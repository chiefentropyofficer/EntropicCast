package com.entropic.cast.probe

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Read-only Wi-Fi Direct / Miracast Sink peer detector using stock Android [WifiP2pManager].
 *
 * Stock Android restricts creating a Miracast source (`setWfdInfo` requires privileged
 * `CONFIGURE_WIFI_DISPLAY`), so this scanner strictly performs read-only peer discovery to
 * identify nearby Wi-Fi Display / Miracast sinks (e.g., JVC Kindlink, LG Screen Share,
 * Samsung Smart View) and guide the user cleanly to Android's native Wireless Display toggle.
 */
object WifiP2pMiracastScanner {

    private data class SinkSnapshot(val names: List<String>, val foundAtMs: Long) {
        fun isFresh(nowMs: Long, maxAgeMs: Long): Boolean = names.isNotEmpty() && (nowMs - foundAtMs) <= maxAgeMs
    }

    private val scanning = AtomicBoolean(false)
    @Volatile private var lastSink: SinkSnapshot = SinkSnapshot(emptyList(), 0L)

    /** Returns true if a read-only Wi-Fi Direct / Miracast display sink was observed within [maxAgeMs]. */
    fun hasRecentWfdSink(maxAgeMs: Long = 60_000L): Boolean =
        lastSink.isFresh(System.currentTimeMillis(), maxAgeMs)

    fun recentWfdSinkNames(maxAgeMs: Long = 60_000L): List<String> {
        val snap = lastSink
        return if (snap.isFresh(System.currentTimeMillis(), maxAgeMs)) snap.names else emptyList()
    }

    /**
     * Clears remembered Wi-Fi Direct / Miracast sink peers (audit Low-25). Peer state is
     * global and otherwise survives only on a 60 s staleness window — a peer observed on
     * one Wi-Fi link must never leak into a different link's probe verdicts, so this is
     * called on every Wi-Fi network change (see `WifiTargetManager` link transitions).
     * Safe to call any time, including while a scan is in flight.
     */
    fun clearPeers() {
        lastSink = SinkSnapshot(emptyList(), 0L)
    }

    @SuppressLint("MissingPermission")
    fun scanOnce(
        context: Context,
        onSinksFound: ((List<String>) -> Unit)? = null,
        onLog: (ProbeLogEntry) -> Unit
    ) {
        if (!hasRequiredPermissions(context)) return
        if (!scanning.compareAndSet(false, true)) return

        val appCtx = context.applicationContext
        val mgr = appCtx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            scanning.set(false)
            return
        }
        val mainLooper = Looper.getMainLooper()
        val channel = runCatching { mgr.initialize(appCtx, mainLooper, null) }.getOrNull()
        if (channel == null) {
            scanning.set(false)
            return
        }

        val handler = Handler(mainLooper)
        val cleaned = AtomicBoolean(false)
        val peerReq = java.util.concurrent.atomic.AtomicReference<Runnable?>(null)
        fun teardown(stalled: Boolean) {
            if (!cleaned.compareAndSet(false, true)) return
            peerReq.getAndSet(null)?.let { handler.removeCallbacks(it) }
            if (stalled) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "WFD_P2P", "discoverPeers/requestPeers callback never fired; releasing scan after 4s"))
            }
            runCatching { mgr.stopPeerDiscovery(channel, null) }
            runCatching { channel.close() }
            scanning.set(false)
        }
        // Watchdog: a never-firing discoverPeers/requestPeers callback must not wedge `scanning`
        // forever — force the same idempotent teardown after ~4s if no callback released it first.
        val watchdog = Runnable { teardown(stalled = true) }
        fun cleanup() {
            handler.removeCallbacks(watchdog)
            peerReq.getAndSet(null)?.let { handler.removeCallbacks(it) }
            teardown(stalled = false)
        }
        handler.postDelayed(watchdog, 4_000L)

        runCatching {
            mgr.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (cleaned.get()) return
                    val req = Runnable {
                        if (cleaned.get()) return@Runnable
                        runCatching {
                            mgr.requestPeers(channel) { peerList ->
                                val devices = peerList?.deviceList.orEmpty()
                                val sinks = devices.filter { isLikelyDisplaySink(it) }
                                val names = sinks.map { it.deviceName.ifBlank { "Unnamed" } }
                                if (names.isNotEmpty()) {
                                    lastSink = SinkSnapshot(names, System.currentTimeMillis())
                                    runCatching { onSinksFound?.invoke(names) }
                                }
                                for (d in sinks) {
                                    val wfdTag = if (isWfdSink(d)) " [WFD-Sink]" else ""
                                    val msg = "Miracast / Wi-Fi Display peer nearby: ${d.deviceName.ifBlank { "Unnamed" }}$wfdTag (use Settings -> System Wireless Display)"
                                    SessionTimeline.state("WFD_P2P", msg)
                                    onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "WFD_P2P", msg))
                                }
                                if (sinks.isEmpty() && devices.isNotEmpty()) {
                                    onLog(
                                        ProbeLogEntry(
                                            System.currentTimeMillis(),
                                            ProbeLevel.INFO,
                                            "WFD_P2P",
                                            "Wi-Fi Direct saw ${devices.size} non-display peer(s)"
                                        )
                                    )
                                }
                                cleanup()
                            }
                        }.onFailure { cleanup() }
                    }
                    peerReq.set(req)
                    if (!cleaned.get()) {
                        handler.postDelayed(req, 2_200L)
                    } else {
                        peerReq.set(null)
                    }
                }

                override fun onFailure(reason: Int) {
                    cleanup()
                }
            })
        }.onFailure {
            cleanup()
        }
    }

    private fun hasRequiredPermissions(context: Context): Boolean {
        val hasFine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasNearby = context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
            return hasNearby || hasFine
        }
        return hasFine
    }

    private fun isWfdSink(device: WifiP2pDevice): Boolean {
        val info = runCatching { device.wfdInfo }.getOrNull() ?: return false
        return info.isEnabled && (info.deviceType == android.net.wifi.p2p.WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK ||
            info.deviceType == android.net.wifi.p2p.WifiP2pWfdInfo.DEVICE_TYPE_SECONDARY_SINK ||
            info.deviceType == android.net.wifi.p2p.WifiP2pWfdInfo.DEVICE_TYPE_SOURCE_OR_PRIMARY_SINK)
    }

    private fun isLikelyDisplaySink(device: WifiP2pDevice): Boolean {
        if (isWfdSink(device)) return true
        val type = device.primaryDeviceType.orEmpty()
        // WPS category 7 = Displays (TV, projector, monitor). R6: real Miracast sink TVs
        // overwhelmingly advertise the Wi-Fi Alliance vendor-specific form "8-0050F204-5"
        // (category 8 + WFA OUI + WFD subcategory — e.g. Roku 4, Realtek dongles, field
        // wpa_supplicant logs); the old "7-" only check missed them, so the OS-Miracast
        // guidance recipe never appeared for exactly the Miracast-capable TVs this
        // scanner exists to find.
        if (type.startsWith("7-") || type.startsWith("8-0050F204-")) return true
        val name = device.deviceName.orEmpty().lowercase()
        return "tv" in name || "display" in name || "cast" in name || "mirror" in name || "kindlink" in name || "screen" in name
    }
}
