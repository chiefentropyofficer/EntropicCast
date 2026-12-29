package com.entropic.cast.ui

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.conduit.CastConduitCoordinator
import com.entropic.cast.conduit.ConduitUiSnapshot
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.ReceiverVector
import com.entropic.cast.model.WifiTarget
import com.entropic.cast.net.WifiTargetManager
import com.entropic.cast.probe.AirPlayRtspClient
import com.entropic.cast.probe.CastProbeEngine
import com.entropic.cast.probe.LanReceiver
import com.entropic.cast.probe.LanReceiverScanner
import com.entropic.cast.sink.LoopbackSinkServer
import com.entropic.cast.stream.AirPlayUdpStreamer
import com.entropic.cast.stream.CastLauncher
import com.entropic.cast.stream.CastStreamHandler
import com.entropic.cast.stream.TestStreamServer
import com.entropic.cast.ui.datum.CastNavBar
import com.entropic.cast.ui.datum.CastNavSlot
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens
import java.util.Locale

/**
 * EntropicCast main activity on the 3-band ENTROPIC // DATUM layout:
 * - Band 1 (40dp Top Spine): brand, status pip, live Stop all button, master log state.
 * - Band 2 (Stage): 4 focused panes (Cast, Targets, Link, Log) with collapsible markers & Wi-Fi search.
 * - Band 3 (56dp Nav Bar): shared CastNavBar (Cast | Targets | Link | Log).
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var activeDialog: Dialog? = null
    private var connectingWifi = false

    private lateinit var consoleLog: ConsoleLogController
    private lateinit var wifiManager: WifiTargetManager
    private lateinit var castHandler: CastStreamHandler
    private lateinit var castLauncher: CastLauncher
    private lateinit var probeEngine: CastProbeEngine
    private lateinit var testStreamServer: TestStreamServer
    private lateinit var rtspClient: AirPlayRtspClient
    private lateinit var airPlayStreamer: AirPlayUdpStreamer
    private lateinit var sinkServer: LoopbackSinkServer
    private lateinit var audit: com.entropic.cast.diag.AuditRunner
    private lateinit var conduit: CastConduitCoordinator
    private lateinit var lanScanner: LanReceiverScanner
    @Volatile private var activeConduitFp: String? = null
    @Volatile private var activeConduitKey: String? = null

    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    private lateinit var topStopAllBtn: TextView
    private lateinit var masterLogBadge: TextView

    private lateinit var paneCast: ScrollView
    private lateinit var paneTargets: LinearLayout
    private lateinit var paneLink: ScrollView
    private lateinit var paneLog: LinearLayout
    private lateinit var navBarHost: LinearLayout

    private lateinit var linkInfoText: TextView
    private lateinit var hostInput: EditText
    private lateinit var encoderLabel: TextView
    private lateinit var sinkToggleBtn: TextView
    private lateinit var wifiStatusText: TextView
    private lateinit var lanListContainer: LinearLayout
    private lateinit var wifiListContainer: LinearLayout
    private lateinit var conduitStatusText: TextView
    private lateinit var diagText: TextView
    private lateinit var diagScroll: ScrollView

    private var activeTab: CastNavSlot = CastNavSlot.CAST
    private var markersExpanded: Boolean = false
    private var phaseAExpanded: Boolean = false
    private var conduitExpanded: Boolean = true
    private var wifiQuery: String = ""
    private var targets: List<WifiTarget> = emptyList()
    private var lanReceivers: List<LanReceiver> = emptyList()
    private var lastLanHost: String = ""
    private var lastLanPorts: Set<Int> = emptySet()
    private var pendingConduitCast: Boolean = false

    private class CastButton(val view: TextView, val label: String, val accent: Int)
    private val castButtons = HashMap<CastStreamHandler.Mode, CastButton>()

    private fun uiAlive(): Boolean = !destroyed && !isDestroyed && !isFinishing

    private fun postUi(block: () -> Unit) {
        mainHandler.post { if (uiAlive()) block() }
    }

    private fun showTrackedDialog(dialog: Dialog) {
        activeDialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        activeDialog = dialog
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        destroyed = false
        com.entropic.cast.log.SessionTimeline.init(this)
        consoleLog = ConsoleLogController(this, mainHandler, isAlive = { uiAlive() })
        wifiManager = WifiTargetManager(this)
        castHandler = CastStreamHandler { entry -> postUi { appendLog(entry) } }
        testStreamServer = TestStreamServer(this) { entry -> postUi { appendLog(entry) } }
        audit = com.entropic.cast.diag.AuditRunner(
            testStreamServer,
            { e -> postUi { appendLog(e) } },
            { t ->
                autoAppendToMasterLog("AUDIT", t)
                castHandler.stopMode(CastStreamHandler.Mode.AUDIT, "audit finished")
            }
        )
        rtspClient = AirPlayRtspClient { entry -> postUi { appendLog(entry) } }
        airPlayStreamer = AirPlayUdpStreamer(this) { entry ->
            postUi {
                appendLog(entry)
                if (entry.tag == "AIRPLAY_UDP_STATS") autoAppendToMasterLog("AIRPLAY_UDP_STATS", entry.message)
            }
        }
        castLauncher = CastLauncher(
            castHandler, rtspClient, airPlayStreamer, testStreamServer, audit,
            onMasterLog = { tag, msg -> autoAppendToMasterLog(tag, msg) },
            onProbeLog = { entry -> postUi { appendLog(entry) } }
        )
        conduit = CastConduitCoordinator(this) { entry -> postUi { appendLog(entry) } }
        lanScanner = LanReceiverScanner(this, wifiManager.wifiManager) { entry -> postUi { appendLog(entry) } }
        probeEngine = CastProbeEngine(
            wifiManager = wifiManager.wifiManager,
            onLog = { entry -> postUi { appendLog(entry) } },
            onVectorUpdate = { v -> postUi { updateVectorUi(v) } },
            onSinkSnapshot = { snap ->
                val link = wifiManager.inspectActiveWifiLink()
                val ui = conduit.onProbeSnapshot(snap, link)
                postUi { updateConduitUi(ui) }
            }
        )
        sinkServer = LoopbackSinkServer(this) { entry -> postUi { appendLog(entry) } }

        activeTab = if (intent?.action == ACTION_OPEN_PICKER) CastNavSlot.TARGETS else CastNavSlot.CAST
        setContentView(buildRootLayout())
        castHandler.onActiveModeChanged = { mode ->
            if (mode == null) {
                activeConduitFp = null
                activeConduitKey = null
            }
            postUi { refreshCastButtons() }
        }
        castHandler.onCastStopped = { mode, reason ->
            activeConduitFp = null
            activeConduitKey = null
            autoAppendToMasterLog("ABORT", "mode=${mode.label} reason=$reason")
        }
        selectTab(activeTab)
        refreshCastButtons()
        refreshSinkButton()
        inspectEncoders()
        refreshActiveLink()
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "INIT", "EntropicCast console ready"))
        if (!wifiManager.hasAllScanPermissions()) requestPermissions(wifiManager.requiredPermissions(), REQ_WIFI_PERM)
        else runWifiScan()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.action == ACTION_OPEN_PICKER) {
            selectTab(CastNavSlot.TARGETS)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshCastButtons()
        refreshActiveLink()
        refreshSinkButton()
    }

    override fun onDestroy() {
        destroyed = true
        activeDialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        activeDialog = null
        castHandler.onActiveModeChanged = null
        castHandler.onCastStopped = null
        consoleLog.clear()
        mainHandler.removeCallbacksAndMessages(null)
        castHandler.stopAll("app closing")
        sinkServer.shutdown()
        lanScanner.shutdown()
        wifiManager.unregisterScanReceiver()
        probeEngine.shutdown()
        airPlayStreamer.shutdown()
        testStreamServer.shutdown()
        wifiManager.releaseBoundNetwork()
        autoAppendToMasterLog("SESSION_END", "App closed cleanly.", badge = null)
        super.onDestroy()
    }

    private fun buildRootLayout(): View {
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(DatumTokens.GROUND)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // Band 1: Top Spine (40dp)
        shell.addView(buildTopSpine())

        // Band 2: Compartmentalized Stage
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        paneCast = buildCastPane()
        paneTargets = buildTargetsPane()
        paneLink = buildLinkPane()
        paneLog = buildLogPane()
        stage.addView(paneCast, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(paneTargets, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(paneLink, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(paneLog, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        shell.addView(stage)

        // Band 3: Shared 56dp CastNavBar
        navBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                DatumTokens.dp(this@MainActivity, DatumTokens.BOTTOM_BAR_HEIGHT_DP)
            )
        }
        shell.addView(navBarHost)
        shell.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        return shell
    }

    private fun buildTopSpine(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = DatumDrawables.hairlineBorder(
                context = this@MainActivity,
                bgColor = DatumTokens.PLATE,
                bottom = true,
                ruleColor = DatumTokens.RULE
            )
            setPadding(dp(12), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                DatumTokens.dp(this@MainActivity, DatumTokens.TOP_RAIL_HEIGHT_DP)
            )
        }

        statusDot = View(this).apply {
            background = DatumDrawables.squarePip(this@MainActivity, DatumTokens.INK_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
        }
        bar.addView(statusDot)

        bar.addView(TextView(this).apply {
            text = "EntropicCast"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(0, 0, dp(10), 0)
        })

        bar.addView(makeVerticalHairline())

        statusLabel = TextView(this).apply {
            text = "Ready"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(statusLabel)

        topStopAllBtn = TextView(this).apply {
            text = "Stop all"
            setTextColor(DatumTokens.STOP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.WELL, DatumTokens.STOP, DatumTokens.RADIUS_WELL_DP)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener {
                val hadCast = castHandler.isBusy()
                castHandler.stopAll("master kill switch")
                Toast.makeText(this@MainActivity, if (hadCast) "Stopping all casts" else "No active cast", Toast.LENGTH_SHORT).show()
            }
        }
        bar.addView(topStopAllBtn)

        masterLogBadge = EntropicCastTheme.makeBadge(this, "Log idle", DatumTokens.INK_SECONDARY, DatumTokens.WELL)
        bar.addView(masterLogBadge)
        return bar
    }

    private fun buildCastPane(): ScrollView {
        val scroll = ScrollView(this).apply { isFillViewport = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
        }

        col.addView(makeSectionLabel("Target host"))
        hostInput = EditText(this).apply {
            hint = "Target IP (auto-filled from gateway)"
            setHintTextColor(DatumTokens.INK_MUTED)
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            background = DatumDrawables.recessedWell(this@MainActivity)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        col.addView(hostInput)

        col.addView(makeSectionLabel("Manual lanes (uses probed URL)"))
        col.addView(makeActionRow(
            buildCastButton(CastStreamHandler.Mode.AIRPLAY, "AirPlay", DatumTokens.SIGNAL),
            buildCastButton(CastStreamHandler.Mode.HLS, "HLS cast", DatumTokens.CAUTION)
        ))
        col.addView(makeActionRow(
            buildCastButton(CastStreamHandler.Mode.MPEGTS, "MPEG-TS", DatumTokens.PROVEN),
            buildCastButton(CastStreamHandler.Mode.AUDIT, "Run audit", DatumTokens.INK_SECONDARY)
        ))
        col.addView(
            makeActionButton("Handshake", DatumTokens.PLATE, DatumTokens.INK) {
                refreshActiveLink()
                val h = hostInput.text.toString().trim()
                if (h.isEmpty() || h == "0.0.0.0" || h == "255.255.255.255" || h.any { it.isWhitespace() }) {
                    Toast.makeText(this, "Enter or select a valid target IP first", Toast.LENGTH_SHORT).show()
                    return@makeActionButton
                }
                val vec = conduit.currentVector()
                val discoveredPort = if (vec != null && vec.targetHost == h && vec.avTransportControlUrl.isNotBlank()) {
                    runCatching {
                        val u = java.net.URL(vec.avTransportControlUrl)
                        when {
                            u.port > 0 -> u.port
                            u.protocol.equals("https", ignoreCase = true) -> 443
                            else -> 80
                        }
                    }.getOrDefault(60099)
                } else {
                    60099
                }
                showTrackedDialog(HandshakeConsoleDialog.show(this, h, discoveredPort))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        // Live Sink toggle (updates label & color on actual socket bind/stop)
        col.addView(makeSectionLabel("Loopback receiver"))
        sinkToggleBtn = makeActionButton("Sink: off", DatumTokens.PLATE, DatumTokens.INK_SECONDARY) {
            if (sinkServer.isRunning()) {
                sinkServer.stopReceiver()
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "SINK", "Receiver mode disabled"))
                refreshSinkButton()
            } else {
                sinkServer.startReceiver(null, 5004) {
                    postUi { refreshSinkButton() }
                }
                refreshSinkButton()
            }
        }
        col.addView(sinkToggleBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) })

        // Collapsible TV screen markers section (collapsed by default + auto-scroll on expand)
        val markersWrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val markersContent = TvScreenMarkerBar.build(
            context = this,
            onLog = { entry -> appendLog(entry) },
            onMarkerRecorded = { stateName, kb ->
                val fp = activeConduitFp
                val key = activeConduitKey
                if (fp != null && key != null) {
                    val detail = if (kb.isNotBlank()) "kb=$kb" else stateName
                    conduit.onVisualFeedback(stateName, detail, expectedFingerprint = fp, expectedAdapterKey = key)
                        ?.let { updateConduitUi(it) }
                }
            }
        ).apply {
            visibility = if (markersExpanded) View.VISIBLE else View.GONE
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val arrowTv = TextView(this).apply {
            text = if (markersExpanded) "▾" else "▸"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(dp(18), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.PLATE, top = true, bottom = true)
            setOnClickListener {
                markersExpanded = !markersExpanded
                markersContent.visibility = if (markersExpanded) View.VISIBLE else View.GONE
                arrowTv.text = if (markersExpanded) "▾" else "▸"
                background = if (markersExpanded) {
                    DatumDrawables.selectionRow(
                        context = this@MainActivity,
                        bgColor = DatumTokens.GROUND,
                        topRuleColor = DatumTokens.RULE
                    )
                } else {
                    DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.PLATE, top = true, bottom = true)
                }
                if (markersExpanded) {
                    markersWrapper.post {
                        val availH = scroll.height - scroll.paddingTop - scroll.paddingBottom
                        if (markersWrapper.height <= availH) {
                            val bottomTarget = (scroll.paddingTop + markersWrapper.bottom + scroll.paddingBottom - scroll.height).coerceAtLeast(0)
                            if (bottomTarget > scroll.scrollY) scroll.smoothScrollTo(0, bottomTarget)
                        } else {
                            scroll.smoothScrollTo(0, markersWrapper.top.coerceAtLeast(0))
                        }
                    }
                }
            }
        }
        val headerText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerText.addView(TextView(this).apply {
            text = "TV screen markers"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        headerText.addView(TextView(this).apply {
            text = "Stamp picture, buffering, frozen, or error events"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        headerRow.addView(arrowTv)
        headerRow.addView(headerText)
        markersWrapper.addView(headerRow)
        markersWrapper.addView(markersContent)
        col.addView(markersWrapper)

        // Collapsible AirPlay stream config (D4 locked, D1 timestamp & D8 video profile selectable)
        val phaseAWrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val phaseAContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (phaseAExpanded) View.VISIBLE else View.GONE
            setPadding(dp(10), dp(10), dp(10), dp(12))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.GROUND, bottom = true)
        }
        val phaseASummary = TextView(this).apply {
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(2), 0, 0, dp(8))
        }
        val d4LockedRow = TextView(this).apply {
            text = "D4 handshake: 7000+7100 (locked — 7100 requires 7000)"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.WELL, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
        }
        lateinit var d1Btn: TextView
        lateinit var d8Btn: TextView
        fun refreshPhaseA() {
            val q32 = airPlayStreamer.useQ3232Timestamps
            val profile = airPlayStreamer.videoProfile
            val tsLabel = if (q32) "q3232" else "bootUs"
            phaseASummary.text = "Next manual AirPlay run: $tsLabel + 7000+7100 · ${profile.label}"
            d1Btn.text = "D1 timestamp: $tsLabel"
            d1Btn.setTextColor(if (q32) DatumTokens.CAUTION else DatumTokens.INK)
            d1Btn.background = DatumDrawables.flatPlate(
                this, if (q32) DatumTokens.WELL else DatumTokens.PLATE,
                if (q32) DatumTokens.CAUTION else DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP
            )
            val isDefaultProfile = profile.id == com.entropic.cast.stream.AirPlayVideoProfile.DEFAULT_720P.id
            d8Btn.text = "D8 video: ${profile.label}"
            d8Btn.setTextColor(if (isDefaultProfile) DatumTokens.INK else DatumTokens.CAUTION)
            d8Btn.background = DatumDrawables.flatPlate(
                this, if (isDefaultProfile) DatumTokens.PLATE else DatumTokens.WELL,
                if (isDefaultProfile) DatumTokens.RULE else DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP
            )
        }
        d1Btn = makeActionButton("D1 timestamp: bootUs", DatumTokens.PLATE, DatumTokens.INK) {
            airPlayStreamer.useQ3232Timestamps = !airPlayStreamer.useQ3232Timestamps
            refreshPhaseA()
        }
        d8Btn = makeActionButton("D8 video: 720p30 Default (4M VBR)", DatumTokens.PLATE, DatumTokens.INK) {
            val presets = com.entropic.cast.stream.AirPlayVideoProfile.PRESETS
            val idx = presets.indexOfFirst { it.id == airPlayStreamer.videoProfile.id }.coerceAtLeast(0)
            airPlayStreamer.videoProfile = presets[(idx + 1) % presets.size]
            refreshPhaseA()
        }
        phaseAContent.addView(phaseASummary)
        phaseAContent.addView(d1Btn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })
        phaseAContent.addView(d8Btn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })
        phaseAContent.addView(d4LockedRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        refreshPhaseA()

        val phaseAArrow = TextView(this).apply {
            text = if (phaseAExpanded) "▾" else "▸"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(dp(18), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val phaseAHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.PLATE, bottom = true)
            setOnClickListener {
                phaseAExpanded = !phaseAExpanded
                phaseAContent.visibility = if (phaseAExpanded) View.VISIBLE else View.GONE
                phaseAArrow.text = if (phaseAExpanded) "▾" else "▸"
                background = if (phaseAExpanded) {
                    DatumDrawables.selectionRow(this@MainActivity, DatumTokens.GROUND)
                } else {
                    DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.PLATE, bottom = true)
                }
                if (phaseAExpanded) {
                    phaseAWrapper.post {
                        val availH = scroll.height - scroll.paddingTop - scroll.paddingBottom
                        if (phaseAWrapper.height <= availH) {
                            val bottomTarget = (scroll.paddingTop + phaseAWrapper.bottom + scroll.paddingBottom - scroll.height).coerceAtLeast(0)
                            if (bottomTarget > scroll.scrollY) scroll.smoothScrollTo(0, bottomTarget)
                        } else {
                            scroll.smoothScrollTo(0, phaseAWrapper.top.coerceAtLeast(0))
                        }
                    }
                }
            }
        }
        val phaseAText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        phaseAText.addView(TextView(this).apply {
            text = "AirPlay stream config"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        phaseAText.addView(TextView(this).apply {
            text = "D1 timestamp, D8 video profile, D4 locked (7000+7100)"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        phaseAHeader.addView(phaseAArrow)
        phaseAHeader.addView(phaseAText)
        phaseAWrapper.addView(phaseAHeader)
        phaseAWrapper.addView(phaseAContent)
        col.addView(phaseAWrapper)

        // Collapsible ConduitCube solver controls (Phase D)
        val conduitWrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val conduitContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (conduitExpanded) View.VISIBLE else View.GONE
            setPadding(dp(10), dp(10), dp(10), dp(12))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.GROUND, bottom = true)
        }
        conduitStatusText = TextView(this).apply {
            text = "Not probed yet — tap a LAN receiver or Probe on Log tab"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = DatumDrawables.recessedWell(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        conduitContent.addView(conduitStatusText)
        val autoCastBtn = makeActionButton("Cast candidate", DatumTokens.PLATE, DatumTokens.PROVEN, DatumTokens.PROVEN) {
            launchConduitCandidate()
        }
        val nextCandBtn = makeActionButton("Next candidate", DatumTokens.PLATE, DatumTokens.SIGNAL) {
            val snap = conduit.stepCandidate(1)
            if (snap != null) {
                updateConduitUi(snap)
                Toast.makeText(this, "Candidate ${snap.selectedRank}/${snap.candidateCount}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "No alternate candidate to step to", Toast.LENGTH_SHORT).show()
            }
        }
        conduitContent.addView(makeActionRow(autoCastBtn, nextCandBtn))
        val sealBtn = makeActionButton("Seal current", DatumTokens.PLATE, DatumTokens.INK) {
            if (conduit.currentVector() == null) {
                Toast.makeText(this, "Probe a target first", Toast.LENGTH_SHORT).show()
                return@makeActionButton
            }
            val snap = conduit.sealCurrentManual()
            if (snap != null) {
                updateConduitUi(snap)
                Toast.makeText(this, "Sealed adapter for ${snap.label}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Failed saving sealed adapter", Toast.LENGTH_SHORT).show()
            }
        }
        val rollbackBtn = makeActionButton("Rollback .prev", DatumTokens.PLATE, DatumTokens.CAUTION) {
            val snap = conduit.rollbackPrevious()
            if (snap != null) {
                updateConduitUi(snap)
                Toast.makeText(this, "Restored .prev adapter", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "No .prev rollback saved", Toast.LENGTH_SHORT).show()
            }
        }
        conduitContent.addView(makeActionRow(sealBtn, rollbackBtn))
        val resetBtn = makeActionButton("Reset chamber", DatumTokens.PLATE, DatumTokens.INK_SECONDARY) {
            val snap = conduit.resetChamber()
            if (snap != null) {
                updateConduitUi(snap)
                Toast.makeText(this, "Cleared quarantines", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Probe a target first", Toast.LENGTH_SHORT).show()
            }
        }
        conduitContent.addView(resetBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        val conduitArrow = TextView(this).apply {
            text = if (conduitExpanded) "▾" else "▸"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(dp(18), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val conduitHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.PLATE, bottom = true)
            setOnClickListener {
                conduitExpanded = !conduitExpanded
                conduitContent.visibility = if (conduitExpanded) View.VISIBLE else View.GONE
                conduitArrow.text = if (conduitExpanded) "▾" else "▸"
                background = if (conduitExpanded) {
                    DatumDrawables.selectionRow(this@MainActivity, DatumTokens.GROUND)
                } else {
                    DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.PLATE, bottom = true)
                }
                if (conduitExpanded) {
                    conduitWrapper.post {
                        val availH = scroll.height - scroll.paddingTop - scroll.paddingBottom
                        if (conduitWrapper.height <= availH) {
                            val bottomTarget = (scroll.paddingTop + conduitWrapper.bottom + scroll.paddingBottom - scroll.height).coerceAtLeast(0)
                            if (bottomTarget > scroll.scrollY) scroll.smoothScrollTo(0, bottomTarget)
                        } else {
                            scroll.smoothScrollTo(0, conduitWrapper.top.coerceAtLeast(0))
                        }
                    }
                }
            }
        }
        val conduitText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        conduitText.addView(TextView(this).apply {
            text = "ConduitCube solver"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        conduitText.addView(TextView(this).apply {
            text = "Ranked adapters, Sight Gate seal, rollback & quarantine"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        conduitHeader.addView(conduitArrow)
        conduitHeader.addView(conduitText)
        conduitWrapper.addView(conduitHeader)
        conduitWrapper.addView(conduitContent)
        col.addView(conduitWrapper)

        scroll.addView(col)
        return scroll
    }

    private fun buildTargetsPane(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        // Persistent search bar + Scan button (outside list container so typing never drops focus)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.GROUND, bottom = true)
        }
        val searchWell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = DatumDrawables.recessedWell(this@MainActivity)
            setPadding(dp(10), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val searchInput = EditText(this).apply {
            hint = "Filter Wi-Fi targets..."
            setHintTextColor(DatumTokens.INK_MUTED)
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setSingleLine(true)
            background = null
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = TextView(this).apply {
            text = "×"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(6), 0, dp(2), 0)
            visibility = View.GONE
            setOnClickListener { searchInput.setText("") }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                wifiQuery = s?.toString().orEmpty()
                clearBtn.visibility = if (wifiQuery.isNotBlank()) View.VISIBLE else View.GONE
                renderWifiTargets()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        searchWell.addView(searchInput)
        searchWell.addView(clearBtn)
        topBar.addView(searchWell)
        topBar.addView(makeActionButton("Scan", DatumTokens.PLATE, DatumTokens.SIGNAL, DatumTokens.SIGNAL) {
            if (!wifiManager.hasAllScanPermissions()) requestPermissions(wifiManager.requiredPermissions(), REQ_WIFI_PERM)
            else runWifiScan()
        })
        root.addView(topBar)

        wifiStatusText = TextView(this).apply {
            text = "Idle"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.GROUND, bottom = true)
        }
        root.addView(wifiStatusText)

        val listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val listRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val lanHeader = TextView(this).apply {
            text = "On this Wi-Fi (LAN receivers)"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(dp(14), dp(10), dp(14), dp(6))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.GROUND, bottom = true)
        }
        lanListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val softApHeader = TextView(this).apply {
            text = "Direct Wi-Fi displays (SoftAP)"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(dp(14), dp(12), dp(14), dp(6))
            background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.GROUND, top = true, bottom = true)
        }
        wifiListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        listRoot.addView(lanHeader)
        listRoot.addView(lanListContainer)
        listRoot.addView(softApHeader)
        listRoot.addView(wifiListContainer)
        listScroll.addView(listRoot)
        root.addView(listScroll)
        return root
    }

    private fun buildLinkPane(): ScrollView {
        val scroll = ScrollView(this).apply { visibility = View.GONE }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
        }

        col.addView(makeSectionLabel("Active Wi-Fi link"))
        linkInfoText = TextView(this).apply {
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = DatumDrawables.recessedWell(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        col.addView(linkInfoText)

        col.addView(makeSectionLabel("Hardware video encoder"))
        encoderLabel = TextView(this).apply {
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = DatumDrawables.recessedWell(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        col.addView(encoderLabel)

        col.addView(makeActionRow(
            makeActionButton("Location settings", DatumTokens.PLATE, DatumTokens.CAUTION) {
                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            },
            makeActionButton("Refresh link", DatumTokens.PLATE, DatumTokens.SIGNAL, DatumTokens.SIGNAL) {
                refreshActiveLink()
            }
        ))

        scroll.addView(col)
        return scroll
    }

    private fun buildLogPane(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        root.addView(makeActionRow(
            makeActionButton("Save master log", DatumTokens.PLATE, DatumTokens.PROVEN) {
                Toast.makeText(this, "Saving master log...", Toast.LENGTH_SHORT).show()
                autoAppendToMasterLog("MANUAL_EXPORT", getFullLogText())
            },
            makeActionButton("Probe", DatumTokens.PLATE, DatumTokens.INK) {
                refreshActiveLink()
                wifiManager.bindToActiveWifiForLan()
                if (wifiManager.isVpnActive()) {
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "LINK", "VPN active — exclude EntropicCast from VPN apps (DNS/firewall bypass alone still tunnels LAN/multicast)"))
                }
                val h = hostInput.text.toString().trim()
                val extra = if (h.isNotBlank() && h == lastLanHost) lastLanPorts else emptySet()
                updateConduitUi(conduit.clearCurrentTarget(h))
                probeEngine.runFullProbe(h, extraPorts = extra, forceRestart = true)
            }
        ))

        diagScroll = ScrollView(this).apply {
            background = DatumDrawables.recessedWell(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(6)
            }
        }
        diagText = TextView(this).apply {
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        diagScroll.addView(diagText)
        root.addView(diagScroll)
        return root
    }

    private fun selectTab(slot: CastNavSlot) {
        activeTab = slot
        paneCast.visibility = if (slot == CastNavSlot.CAST) View.VISIBLE else View.GONE
        paneTargets.visibility = if (slot == CastNavSlot.TARGETS) View.VISIBLE else View.GONE
        paneLink.visibility = if (slot == CastNavSlot.LINK) View.VISIBLE else View.GONE
        paneLog.visibility = if (slot == CastNavSlot.LOG) View.VISIBLE else View.GONE
        navBarHost.removeAllViews()
        navBarHost.addView(CastNavBar.build(this, activeTab) { selectTab(it) })
    }

    private fun makeVerticalHairline(): View = View(this).apply {
        setBackgroundColor(DatumTokens.RULE)
        layoutParams = LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun makeSectionLabel(title: String): TextView = TextView(this).apply {
        text = title
        setTextColor(DatumTokens.INK_MUTED)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = EntropicCastTheme.FONT_MEDIUM
        setPadding(dp(2), 0, 0, dp(6))
    }

    private fun makeActionRow(left: View, right: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
        addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
    }

    private fun makeActionButton(
        label: String,
        bg: Int,
        fg: Int,
        strokeColor: Int = DatumTokens.RULE,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = EntropicCastTheme.FONT_MEDIUM
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = DatumDrawables.flatPlate(this@MainActivity, bg, strokeColor, DatumTokens.RADIUS_WELL_DP)
        setOnClickListener { onClick() }
    }

    private fun buildCastButton(mode: CastStreamHandler.Mode, label: String, accent: Int): TextView {
        val btn = makeActionButton(label, DatumTokens.PLATE, accent, accent) { onCastButtonClicked(mode) }
        castButtons[mode] = CastButton(btn, label, accent)
        return btn
    }

    private fun onCastButtonClicked(mode: CastStreamHandler.Mode) {
        refreshActiveLink()
        wifiManager.bindToActiveWifiForLan()
        if (castHandler.isRunning(mode) || castHandler.pendingMode() == mode) {
            com.entropic.cast.log.SessionTimeline.setButton("${mode.label}:STOP")
            castHandler.stopMode(mode, "${mode.label} manual stop")
            Toast.makeText(this, "Stopping ${mode.label}...", Toast.LENGTH_SHORT).show()
            return
        }
        val host = hostInput.text.toString().trim()
        com.entropic.cast.log.SessionTimeline.setButton(mode.label)
        val probedVec = conduit.currentVector()?.takeIf { it.targetHost == host }
        if (mode == CastStreamHandler.Mode.AIRPLAY) {
            if (host.isEmpty() || host == "0.0.0.0" || host == "255.255.255.255" || host.any { it.isWhitespace() }) {
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "AIRPLAY", "Invalid target IP '$host' — bind or enter the display IP first"))
                Toast.makeText(this, "Enter or bind target IP first", Toast.LENGTH_SHORT).show()
                return
            }
            if (probedVec != null && 7000 !in probedVec.openPorts) {
                val pairedAirPlay = probedVec.airPlayRequiresFairPlay ||
                    probedVec.mdnsReplies.any { "pk=" in it || "_airplay" in it.lowercase(Locale.ROOT) }
                val reason = if (pairedAirPlay) {
                    "paired/encrypted AirPlay (not classic unencrypted 7000)"
                } else {
                    "no classic AirPlay 7000"
                }
                val hint = if (probedVec.avTransportControlUrl.isNotBlank()) "use Conduit DLNA (Next candidate for HLS)" else "no DLNA URL found"
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "AIRPLAY", "Skipped AirPlay on $host — $reason; $hint"))
                Toast.makeText(this, "$reason — $hint", Toast.LENGTH_LONG).show()
                return
            }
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
        activeConduitFp = null
        activeConduitKey = null
        val dlnaUrl = if (mode == CastStreamHandler.Mode.HLS || mode == CastStreamHandler.Mode.MPEGTS) {
            probedVec?.avTransportControlUrl?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val accepted = castLauncher.startCast(mode, host, linkInfoText.text.toString(), dlnaControlUrl = dlnaUrl)
        Toast.makeText(this, if (accepted) "Starting ${mode.label}..." else "${mode.label} start refused or already pending", Toast.LENGTH_SHORT).show()
    }

    private fun refreshCastButtons() {
        val active = castHandler.activeMode()
        val pending = castHandler.pendingMode()
        val anyRunning = active != null || pending != null
        topStopAllBtn.visibility = if (anyRunning) View.VISIBLE else View.GONE
        for ((mode, cb) in castButtons) {
            when {
                active == mode -> {
                    cb.view.text = "${cb.label}: stop"
                    cb.view.setTextColor(DatumTokens.INK)
                    cb.view.background = DatumDrawables.flatPlate(this, DatumTokens.STOP, DatumTokens.STOP, DatumTokens.RADIUS_WELL_DP)
                }
                pending == mode -> {
                    cb.view.text = "${cb.label}: cancel"
                    cb.view.setTextColor(DatumTokens.CAUTION)
                    cb.view.background = DatumDrawables.flatPlate(this, DatumTokens.WELL, DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP)
                }
                else -> {
                    cb.view.text = cb.label
                    cb.view.setTextColor(cb.accent)
                    cb.view.background = DatumDrawables.flatPlate(this, DatumTokens.PLATE, cb.accent, DatumTokens.RADIUS_WELL_DP)
                }
            }
        }
    }

    private fun refreshSinkButton() {
        val on = sinkServer.isRunning()
        sinkToggleBtn.text = if (on) "Sink: on (UDP 5004, monitor)" else "Sink: off"
        sinkToggleBtn.setTextColor(if (on) DatumTokens.PROVEN else DatumTokens.INK_SECONDARY)
        sinkToggleBtn.background = DatumDrawables.flatPlate(
            this,
            if (on) DatumTokens.WELL else DatumTokens.PLATE,
            if (on) DatumTokens.PROVEN else DatumTokens.RULE,
            DatumTokens.RADIUS_WELL_DP
        )
    }

    private fun refreshActiveLink() {
        val link = wifiManager.inspectActiveWifiLink()
        linkInfoText.text = buildString {
            appendLine("Wi-Fi: ${if (link.connected) link.ssid else "Not connected"} · Internet=${link.hasInternet}")
            appendLine("Phone: ${link.phoneIp.ifBlank { "-" }} · Gateway: ${link.gatewayIp.ifBlank { "-" }}")
            appendLine("Radio: ${link.linkSpeedMbps} Mbps · ${link.rssiDbm} dBm · ${link.frequencyMhz} MHz")
            append("Perms: fine=${wifiManager.hasFineLocation()} · nearby=${wifiManager.hasNearbyWifi()} · loc=${wifiManager.isLocationServiceEnabled()}")
        }
        if (link.gatewayIp.isNotBlank() && !link.hasInternet && hostInput.text.isNullOrBlank()) {
            hostInput.setText(link.gatewayIp)
        }
    }

    private fun inspectEncoders() {
        val best = CodecToolbox.discoverVideoEncoders(CodecToolbox.MIME_AVC, 1280, 720).firstOrNull()
        encoderLabel.text = if (best != null) {
            val tag = if (best.isHardware) "HW" else "SW"
            "H.264 $tag: ${best.name} (hw=${best.isHardware}, lowLat=${best.isLowLatency})"
        } else "H.264: no encoder reported by MediaCodecList"
    }

    private fun runWifiScan() {
        val lanBound = wifiManager.bindToActiveWifiForLan()
        val link = wifiManager.inspectActiveWifiLink()
        val vpn = wifiManager.isVpnActive()
        val vpnNote = if (vpn) " [VPN ACTIVE — exclude EntropicCast from VPN apps if LAN is blocked]" else ""
        appendLog(
            ProbeLogEntry(
                System.currentTimeMillis(),
                if (vpn) ProbeLevel.WARN else ProbeLevel.INFO,
                "LINK",
                "Scan link: ssid=${link.ssid.ifBlank { "?" }} ip=${link.phoneIp.ifBlank { "?" }} gw=${link.gatewayIp.ifBlank { "?" }} lanBind=$lanBound$vpnNote"
            )
        )
        wifiStatusText.text = if (vpn) "Scanning (VPN active — LAN may be blocked)..." else "Scanning Wi-Fi + LAN receivers..."
        lanScanner.scan { foundLan, lanNote ->
            postUi {
                if (lanNote != "LAN scan already running") {
                    lanReceivers = foundLan
                    renderLanReceivers()
                }
                wifiStatusText.text = if (targets.isNotEmpty()) "${targets.size} SSID(s) · $lanNote" else lanNote
            }
        }
        wifiManager.startScan { found, note ->
            postUi {
                targets = found
                wifiStatusText.text = if (lanReceivers.isNotEmpty()) "$note · ${lanReceivers.size} LAN" else note
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (note.startsWith("BLOCKED")) ProbeLevel.FAIL else ProbeLevel.INFO, "WIFI", note))
                renderWifiTargets()
                renderLanReceivers()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshActiveLink()
        if (requestCode == REQ_WIFI_PERM && wifiManager.hasAllScanPermissions()) runWifiScan()
    }

    private fun renderLanReceivers() {
        lanListContainer.removeAllViews()
        val q = wifiQuery.trim().lowercase(Locale.ROOT)
        val shown = if (q.isEmpty()) lanReceivers else lanReceivers.filter {
            it.name.lowercase(Locale.ROOT).contains(q) ||
                it.hostIp.lowercase(Locale.ROOT).contains(q) ||
                it.services.any { s -> s.lowercase(Locale.ROOT).contains(q) }
        }
        if (shown.isEmpty()) {
            lanListContainer.addView(TextView(this).apply {
                text = if (lanReceivers.isEmpty()) "No LAN receivers found yet (tap Scan while on Wi-Fi)." else "No matching LAN receivers."
                setTextColor(DatumTokens.INK_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            })
            return
        }
        for (rx in shown) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = DatumDrawables.hairlineBorder(this@MainActivity, DatumTokens.PLATE, bottom = true)
                setOnClickListener {
                    wifiManager.bindToActiveWifiForLan()
                    lastLanHost = rx.hostIp
                    lastLanPorts = rx.ports
                    hostInput.setText(rx.hostIp)
                    updateConduitUi(conduit.clearCurrentTarget("${rx.name} (${rx.hostIp})"))
                    selectTab(CastNavSlot.CAST)
                    val portSuffix = if (rx.ports.isNotEmpty()) " ports=${rx.ports.sorted().joinToString(",")}" else ""
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "LAN_SCAN", "Selected ${rx.name} (${rx.hostIp})$portSuffix [${rx.services.joinToString(",")}] — probing..."))
                    probeEngine.runFullProbe(rx.hostIp, extraPorts = rx.ports, forceRestart = true)
                }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = rx.name
                setTextColor(DatumTokens.INK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = EntropicCastTheme.FONT_MEDIUM
            })
            textCol.addView(TextView(this).apply {
                val svcText = rx.services.joinToString(" · ").ifBlank { "UPnP" }
                text = "${rx.hostIp}  ·  $svcText"
                setTextColor(DatumTokens.INK_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            })
            row.addView(textCol)
            row.addView(TextView(this).apply {
                text = "Use"
                setTextColor(DatumTokens.PROVEN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = EntropicCastTheme.FONT_MEDIUM
                setPadding(dp(10), dp(4), dp(2), dp(4))
            })
            lanListContainer.addView(row)
        }
    }

    private fun renderWifiTargets() {
        wifiListContainer.removeAllViews()
        val q = wifiQuery.trim().lowercase(Locale.ROOT)
        val shown = if (q.isEmpty()) targets else targets.filter {
            it.ssid.lowercase(Locale.ROOT).contains(q) ||
                it.securityLabel.lowercase(Locale.ROOT).contains(q) ||
                it.bandLabel.lowercase(Locale.ROOT).contains(q)
        }
        if (shown.isEmpty()) {
            wifiListContainer.addView(TextView(this).apply {
                text = if (targets.isEmpty()) "No SSIDs returned." else "No matching targets."
                setTextColor(DatumTokens.INK_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(24), dp(14), dp(24))
            })
            return
        }
        for (t in shown) {
            wifiListContainer.addView(WifiTargetRowView.build(this, t) {
                if (t.securityLabel == "WEP" || t.securityLabel == "EAP") {
                    Toast.makeText(this, "${t.securityLabel} Wi-Fi is not supported for direct binding", Toast.LENGTH_SHORT).show()
                } else if (t.requiresPassword) {
                    showTrackedDialog(
                        WifiTargetRowView.showPasswordDialog(
                            this, t, wifiManager.savedPasswordFor(t.ssid),
                            onConnect = { pw -> connectToTarget(t, pw) },
                            onForget = {
                                wifiManager.forgetPasswordFor(t.ssid)
                                targets = wifiManager.readCachedTargets()
                                renderWifiTargets()
                            }
                        )
                    )
                } else connectToTarget(t, null)
            })
        }
    }

    private fun connectToTarget(t: WifiTarget, pw: String?) {
        if (connectingWifi) {
            Toast.makeText(this, "Wi-Fi binding already in progress", Toast.LENGTH_SHORT).show()
            return
        }
        connectingWifi = true
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "LINK", "Binding without internet to ${t.ssid}..."))
        wifiManager.connectAndBindWithoutInternet(t.ssid, pw) { ok, msg, gw ->
            postUi {
                connectingWifi = false
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "LINK", msg))
                if (ok && !gw.isNullOrBlank()) {
                    hostInput.setText(gw)
                    updateConduitUi(conduit.clearCurrentTarget("${t.ssid} ($gw)"))
                }
                refreshActiveLink()
                targets = wifiManager.readCachedTargets()
                renderWifiTargets()
            }
        }
    }

    private fun updateConduitUi(ui: ConduitUiSnapshot) {
        if (!::conduitStatusText.isInitialized) return
        conduitStatusText.text = buildString {
            appendLine("Target: ${ui.label.ifBlank { "none" }} (${ui.fingerprint.ifBlank { "-" }})")
            appendLine("Candidate ${ui.selectedRank}/${ui.candidateCount}: ${ui.activeSummary}")
            append("Sealed: ${ui.sealedSummary} · Quarantined: ${ui.quarantinedCount}${if (ui.hasPrev) " · .prev OK" else ""}")
        }
    }

    private fun launchConduitCandidate() {
        wifiManager.bindToActiveWifiForLan()
        val (cand, box) = conduit.currentCandidate() ?: run {
            Toast.makeText(this, "Probe a target first to solve adapters", Toast.LENGTH_SHORT).show()
            return
        }
        val host = hostInput.text.toString().trim()
        if (host.isEmpty() || host == "0.0.0.0" || host == "255.255.255.255" || host.any { it.isWhitespace() }) {
            Toast.makeText(this, "Enter or select a valid target IP first", Toast.LENGTH_SHORT).show()
            return
        }
        val solvedHost = conduit.currentVector()?.targetHost.orEmpty()
        if (solvedHost.isNotBlank() && solvedHost != host) {
            Toast.makeText(this, "Target IP changed — probe $host first", Toast.LENGTH_SHORT).show()
            return
        }
        if (cand.laneKey() == "airplay") {
            val mpMgr = getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
            if (mpMgr == null) {
                Toast.makeText(this, "MediaProjection unavailable", Toast.LENGTH_SHORT).show()
                return
            }
            pendingConduitCast = true
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(mpMgr.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
            } catch (t: Throwable) {
                pendingConduitCast = false
                Toast.makeText(this, "Screen capture prompt failed: ${t.message}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val launchedFp = cand.fingerprint
        val ok = castLauncher.startAdapter(
            cand, host, box, capture = null,
            onTransientCooldown = { reason, detail -> conduit.recordTransientCooldown(reason, detail, launchedFp) }
        )
        if (ok) {
            activeConduitFp = launchedFp
            activeConduitKey = cand.adapterKey
            conduit.markLaunching(cand)
        }
        Toast.makeText(this, if (ok) "Launching ${cand.shortLabel()}" else "Start refused", Toast.LENGTH_SHORT).show()
    }

    private fun updateVectorUi(v: ReceiverVector) {
        val hit = v.openPorts.isNotEmpty() || v.ssdpLocations.isNotEmpty() || v.mdnsReplies.isNotEmpty()
        statusDot.background = DatumDrawables.squarePip(this, if (hit) DatumTokens.PROVEN else DatumTokens.CAUTION)
        statusLabel.text = v.lastReason
    }

    private fun autoAppendToMasterLog(tag: String, content: String, badge: TextView? = masterLogBadge) {
        consoleLog.appendToMasterLog(tag, content, badge)
    }

    private fun getFullLogText(): String =
        consoleLog.buildSnapshot(linkInfoText.text, encoderLabel.text)

    private fun appendLog(entry: ProbeLogEntry) {
        consoleLog.append(entry, audit, diagText, diagScroll)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MEDIA_PROJECTION) return
        val useConduit = pendingConduitCast
        pendingConduitCast = false
        if (resultCode == RESULT_OK && data != null) {
            val perm = com.entropic.cast.capture.ScreenCapturePermission(resultCode, data)
            val host = hostInput.text.toString().trim()
            val accepted = if (useConduit) {
                val pair = conduit.currentCandidate()
                val solvedHost = conduit.currentVector()?.targetHost.orEmpty()
                if (pair != null && pair.first.laneKey() == "airplay" && (solvedHost.isBlank() || solvedHost == host)) {
                    val launchedFp = pair.first.fingerprint
                    val ok = castLauncher.startAdapter(
                        pair.first, host, pair.second, perm,
                        onTransientCooldown = { reason, detail -> conduit.recordTransientCooldown(reason, detail, launchedFp) }
                    )
                    if (ok) {
                        activeConduitFp = launchedFp
                        activeConduitKey = pair.first.adapterKey
                        conduit.markLaunching(pair.first)
                    }
                    ok
                } else {
                    activeConduitFp = null
                    activeConduitKey = null
                    castLauncher.startCast(CastStreamHandler.Mode.AIRPLAY, host, linkInfoText.text.toString(), perm)
                }
            } else {
                activeConduitFp = null
                activeConduitKey = null
                castLauncher.startCast(CastStreamHandler.Mode.AIRPLAY, host, linkInfoText.text.toString(), perm)
            }
            Toast.makeText(
                this,
                if (accepted) "Starting AirPlay screen mirroring..." else "AirPlay start refused or already pending",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            com.entropic.cast.log.SessionTimeline.state("CAPTURE_DENIED", "resultCode=$resultCode")
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val ACTION_OPEN_PICKER = "com.entropic.cast.action.OPEN_PICKER"
        private const val REQ_WIFI_PERM = 4101
        private const val REQ_MEDIA_PROJECTION = 4102
    }
}
