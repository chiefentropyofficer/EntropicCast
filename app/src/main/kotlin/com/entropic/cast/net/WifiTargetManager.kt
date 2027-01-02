package com.entropic.cast.net

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.probe.LanPrefix
import com.entropic.cast.probe.WifiP2pMiracastScanner
import java.net.Inet4Address

/**
 * Unified OS-synced Wi-Fi link observer and LAN socket binder.
 *
 * Android OS Settings is the single source of truth for Wi-Fi connections and saved
 * Wi-Fi credentials (no split in-app Wi-Fi keychain or temporary WifiNetworkSpecifier).
 * Registers a live ConnectivityManager.NetworkCallback for TRANSPORT_WIFI (including
 * no-internet SoftAP dongles) so switching Wi-Fi outside the app syncs immediately.
 */
class WifiTargetManager(private val context: Context) {

    private val appCtx = context.applicationContext
    val wifiManager = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val locationManager =
        appCtx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cbLock = Any()
    private var osWifiCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var observedWifiNetwork: Network? = null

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

    /**
     * Opens Android's native Wi-Fi switcher panel (uses the real OS Wi-Fi keychain),
     * falling back to full Wi-Fi Settings on ROMs without Settings Panel support.
     */
    fun openOsWifiSettings(activity: Activity) {
        val panelIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            null
        }
        val launchedPanel = panelIntent != null && runCatching {
            if (panelIntent.resolveActivity(activity.packageManager) != null) {
                activity.startActivity(panelIntent)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (!launchedPanel) {
            runCatching { activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
    }

    /**
     * Subscribes to live OS Wi-Fi network transitions (both Home WLAN with internet and
     * no-internet SoftAP display dongles). Automatically re-binds process sockets to the
     * active non-VPN Wi-Fi network and notifies [onLinkChanged] on the main thread.
     */
    fun startObservingOsWifi(onLinkChanged: (ActiveWifiLink) -> Unit) {
        stopObservingOsWifi()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // Critically omit NET_CAPABILITY_INTERNET so no-internet SoftAP dongles fire too!
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handleWifiUpdate(this, network, onLinkChanged)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                handleWifiUpdate(this, network, onLinkChanged)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    handleWifiUpdate(this, network, onLinkChanged)
                }
            }

            override fun onLost(network: Network) {
                val wasObserved = synchronized(cbLock) {
                    if (osWifiCallback !== this) return
                    val was = observedWifiNetwork == network
                    if (was) observedWifiNetwork = null
                    was
                }
                if (wasObserved) {
                    // Wi-Fi Direct / Miracast peers observed on the lost link must not leak
                    // into later probe verdicts (audit Low-25).
                    WifiP2pMiracastScanner.clearPeers()
                }
                synchronized(cbLock) {
                    if (osWifiCallback !== this) return
                }
                bindToActiveWifiForLan()
                val link = inspectActiveWifiLink()
                mainHandler.post { onLinkChanged(link) }
            }
        }
        synchronized(cbLock) { osWifiCallback = cb }
        runCatching { connectivityManager.registerNetworkCallback(req, cb) }
    }

    private fun handleWifiUpdate(
        callback: ConnectivityManager.NetworkCallback,
        network: Network,
        onLinkChanged: (ActiveWifiLink) -> Unit
    ) {
        val caps = runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        val prev = synchronized(cbLock) {
            if (osWifiCallback !== callback) return
            val p = observedWifiNetwork
            observedWifiNetwork = network
            p
        }
        if (prev != null && prev != network) {
            // The OS moved to a DIFFERENT Wi-Fi network: Wi-Fi Direct / Miracast peers observed
            // on the old link must not outlive it (audit Low-25) — the 60 s staleness window
            // would otherwise leak a stale WFD sink into the new link's probe verdicts.
            WifiP2pMiracastScanner.clearPeers()
        } else if (prev == null) {
            // R3-Low7: observation is (re)starting with no remembered link — the Wi-Fi may
            // have CHANGED while nobody was watching, so any WFD peers still cached from a
            // previous observation window are suspect for the same staleness reason.
            WifiP2pMiracastScanner.clearPeers()
        }
        synchronized(cbLock) {
            if (osWifiCallback !== callback) return
            runCatching { connectivityManager.bindProcessToNetwork(network) }
        }
        val link = inspectActiveWifiLink()
        mainHandler.post { onLinkChanged(link) }
    }

