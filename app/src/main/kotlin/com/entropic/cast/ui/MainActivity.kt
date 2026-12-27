package com.entropic.cast.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.log.LogManager
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.ReceiverVector
import com.entropic.cast.model.WifiTarget
import com.entropic.cast.net.WifiTargetManager
import com.entropic.cast.probe.AirPlayRtspClient
import com.entropic.cast.probe.CastProbeEngine
import com.entropic.cast.sink.LoopbackSinkServer
import com.entropic.cast.stream.AirPlayUdpStreamer
import com.entropic.cast.stream.TestStreamServer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * EntropicCast Phase 2D Real Test & Protocol Console.
 * Real transmission pipelines for AirPlay UDP & DLNA A/V stream with live telemetry.
 *
 * Mode exclusivity (this revision): starting any cast mode (AIRPLAY / HLS CAST /
 * MPEG-TS / RUN AUDIT) first stops every other stream, so one test equals one
 * encoder at a time. A dead AirPlay control link now stops the whole session
 * instead of streaming into the void.
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var wifiManager: WifiTargetManager
    private lateinit var probeEngine: CastProbeEngine
    private lateinit var testStreamServer: TestStreamServer
    private lateinit var rtspClient: AirPlayRtspClient
    private lateinit var airPlayStreamer: AirPlayUdpStreamer
    private lateinit var sinkServer: LoopbackSinkServer

    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    private lateinit var linkInfoText: TextView
    private lateinit var hostInput: EditText
    private lateinit var encoderLabel: TextView
    private lateinit var wifiStatusText: TextView
    private lateinit var wifiListContainer: LinearLayout
    private lateinit var diagText: TextView
    private lateinit var diagScroll: ScrollView
    private lateinit var masterLogBadge: TextView
    private lateinit var airPlayBtn: TextView
    private lateinit var audit: com.entropic.cast.diag.AuditRunner

    private val logLines = ArrayDeque<String>()
    private var targets: List<WifiTarget> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wifiManager = WifiTargetManager(this)
        testStreamServer = TestStreamServer(this) { entry -> mainHandler.post { appendLog(entry) } }
        audit = com.entropic.cast.diag.AuditRunner(testStreamServer, { e -> mainHandler.post { appendLog(e) } }, { t -> autoAppendToMasterLog("AUDIT", t) })
        rtspClient = AirPlayRtspClient { entry -> mainHandler.post { appendLog(entry) } }
        airPlayStreamer = AirPlayUdpStreamer(this) { entry ->
            mainHandler.post {
                appendLog(entry)
                if (entry.tag == "AIRPLAY_UDP_STATS") autoAppendToMasterLog("AIRPLAY_UDP_STATS", entry.message)
            }
        }
        probeEngine = CastProbeEngine(
            wifiManager = wifiManager.wifiManager,
            onLog = { entry -> mainHandler.post { appendLog(entry) } },
            onVectorUpdate = { v -> mainHandler.post { updateVectorUi(v) } }
        )
        sinkServer = LoopbackSinkServer(this) { entry -> mainHandler.post { appendLog(entry) } }

        setContentView(buildRootLayout())
        inspectEncoders()
        refreshActiveLink()
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "INIT", "EntropicCast v0.4 Phase 2D Console Ready"))
        if (!wifiManager.hasAllScanPermissions()) requestPermissions(wifiManager.requiredPermissions(), REQ_WIFI_PERM)
        else runWifiScan()
    }

    override fun onResume() {
        super.onResume()
        refreshActiveLink()
    }

    override fun onDestroy() {
        airPlayStreamer.stopStreaming()
        rtspClient.disconnect()
        testStreamServer.stopServer()
        sinkServer.stopReceiver()
        wifiManager.unregisterScanReceiver()
        probeEngine.stopAll()
        wifiManager.releaseBoundNetwork()
        autoAppendToMasterLog("SESSION_END", "App closed cleanly.")
        super.onDestroy()
    }

    private fun buildRootLayout(): View {
        val scroll = ScrollView(this).apply { setBackgroundColor(EntropicCastTheme.BG); isFillViewport = true }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(16), dp(14), dp(24))
        }
        root.addView(buildHeader())
        root.addView(buildActiveLinkCard())
        root.addView(buildProbeControlCard())
        root.addView(buildDiagnosticCard())
        root.addView(buildWifiCard())
        scroll.addView(root)
        return scroll
    }

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        statusDot = View(this).apply {
            background = EntropicCastTheme.dotDrawable(EntropicCastTheme.CYAN)
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(10) }
        }
        row.addView(statusDot)
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
                text = "EntropicCast"; setTextColor(EntropicCastTheme.TEXT_PRIMARY); setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); paint.isFakeBoldText = true
        })
        statusLabel = TextView(this).apply {
            text = "Phase 2D • Live AirPlay UDP & DLNA A/V"; setTextColor(EntropicCastTheme.TEXT_SECONDARY); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        titleCol.addView(statusLabel); row.addView(titleCol)
        masterLogBadge = EntropicCastTheme.makeBadge(this, "MASTER LOG", EntropicCastTheme.EMERALD, EntropicCastTheme.SURFACE)
        row.addView(masterLogBadge)
        return row
    }

    private fun buildActiveLinkCard(): View {
        val card = makeSectionCard("ACTIVE WI-FI LINK & HARDWARE CHECK")
        linkInfoText = TextView(this).apply {
            setTextColor(EntropicCastTheme.TEXT_PRIMARY); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f); typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        card.addView(linkInfoText)
        encoderLabel = TextView(this).apply {
            setTextColor(EntropicCastTheme.TEXT_SECONDARY); setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f); typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }
        card.addView(encoderLabel)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        btnRow.addView(makeActionButton("LOC SETTINGS", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.AMBER) { runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } })
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        btnRow.addView(makeActionButton("REFRESH LINK", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) { refreshActiveLink() })
        card.addView(btnRow)
        return card
    }

    private fun buildProbeControlCard(): View {
        val card = makeSectionCard("REAL PROTOCOL & TRANSMISSION CONTROLS")
        hostInput = EditText(this).apply {
            hint = "Target IP (auto-filled from gateway)"
            setHintTextColor(EntropicCastTheme.TEXT_MUTED); setTextColor(EntropicCastTheme.TEXT_PRIMARY); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f); setSingleLine(true)
            background = EntropicCastTheme.cardDrawable(this@MainActivity, EntropicCastTheme.BG, EntropicCastTheme.BORDER, 8f); setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        card.addView(hostInput)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }

        airPlayBtn = makeActionButton("AIRPLAY RTSP+UDP", EntropicCastTheme.CYAN, EntropicCastTheme.BG) {
            val host = hostInput.text.toString().trim()
            when {
                audit.isBusy() -> appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "MODE", "Audit run in progress - AirPlay start refused (one mode at a time)"))
                airPlayStreamer.isRunning() || rtspClient.isConnected() -> {
                    stopAllCastStreams("AirPlay manual stop")
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "AIRPLAY", "Stopped AirPlay session"))
                }
                else -> {
                    refreshActiveLink()
                    Thread {
                        stopAllCastStreams("AirPlay start")
                        Thread.sleep(400) // let the previous mode's encoder finish releasing
                        val res = rtspClient.executeRtspHandshake(host, 7000)
                        autoAppendToMasterLog("AIRPLAY_RTSP", res.summary)
                        if (res.success && res.serverUdpPort > 0) {
                            mainHandler.post { setAirPlayButtonActive(true) }
                            airPlayStreamer.startStreaming(host, res.serverUdpPort)
                            Thread {
                                while (airPlayStreamer.isRunning() && rtspClient.isConnected()) {
                                    Thread.sleep(3000)
                                    if (airPlayStreamer.isRunning() && rtspClient.isConnected()) {
                                        if (!rtspClient.sendKeepAlive()) {
                                            airPlayStreamer.stopStreaming()
                                            rtspClient.disconnect()
                                            mainHandler.post {
                                                setAirPlayButtonActive(false)
                                                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "AIRPLAY", "Control link lost - AirPlay session stopped (see RTSP_CLOSE for the reason)"))
                                            }
                                        }
                                    }
                                }
                            }.start()
                        }
                    }.start()
                }
            }
        }
        row1.addView(airPlayBtn)
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        val hlsBtn = makeActionButton("HLS CAST", EntropicCastTheme.AMBER, EntropicCastTheme.BG) {
            refreshActiveLink()
            val host = hostInput.text.toString().trim()
            if (audit.isBusy()) {
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "MODE", "Audit run in progress - HLS cast refused (one mode at a time)"))
            } else {
                Thread {
                    stopAllCastStreams("HLS cast start")
                    Thread.sleep(400) // let the previous mode's encoder finish releasing
                    testStreamServer.pushDlnaTestCast(host, mode = "hls") { ok, msg ->
                        mainHandler.post {
                            appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg))
                            autoAppendToMasterLog("DLNA_HLS", msg)
                        }
                    }
                }.start()
            }
        }
        row1.addView(hlsBtn)
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        val mpegTsBtn = makeActionButton("MPEG-TS", EntropicCastTheme.EMERALD, EntropicCastTheme.BG) {
            refreshActiveLink()
            val host = hostInput.text.toString().trim()
            if (audit.isBusy()) {
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "MODE", "Audit run in progress - MPEG-TS cast refused (one mode at a time)"))
            } else {
                Thread {
                    stopAllCastStreams("MPEG-TS cast start")
                    Thread.sleep(400) // let the previous mode's encoder finish releasing
                    testStreamServer.pushDlnaTestCast(host, mode = "ts") { ok, msg ->
                        mainHandler.post {
                            appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg))
                            autoAppendToMasterLog("DLNA_MPEGTS", msg)
                        }
                    }
                }.start()
            }
        }
        row1.addView(mpegTsBtn)
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row1.addView(makeActionButton("HANDSHAKE", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) {
                refreshActiveLink(); HandshakeConsoleDialog.show(this, hostInput.text.toString().trim())
        })
        card.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
        }

        val rxLabel = if (sinkServer.isRunning()) "SINK: ON" else "SINK: OFF"
        row2.addView(makeActionButton(rxLabel, EntropicCastTheme.SURFACE_ELEVATED, if (sinkServer.isRunning()) EntropicCastTheme.EMERALD else EntropicCastTheme.TEXT_SECONDARY) {
                if (sinkServer.isRunning()) {
                    sinkServer.stopReceiver()
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "SINK", "Receiver mode disabled"))
                } else {
                    sinkServer.startReceiver(null, 5004)
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "SINK", "Receiver mode enabled on UDP 5004"))
                }
        })
        row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row2.addView(makeActionButton("SAVE MASTER LOG", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.EMERALD) {
                autoAppendToMasterLog("MANUAL_EXPORT", getFullLogText())
        })
        row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row2.addView(makeActionButton("PROBE", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.TEXT_PRIMARY) {
                refreshActiveLink(); probeEngine.runFullProbe(hostInput.text.toString().trim())
        })
        card.addView(row2)
        card.addView(makeActionButton("RUN AUDIT", EntropicCastTheme.CYAN, EntropicCastTheme.BG) {
                if (audit.isBusy()) {
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "MODE", "Audit already running - ignored"))
                } else {
                    val host = hostInput.text.toString().trim()
                    val linkInfo = linkInfoText.text.toString()
                    Thread {
                        stopAllCastStreams("audit run")
                        Thread.sleep(600) // let the previous mode's encoder finish releasing
                        audit.run(host, linkInfo)
                    }.start()
                }
        })
        return card
    }

    private fun buildDiagnosticCard(): View {
        val card = makeSectionCard("REAL PROBE & TRANSMISSION LOG")
        diagScroll = ScrollView(this).apply {
            background = EntropicCastTheme.cardDrawable(this@MainActivity, EntropicCastTheme.SHELL_BG, EntropicCastTheme.BORDER, 8f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)).apply { topMargin = dp(8) }
        }
        diagText = TextView(this).apply {
            setTextColor(EntropicCastTheme.TEXT_PRIMARY); setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f); typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        diagScroll.addView(diagText); card.addView(diagScroll)
        return card
    }

    private fun buildWifiCard(): View {
        val card = makeSectionCard("NEARBY WI-FI TARGETS")
        wifiStatusText = TextView(this).apply {
            text = "Idle"; setTextColor(EntropicCastTheme.TEXT_SECONDARY); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
        }
        card.addView(wifiStatusText)

        val scanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(8) }
        }
        scanRow.addView(makeActionButton("SCAN WIFI", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) {
                if (!wifiManager.hasAllScanPermissions()) requestPermissions(wifiManager.requiredPermissions(), REQ_WIFI_PERM)
                else runWifiScan()
        })
        card.addView(scanRow)

        wifiListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(wifiListContainer)
        return card
    }

    private fun makeSectionCard(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = EntropicCastTheme.cardDrawable(this@MainActivity, EntropicCastTheme.SURFACE, EntropicCastTheme.BORDER, 12f)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
        addView(TextView(this@MainActivity).apply { text = title; setTextColor(EntropicCastTheme.TEXT_MUTED); setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f); paint.isFakeBoldText = true })
    }

    private fun makeActionButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView =
    TextView(this).apply {
        text = label; setTextColor(fg); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); paint.isFakeBoldText = true
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = EntropicCastTheme.cardDrawable(this@MainActivity, bg, EntropicCastTheme.BORDER, 8f)
        setOnClickListener { onClick() }
    }

    /**
     * Single point of truth for mode exclusivity: starting any cast mode stops
     * every other stream first, so tests measure one mode at a time.
     * Safe to call from any thread; UI work is posted to the main looper.
     */
    private fun stopAllCastStreams(reason: String) {
        if (airPlayStreamer.isRunning()) {
            mainHandler.post { appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "MODE", "Stopping AirPlay UDP stream ($reason)")) }
            airPlayStreamer.stopStreaming()
        }
        if (rtspClient.isConnected()) {
            mainHandler.post { appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "MODE", "Tearing down AirPlay RTSP control link ($reason)")) }
            rtspClient.disconnect()
        }
        if (testStreamServer.isRunning()) {
            mainHandler.post { appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "MODE", "Stopping HTTP/HLS/DLNA stream server ($reason)")) }
            testStreamServer.stopServer()
        }
        mainHandler.post { setAirPlayButtonActive(false) }
    }

    private fun setAirPlayButtonActive(active: Boolean) {
        if (active) {
            airPlayBtn.text = "AIRPLAY: STOP"
            airPlayBtn.setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            airPlayBtn.background = EntropicCastTheme.cardDrawable(this, EntropicCastTheme.CRIMSON, EntropicCastTheme.BORDER, 8f)
        } else {
            airPlayBtn.text = "AIRPLAY RTSP+UDP"
            airPlayBtn.setTextColor(EntropicCastTheme.BG)
            airPlayBtn.background = EntropicCastTheme.cardDrawable(this, EntropicCastTheme.CYAN, EntropicCastTheme.BORDER, 8f)
        }
    }

    private fun refreshActiveLink() {
        val link = wifiManager.inspectActiveWifiLink()
        linkInfoText.text = buildString {
            appendLine("Wi-Fi: ${if (link.connected) link.ssid else "NOT CONNECTED"} | Internet=${link.hasInternet}")
            appendLine("Phone: ${link.phoneIp.ifBlank { "-" }} | Gateway: ${link.gatewayIp.ifBlank { "-" }}")
            appendLine("Radio: ${link.linkSpeedMbps} Mbps | ${link.rssiDbm} dBm | ${link.frequencyMhz} MHz")
            append("Perms: FINE=${wifiManager.hasFineLocation()} NEARBY=${wifiManager.hasNearbyWifi()} LOC_ON=${wifiManager.isLocationServiceEnabled()}")
        }
        if (link.gatewayIp.isNotBlank() && hostInput.text.isNullOrBlank()) hostInput.setText(link.gatewayIp)
    }

    private fun inspectEncoders() {
        val best = CodecToolbox.discoverVideoEncoders(CodecToolbox.MIME_AVC, 1280, 720).firstOrNull()
        encoderLabel.text = if (best != null) "H.264 HW: ${best.name} (hw=${best.isHardware}, lowLat=${best.isLowLatency})"
        else "H.264: no encoder reported by MediaCodecList"
    }

    private fun runWifiScan() {
        wifiStatusText.text = "Scanning..."
        wifiManager.startScan { found, note ->
            mainHandler.post {
                targets = found; wifiStatusText.text = note
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (note.startsWith("BLOCKED")) ProbeLevel.FAIL else ProbeLevel.INFO, "WIFI", note))
                renderWifiTargets()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshActiveLink()
        if (requestCode == REQ_WIFI_PERM && wifiManager.hasFineLocation()) runWifiScan()
    }

    private fun renderWifiTargets() {
        wifiListContainer.removeAllViews()
        if (targets.isEmpty()) {
            wifiListContainer.addView(TextView(this).apply { text = "No SSIDs returned."; setTextColor(EntropicCastTheme.TEXT_MUTED); setPadding(dp(4), dp(6), dp(4), dp(6)) })
            return
        }
        for (t in targets) {
            wifiListContainer.addView(WifiTargetRowView.build(this, t) {
                    if (t.requiresPassword) {
                        WifiTargetRowView.showPasswordDialog(this, t, wifiManager.savedPasswordFor(t.ssid),
                            onConnect = { pw -> connectToTarget(t, pw) },
                            onForget = { wifiManager.forgetPasswordFor(t.ssid); targets = wifiManager.readCachedTargets(); renderWifiTargets() })
                    } else connectToTarget(t, null)
            })
        }
    }

    private fun connectToTarget(t: WifiTarget, pw: String?) {
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "LINK", "Binding without internet to ${t.ssid}..."))
        wifiManager.connectAndBindWithoutInternet(t.ssid, pw) { ok, msg, gw ->
            mainHandler.post {
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "LINK", msg))
                if (ok && !gw.isNullOrBlank()) hostInput.setText(gw)
                refreshActiveLink(); targets = wifiManager.readCachedTargets(); renderWifiTargets()
            }
        }
    }

    private fun updateVectorUi(v: ReceiverVector) {
        val hit = v.openPorts.isNotEmpty() || v.ssdpLocations.isNotEmpty() || v.mdnsReplies.isNotEmpty()
        statusDot.background = EntropicCastTheme.dotDrawable(if (hit) EntropicCastTheme.EMERALD else EntropicCastTheme.AMBER)
        statusLabel.text = v.lastReason
    }

    private fun autoAppendToMasterLog(tag: String, content: String) {
        LogManager.appendToMasterLog(this, tag, content) { ok, msg ->
            mainHandler.post {
                masterLogBadge.text = if (ok) "MASTER LOG OK" else "LOG ERR"
                masterLogBadge.setTextColor(if (ok) EntropicCastTheme.EMERALD else EntropicCastTheme.CRIMSON)
            }
        }
    }

    private fun getFullLogText(): String = buildString {
        appendLine("=== EntropicCast Run Snapshot ===")
        appendLine(linkInfoText.text); appendLine(encoderLabel.text)
        appendLine("--- Log Lines ---")
        for (l in logLines) appendLine(l)
    }

    private fun appendLog(entry: ProbeLogEntry) {
        val ts = timeFmt.format(Date(entry.timestampMs))
        val line = "[$ts] [${entry.level.name}] ${entry.tag}: ${entry.message}"
        logLines.addLast(line)
        audit.record(line)
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        diagText.text = logLines.joinToString("\n")
        diagScroll.post { diagScroll.fullScroll(View.FOCUS_DOWN) }
    }

    companion object {
        private const val REQ_WIFI_PERM = 4101
        private const val MAX_LOG_LINES = 300
    }
}
