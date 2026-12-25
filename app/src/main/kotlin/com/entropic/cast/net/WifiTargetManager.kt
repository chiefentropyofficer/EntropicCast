package com.entropic.cast.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import com.entropic.cast.model.WifiTarget
import java.net.Inet4Address

/**
 * Rootless Wi-Fi target discovery, local credential storage, and no-internet hotspot binding.
 *
 * Passwords are stored strictly in app-private SharedPreferences (never logged or exported).
 * Uses ConnectivityManager.requestNetwork without NET_CAPABILITY_INTERNET so Android does not
 * drop receiver hotspots that lack internet access.
 */
class WifiTargetManager(private val context: Context) {

    private val appCtx = context.applicationContext
    private val wifiManager = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var scanReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile var boundNetwork: Network? = null
        private set

    fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun savedPasswordFor(ssid: String): String? =
        prefs.getString(keyForSsid(ssid), null)?.takeIf { it.isNotEmpty() }

    fun savePasswordFor(ssid: String, password: String) {
        if (ssid.isBlank() || password.isEmpty()) return
        prefs.edit().putString(keyForSsid(ssid), password).apply()
    }

    fun forgetPasswordFor(ssid: String) {
        prefs.edit().remove(keyForSsid(ssid)).apply()
    }

    @SuppressLint("MissingPermission")
    fun currentWifiInfo(): WifiInfo? = runCatching { wifiManager.connectionInfo }.getOrNull()

    fun currentLinkSpeedMbps(): Int = currentWifiInfo()?.linkSpeed?.coerceAtLeast(1) ?: 54

    fun currentRssiDbm(): Int = currentWifiInfo()?.rssi ?: -70

    fun currentGatewayIp(): String? {
        val active = boundNetwork ?: connectivityManager.activeNetwork ?: return null
        val lp = connectivityManager.getLinkProperties(active) ?: return null
        return lp.routes
            .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress
            ?: lp.dhcpServerAddress?.hostAddress
    }

    @SuppressLint("MissingPermission")
    fun readCachedTargets(): List<WifiTarget> {
        if (!hasScanPermission()) return emptyList()
        val connectedSsid = currentWifiInfo()?.ssid
            ?.removePrefix("\"")?.removeSuffix("\"")
            ?.takeIf { it != "<unknown ssid>" }
            .orEmpty()

        val results: List<ScanResult> = runCatching { wifiManager.scanResults }.getOrDefault(emptyList())
        val bestBySsid = LinkedHashMap<String, ScanResult>()
        for (sr in results) {
            val ssid = sr.SSID.orEmpty().trim()
            if (ssid.isEmpty()) continue
            val prev = bestBySsid[ssid]
            if (prev == null || sr.level > prev.level) {
                bestBySsid[ssid] = sr
            }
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
    fun startScan(onResults: (List<WifiTarget>, Boolean) -> Unit) {
        if (!hasScanPermission()) {
            onResults(emptyList(), false)
            return
        }
        unregisterScanReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                unregisterScanReceiver()
                onResults(readCachedTargets(), true)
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
            onResults(readCachedTargets(), false)
        }
    }

    fun connectAndBindWithoutInternet(
        ssid: String,
        password: String?,
        onStatus: (ok: Boolean, message: String, gatewayIp: String?) -> Unit
    ) {
        releaseBoundNetwork()
        val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (!password.isNullOrEmpty()) {
            specBuilder.setWpa2Passphrase(password)
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specBuilder.build())
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                boundNetwork = network
                connectivityManager.bindProcessToNetwork(network)
                val gw = currentGatewayIp()
                if (!password.isNullOrEmpty()) {
                    savePasswordFor(ssid, password)
                }
                onStatus(true, "Bound without internet requirement${if (gw != null) " (gw $gw)" else ""}", gw)
            }

            override fun onUnavailable() {
                onStatus(false, "Network unavailable or passphrase rejected", null)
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
        networkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        boundNetwork = null
        runCatching { connectivityManager.bindProcessToNetwork(null) }
    }

    fun unregisterScanReceiver() {
        scanReceiver?.let { r ->
            runCatching { appCtx.unregisterReceiver(r) }
        }
        scanReceiver = null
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
