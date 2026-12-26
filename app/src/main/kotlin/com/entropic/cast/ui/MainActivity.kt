package com.entropic.cast.ui

import android.app.Activity
import android.content.Context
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
import com.entropic.cast.stream.TestStreamServer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * EntropicCast Phase 2C Real Test & Protocol Console.
 *
 * Enforces rule: NO separate log files for each run.
 * Appends all probes, handshakes, RTSP setups, and errors into ONE single file:
 *   /Downloads/EntropicCast_Master_Log.txt
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var wifiManager: WifiTargetManager
    private lateinit var probeEngine: CastProbeEngine
    private lateinit var testStreamServer: TestStreamServer
    private lateinit var rtspClient: AirPlayRtspClient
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

    private val logLines = ArrayDeque<String>()
    private var targets: List<WifiTarget> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wifiManager = WifiTargetManager(this)

        testStreamServer = TestStreamServer(this) { entry ->
            mainHandler.post { appendLog(entry) }
        }
        probeEngine = CastProbeEngine(
            wifiManager = wifiManager.wifiManager,
            onLog = { entry -> mainHandler.post { appendLog(entry) } },
            onVectorUpdate = { v -> mainHandler.post { updateVectorUi(v) } }
        )
        rtspClient = AirPlayRtspClient { entry ->
            mainHandler.post { appendLog(entry) }
        }
        sinkServer = LoopbackSinkServer(this) { entry ->
            mainHandler.post { appendLog(entry) }
        }

        setContentView(buildRootLayout())
        inspectEncoders()
        refreshActiveLink()
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "INIT", "EntropicCast v0.4 Phase 2C Console Ready"))
        if (!wifiManager.hasAllScanPermissions()) {
            requestPermissions(wifiManager.requiredPermissions(), REQ_WIFI_PERM)
        } else {
            runWifiScan()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshActiveLink()
    }

    override fun onDestroy() {
        testStreamServer.stopServer()
        sinkServer.stopReceiver()
        wifiManager.unregisterScanReceiver()
        probeEngine.stopAll()
        wifiManager.releaseBoundNetwork()
        autoAppendToMasterLog("SESSION_END", "App closed cleanly.")
        super.onDestroy()
    }

    private fun buildRootLayout(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(EntropicCastTheme.BG)
            isFillViewport = true
        }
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
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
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
            text = "EntropicCast"
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            paint.isFakeBoldText = true
        })
        statusLabel = TextView(this).apply {
            text = "Phase 2C • Real RTSP/UDP & Master Log"
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        titleCol.addView(statusLabel)
        row.addView(titleCol)

        masterLogBadge = EntropicCastTheme.makeBadge(this, "MASTER LOG", EntropicCastTheme.EMERALD, EntropicCastTheme.SURFACE)
        row.addView(masterLogBadge)
        return row
    }

    private fun buildActiveLinkCard(): View {
        val card = makeSectionCard("ACTIVE WI-FI LINK & HARDWARE CHECK")
        linkInfoText = TextView(this).apply {
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(linkInfoText)

        encoderLabel = TextView(this).apply {
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(encoderLabel)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        btnRow.addView(makeActionButton("LOC SETTINGS", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.AMBER) {
            runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        })
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        btnRow.addView(makeActionButton("REFRESH LINK", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) {
            refreshActiveLink()
        })
        card.addView(btnRow)
        return card
    }

    private fun buildProbeControlCard(): View {
        val card = makeSectionCard("REAL PROTOCOL & TRANSMISSION CONTROLS")
        hostInput = EditText(this).apply {
            hint = "Target IP (auto-filled from gateway)"
            setHintTextColor(EntropicCastTheme.TEXT_MUTED)
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setSingleLine(true)
            background = EntropicCastTheme.cardDrawable(this@MainActivity, EntropicCastTheme.BG, EntropicCastTheme.BORDER, 8f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(hostInput)

        // Row 1: Real Streaming & Handshakes
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        row1.addView(makeActionButton("AIRPLAY RTSP", EntropicCastTheme.CYAN, EntropicCastTheme.BG) {
            refreshActiveLink()
            val host = hostInput.text.toString().trim()
            Thread {
                val res = rtspClient.executeRtspHandshake(host, 7000)
                autoAppendToMasterLog("AIRPLAY_RTSP", res.summary)
            }.start()
        })
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row1.addView(makeActionButton("MPEG-TS", EntropicCastTheme.EMERALD, EntropicCastTheme.BG) {
            refreshActiveLink()
            val host = hostInput.text.toString().trim()
            testStreamServer.pushDlnaTestCast(host, mode = "ts") { ok, msg ->
                mainHandler.post {
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg))
                    autoAppendToMasterLog("DLNA_MPEGTS", msg)
                }
            }
        })
        row1.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row1.addView(makeActionButton("HANDSHAKE", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) {
            refreshActiveLink()
            val host = hostInput.text.toString().trim()
            HandshakeConsoleDialog.show(this, host)
        })
        card.addView(row1)

        // Row 2: Diagnostics & Receiver Modes
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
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
            buildProbeControlCard() // refresh button UI
        })
        row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row2.addView(makeActionButton("SAVE MASTER LOG", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.EMERALD) {
            autoAppendToMasterLog("MANUAL_EXPORT", getFullLogText())
        })
        row2.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })

        row2.addView(makeActionButton("PROBE", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.TEXT_PRIMARY) {
            refreshActiveLink()
            val host = hostInput.text.toString().trim()
            probeEngine.runFullProbe(host)
        })
        card.addView(row2)

        return card
    }

    private fun buildDiagnosticCard(): View {
        val card = makeSectionCard("REAL PROBE & TRANSMISSION LOG")
        diagScroll = ScrollView(this).apply {
            background = EntropicCastTheme.cardDrawable(this@MainActivity, EntropicCastTheme.SHELL_BG, EntropicCastTheme.BORDER, 8f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(260)
            ).apply { topMargin = dp(8) }
        }
        diagText = TextView(this).apply {
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        diagScroll.addView(diagText)
        card.addView(diagScroll)
        return card
    }

    private fun buildWifiCard(): View {
        val card = makeSectionCard("NEARBY WI-FI TARGETS")
        wifiStatusText = TextView(this).apply {
            text = "Idle"
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        card.addView(wifiStatusText)

        val scanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6); bottomMargin = dp(8) }
        }
        scanRow.addView(makeActionButton("SCAN WIFI", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) {
            if (!wifiManager.hasAllScanPermissions()) {
                requestPermissions(wifiManager.requiredPermissions(), REQ_WIFI_PERM)
            } else {
                runWifiScan()
            }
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
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
        addView(TextView(this@MainActivity).apply {
            text = title
            setTextColor(EntropicCastTheme.TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            paint.isFakeBoldText = true
        })
    }

    private fun makeActionButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            paint.isFakeBoldText = true
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = EntropicCastTheme.cardDrawable(this@MainActivity, bg, EntropicCastTheme.BORDER, 8f)
            setOnClickListener { onClick() }
        }

    private fun refreshActiveLink() {
        val link = wifiManager.inspectActiveWifiLink()
        val locOn = wifiManager.isLocationServiceEnabled()
        val fineOk = wifiManager.hasFineLocation()
        val nearbyOk = wifiManager.hasNearbyWifi()
        linkInfoText.text = buildString {
            appendLine("Wi-Fi: ${if (link.connected) link.ssid else "NOT CONNECTED"} | Internet=${link.hasInternet}")
            appendLine("Phone: ${link.phoneIp.ifBlank { "-" }} | Gateway: ${link.gatewayIp.ifBlank { "-" }}")
            appendLine("Radio: ${link.linkSpeedMbps} Mbps | ${link.rssiDbm} dBm | ${link.frequencyMhz} MHz")
            append("Perms: FINE=$fineOk NEARBY=$nearbyOk LOC_ON=$locOn")
        }
        if (link.gatewayIp.isNotBlank() && hostInput.text.isNullOrBlank()) {
            hostInput.setText(link.gatewayIp)
        }
    }

    private fun inspectEncoders() {
        val best = CodecToolbox.discoverVideoEncoders(CodecToolbox.MIME_AVC, 1280, 720).firstOrNull()
        encoderLabel.text = if (best != null) {
            "H.264 HW: ${best.name} (hw=${best.isHardware}, lowLat=${best.isLowLatency})"
        } else {
            "H.264: no encoder reported by MediaCodecList"
        }
    }

    private fun runWifiScan() {
        wifiStatusText.text = "Scanning..."
        wifiManager.startScan { found, note ->
            mainHandler.post {
                targets = found
                wifiStatusText.text = note
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (note.startsWith("BLOCKED")) ProbeLevel.FAIL else ProbeLevel.INFO, "WIFI", note))
                renderWifiTargets()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshActiveLink()
        if (requestCode == REQ_WIFI_PERM) {
            if (wifiManager.hasFineLocation()) {
                runWifiScan()
            } else {
                val msg = "ACCESS_FINE_LOCATION denied — Android 13-16 blocks Wi-Fi scans without it"
                wifiStatusText.text = msg
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "WIFI", msg))
            }
        }
    }

    private fun renderWifiTargets() {
        wifiListContainer.removeAllViews()
        if (targets.isEmpty()) {
            wifiListContainer.addView(TextView(this).apply {
                text = "No SSIDs returned. Check FINE=true and LOC_ON=true above."
                setTextColor(EntropicCastTheme.TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(4), dp(6), dp(4), dp(6))
            })
            return
        }
        for (t in targets) {
            wifiListContainer.addView(
                WifiTargetRowView.build(
                    context = this,
                    target = t,
                    onTap = {
                        if (t.requiresPassword) {
                            WifiTargetRowView.showPasswordDialog(
                                context = this,
                                target = t,
                                savedPassword = wifiManager.savedPasswordFor(t.ssid),
                                onConnect = { pw -> connectToTarget(t, pw) },
                                onForget = {
                                    wifiManager.forgetPasswordFor(t.ssid)
                                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "LINK", "Cleared saved passkey for ${t.ssid}"))
                                    targets = wifiManager.readCachedTargets()
                                    renderWifiTargets()
                                }
                            )
                        } else {
                            connectToTarget(t, null)
                        }
                    }
                )
            )
        }
    }

    private fun connectToTarget(t: WifiTarget, pw: String?) {
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "LINK", "Binding without internet to ${t.ssid}..."))
        wifiManager.connectAndBindWithoutInternet(t.ssid, pw) { ok, msg, gw ->
            mainHandler.post {
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "LINK", msg))
                if (ok && !gw.isNullOrBlank()) {
                    hostInput.setText(gw)
                }
                refreshActiveLink()
                targets = wifiManager.readCachedTargets()
                renderWifiTargets()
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
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.WARN, "LOG", msg))
            }
        }
    }

    private fun getFullLogText(): String = buildString {
        appendLine("=== EntropicCast Run Snapshot ===")
        appendLine(linkInfoText.text)
        appendLine(encoderLabel.text)
        appendLine("--- Log Lines ---")
        for (l in logLines) appendLine(l)
    }

    private fun appendLog(entry: ProbeLogEntry) {
        val ts = timeFmt.format(Date(entry.timestampMs))
        val line = "[$ts] [${entry.level.name}] ${entry.tag}: ${entry.message}"
        logLines.addLast(line)
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        diagText.text = logLines.joinToString("\n")
        diagScroll.post { diagScroll.fullScroll(View.FOCUS_DOWN) }
    }

    companion object {
        private const val REQ_WIFI_PERM = 4101
        private const val MAX_LOG_LINES = 300
    }
}
