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
import android.widget.Toast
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
import com.entropic.cast.stream.CastLauncher
import com.entropic.cast.stream.CastStreamHandler
import com.entropic.cast.stream.TestStreamServer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * EntropicCast Phase 2D Real Test & Protocol Console.
 * Real transmission pipelines for AirPlay UDP & DLNA A/V stream with live telemetry.
 *
 * Mode exclusivity (this revision): every cast button routes through a central
 * CastStreamHandler. Starting any cast kills all running casts first (a duplicate
 * cast thread can never come to life), each button is the stop switch for its own
 * stream, and a master kill switch cuts everything at once. A dead AirPlay control
 * link stops the whole session instead of streaming into the void.
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var wifiManager: WifiTargetManager
    private lateinit var castHandler: CastStreamHandler
    private lateinit var castLauncher: CastLauncher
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
    private lateinit var audit: com.entropic.cast.diag.AuditRunner

    private val logLines = ArrayDeque<String>()
    private var targets: List<WifiTarget> = emptyList()

    /** One row per cast mode: the button plus its idle look, for stop indicators. */
    private class CastButton(val view: TextView, val label: String, val accent: Int)

    private val castButtons = HashMap<CastStreamHandler.Mode, CastButton>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.entropic.cast.log.SessionTimeline.init(this)
        wifiManager = WifiTargetManager(this)
        castHandler = CastStreamHandler { entry -> mainHandler.post { appendLog(entry) } }
        testStreamServer = TestStreamServer(this) { entry -> mainHandler.post { appendLog(entry) } }
        audit = com.entropic.cast.diag.AuditRunner(testStreamServer, { e -> mainHandler.post { appendLog(e) } }, { t ->
            autoAppendToMasterLog("AUDIT", t)
            castHandler.stopMode(CastStreamHandler.Mode.AUDIT, "audit finished")
        })
        rtspClient = AirPlayRtspClient { entry -> mainHandler.post { appendLog(entry) } }
        airPlayStreamer = AirPlayUdpStreamer(this) { entry ->
            mainHandler.post {
                appendLog(entry)
                if (entry.tag == "AIRPLAY_UDP_STATS") autoAppendToMasterLog("AIRPLAY_UDP_STATS", entry.message)
            }
        }
        castLauncher = CastLauncher(castHandler, rtspClient, airPlayStreamer, testStreamServer, audit,
            onMasterLog = { tag, msg -> autoAppendToMasterLog(tag, msg) },
            onProbeLog = { entry -> mainHandler.post { appendLog(entry) } })
        probeEngine = CastProbeEngine(
            wifiManager = wifiManager.wifiManager,
            onLog = { entry -> mainHandler.post { appendLog(entry) } },
            onVectorUpdate = { v -> mainHandler.post { updateVectorUi(v) } }
        )
        sinkServer = LoopbackSinkServer(this) { entry -> mainHandler.post { appendLog(entry) } }

        setContentView(buildRootLayout())
        castHandler.onActiveModeChanged = { mainHandler.post { refreshCastButtons() } }
        refreshCastButtons()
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
        castHandler.stopAll("app closing") // single kill path: every stream, encoder and socket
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

        // Master kill switch: cuts every cast the handler knows about, any mode, live or pending.
        card.addView(makeActionButton("STOP ALL CASTS", EntropicCastTheme.CRIMSON, EntropicCastTheme.TEXT_PRIMARY) {
            val hadCast = castHandler.isBusy()
            castHandler.stopAll("master kill switch")
            Toast.makeText(this, if (hadCast) "Stopping all casts" else "No active cast", Toast.LENGTH_SHORT).show()
        })

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }

        row1.addView(buildCastButton(CastStreamHandler.Mode.AIRPLAY, "AIRPLAY RTSP+UDP", EntropicCastTheme.CYAN))
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row1.addView(buildCastButton(CastStreamHandler.Mode.HLS, "HLS CAST", EntropicCastTheme.AMBER))
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row1.addView(buildCastButton(CastStreamHandler.Mode.MPEGTS, "MPEG-TS", EntropicCastTheme.EMERALD))
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row1.addView(makeActionButton("HANDSHAKE", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) {
                refreshActiveLink(); HandshakeConsoleDialog.show(this, hostInput.text.toString().trim())
        })
        card.addView(row1)
        card.addView(TvScreenMarkerBar.build(this) { entry -> appendLog(entry) })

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
                Toast.makeText(this, "Saving master log...", Toast.LENGTH_SHORT).show()
                autoAppendToMasterLog("MANUAL_EXPORT", getFullLogText())
        })
        row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row2.addView(makeActionButton("PROBE", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.TEXT_PRIMARY) {
                refreshActiveLink(); probeEngine.runFullProbe(hostInput.text.toString().trim())
        })
        card.addView(row2)
        card.addView(buildCastButton(CastStreamHandler.Mode.AUDIT, "RUN AUDIT", EntropicCastTheme.CYAN))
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
     * Builds a cast button and registers it for the stop-indicator refresh.
     * Every mode button gets the same contract: tap = start if idle, stop if running.
     */
    private fun buildCastButton(mode: CastStreamHandler.Mode, label: String, accent: Int): TextView {
        val btn = makeActionButton(label, accent, EntropicCastTheme.BG) { onCastButtonClicked(mode) }
        castButtons[mode] = CastButton(btn, label, accent)
        return btn
    }

    /**
     * One cast button, one cast thread: tapping the running mode stops that mode
     * only; tapping an idle mode starts it through the handler, which kills every
     * other cast first. Duplicate taps of a pending start are refused by the handler.
     */
    private fun onCastButtonClicked(mode: CastStreamHandler.Mode) {
        refreshActiveLink()
        if (castHandler.isRunning(mode)) {
            com.entropic.cast.log.SessionTimeline.setButton("${mode.label}:STOP")
            castHandler.stopMode(mode, "${mode.label} manual stop")
            Toast.makeText(this, "Stopping ${mode.label}...", Toast.LENGTH_SHORT).show()
            return
        }
        com.entropic.cast.log.SessionTimeline.setButton(mode.label)
        if (mode == CastStreamHandler.Mode.AIRPLAY) {
            val mpMgr = getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
            if (mpMgr == null) {
                Toast.makeText(this, "MediaProjection unavailable", Toast.LENGTH_SHORT).show()
                com.entropic.cast.log.SessionTimeline.err("CAPTURE", "MediaProjectionManager unavailable")
                return
            }
            @Suppress("DEPRECATION")
            startActivityForResult(mpMgr.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
            return
        }
        val accepted = castLauncher.startCast(mode, hostInput.text.toString().trim(), linkInfoText.text.toString())
        Toast.makeText(this, if (accepted) "Starting ${mode.label}..." else "${mode.label} start already pending", Toast.LENGTH_SHORT).show()
    }

    /** Stop indicator for every cast mode: crimson "<LABEL>: STOP" while running, normal look when idle. */
    private fun refreshCastButtons() {
        for ((mode, cb) in castButtons) {
            if (castHandler.isRunning(mode)) {
                cb.view.text = "${cb.label}: STOP"
                cb.view.setTextColor(EntropicCastTheme.TEXT_PRIMARY)
                cb.view.background = EntropicCastTheme.cardDrawable(this, EntropicCastTheme.CRIMSON, EntropicCastTheme.BORDER, 8f)
            } else {
                cb.view.text = cb.label
                cb.view.setTextColor(EntropicCastTheme.BG)
                cb.view.background = EntropicCastTheme.cardDrawable(this, cb.accent, EntropicCastTheme.BORDER, 8f)
            }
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
                if (tag == "MANUAL_EXPORT") {
                    // WS6 quirk: the badge never reset, so every save after the
                    // first looked like a no-op and got hammered (three identical
                    // MANUAL_EXPORT entries in one session). Toast the result and
                    // reset the badge so the next save is visibly a new event.
                    Toast.makeText(this, if (ok) "Master log saved to Downloads" else "Log save failed", Toast.LENGTH_SHORT).show()
                    mainHandler.postDelayed({
                        masterLogBadge.text = "MASTER LOG"
                        masterLogBadge.setTextColor(EntropicCastTheme.EMERALD)
                    }, 2500)
                }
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
        when (entry.level) {
            ProbeLevel.FAIL -> com.entropic.cast.log.SessionTimeline.err(entry.tag, entry.message)
            else -> com.entropic.cast.log.SessionTimeline.state(entry.tag, "[${entry.level.name}] ${entry.message}")
        }
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        diagText.text = logLines.joinToString("\n")
        diagScroll.post { diagScroll.fullScroll(View.FOCUS_DOWN) }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MEDIA_PROJECTION) return
        if (resultCode == RESULT_OK && data != null) {
            val perm = com.entropic.cast.capture.ScreenCapturePermission(resultCode, data)
            val accepted = castLauncher.startCast(
                CastStreamHandler.Mode.AIRPLAY,
                hostInput.text.toString().trim(),
                linkInfoText.text.toString(),
                perm
            )
            Toast.makeText(
                this,
                if (accepted) "Starting AirPlay screen mirroring..." else "AirPlay start already pending",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            com.entropic.cast.log.SessionTimeline.state("CAPTURE_DENIED", "resultCode=$resultCode")
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val REQ_WIFI_PERM = 4101
        private const val REQ_MEDIA_PROJECTION = 4102
        private const val MAX_LOG_LINES = 300
    }
}
