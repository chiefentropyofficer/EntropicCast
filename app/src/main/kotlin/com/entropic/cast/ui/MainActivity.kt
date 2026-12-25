package com.entropic.cast.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.entropic.cast.codec.BitrateSeesawEngine
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.model.PortVerdict
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.ReceiverVector
import com.entropic.cast.model.WifiTarget
import com.entropic.cast.net.WifiTargetManager
import com.entropic.cast.probe.CastProbeEngine
import com.entropic.cast.sandbox.SandboxTestFrameView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * EntropicCast Phase 1 Probe Console.
 *
 * Brings together:
 *  - Isolated ConduitCube-inspired Sandbox Test Frame visual
 *  - Hardware-first CodecToolbox + real-time BitrateSeesawEngine telemetry
 *  - Nearby Wi-Fi target list with beautified inline password prompt & local storage
 *  - Live Diagnostic Box showing door-knock probes (7236 / 7000 / 7100 / 60099)
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val seesaw = BitrateSeesawEngine()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var wifiManager: WifiTargetManager
    private lateinit var probeEngine: CastProbeEngine
    private lateinit var sandboxView: SandboxTestFrameView
    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    private lateinit var hostInput: EditText
    private lateinit var seesawBadge: TextView
    private lateinit var encoderLabel: TextView
    private lateinit var wifiListContainer: LinearLayout
    private lateinit var diagText: TextView
    private lateinit var diagScroll: ScrollView

    private val logLines = ArrayDeque<String>()
    private var targets: List<WifiTarget> = emptyList()
    private var expandedSsid: String? = null
    private var latestActivity = 0.45f
    private var vector = ReceiverVector()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wifiManager = WifiTargetManager(this)
        probeEngine = CastProbeEngine(
            onLog = { entry -> mainHandler.post { appendLog(entry) } },
            onVectorUpdate = { v -> mainHandler.post { updateVectorUi(v) } }
        )

        setContentView(buildRootLayout())
        inspectEncoders()
        ensureWifiPermissionAndScan()
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "INIT", "EntropicCast Phase 1 Probe Console ready"))
    }

    override fun onDestroy() {
        sandboxView.stopSignal()
        wifiManager.unregisterScanReceiver()
        probeEngine.stopAll()
        wifiManager.releaseBoundNetwork()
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
        root.addView(buildSandboxCard())
        root.addView(buildProbeControlCard())
        root.addView(buildWifiCard())
        root.addView(buildDiagnosticCard())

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
            text = "Probe Console • Pure Kotlin • Rootless"
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        titleCol.addView(statusLabel)
        row.addView(titleCol)

        seesawBadge = EntropicCastTheme.makeBadge(this, "SEESAW", EntropicCastTheme.CYAN, EntropicCastTheme.SURFACE)
        row.addView(seesawBadge)
        return row
    }

    private fun buildSandboxCard(): View {
        val card = makeSectionCard("SANDBOX TEST FRAME & VBR SEESAW")
        sandboxView = SandboxTestFrameView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(170)
            ).apply { topMargin = dp(8) }
            onActivitySample = { activity ->
                latestActivity = activity
                tickSeesawTelemetry()
            }
        }
        card.addView(sandboxView)

        encoderLabel = TextView(this).apply {
            text = "Checking MediaCodec hardware encoders..."
            setTextColor(EntropicCastTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(encoderLabel)
        return card
    }

    private fun buildProbeControlCard(): View {
        val card = makeSectionCard("RECEIVER DOOR PROBE (7236 / 7000 / 7100 / 60099)")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        hostInput = EditText(this).apply {
            hint = "Receiver IP (auto-fills on bind)"
            setHintTextColor(EntropicCastTheme.TEXT_MUTED)
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setSingleLine(true)
            background = EntropicCastTheme.cardDrawable(this@MainActivity, EntropicCastTheme.BG, EntropicCastTheme.BORDER, 8f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        row.addView(hostInput)

        row.addView(makeActionButton("PROBE", EntropicCastTheme.CYAN, EntropicCastTheme.BG) {
            val host = hostInput.text.toString().ifBlank { wifiManager.currentGatewayIp().orEmpty() }
            if (host.isNotBlank()) hostInput.setText(host)
            probeEngine.runFullProbe(host)
        })
        card.addView(row)
        return card
    }

    private fun buildWifiCard(): View {
        val card = makeSectionCard("WI-FI TARGETS (TAP SECURED SSID FOR INLINE PASSKEY)")
        val scanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(8) }
        }
        scanRow.addView(makeActionButton("SCAN WIFI", EntropicCastTheme.SURFACE_ELEVATED, EntropicCastTheme.CYAN) {
            ensureWifiPermissionAndScan()
        })
        card.addView(scanRow)

        wifiListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(wifiListContainer)
        return card
    }

    private fun buildDiagnosticCard(): View {
        val card = makeSectionCard("LIVE PROBE DIAGNOSTICS")
        diagScroll = ScrollView(this).apply {
            background = EntropicCastTheme.cardDrawable(this@MainActivity, EntropicCastTheme.SHELL_BG, EntropicCastTheme.BORDER, 8f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(210)
            ).apply { topMargin = dp(8) }
        }
        diagText = TextView(this).apply {
            setTextColor(EntropicCastTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        diagScroll.addView(diagText)
        card.addView(diagScroll)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            paint.isFakeBoldText = true
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = EntropicCastTheme.cardDrawable(this@MainActivity, bg, EntropicCastTheme.BORDER, 8f)
            setOnClickListener { onClick() }
        }

    private fun inspectEncoders() {
        val best = CodecToolbox.discoverVideoEncoders(CodecToolbox.MIME_AVC, 1280, 720).firstOrNull()
        encoderLabel.text = if (best != null) {
            "Best H.264: ${best.name} (hw=${best.isHardware}, lowLat=${best.isLowLatency}, score=${best.score})"
        } else {
            "No H.264 encoder reported by MediaCodecList"
        }
    }

    private fun tickSeesawTelemetry() {
        val snap = seesaw.step(
            measuredLatencyMs = 42f, // Phase 1 sandbox baseline; replaced by measured RTT in Phase 2
            linkSpeedMbps = wifiManager.currentLinkSpeedMbps(),
            rssiDbm = wifiManager.currentRssiDbm(),
            frameActivity = latestActivity
        )
        sandboxView.updateSeesaw(snap)
        seesawBadge.text = "${String.format(Locale.US, "%.1f", snap.targetBitrateBps / 1_000_000f)}M • ${snap.phase.label}"
    }

    private fun ensureWifiPermissionAndScan() {
        if (wifiManager.hasScanPermission()) {
            appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "WIFI", "Scanning nearby SSIDs..."))
            wifiManager.startScan { found, live ->
                mainHandler.post {
                    targets = found
                    renderWifiTargets()
                    val note = if (live) "Found ${found.size} Wi-Fi targets" else "Showing ${found.size} cached targets (scan throttled)"
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "WIFI", note))
                }
            }
        } else {
            val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
            requestPermissions(arrayOf(perm), REQ_WIFI_PERM)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WIFI_PERM && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            ensureWifiPermissionAndScan()
        } else {
            appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "WIFI", "Wi-Fi scan permission denied"))
        }
    }

    private fun renderWifiTargets() {
        wifiListContainer.removeAllViews()
        if (targets.isEmpty()) {
            wifiListContainer.addView(TextView(this).apply {
                text = "No SSIDs visible yet. Tap SCAN WIFI."
                setTextColor(EntropicCastTheme.TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(6), dp(4), dp(6))
            })
            return
        }
        for (t in targets) {
            val row = WifiTargetRowView.build(
                context = this,
                target = t,
                expanded = (expandedSsid == t.ssid),
                savedPassword = wifiManager.savedPasswordFor(t.ssid),
                onToggleExpand = {
                    expandedSsid = if (expandedSsid == t.ssid) null else t.ssid
                    renderWifiTargets()
                },
                onConnect = { pw ->
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "LINK", "Requesting no-internet link to ${t.ssid}..."))
                    wifiManager.connectAndBindWithoutInternet(t.ssid, pw) { ok, msg, gw ->
                        mainHandler.post {
                            appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "LINK", msg))
                            if (ok && !gw.isNullOrBlank()) {
                                hostInput.setText(gw)
                                expandedSsid = null
                            }
                            targets = wifiManager.readCachedTargets()
                            renderWifiTargets()
                        }
                    }
                },
                onForget = {
                    wifiManager.forgetPasswordFor(t.ssid)
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "LINK", "Cleared saved passkey for ${t.ssid}"))
                    targets = wifiManager.readCachedTargets()
                    renderWifiTargets()
                }
            )
            wifiListContainer.addView(row)
        }
    }

    private fun updateVectorUi(v: ReceiverVector) {
        vector = v
        val openAny = v.wfdDialIn7236 == PortVerdict.OPEN_SERVICE ||
            v.airPlay7000 == PortVerdict.OPEN_SERVICE ||
            v.airPlay7100 == PortVerdict.OPEN_SERVICE ||
            v.dlna60099 == PortVerdict.OPEN_SERVICE
        val dotColor = if (openAny) EntropicCastTheme.EMERALD else EntropicCastTheme.AMBER
        statusDot.background = EntropicCastTheme.dotDrawable(dotColor)
        statusLabel.text = v.lastReason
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
        private const val MAX_LOG_LINES = 120
    }
}