    fun stopObservingOsWifi() {
        val cb = synchronized(cbLock) {
            val existing = osWifiCallback
            osWifiCallback = null
            observedWifiNetwork = null
            existing
        }
        if (cb != null) {
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        // Self-balancing: also drop any process bind so stopping observation never leaves sockets pinned to a dead Wi-Fi.
        runCatching { connectivityManager.bindProcessToNetwork(null) }
    }

    fun findActiveWifiNetwork(): Network? {
        observedWifiNetwork?.let { net ->
            val caps = runCatching { connectivityManager.getNetworkCapabilities(net) }.getOrNull()
            if (caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                return net
            }
        }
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
     * Always binds process sockets to the current OS non-VPN Wi-Fi network so probes and
     * streams stay on wlan0 (even on no-internet SoftAP dongles while mobile data is on).
     */
    fun bindToActiveWifiForLan(): Boolean {
        val wifi = findActiveWifiNetwork()
        if (wifi == null) {
            runCatching { connectivityManager.bindProcessToNetwork(null) }
            return false
        }
        return runCatching {
            connectivityManager.bindProcessToNetwork(wifi)
        }.getOrDefault(false)
    }

    fun releaseBoundNetwork() {
        stopObservingOsWifi()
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
        val legacyInfo: WifiInfo? = runCatching { wifiManager.connectionInfo }.getOrNull()
        val info: WifiInfo? = capsWifi ?: legacyInfo

        val capsSsid = capsWifi?.ssid?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
        val legacySsid = legacyInfo?.ssid?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
        val ssidRaw = if (capsSsid.isNotBlank() && capsSsid != "<unknown ssid>") capsSsid else legacySsid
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
        // Gateway inference generalized to ANY prefix length (audit M-20): network address + 1
        // within the phone's real prefix (/24 keeps the legacy x.y.z.1 behavior exactly;
        // invalid/unknown lengths fall back to /24 inside LanPrefix).
        val effectiveGw = gatewayIp.ifBlank { dhcpIp }.ifBlank {
            LanPrefix.networkAddressPlusOne(phoneIp, prefixLen)
        }

        val connected = net != null && phoneIp.isNotBlank()
        return ActiveWifiLink(
            connected = connected,
            ssid = ssid,
            phoneIp = phoneIp,
            gatewayIp = effectiveGw,
            dhcpServerIp = dhcpIp,
            linkSpeedMbps = info?.linkSpeed ?: -1,
            rssiDbm = info?.rssi ?: -127,
            frequencyMhz = info?.frequency ?: -1,
            // R6-H2: VALIDATED is honest internet TELEMETRY; the CLAIM (below) is the
            // link-kind truth — classification must never key on validation (an ISP
            // outage / captive portal / join-lag WLAN still claims INTERNET and must keep
            // its LAN recipes, QR lane, and bitrate ceilings).
            hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            internetClaimed = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        )
    }

    /**
     * Generalized same-subnet check (audit M-20): an InetAddress-based mask compare at
     * [prefixLen] (invalid/unknown lengths fall back to /24), so /16 and /8 LANs work.
     */
    fun isSameSubnet(ipA: String, ipB: String, prefixLen: Int): Boolean =
        LanPrefix.samePrefix(ipA, ipB, prefixLen)

    /** Legacy /24 comparison kept for existing call sites; identical behavior, now routed
     *  through the generalized [isSameSubnet] mask compare. */
    fun isSameSlash24(ipA: String, ipB: String): Boolean = isSameSubnet(ipA, ipB, 24)

    /**
     * Prefix length of the active Wi-Fi link's IPv4 address (24 when unknown/invalid) —
     * pass to `KnownLanDisplayStore` prefix-aware lookups and [isSameSubnet] (audit M-20).
     */
    fun activeLinkPrefixLength(): Int {
        val net = findActiveWifiNetwork() ?: return 24
        val lp = runCatching { connectivityManager.getLinkProperties(net) }.getOrNull() ?: return 24
        val len = lp.linkAddresses.firstOrNull {
            val a = it.address
            a is Inet4Address && !a.isLoopbackAddress
        }?.prefixLength ?: 24
        return LanPrefix.effectivePrefixLen(len)
    }

    /**
     * True when the current Wi-Fi link is a DIRECT SoftAP-style dongle link (audit M-12):
     * the connected network does not claim NET_CAPABILITY_INTERNET at all — unlike an
     * infrastructure WLAN whose ISP validation merely failed (ISP outage), which still
     * CLAIMS the capability and only loses NET_CAPABILITY_VALIDATED.
     *
     * Router-gateway exclusion (`RouterGuardPolicy`) is keyed on THIS flag, never on
     * validation, so an ISP outage can no longer re-enable router-IP poisoning.
     * Conservative by design: when the capability claim is ambiguous the gateway gets
     * excluded (the dongle flow still targets its gateway through the direct-probe and
     * host auto-fill paths — only the "Recent" row is skipped).
     */
    fun isCurrentLinkSoftAp(): Boolean {
        val net = findActiveWifiNetwork() ?: return false
        val caps = runCatching { connectivityManager.getNetworkCapabilities(net) }.getOrNull() ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // R4-13: the dead `isPhoneIpInCgnatRange()` wrapper was removed. The round-3
    // disposition said "wired and live" but the probe lane actually reads the phone IP
    // via CastProbeEngine.currentPhoneIpForVpnCheck() + LanPrefix.isCgnat directly —
    // this wrapper had zero callers (and, after R4-1, a CGNAT link is only ever a
    // corroborating signal there, never a standalone verdict).
}
