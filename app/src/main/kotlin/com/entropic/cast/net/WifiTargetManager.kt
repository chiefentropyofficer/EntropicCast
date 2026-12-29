package com.entropic.cast.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.WifiTarget
import java.net.Inet4Address
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Real rootless Wi-Fi discovery, active-link inspection, and no-internet hotspot binding.
 */
class WifiTargetManager(private val context: Context) {

    private val appCtx = context.applicationContext
    val wifiManager = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val locationManager =
        appCtx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cbLock = Any()
    private val keyLock = Any()
    private var scanReceiver: BroadcastReceiver? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var pendingLinkReport: Runnable? = null
    @Volatile var boundNetwork: Network? = null
        private set

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.NEARBY_WIFI_DEVICES
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }

    fun hasFineLocation(): Boolean =
        appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasNearbyWifi(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun hasAllScanPermissions(): Boolean = hasFineLocation() && hasNearbyWifi()

    fun isLocationServiceEnabled(): Boolean = runCatching {
        locationManager.isLocationEnabled
    }.getOrDefault(false)

    fun savedPasswordFor(ssid: String): String? {
        val encKey = encKeyForSsid(ssid)
        val encoded = prefs.getString(encKey, null)
        if (!encoded.isNullOrEmpty()) {
            val decrypted = decryptSecret(encoded)
            if (!decrypted.isNullOrEmpty()) return decrypted
        }
        // One-time migration from legacy plaintext hashCode key.
        val legacyKey = legacyKeyForSsid(ssid)
        val legacyVal = prefs.getString(legacyKey, null)?.takeIf { it.isNotEmpty() } ?: return null
        if (savePasswordFor(ssid, legacyVal)) {
            prefs.edit().remove(legacyKey).apply()
        }
        return legacyVal
    }

    fun savePasswordFor(ssid: String, password: String): Boolean {
        if (ssid.isBlank() || password.isEmpty()) return false
        val encrypted = encryptSecret(password) ?: return false
        prefs.edit()
            .putString(encKeyForSsid(ssid), encrypted)
            .remove(legacyKeyForSsid(ssid))
            .apply()
        return true
    }

    fun forgetPasswordFor(ssid: String) {
        prefs.edit()
            .remove(encKeyForSsid(ssid))
            .remove(legacyKeyForSsid(ssid))
            .apply()
    }

    fun findActiveWifiNetwork(): Network? {
        boundNetwork?.let { return it }
        connectivityManager.activeNetwork?.let { active ->
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                return active
            }
        }
        @Suppress("DEPRECATION")
        val all = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())
        for (net in all) {
            val caps = connectivityManager.getNetworkCapabilities(net) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                return net
            }
        }
        return null
    }

    fun isVpnActive(): Boolean {
        connectivityManager.activeNetwork?.let { active ->
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true
        }
        @Suppress("DEPRECATION")
        val all = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())
        return all.any { net ->
            connectivityManager.getNetworkCapabilities(net)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    /**
     * Binds process sockets to the active non-VPN Wi-Fi network so LAN probes/casts
     * stay on wlan0 instead of leaking onto cellular/CGNAT (100.64.0.0/10) or a
     * non-lockdown VPN tunnel. Does not interfere with SoftAP specifier binds.
     */
    fun bindToActiveWifiForLan(): Boolean {
        if (boundNetwork != null) return true
        val wifi = findActiveWifiNetwork()
        if (wifi == null) {
            runCatching { connectivityManager.bindProcessToNetwork(null) }
            return false
        }
        return runCatching {
            connectivityManager.bindProcessToNetwork(wifi)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun inspectActiveWifiLink(): ActiveWifiLink {
        val net = findActiveWifiNetwork()
        val lp = net?.let { connectivityManager.getLinkProperties(it) }
        val caps = net?.let { connectivityManager.getNetworkCapabilities(it) }
        val capsWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            caps?.transportInfo as? WifiInfo
        } else {
            null
        }
        @Suppress("DEPRECATION")
        val info: WifiInfo? = capsWifi ?: runCatching { wifiManager.connectionInfo }.getOrNull()

        val ssidRaw = info?.ssid?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
        val ssid = if (ssidRaw.isBlank() || ssidRaw == "<unknown ssid>") "(hidden/unknown)" else ssidRaw

        val ipv4Link = lp?.linkAddresses?.firstOrNull {
            val a = it.address
            a is Inet4Address && !a.isLoopbackAddress
        }
        val phoneIp = ipv4Link?.address?.hostAddress.orEmpty()
        val prefixLen = ipv4Link?.prefixLength ?: -1

        val gatewayIp = lp?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress.orEmpty()

        val dhcpIp = lp?.dhcpServerAddress?.hostAddress.orEmpty()
        val effectiveGw = gatewayIp.ifBlank { dhcpIp }.ifBlank {
            if (prefixLen == 24) inferSubnetDotOne(phoneIp) else ""
        }

        val connected = net != null || phoneIp.isNotBlank()
        return ActiveWifiLink(
            connected = connected,
            ssid = ssid,
            phoneIp = phoneIp,
            gatewayIp = effectiveGw,
            dhcpServerIp = dhcpIp,
            linkSpeedMbps = info?.linkSpeed ?: -1,
            rssiDbm = info?.rssi ?: -127,
            frequencyMhz = info?.frequency ?: -1,
            hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        )
    }

    @SuppressLint("MissingPermission")
    fun readCachedTargets(): List<WifiTarget> {
        if (!hasFineLocation()) return emptyList()
        @Suppress("DEPRECATION")
        val connectedSsid = runCatching {
            wifiManager.connectionInfo?.ssid?.removePrefix("\"")?.removeSuffix("\"")
        }.getOrNull()?.takeIf { it != "<unknown ssid>" }.orEmpty()

        val results: List<ScanResult> = runCatching { wifiManager.scanResults }.getOrDefault(emptyList())
        val bestBySsid = LinkedHashMap<String, ScanResult>()
        for (sr in results) {
            val ssid = sr.SSID.orEmpty().trim()
            if (ssid.isEmpty()) continue
            val prev = bestBySsid[ssid]
            if (prev == null || sr.level > prev.level) bestBySsid[ssid] = sr
        }
        return bestBySsid.values
            .sortedByDescending { it.level }
            .map { sr ->
                val ssid = sr.SSID.orEmpty().trim()
                val sec = securityLabel(sr.capabilities.orEmpty())
                val secured = sec != "OPEN" && sec != "OWE"
                WifiTarget(
                    ssid = ssid,
                    bssid = sr.BSSID.orEmpty(),
                    rssiDbm = sr.level,
                    frequencyMhz = sr.frequency,
                    requiresPassword = secured,
                    securityLabel = sec,
                    hasSavedPassword = secured && !savedPasswordFor(ssid).isNullOrEmpty(),
                    isConnected = ssid == connectedSsid
                )
            }
    }

    @Suppress("DEPRECATION")
    fun startScan(onResults: (targets: List<WifiTarget>, statusNote: String) -> Unit) {
        if (!hasAllScanPermissions()) {
            onResults(emptyList(), "BLOCKED: Wi-Fi scan permissions not granted (Location + Nearby Wi-Fi on Android 13-16)")
            return
        }
        if (!isLocationServiceEnabled()) {
            onResults(readCachedTargets(), "BLOCKED: System Location toggle is OFF (Android hides Wi-Fi scan results when Location is off)")
            return
        }
        if (!wifiManager.isWifiEnabled) {
            onResults(emptyList(), "BLOCKED: Wi-Fi radio is turned OFF")
            return
        }
        unregisterScanReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val updated = intent?.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false) ?: false
                unregisterScanReceiver()
                val list = readCachedTargets()
                val note = if (updated) {
                    "Live scan complete: ${list.size} SSID(s)"
                } else {
                    "Scan throttled (4/2min limit): ${list.size} cached SSID(s)"
                }
                onResults(list, note)
            }
        }
        scanReceiver = receiver
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appCtx.registerReceiver(receiver, filter)
        }
        val started = runCatching { wifiManager.startScan() }.getOrDefault(false)
        if (!started) {
            unregisterScanReceiver()
            val list = readCachedTargets()
            onResults(list, "startScan() returned false (throttled or denied): ${list.size} cached SSID(s)")
        }
    }

    @SuppressLint("MissingPermission")
    private fun isWpa3Only(ssid: String): Boolean {
        if (!hasFineLocation()) return false
        val sr = runCatching { wifiManager.scanResults }.getOrDefault(emptyList())
            .filter { it.SSID.orEmpty().trim() == ssid }
            .maxByOrNull { it.level } ?: return false
        val upper = sr.capabilities.orEmpty().uppercase(Locale.ROOT)
        return "SAE" in upper && "PSK" !in upper
    }

    fun connectAndBindWithoutInternet(
        ssid: String,
        password: String?,
        onStatus: (ok: Boolean, message: String, gatewayIp: String?) -> Unit
    ) {
        releaseBoundNetwork()
        val request = try {
            val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            if (!password.isNullOrEmpty()) {
                if (isWpa3Only(ssid)) {
                    specBuilder.setWpa3Passphrase(password)
                } else {
                    specBuilder.setWpa2Passphrase(password)
                }
            }
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specBuilder.build())
                .build()
        } catch (err: IllegalArgumentException) {
            onStatus(false, "Invalid Wi-Fi passphrase: ${err.message ?: "must be 8-63 ASCII characters"}", null)
            return
        }

        val reported = AtomicBoolean(false)
        lateinit var cb: ConnectivityManager.NetworkCallback

        fun emitConnectedIfReady(force: Boolean) {
            val isActive = synchronized(cbLock) { networkCallback === cb }
            if (!isActive) return
            val link = inspectActiveWifiLink()
            if (!force && link.phoneIp.isBlank() && link.gatewayIp.isBlank()) return
            if (!reported.compareAndSet(false, true)) return
            synchronized(cbLock) {
                if (networkCallback !== cb) return
                pendingLinkReport?.let { mainHandler.removeCallbacks(it) }
                pendingLinkReport = null
            }
            if (!password.isNullOrEmpty()) savePasswordFor(ssid, password)
            val gw = link.gatewayIp.takeIf { it.isNotBlank() }
            onStatus(true, "Bound to $ssid (phone=${link.phoneIp.ifBlank { "?" }}, gw=${gw ?: "unknown"})", gw)
        }

        cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(cbLock) {
                    if (networkCallback !== this) return
                    boundNetwork = network
                    connectivityManager.bindProcessToNetwork(network)
                }
                emitConnectedIfReady(force = false)
                if (!reported.get()) {
                    val fallback = Runnable { emitConnectedIfReady(force = true) }
                    val posted = synchronized(cbLock) {
                        if (networkCallback !== this) false
                        else {
                            pendingLinkReport?.let { mainHandler.removeCallbacks(it) }
                            pendingLinkReport = fallback
                            true
                        }
                    }
                    if (posted) mainHandler.postDelayed(fallback, LINK_PROPS_GRACE_MS)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                val active = synchronized(cbLock) { networkCallback === this && boundNetwork == network }
                if (!active) return
                emitConnectedIfReady(force = false)
            }

            override fun onUnavailable() {
                val mine = synchronized(cbLock) {
                    if (networkCallback !== this) false
                    else {
                        pendingLinkReport?.let { mainHandler.removeCallbacks(it) }
                        pendingLinkReport = null
                        networkCallback = null
                        true
                    }
                }
                if (!mine) return
                onStatus(false, "Network unavailable, cancelled, or passkey rejected", null)
            }

            override fun onLost(network: Network) {
                val mine = synchronized(cbLock) {
                    if (networkCallback !== this) false
                    else {
                        pendingLinkReport?.let { mainHandler.removeCallbacks(it) }
                        pendingLinkReport = null
                        networkCallback = null
                        if (boundNetwork == network) {
                            boundNetwork = null
                            connectivityManager.bindProcessToNetwork(null)
                        }
                        true
                    }
                }
                if (!mine) return
                runCatching { connectivityManager.unregisterNetworkCallback(this) }
                onStatus(false, "Receiver network link lost", null)
            }
        }
        synchronized(cbLock) { networkCallback = cb }
        runCatching {
            connectivityManager.requestNetwork(request, cb, CONNECT_TIMEOUT_MS)
        }.onFailure { err ->
            synchronized(cbLock) {
                if (networkCallback === cb) networkCallback = null
            }
            onStatus(false, "requestNetwork failed: ${err.message}", null)
        }
    }

    fun releaseBoundNetwork() {
        val cb: ConnectivityManager.NetworkCallback?
        synchronized(cbLock) {
            pendingLinkReport?.let { mainHandler.removeCallbacks(it) }
            pendingLinkReport = null
            cb = networkCallback
            networkCallback = null
            boundNetwork = null
        }
        if (cb != null) runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        runCatching { connectivityManager.bindProcessToNetwork(null) }
    }

    fun unregisterScanReceiver() {
        scanReceiver?.let { r -> runCatching { appCtx.unregisterReceiver(r) } }
        scanReceiver = null
    }

    private fun inferSubnetDotOne(phoneIp: String): String {
        val parts = phoneIp.split(".")
        return if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}.1" else ""
    }

    private fun securityLabel(caps: String): String {
        val upper = caps.uppercase(Locale.ROOT)
        return when {
            "EAP" in upper -> "EAP"
            "SAE" in upper -> "WPA3"
            "WPA2" in upper || "RSN" in upper -> "WPA2"
            "WPA" in upper || "PSK" in upper -> "WPA"
            "WEP" in upper -> "WEP"
            "OWE" in upper -> "OWE"
            else -> "OPEN"
        }
    }

    private fun legacyKeyForSsid(ssid: String): String = "pw_${ssid.hashCode()}"

    private fun encKeyForSsid(ssid: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(ssid.toByteArray(Charsets.UTF_8))
        return "pw2_${digest.joinToString("") { "%02x".format(Locale.ROOT, it) }}"
    }

    private fun getOrCreateKey(): SecretKey = synchronized(keyLock) {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encryptSecret(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        "${Base64.encodeToString(iv, Base64.NO_WRAP)}:${Base64.encodeToString(ct, Base64.NO_WRAP)}"
    }.getOrNull()

    private fun decryptSecret(stored: String): String? = runCatching {
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2) return null
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ct = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    companion object {
        private const val PREFS_NAME = "entropic_cast_wifi_creds"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "entropic_cast_wifi_pw_key"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val LINK_PROPS_GRACE_MS = 1_500L
    }
}
