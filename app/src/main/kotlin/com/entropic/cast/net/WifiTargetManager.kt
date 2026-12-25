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
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.WifiTarget
import java.net.Inet4Address

/**
 * Real rootless Wi-Fi discovery, active-link inspection, and no-internet hotspot binding.
 *
 * Key Android API 33-36 facts enforced here:
 *  - WifiManager.startScan()/getScanResults() strictly require ACCESS_FINE_LOCATION.
 *  - System Location Services toggle MUST be enabled or Android returns empty scan results.
 *  - Manual Wi-Fi hotspot connections are detected directly via ConnectivityManager.allNetworks.
 */
class WifiTargetManager(private val context: Context) {

    private val appCtx = context.applicationContext
    val wifiManager = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val locationManager =
        appCtx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var scanReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }.getOrDefault(false)

    fun savedPasswordFor(ssid: String): String? =
        prefs.getString(keyForSsid(ssid), null)?.takeIf { it.isNotEmpty() }

    fun savePasswordFor(ssid: String, password: String) {
        if (ssid.isBlank() || password.isEmpty()) return
        prefs.edit().putString(keyForSsid(ssid), password).apply()
    }

    fun forgetPasswordFor(ssid: String) {
        prefs.edit().remove(keyForSsid(ssid)).apply()
    }

    fun findActiveWifiNetwork(): Network? {
        boundNetwork?.let { return it }
        @Suppress("DEPRECATION")
        val all = runCatching { connectivityManager.allNetworks }.getOrDefault(emptyArray())
        for (net in all) {
            val caps = connectivityManager.getNetworkCapabilities(net) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return net
        }
        val active = connectivityManager.activeNetwork ?: return null
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return null
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) active else null
    }

    @SuppressLint("MissingPermission")
    fun inspectActiveWifiLink(): ActiveWifiLink {
        val net = findActiveWifiNetwork()
        val info: WifiInfo? = runCatching { wifiManager.connectionInfo }.getOrNull()
        val lp = net?.let { connectivityManager.getLinkProperties(it) }
        val caps = net?.let { connectivityManager.getNetworkCapabilities(it) }

        val ssidRaw = info?.ssid?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
        val ssid = if (ssidRaw.isBlank() || ssidRaw == "<unknown ssid>") "(hidden/unknown)" else ssidRaw

        val phoneIp = lp?.linkAddresses
            ?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress.orEmpty()

        val gatewayIp = lp?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress.orEmpty()

        val dhcpIp = lp?.dhcpServerAddress?.hostAddress.orEmpty()
        val effectiveGw = gatewayIp.ifBlank { dhcpIp }.ifBlank { inferSubnetDotOne(phoneIp) }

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
                val secured = sec != "OPEN"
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
        if (!hasFineLocation()) {
            onResults(emptyList(), "BLOCKED: ACCESS_FINE_LOCATION not granted (required even on Android 13-16)")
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
                val updated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    intent?.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false) ?: false
                } else true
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

    fun connectAndBindWithoutInternet(
        ssid: String,
        password: String?,
        onStatus: (ok: Boolean, message: String, gatewayIp: String?) -> Unit
    ) {
        releaseBoundNetwork()
        val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (!password.isNullOrEmpty()) specBuilder.setWpa2Passphrase(password)

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specBuilder.build())
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                boundNetwork = network
                connectivityManager.bindProcessToNetwork(network)
                val link = inspectActiveWifiLink()
                if (!password.isNullOrEmpty()) savePasswordFor(ssid, password)
                val gw = link.gatewayIp.takeIf { it.isNotBlank() }
                onStatus(true, "Bound to $ssid (phone=${link.phoneIp}, gw=${gw ?: "unknown"})", gw)
            }

            override fun onUnavailable() {
                onStatus(false, "Network unavailable, cancelled, or passkey rejected", null)
            }

            override fun onLost(network: Network) {
                if (boundNetwork == network) {
                    boundNetwork = null
                    connectivityManager.bindProcessToNetwork(null)
                }
                onStatus(false, "Receiver network link lost", null)
            }
        }
        networkCallback = cb
        runCatching {
            connectivityManager.requestNetwork(request, cb, CONNECT_TIMEOUT_MS)
        }.onFailure { err ->
            networkCallback = null
            onStatus(false, "requestNetwork failed: ${err.message}", null)
        }
    }

    fun releaseBoundNetwork() {
        networkCallback?.let { cb -> runCatching { connectivityManager.unregisterNetworkCallback(cb) } }
        networkCallback = null
        boundNetwork = null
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
        val upper = caps.uppercase()
        return when {
            "SAE" in upper -> "WPA3"
            "WPA2" in upper -> "WPA2"
            "WPA" in upper -> "WPA"
            "WEP" in upper -> "WEP"
            else -> "OPEN"
        }
    }

    private fun keyForSsid(ssid: String): String = "pw_${ssid.hashCode()}"

    companion object {
        private const val PREFS_NAME = "entropic_cast_wifi_creds"
        private const val CONNECT_TIMEOUT_MS = 20_000
    }
}
