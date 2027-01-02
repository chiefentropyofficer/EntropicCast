package com.entropic.cast.ui

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.capture.ScreenCapturePermission
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.bridge.ActiveCastArbiter
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.CastConduitCoordinator
import com.entropic.cast.conduit.ConduitUiSnapshot
import com.entropic.cast.conduit.ConduitRollbackResult
import com.entropic.cast.conduit.FeedbackOutcome
import com.entropic.cast.conduit.PreparedLaunch
import com.entropic.cast.conduit.VisualFeedback
import com.entropic.cast.diag.AuditRunner
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.ReceiverVector
import com.entropic.cast.model.buildLinkInfoBlock
import com.entropic.cast.net.WifiTargetManager
import com.entropic.cast.probe.AirPlayRtspClient
import com.entropic.cast.probe.CastProbeEngine
import com.entropic.cast.probe.KnownLanDisplayStore
import com.entropic.cast.probe.LanReceiver
import com.entropic.cast.probe.LanReceiverScanner
import com.entropic.cast.probe.RouterGuardPolicy
import com.entropic.cast.sink.LoopbackSinkServer
import com.entropic.cast.stream.AirPlayUdpStreamer
import com.entropic.cast.stream.AirPlayVideoProfile
import com.entropic.cast.stream.CastLauncher
import com.entropic.cast.stream.CastStreamHandler
import com.entropic.cast.stream.TestStreamServer
import com.entropic.cast.ui.datum.CastNavBar
import com.entropic.cast.ui.datum.CastNavSlot
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens
import java.net.URL
import java.util.Locale

/**
 * EntropicCast main activity on the 3-band ENTROPIC // DATUM layout:
 * - Band 1 (40dp Top Spine): status pip, EntropicCast, live status, Stop button, Master Log badge.
 * - Band 2 (Stage):
 *     * Probe (Home): live OS Wi-Fi sync bar, Run Probe / Stop Cast primary action, inline
 *       Conduit Probe prompt -> Top-3 candidate adapter buttons -> auto-opening Cast Feedback
 *       tab (Black screen / Loading / Casting) + automatic Master Log self-healing, and live
 *       Master Console.
 *     * Settings: OS Wi-Fi switcher, LAN displays, manual lanes, ConduitCube IR workbench, and
 *       diagnostics tucked into 4 collapsed-by-default Datum accordions.
 * - Band 3 (56dp Nav Bar): shared 2-slot CastNavBar (Probe | Settings).
 */
class MainActivity : Activity() {

    private enum class HomeStage { IDLE, PROMPT, DECK, FEEDBACK, SEALED_ACTIVE }

    private sealed class PendingCaptureAction {
        data class Deck(val index: Int) : PendingCaptureAction()
        data object Sealed : PendingCaptureAction()
        data object Workbench : PendingCaptureAction()
        data class ManualAirPlay(val host: String) : PendingCaptureAction()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var activeDialog: Dialog? = null
    private var probingNow = false
    private var feedbackProcessing = false

    private lateinit var consoleLog: ConsoleLogController
    private lateinit var wifiManager: WifiTargetManager
    private lateinit var captureHub: ScreenCaptureHub
    private lateinit var castHandler: CastStreamHandler
    private lateinit var castLauncher: CastLauncher
    private lateinit var probeEngine: CastProbeEngine
    private lateinit var testStreamServer: TestStreamServer
    private lateinit var rtspClient: AirPlayRtspClient
    private lateinit var airPlayStreamer: AirPlayUdpStreamer
    private lateinit var sinkServer: LoopbackSinkServer
    private lateinit var audit: AuditRunner
    private lateinit var conduit: CastConduitCoordinator
    private lateinit var lanScanner: LanReceiverScanner
    private lateinit var knownDisplays: KnownLanDisplayStore

    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    private lateinit var topStopBtn: TextView
    private lateinit var masterLogBadge: TextView

    private lateinit var paneProbe: LinearLayout
    private lateinit var settingsPane: SettingsDebugPane
    private lateinit var navBarHost: LinearLayout

    private lateinit var homeWifiDot: View
    private lateinit var homeWifiText: TextView
    private lateinit var primaryActionBtn: TextView
    private lateinit var switchDisplayBtn: TextView
    private lateinit var conduitStageContainer: LinearLayout
    private lateinit var diagText: TextView
    private lateinit var diagScroll: ScrollView

    private var activeTab: CastNavSlot = CastNavSlot.PROBE
    private var homeStage: HomeStage = HomeStage.IDLE
    private var lastConduitUi: ConduitUiSnapshot = ConduitUiSnapshot()
    private var activeLaunch: PreparedLaunch? = null
    private var activeBrowserQrUrl: String? = null
    private var pendingCaptureAction: PendingCaptureAction? = null

    // Deck/target generation the pending capture consent was opened against; a probe refresh
    // bumps it so the stale action is dropped instead of dispatched post-grant (L-44).
    @Volatile private var probeGen = 0
    @Volatile private var activeProbeStartGen = 0
    private var pendingCaptureGen = 0

    private var lanReceivers: List<LanReceiver> = emptyList()
    private var lastLanHost: String = ""
    private var lastLanPorts: Set<Int> = emptySet()
    private var lastPhoneIp: String = ""
    private var lastLinkSig: String = ""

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
        SessionTimeline.init(this)
        consoleLog = ConsoleLogController(this, mainHandler, isAlive = { uiAlive() })
        wifiManager = WifiTargetManager(this)
        knownDisplays = KnownLanDisplayStore(this)
        captureHub = ScreenCaptureHub(this)
        castHandler = CastStreamHandler { entry -> postUi { appendLog(entry) } }
        testStreamServer = TestStreamServer(this, wifiNetworkProvider = { wifiManager.findActiveWifiNetwork() }) { entry -> postUi { appendLog(entry) } }
        audit = AuditRunner(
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
            onProbeLog = { entry -> postUi { appendLog(entry) } },
            // R4-10: bound-Wi-Fi provider for the Roku launch lane (mirrors the
            // wifiNetworkProvider already plumbed into the scanner/probe lanes).
            wifiNetworkProvider = { wifiManager.findActiveWifiNetwork() }
        )
        conduit = CastConduitCoordinator(this) { entry -> postUi { appendLog(entry) } }
        lanScanner = LanReceiverScanner(
            context = this,
            wifiManager = wifiManager.wifiManager,
            wifiNetworkProvider = { wifiManager.findActiveWifiNetwork() },
            knownHostsProvider = {
                val link = wifiManager.inspectActiveWifiLink()
                if (link.connected && link.phoneIp.isNotBlank()) {
                    knownDisplays.recentHostsForPhoneIp(
                        phoneIp = link.phoneIp,
                        excludeGatewayIp = RouterGuardPolicy.excludeGatewayIp(
                            wifiManager.isCurrentLinkSoftAp(), link.gatewayIp
                        ),
                        prefixLen = wifiManager.activeLinkPrefixLength()
                    )
                } else {
                    emptyList()
                }
            },
            onLog = { entry -> postUi { appendLog(entry) } }
        )
        probeEngine = CastProbeEngine(
            wifiManager = wifiManager.wifiManager,
            onLog = { entry -> postUi { appendLog(entry) } },
            onVectorUpdate = { v -> postUi { updateVectorUi(v) } },
            onSinkSnapshot = { snap ->
                val expectedGen = activeProbeStartGen
                val link = wifiManager.inspectActiveWifiLink()
                val ui = conduit.onProbeSnapshot(snap, link)
                // Remember genuine receivers (never a plain HTTP-only WLAN router gateway), including any encryption/DRM warning sign
                val isGenuineReceiver = snap.avTransportControlUrl.isNotBlank() ||
                    snap.airPlayPort > 0 ||
                    snap.tizenOs.isNotBlank() ||
                    snap.castTls8009Open ||
                    snap.webOsDetected ||
                    snap.vidaaDetected ||
                    snap.msMice7250Open ||
                    snap.rokuModel.isNotBlank()
                if ((isGenuineReceiver || ui.warningSeverity == com.entropic.cast.probe.WarningSeverity.BLOCKED) && snap.targetHost.isNotBlank()) {
                    val svcs = LinkedHashSet<String>().apply {
                        if (snap.airPlayPort > 0) add("AirPlay")
                        if (snap.avTransportControlUrl.isNotBlank() || 60099 in snap.openPorts) add("DLNA")
                        if (snap.tizenOs.isNotBlank() || (8001 in snap.openPorts && 8002 in snap.openPorts)) add("Tizen")
                        if (snap.castTls8009Open || 8009 in snap.openPorts) add("Cast")
                        if (snap.webOsDetected || 3000 in snap.openPorts || 3001 in snap.openPorts) add("webOS")
                        if (snap.vidaaDetected || 36669 in snap.openPorts) add("VIDAA")
                        if (snap.msMice7250Open) add("MS-MICE")
                        if (snap.rokuModel.isNotBlank() || 8060 in snap.openPorts) add("Roku")
                    }
                    knownDisplays.rememberHost(
                        hostIp = snap.targetHost,
                        name = snap.upnpFriendlyName.ifBlank { snap.tizenModel }.ifBlank { snap.rokuModel }.ifBlank { snap.targetHost },
                        services = svcs,
                        airPlayPort = snap.airPlayPort,
                        warningSeverity = ui.warningSeverity,
                        warningBadge = ui.warningBadge,
                        warningDetail = ui.warningDetail,
                        overwriteWarning = true,
                        // R3-H2 + R6: this write is overwriteWarning=true, so a poisoned
                        // router row overwrites any prior warning — key the exclusion on
                        // link KIND (the SoftAP claim test), like every other site; the
                        // R6 sweep moved the last hasInternet-keyed CLASSIFICATION sites
                        // (banks, QR gate, gateway auto-fill, direct-probe flow) to the
                        // claim as well.
                        excludeGatewayIp = RouterGuardPolicy.excludeGatewayIp(
                            wifiManager.isCurrentLinkSoftAp(), link.gatewayIp
                        )
                    )
                }
                postUi {
                    if (probeGen != expectedGen) return@postUi
                    probingNow = false
                    lastConduitUi = ui
                    homeStage = HomeStage.PROMPT
                    refreshHomeStage()
                    refreshPrimaryButton()
                    refreshWorkbench()
                }
            },
            wifiNetworkProvider = { wifiManager.findActiveWifiNetwork() }
        )
        sinkServer = LoopbackSinkServer(this) { entry -> postUi { appendLog(entry) } }

        activeTab = if (intent?.action == ACTION_OPEN_PICKER) CastNavSlot.SETTINGS else CastNavSlot.PROBE

        // targetSdk 36 enforces edge-to-edge on Android 15+ (content draws behind the status and
        // navigation bars). The root shell's OnApplyWindowInsetsListener already pads by
        // systemBars + displayCutout + IME; opting in explicitly makes that listener the single
        // insets authority on every API level 30-36 instead of relying on the OS to force it.
        // Platform Window API only — the repo wall forbids the AndroidX WindowCompat wrapper.
        window.setDecorFitsSystemWindows(false)
        setContentView(buildRootLayout())

        // Mirror high-signal wire events directly into the live Home console
        SessionTimeline.onTimelineEventForUi = { evt ->
            postUi { consoleLog.appendWireEvent(evt, diagText, diagScroll) }
        }

        captureHub.setGlobalRevokeListener {
            val claimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf("ui")
            Thread({
                try {
                    castHandler.stopAll("screen capture revoked")
                } finally {
                    ActiveCastArbiter.PROCESS.release("ui", claimToken)
                }
            }, "ui-revoke-stop").apply { isDaemon = true; start() }
            postUi {
                activeLaunch = null
                if (homeStage == HomeStage.FEEDBACK || homeStage == HomeStage.SEALED_ACTIVE) {
                    homeStage = if (lastConduitUi.solved) HomeStage.DECK else HomeStage.IDLE
                }
                refreshHomeStage()
                refreshPrimaryButton()
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "CAPTURE", "Screen sharing stopped by Android system"))
            }
        }

        castHandler.onActiveModeChanged = {
            postUi {
                if (!castHandler.isBusy()) {
                    // R3-M6: every UI cast lane (deck, sealed, workbench, manual) goes idle
                    // through here — release the single-cast claim centrally instead of
                    // relying on each stop path remembering to.
                    ActiveCastArbiter.PROCESS.release("ui")
                }
                refreshCastControls()
                refreshPrimaryButton()
            }
        }
        castHandler.onCastStopped = { mode, reason ->
            autoAppendToMasterLog("ABORT", "mode=${mode.label} reason=$reason")
            // R3-M18: a cast dying on its own (TV off, Wi-Fi drop, receiver teardown) must
            // reset the stage — previously only a manual Stop did, so the "Casting" card
            // and status asserted a live cast indefinitely. FEEDBACK deliberately stays:
            // it is the black-screen report path for exactly this situation.
            postUi {
                if (homeStage == HomeStage.SEALED_ACTIVE) {
                    homeStage = if (lastConduitUi.solved) HomeStage.DECK else HomeStage.IDLE
                    statusLabel.text = "Cast ended: ${mode.label} stopped ($reason)"
                    refreshHomeStage()
                    refreshPrimaryButton()
                }
            }
        }

        // Observe live OS Wi-Fi transitions (both WLAN and no-internet SoftAP dongles)
        wifiManager.startObservingOsWifi { link ->
            postUi { onOsWifiLinkSynced(link, fromCallback = true) }
        }

        selectTab(activeTab)
        if (intent?.action == ACTION_OPEN_PICKER) {
            settingsPane.expandWifiAccordion()
        }
        refreshCastControls()
        refreshPrimaryButton()
        settingsPane.refreshSinkButton(sinkServer.isRunning())
        settingsPane.refreshAirPlayConfig(airPlayStreamer.useQ3232Timestamps, airPlayStreamer.videoProfile)
        settingsPane.refreshCaptureSource(conduit.getCaptureSource())
        settingsPane.refreshTsDiskCapture(SessionTimeline.tsDiskCaptureEnabled)
        inspectEncoders()
        wifiManager.bindToActiveWifiForLan()
        onOsWifiLinkSynced(wifiManager.inspectActiveWifiLink(), fromCallback = false)
        refreshHomeStage()
        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "INIT", "EntropicCast ready — tap Run Probe to inspect a display"))
        requestMissingStartupPermissions()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.action == ACTION_OPEN_PICKER) {
            selectTab(CastNavSlot.SETTINGS)
            settingsPane.expandWifiAccordion()
        }
    }

    override fun onResume() {
        super.onResume()
        wifiManager.bindToActiveWifiForLan()
        refreshCastControls()
        refreshPrimaryButton()
        onOsWifiLinkSynced(wifiManager.inspectActiveWifiLink(), fromCallback = false)
        settingsPane.refreshSinkButton(sinkServer.isRunning())
    }

    override fun onDestroy() {
        destroyed = true
        SessionTimeline.onTimelineEventForUi = null
        captureHub.setGlobalRevokeListener(null)
        activeDialog?.let { runCatching { if (it.isShowing) it.dismiss() } }
        activeDialog = null
        castHandler.onActiveModeChanged = null
        castHandler.onCastStopped = null
        consoleLog.clear()
        mainHandler.removeCallbacksAndMessages(null)
        // R9-3.4 (completes R8-L14): the joining teardown (stopAll's engine-stop thread
        // joins + captureHub.release's EGL pacer join, up to ~3 s) moves OFF the main
        // thread exactly like stopCastingCompletely's worker — onDestroy runs on main
        // during activity close and was the last remaining synchronous stop lane. The
        // arbiter release snapshots the claim token BEFORE the teardown and releases
        // token-checked afterwards (R5-2 pattern): a NEW "ui" claim (a recreated
        // Activity racing this teardown) gets a fresh token and is never dropped by the
        // stale stop. R3-M17's process-lifetime hook leak is still resolved — the token-
        // checked release runs in the worker's finally on every exit path.
        val claimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf("ui")
        Thread({
            try {
                castHandler.stopAll("app closing")
                captureHub.release()
            } finally {
                ActiveCastArbiter.PROCESS.release("ui", claimToken)
                runCatching { airPlayStreamer.shutdown() }
                runCatching { testStreamServer.shutdown() }
                runCatching { wifiManager.releaseBoundNetwork() }
            }
        }, "ui-destroy-stop").apply { isDaemon = true; start() }
        conduit.shutdown()
        sinkServer.shutdown()
        lanScanner.shutdown()
        probeEngine.shutdown()
        autoAppendToMasterLog("SESSION_END", "App closed cleanly.", badge = null)
        super.onDestroy()
    }

    private fun requestMissingStartupPermissions() {
        val needed = ArrayList<String>()
        if (!wifiManager.hasAllScanPermissions()) {
            needed += wifiManager.requiredPermissions()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.distinct().toTypedArray(), REQ_WIFI_PERM)
        } else {
            runLanDiscoveryOnly(silent = true)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        onOsWifiLinkSynced(wifiManager.inspectActiveWifiLink(), fromCallback = false)
        if (requestCode == REQ_WIFI_PERM && wifiManager.hasAllScanPermissions()) {
            runLanDiscoveryOnly(silent = true)
        }
    }

    private fun buildRootLayout(): View {
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(DatumTokens.GROUND)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // Band 1: Top Spine (40dp)
        shell.addView(buildTopSpine())

        // Band 2: Stage (Probe | Settings)
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        paneProbe = buildProbeHomePane()
        settingsPane = SettingsDebugPane(this, buildSettingsCallbacks())
        stage.addView(paneProbe, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(settingsPane.rootScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        shell.addView(stage)

        // Band 3: Shared 56dp CastNavBar (Probe | Settings)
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

        bar.addView(View(this).apply {
            setBackgroundColor(DatumTokens.RULE)
            layoutParams = LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT)
        })

        statusLabel = TextView(this).apply {
            text = "Ready"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(statusLabel)

        topStopBtn = TextView(this).apply {
            text = "Stop"
            setTextColor(DatumTokens.STOP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.WELL, DatumTokens.STOP, DatumTokens.RADIUS_WELL_DP)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener { stopCastingCompletely("top stop button") }
        }
        bar.addView(topStopBtn)

        masterLogBadge = EntropicCastTheme.makeBadge(this, "Log idle", DatumTokens.INK_SECONDARY, DatumTokens.WELL)
        bar.addView(masterLogBadge)
        return bar
    }

    private fun buildProbeHomePane(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // Row 0: Live OS Wi-Fi sync strip (single source of truth = Android OS Wi-Fi keychain)
        val wifiStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.PLATE, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        homeWifiDot = View(this).apply {
            background = DatumDrawables.squarePip(this@MainActivity, DatumTokens.INK_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) }
        }
        homeWifiText = TextView(this).apply {
            text = "Wi-Fi: checking OS..."
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val switchWifiBtn = TextView(this).apply {
            text = "Switch Wi-Fi"
            setTextColor(DatumTokens.SIGNAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.WELL, DatumTokens.SIGNAL, DatumTokens.RADIUS_WELL_DP)
            setOnClickListener { wifiManager.openOsWifiSettings(this@MainActivity) }
        }
        wifiStrip.addView(homeWifiDot)
        wifiStrip.addView(homeWifiText)
        wifiStrip.addView(switchWifiBtn)
        root.addView(wifiStrip)

        // Row 1: Primary Run Probe / Stop Cast button + compact Switch display button
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        primaryActionBtn = TextView(this).apply {
            text = "Run Probe"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.SIGNAL, DatumTokens.SIGNAL, DatumTokens.RADIUS_WELL_DP)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onPrimaryButtonTapped() }
        }
        switchDisplayBtn = TextView(this).apply {
            text = "Switch"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.PLATE, DatumTokens.RULE_ACTIVE, DatumTokens.RADIUS_WELL_DP)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            setOnClickListener { runLanScanAndChooseDisplay(forceChooser = true) }
        }
        actionRow.addView(primaryActionBtn)
        actionRow.addView(switchDisplayBtn)
        root.addView(actionRow)

        // Row 2: Dynamic Conduit Probe Stage (Prompt / Top-3 Buttons / Feedback Tab / Sealed Active)
        conduitStageContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(conduitStageContainer)

        // Row 3: Live Master Console (fills remaining height)
        root.addView(TextView(this).apply {
            text = "Master log console"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(dp(2), 0, 0, dp(4))
        })
        diagScroll = ScrollView(this).apply {
            background = DatumDrawables.recessedWell(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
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
        paneProbe.visibility = if (slot == CastNavSlot.PROBE) View.VISIBLE else View.GONE
        settingsPane.rootScroll.visibility = if (slot == CastNavSlot.SETTINGS) View.VISIBLE else View.GONE
        if (slot == CastNavSlot.SETTINGS) {
            refreshWorkbench()
            onOsWifiLinkSynced(wifiManager.inspectActiveWifiLink(), fromCallback = false)
        }
        navBarHost.removeAllViews()
        navBarHost.addView(CastNavBar.build(this, activeTab) { selectTab(it) })
    }

    private fun refreshPrimaryButton() {
        val casting = castHandler.isBusy()
        val hasTarget = lastConduitUi.targetHost.isNotBlank() || lanReceivers.size > 1
        switchDisplayBtn.visibility = if (!casting && !probingNow && hasTarget) View.VISIBLE else View.GONE
        when {
            casting -> {
                primaryActionBtn.text = "Stop Cast"
                primaryActionBtn.setTextColor(DatumTokens.INK)
                primaryActionBtn.background = DatumDrawables.flatPlate(this, DatumTokens.STOP, DatumTokens.STOP, DatumTokens.RADIUS_WELL_DP)
            }
            probingNow -> {
                primaryActionBtn.text = "Probing display..."
                primaryActionBtn.setTextColor(DatumTokens.CAUTION)
                primaryActionBtn.background = DatumDrawables.flatPlate(this, DatumTokens.WELL, DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP)
            }
            else -> {
                primaryActionBtn.text = "Run Probe"
                primaryActionBtn.setTextColor(DatumTokens.INK)
                primaryActionBtn.background = DatumDrawables.flatPlate(this, DatumTokens.SIGNAL, DatumTokens.SIGNAL, DatumTokens.RADIUS_WELL_DP)
            }
        }
    }

    private fun refreshHomeStage() {
        conduitStageContainer.removeAllViews()
        val ui = lastConduitUi
        val launch = activeLaunch

        when (homeStage) {
            HomeStage.IDLE -> {
                conduitStageContainer.addView(TextView(this).apply {
                    text = "Tap Run Probe to discover your TV or dongle and solve its Display Adapter."
                    setTextColor(DatumTokens.INK_MUTED)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = DatumDrawables.flatPlate(this@MainActivity, DatumTokens.PLATE, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
                })
            }

            HomeStage.PROMPT -> {
                conduitStageContainer.addView(
                    ProbeFlowDialogs.buildConduitPromptCard(
                        context = this,
                        ui = ui,
                        onSolveYes = { solveDisplayAdapters() },
                        onCastSealed = { requestLaunchAction(PendingCaptureAction.Sealed) },
                        onLater = {
                            homeStage = HomeStage.IDLE
                            refreshHomeStage()
                        }
                    )
                )
            }

            HomeStage.DECK -> {
                val activeIdx = if (castHandler.isBusy() && launch != null) launch.deckIndex else -1
                conduitStageContainer.addView(
                    ProbeFlowDialogs.buildCandidateDeckCard(
                        context = this,
                        ui = ui,
                        activeLaunchIndex = activeIdx,
                        onPickCandidate = { idx -> requestLaunchAction(PendingCaptureAction.Deck(idx)) },
                        onReProbe = { onRunProbeRequested() },
                        onOpenSettings = { selectTab(CastNavSlot.SETTINGS) }
                    )
                )
            }

            HomeStage.FEEDBACK -> {
                if (launch != null) {
                    conduitStageContainer.addView(
                        ProbeFlowDialogs.buildFeedbackTabCard(
                            context = this,
                            launch = launch,
                            browserQrUrl = activeBrowserQrUrl,
                            onBlackScreen = { submitCastFeedback(VisualFeedback.BLACK_SCREEN) },
                            onLoading = { submitCastFeedback(VisualFeedback.LOADING) },
                            onCasting = { submitCastFeedback(VisualFeedback.CRISP) },
                            onStop = { stopCastingCompletely("user stopped during feedback") }
                        )
                    )
                } else {
                    homeStage = if (ui.solved) HomeStage.DECK else HomeStage.IDLE
                    refreshHomeStage()
                }
            }

            HomeStage.SEALED_ACTIVE -> {
                if (launch != null) {
                    conduitStageContainer.addView(
                        ProbeFlowDialogs.buildSealedActiveCard(
                            context = this,
                            launch = launch,
                            onShowCandidates = {
                                homeStage = HomeStage.DECK
                                refreshHomeStage()
                                if (lastConduitUi.deck.size < 2) {
                                    val expectedGen = probeGen
                                    Thread({
                                        val expanded = conduit.ensureFullDeckSolved(3)
                                        postUi {
                                            if (probeGen != expectedGen) return@postUi
                                            lastConduitUi = expanded
                                            refreshWorkbench()
                                            refreshHomeStage()
                                        }
                                    }, "conduit-deck-expand").apply { isDaemon = true; start() }
                                }
                            },
                            onStop = { stopCastingCompletely("user stopped sealed cast") }
                        )
                    )
                } else {
                    homeStage = if (ui.solved) HomeStage.DECK else HomeStage.IDLE
                    refreshHomeStage()
                }
            }
        }
    }

    private fun onPrimaryButtonTapped() {
        if (castHandler.isBusy()) {
            stopCastingCompletely("primary stop cast button")
            return
        }
        if (probingNow) {
            Toast.makeText(this, "Probe already running...", Toast.LENGTH_SHORT).show()
            return
        }
        onRunProbeRequested()
    }

    /**
     * One-tap Run Probe:
     *  - Syncs live to whichever Wi-Fi Android OS is connected to & binds process sockets to wlan0.
     *  - If Wi-Fi is not connected, opens the OS Wi-Fi switcher directly.
     *  - On SoftAP direct Wi-Fi (no internet + valid gateway IP), always probes the dongle gateway
     *    unless the manual override IP is on the same /24 subnet (prevents stale previous-LAN IPs).
     *  - On Home WLAN, discovers LAN receivers first: 1 hit -> probes immediately; >1 or 0 hits -> Display Chooser.
     */
    private fun onRunProbeRequested() {
        SessionTimeline.setButton("RUN_PROBE")
        val lanBound = wifiManager.bindToActiveWifiForLan()
        val link = wifiManager.inspectActiveWifiLink()
        onOsWifiLinkSynced(link, fromCallback = false)

        if (!link.connected) {
            appendLog(
                ProbeLogEntry(
                    System.currentTimeMillis(), ProbeLevel.WARN, "LINK",
                    "No OS Wi-Fi connected — opening Android Wi-Fi settings"
                )
            )
            Toast.makeText(this, "Connect to your TV's Wi-Fi or dongle in OS Settings", Toast.LENGTH_SHORT).show()
            wifiManager.openOsWifiSettings(this)
            return
        }

        val vpn = wifiManager.isVpnActive()
        if (vpn) {
            appendLog(
                ProbeLogEntry(
                    System.currentTimeMillis(), ProbeLevel.WARN, "LINK",
                    "VPN active — exclude EntropicCast from VPN apps if LAN discovery or HTTP fetch is blocked"
                )
            )
        }
        appendLog(
            ProbeLogEntry(
                System.currentTimeMillis(), ProbeLevel.STEP, "PROBE",
                // Network names are personal; only log SSID presence, never the value (M-20).
                "Run Probe: ssid=${if (link.ssid.isBlank()) "?" else "<redacted>"} ip=${link.phoneIp.ifBlank { "?" }} gw=${link.gatewayIp.ifBlank { "?" }} internet=${link.hasInternet} claimed=${link.internetClaimed} lanBind=$lanBound"
            )
        )
        // Non-blocking read-only Wi-Fi Direct / Miracast peer scan (spots Kindlink / Miracast TVs nearby)
        com.entropic.cast.probe.WifiP2pMiracastScanner.scanOnce(
            context = this,
            onSinksFound = {
                val shouldRefresh = conduit.markWfdPeerFound()
                if (shouldRefresh) {
                    postUi {
                        if (!castHandler.isBusy() && homeStage == HomeStage.DECK) {
                            val expectedGen = probeGen
                            Thread({
                                val refreshed = conduit.solveTopCandidates(3)
                                postUi {
                                    if (probeGen != expectedGen) return@postUi
                                    lastConduitUi = refreshed
                                    refreshWorkbench()
                                    refreshHomeStage()
                                }
                            }, "conduit-wfd-refresh").apply { isDaemon = true; start() }
                        }
                    }
                }
            },
            onLog = { entry -> postUi { appendLog(entry) } }
        )

        val manualHost = settingsPane.getHostText()
        // Case 1: SoftAP / Direct Wi-Fi dongle (no internet CLAIM, gateway is the dongle).
        // R6-H2: keyed on the claim, not validation — a captive-portal / ISP-outage WLAN
        // must fall through to the LAN scan flow, not be treated as a dongle.
        if (!link.internetClaimed && link.gatewayIp.isNotBlank()) {
            val manualMatchesSubnet = manualHost.isNotBlank() &&
                link.phoneIp.isNotBlank() &&
                wifiManager.isSameSubnet(manualHost, link.phoneIp, wifiManager.activeLinkPrefixLength())
            val target = if (manualMatchesSubnet) manualHost else link.gatewayIp
            settingsPane.setHostText(target)
            probeSpecificHost(target, label = link.ssid.ifBlank { target }, extraPorts = emptySet())
            return
        }

        // Case 2: Home WLAN -> scan LAN displays first so user never stalls on a blank host!
        runLanScanAndChooseDisplay(forceChooser = false)
    }

    private fun runLanScanAndChooseDisplay(forceChooser: Boolean) {
        probingNow = true
        refreshPrimaryButton()
        statusLabel.text = "Scanning Wi-Fi for displays..."
        lanScanner.scan { found, note ->
            postUi {
                if (note == "LAN scan already running") {
                    // Another scan was already in flight; release the probe flag so the primary
                    // button does not stay stuck on "Probing display..." forever.
                    probingNow = false
                    refreshPrimaryButton()
                    return@postUi
                }
                val link = wifiManager.inspectActiveWifiLink()
                val excludeGw = RouterGuardPolicy.excludeGatewayIp(wifiManager.isCurrentLinkSoftAp(), link.gatewayIp)
                for (rx in found) knownDisplays.remember(rx, excludeGatewayIp = excludeGw)
                val enriched = knownDisplays.enrichWithStoredWarnings(
                    found, link.phoneIp, excludeGatewayIp = excludeGw, prefixLen = wifiManager.activeLinkPrefixLength()
                )
                lanReceivers = enriched
                settingsPane.renderLanReceivers(enriched)
                settingsPane.setLanStatus(note)
                if (!forceChooser && enriched.size == 1) {
                    val rx = enriched.first()
                    lastLanHost = rx.hostIp
                    lastLanPorts = rx.ports
                    settingsPane.setHostText(rx.hostIp)
                    probeSpecificHost(
                        host = rx.hostIp,
                        label = "${rx.name} (${rx.hostIp})",
                        extraPorts = rx.ports,
                        knownAirPlayPort = rx.airPlayPort,
                        knownMdnsTxt = rx.txtAttributes
                    )
                } else {
                    probingNow = false
                    refreshPrimaryButton()
                    val recents = if (link.connected && link.phoneIp.isNotBlank()) {
                        knownDisplays.recentForPhoneIp(
                            link.phoneIp, excludeGatewayIp = excludeGw, prefixLen = wifiManager.activeLinkPrefixLength()
                        )
                    } else {
                        emptyList()
                    }
                    // Never pre-fill the WLAN router gateway (e.g. 192.168.0.1) as a display IP!
                    val rawManual = settingsPane.getHostText()
                    val safeManual = if (excludeGw.isNotBlank() && rawManual.equals(excludeGw, ignoreCase = true)) {
                        settingsPane.setHostText("")
                        ""
                    } else {
                        rawManual
                    }
                    statusLabel.text = when {
                        enriched.isNotEmpty() -> "${enriched.size} displays found"
                        recents.isNotEmpty() -> "Pick recent display"
                        else -> "No LAN display found"
                    }
                    showTrackedDialog(
                        ProbeFlowDialogs.showDisplayChooserDialog(
                            context = this,
                            receivers = enriched,
                            recentReceivers = recents,
                            currentManualHost = safeManual,
                            vpnActive = wifiManager.isVpnActive(),
                            onPickReceiver = { rx ->
                                lastLanHost = rx.hostIp
                                lastLanPorts = rx.ports
                                settingsPane.setHostText(rx.hostIp)
                                probeSpecificHost(
                                    host = rx.hostIp,
                                    label = "${rx.name} (${rx.hostIp})",
                                    extraPorts = rx.ports,
                                    knownAirPlayPort = rx.airPlayPort,
                                    knownMdnsTxt = rx.txtAttributes
                                )
                            },
                            onManualHost = { ip ->
                                settingsPane.setHostText(ip)
                                probeSpecificHost(ip, label = ip, extraPorts = if (ip == lastLanHost) lastLanPorts else emptySet())
                            },
                            onOpenWifiSettings = {
                                wifiManager.openOsWifiSettings(this)
                            }
                        )
                    )
                }
            }
        }
    }

    private fun probeSpecificHost(
        host: String,
        label: String,
        extraPorts: Set<Int>,
        knownAirPlayPort: Int = 0,
        knownMdnsTxt: Map<String, String> = emptyMap()
    ) {
        val clean = host.trim()
        if (clean.isEmpty() || clean == "0.0.0.0" || clean == "255.255.255.255" || clean.any { it.isWhitespace() }) {
            probingNow = false
            refreshPrimaryButton()
            Toast.makeText(this, "Enter or pick a valid display IP first", Toast.LENGTH_SHORT).show()
            return
        }
        val wasBusy = castHandler.isBusy()
        wifiManager.bindToActiveWifiForLan()
        probingNow = true
        activeLaunch = null
        activeBrowserQrUrl = null
        val myGen = ++probeGen
        activeProbeStartGen = myGen
        lastConduitUi = conduit.clearCurrentTarget(label)
        homeStage = HomeStage.IDLE
        selectTab(CastNavSlot.PROBE)
        refreshPrimaryButton()
        refreshHomeStage()
        statusLabel.text = "Probing $label..."
        val launchProbe = {
            probeEngine.runFullProbe(
                targetHost = clean,
                extraPorts = extraPorts,
                forceRestart = true,
                knownAirPlayPort = knownAirPlayPort,
                knownMdnsTxt = knownMdnsTxt
            )
        }
        if (wasBusy) {
            Thread({
                castHandler.stopAll("re-probing $label")
                if (probeGen == myGen && !destroyed) {
                    launchProbe()
                }
            }, "ui-reprobe-stop").apply { isDaemon = true; start() }
        } else {
            launchProbe()
        }
    }

    private fun solveDisplayAdapters() {
        SessionTimeline.setButton("CONDUIT_SOLVE")
        val expectedGen = probeGen
        Thread({
            val ui = conduit.solveTopCandidates(3)
            postUi {
                if (probeGen != expectedGen) return@postUi
                lastConduitUi = ui
                homeStage = HomeStage.DECK
                refreshHomeStage()
                refreshWorkbench()
            }
        }, "conduit-solver").apply { isDaemon = true; start() }
    }

    /**
     * Single-prompt ScreenCaptureHub gate:
     * Requests Android MediaProjection ONCE per session, then reuses the live VirtualDisplay
     * across Candidate #1 -> #2 -> #3 and any Self-Heal passes with zero repeat consent dialogs.
     */
    private fun requestLaunchAction(action: PendingCaptureAction) {
        wifiManager.bindToActiveWifiForLan()
        val isOsMiracast = when (action) {
            is PendingCaptureAction.Deck ->
                lastConduitUi.deck.getOrNull(action.index)?.ir?.talk?.protocol == com.entropic.cast.conduit.TalkProtocol.MIRACAST_OS_HANDOFF
            is PendingCaptureAction.Sealed ->
                conduit.isSealedOsMiracast()
            is PendingCaptureAction.Workbench ->
                conduit.currentIr()?.talk?.protocol == com.entropic.cast.conduit.TalkProtocol.MIRACAST_OS_HANDOFF
            else -> false
        }
        val needsLiveScreen = when {
            isOsMiracast -> false
            action is PendingCaptureAction.ManualAirPlay -> true
            else -> conduit.getCaptureSource() == CaptureSource.LIVE_SCREEN
        }
        if (needsLiveScreen && !captureHub.isActive()) {
            val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            if (mpMgr == null) {
                Toast.makeText(this, "MediaProjection unavailable on this device", Toast.LENGTH_SHORT).show()
                SessionTimeline.err("CAPTURE", "MediaProjectionManager unavailable")
                return
            }
            // R3-H3: a double-tap before the system consent covers the screen stacks a
            // SECOND consent activity; both grants then return, and the second result
            // unconditionally re-ran captureHub.startSession — whose first statement is
            // release() — killing the cast the first grant just started. One consent at
            // a time: while a capture prompt is up, further launch requests are ignored.
            if (pendingCaptureAction != null) {
                Toast.makeText(this, "Screen capture prompt already open", Toast.LENGTH_SHORT).show()
                return
            }
            pendingCaptureAction = action
            pendingCaptureGen = probeGen
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(mpMgr.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
            } catch (t: Throwable) {
                pendingCaptureAction = null
                Toast.makeText(this, "Screen capture prompt failed: ${t.message}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        dispatchLaunchAction(action)
    }

    private fun dispatchLaunchAction(action: PendingCaptureAction) {
        when (action) {
            is PendingCaptureAction.Deck -> {
                val launch = conduit.prepareDeckLaunch(action.index) ?: run {
                    Toast.makeText(this, "Candidate unavailable — re-probe first", Toast.LENGTH_SHORT).show()
                    return
                }
                executePreparedLaunch(launch)
            }
            is PendingCaptureAction.Sealed -> {
                // M-8: sealed fast path + solve fallback run on the coordinator's background
                // executor (never the main thread); result posted back to the UI thread.
                // R3-M9: the async solve result is stale the moment a re-probe replaced the
                // target — the sync path self-protected; the async callback must too, or it
                // launches the PREVIOUS receiver's sealed adapter (cast to the wrong TV).
                // probeGen is the generation a probe refresh bumps (the same token the
                // consent path checks), so capture it at request and compare at consume.
                val genAtRequest = probeGen
                conduit.prepareSealedLaunchAsync { launch ->
                    postUi {
                        if (genAtRequest != probeGen) {
                            SessionTimeline.state("SEALED_LAUNCH", "dropped: target changed while the sealed solve ran")
                            Toast.makeText(this, "Target changed — sealed launch cancelled", Toast.LENGTH_SHORT).show()
                            return@postUi
                        }
                        if (launch == null) {
                            Toast.makeText(this, "Sealed adapter unavailable", Toast.LENGTH_SHORT).show()
                        } else {
                            executePreparedLaunch(launch)
                        }
                    }
                }
            }
            is PendingCaptureAction.Workbench -> {
                val launch = conduit.prepareCurrentWorkbenchLaunch() ?: run {
                    Toast.makeText(this, "Probe a target first", Toast.LENGTH_SHORT).show()
                    return
                }
                selectTab(CastNavSlot.PROBE)
                executePreparedLaunch(launch)
            }
            is PendingCaptureAction.ManualAirPlay -> {
                activeLaunch = null
                activeBrowserQrUrl = null
                if (homeStage == HomeStage.FEEDBACK || homeStage == HomeStage.SEALED_ACTIVE) {
                    homeStage = if (lastConduitUi.solved) HomeStage.DECK else HomeStage.IDLE
                    refreshHomeStage()
                }
                claimUiCastArbiter()
                val claimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf("ui")
                val ok = castLauncher.startCast(
                    mode = CastStreamHandler.Mode.AIRPLAY,
                    host = action.host,
                    linkInfo = settingsPane.getLinkInfoText().toString(),
                    captureHub = captureHub
                )
                if (!ok && claimToken != 0L) {
                    ActiveCastArbiter.PROCESS.release("ui", claimToken)
                }
                Toast.makeText(this, if (ok) "Starting manual AirPlay..." else "AirPlay start refused", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * R3-M6: single-cast arbitration for EVERY UI launch path — deck, sealed, workbench,
     * and the manual lanes (this helper replaced the executePreparedLaunch-only claim the
     * audit found bypassed by manual AirPlay/HLS/TS/AUDIT starts). The hook is a pure
     * stop path (never re-claims); it runs on the claimant's thread and only the visual
     * refresh is posted.
     */
    private fun claimUiCastArbiter() {
        ActiveCastArbiter.PROCESS.claim("ui") {
            castHandler.stopAll("preempted by bridge cast")
            captureHub.release()
            postUi {
                activeLaunch = null
                // R5-16: an honest label on this null path — a late start outcome
                // arriving after the preemption is dropped by the R4-6 identity gate,
                // and without a label here the old "Switching to #N…" text stuck.
                statusLabel.text = "Stopped — another cast took over"
                homeStage = if (lastConduitUi.solved) HomeStage.DECK else HomeStage.IDLE
                refreshHomeStage()
                refreshPrimaryButton()
            }
        }
    }

    private fun executePreparedLaunch(launch: PreparedLaunch) {
        val wasBusy = castHandler.isBusy()
        activeLaunch = launch
        activeBrowserQrUrl = null
        lastConduitUi = conduit.snapshot()
        homeStage = HomeStage.FEEDBACK
        refreshHomeStage()
        refreshWorkbench()
        // R3-Low19: a workbench-stepped candidate can sit outside the active deck (index -1)
        // — label it honestly instead of rendering "#0".
        SessionTimeline.setButton(
            if (launch.deckIndex >= 0) "CAST_CAND_${launch.deckIndex + 1}" else "CAST_WORKBENCH"
        )
        if (wasBusy) {
            val expectedGen = probeGen
            Thread({
                castHandler.stopAll("switching candidate")
                postUi {
                    if (activeLaunch === launch && probeGen == expectedGen) {
                        startPreparedPipelineNow(launch)
                    }
                }
            }, "ui-switch-stop").apply { isDaemon = true; start() }
        } else {
            startPreparedPipelineNow(launch)
        }
    }

    private fun startPreparedPipelineNow(launch: PreparedLaunch) {
        // Single-cast arbitration (audit M-24): claiming here cleanly preempts a
        // headless bridge cast (its onPreempted hook stops it) before this UI cast
        // starts. Pure stop path only — never re-claims.
        claimUiCastArbiter()
        val claimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf("ui")

        val launchedFp = launch.ir.fingerprint
        val ok = castLauncher.startPipeline(
            ir = launch.ir,
            captureHub = if (launch.ir.video.captureSource == CaptureSource.LIVE_SCREEN) captureHub else null,
            onTransientCooldown = { reason, detail ->
                conduit.recordTransientCooldown(reason, detail, launchedFp)
            },
            onTizenTokenReceived = { token ->
                conduit.saveTizenAuthToken(launchedFp, token)
            },
            onWebOsClientKeyReceived = { key ->
                conduit.saveWebOsClientKey(launchedFp, key)
            },
            onBrowserUrlReady = { url, _ ->
                postUi {
                    if (activeLaunch?.ir?.irHash == launch.ir.irHash) {
                        activeBrowserQrUrl = url
                        refreshHomeStage()
                    }
                }
            },
            onOpenMiracastSettings = {
                postUi {
                    val opened = runCatching {
                        startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
                        true
                    }.getOrDefault(false)
                    if (!opened) {
                        runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                    }
                }
            },
            onStartOutcome = { startedOk, detail ->
                postUi {
                    // R3-Low15 / R4-6: identity-gate the outcome against the CURRENT
                    // launch. A Stop that landed during the 1-3 s driver open cleared
                    // activeLaunch (null !== launch -> drop, the R3-Low15 case), and a
                    // candidate switch A->B replaced it (B !== A -> drop) — under the old
                    // `activeLaunch == null` success-only check, the abandoned candidate
                    // A's late SUCCESS overwrote B's live status with "Casting: A", and
                    // A's late FAILURE was not gated at all, leaving "Start issue: ..."
                    // stuck while B streamed happily.
                    if (activeLaunch !== launch) {
                        appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "CAST", "Start outcome for superseded/stopped launch ignored: ${launch.adapter.displayTitle()}"))
                        return@postUi
                    }
                    if (!startedOk) {
                        statusLabel.text = "Start issue: $detail"
                    } else {
                        statusLabel.text = "Casting: ${launch.adapter.displayTitle()}"
                    }
                }
            }
        )
        if (!ok) {
            if (claimToken != 0L) {
                ActiveCastArbiter.PROCESS.release("ui", claimToken)
            }
            appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "CAST", "Pipeline launch deferred/refused — retry in a moment"))
        }
        refreshPrimaryButton()
    }

    /**
     * Handles the Home Cast Feedback tab (Black screen / Loading / Casting):
     *  - Casting -> seals adapter & keeps streaming.
     *  - Black screen / Loading -> stops current stream (keeping MediaProjection alive!),
     *    runs Master Log causal audit + chamber update, then auto-casts the next candidate
     *    OR runs MasterLogSelfHealer and auto-casts the repaired candidate!
     */
    private fun submitCastFeedback(feedback: VisualFeedback) {
        val launch = activeLaunch ?: return
        if (feedbackProcessing) return
        feedbackProcessing = true
        val expectedGen = probeGen
        SessionTimeline.user("HOME_FEEDBACK", "feedback=${feedback.wireName} ir=${launch.ir.irHash}")

        if (feedback != VisualFeedback.CRISP) {
            activeBrowserQrUrl = null
        }

        Thread({
            if (feedback != VisualFeedback.CRISP) {
                castHandler.stopAll("feedback:${feedback.wireName}")
            }
            // R3-M16: the reset lives in postUi only — one throwable inside the huge
            // coordinator path killed this daemon thread BEFORE the reset ran, wedging
            // feedbackProcessing=true for the whole session (every later feedback tap
            // silently returned: the self-heal loop died with no toast, no log).
            var outcomeOrError: Result<FeedbackOutcome>? = null
            try {
                outcomeOrError = Result.success(conduit.onAttemptFeedback(feedback, launch))
            } catch (t: Throwable) {
                outcomeOrError = Result.failure(t)
            }
            val outcome = outcomeOrError
            postUi {
                feedbackProcessing = false
                if (probeGen != expectedGen) return@postUi
                if (outcome.isFailure) {
                    val t = outcome.exceptionOrNull()
                    SessionTimeline.err("HOME_FEEDBACK", "feedback audit failed", t)
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "FEEDBACK", "Audit failed: ${t?.message ?: "unknown"}"))
                    Toast.makeText(this@MainActivity, "Feedback audit failed — try again", Toast.LENGTH_SHORT).show()
                    return@postUi
                }
                val outcome = outcome.getOrNull() ?: return@postUi
                when (outcome) {
                    is FeedbackOutcome.Sealed -> {
                        lastConduitUi = outcome.snapshot
                        homeStage = HomeStage.SEALED_ACTIVE
                        statusLabel.text = "Sealed: ${outcome.adapter.displayTitle()}"
                        refreshHomeStage()
                        refreshWorkbench()
                        Toast.makeText(this, outcome.summary, Toast.LENGTH_SHORT).show()
                    }

                    is FeedbackOutcome.AdvanceToCandidate -> {
                        lastConduitUi = outcome.snapshot
                        homeStage = HomeStage.DECK
                        statusLabel.text = "Switching to #${outcome.nextIndex + 1} ${outcome.nextEntry.adapter.displayTitle()}..."
                        refreshHomeStage()
                        refreshWorkbench()
                        mainHandler.postDelayed({
                            if (uiAlive() && !probingNow && probeGen == expectedGen) {
                                requestLaunchAction(PendingCaptureAction.Deck(outcome.nextIndex))
                            }
                        }, 450L)
                    }

                    is FeedbackOutcome.SelfHealed -> {
                        lastConduitUi = outcome.snapshot
                        homeStage = HomeStage.DECK
                        statusLabel.text = "Self-healed (pass ${outcome.healResult.healPass}) — launching repaired adapter..."
                        refreshHomeStage()
                        refreshWorkbench()
                        Toast.makeText(this, "Self-healed! Trying repaired adapter #1...", Toast.LENGTH_SHORT).show()
                        mainHandler.postDelayed({
                            if (uiAlive() && !probingNow && probeGen == expectedGen) {
                                requestLaunchAction(PendingCaptureAction.Deck(outcome.nextIndex))
                            }
                        }, 550L)
                    }

                    is FeedbackOutcome.Blocked.SealFailed -> {
                        lastConduitUi = outcome.snapshot
                        statusLabel.text = outcome.reason
                        refreshHomeStage()
                        refreshPrimaryButton()
                        refreshWorkbench()
                        Toast.makeText(this, outcome.reason, Toast.LENGTH_LONG).show()
                    }

                    is FeedbackOutcome.Blocked -> {
                        lastConduitUi = outcome.snapshot
                        // R5-15: gate the teardown on the launch this feedback belonged
                        // to — a superseded heal outcome (target switched / chamber reset
                        // mid-heal) must not null activeLaunch or release the capture hub
                        // of the candidate that went live in the meantime.
                        if (activeLaunch === launch) {
                            activeLaunch = null
                            activeBrowserQrUrl = null
                            Thread({ runCatching { captureHub.release() } }, "ui-blocked-release").apply {
                                isDaemon = true
                                start()
                            }
                        }
                        homeStage = HomeStage.DECK
                        // R5-14: render the actual reason (mirrors Blocked.SealFailed).
                        // The old "Stopped: see diagnosis" label dropped R4-5's honest
                        // superseded-heal reasons on the floor, and in the reset case the
                        // diagnosis surface was blank too (the reset cleared the banner).
                        statusLabel.text = outcome.reason.ifBlank { "Stopped: see diagnosis" }
                        refreshHomeStage()
                        refreshPrimaryButton()
                        refreshWorkbench()
                        Toast.makeText(this, outcome.reason, Toast.LENGTH_LONG).show()
                    }

                    FeedbackOutcome.NoActive -> {
                        activeLaunch = null
                        activeBrowserQrUrl = null
                        homeStage = if (lastConduitUi.solved) HomeStage.DECK else HomeStage.IDLE
                        refreshHomeStage()
                        refreshPrimaryButton()
                    }
                }
            }
        }, "feedback-audit").apply { isDaemon = true; start() }
    }

    private fun stopCastingCompletely(reason: String) {
        SessionTimeline.setButton("STOP_CAST")
        probeGen++
        // R8-L14: stopAll/release join the EGL pacer teardown (up to ~1.5 s) and the Cast
        // engine stop threads (up to ~1.2 s) — run them on a worker exactly like the
        // bridge's CastStopReceiver lane does, instead of freezing the main thread for up
        // to ~3 s on every Stop tap. The arbiter release snapshots the claim token BEFORE
        // the teardown and releases token-checked afterwards (R5-2 pattern), so a
        // same-tag re-claim racing the teardown keeps its registration.
        val claimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf("ui")
        Thread({
            try {
                castHandler.stopAll(reason)
                captureHub.release()
            } finally {
                ActiveCastArbiter.PROCESS.release("ui", claimToken)
            }
        }, "ui-stop-cast").apply { isDaemon = true; start() }
        activeLaunch = null
        activeBrowserQrUrl = null
        if (homeStage == HomeStage.FEEDBACK || homeStage == HomeStage.SEALED_ACTIVE) {
            homeStage = if (lastConduitUi.solved) HomeStage.DECK else HomeStage.IDLE
        }
        statusLabel.text = "Stopped"
        refreshHomeStage()
        refreshPrimaryButton()
        refreshCastControls()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MEDIA_PROJECTION) return
        val action = pendingCaptureAction
        pendingCaptureAction = null
        if (resultCode != RESULT_OK || data == null) {
            SessionTimeline.state("CAPTURE_DENIED", "resultCode=$resultCode")
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
            return
        }
        val perm = ScreenCapturePermission(resultCode, data)
        // Start ScreenCaptureService + MediaProjection off the UI thread so latch wait never deadlocks!
        // R3-H3: action == null means the request was superseded (probe refresh or a
        // duplicate grant) — the hub session is already running from the first grant,
        // and startSession's leading release() would tear down the LIVE cast's
        // VirtualDisplay. Only (re)start capture when a concrete action will use it.
        if (action == null) {
            SessionTimeline.state("CAPTURE_RESULT_DROPPED", "superseded grant ignored (hub left running for the live cast)")
            return
        }
        statusLabel.text = "Starting screen capture..."
        Thread({
            val started = captureHub.startSession(perm)
            postUi {
                if (!started) {
                    Toast.makeText(this, "Failed starting shared screen capture", Toast.LENGTH_SHORT).show()
                    statusLabel.text = "Capture failed"
                    return@postUi
                }
                // R3-H3: action is non-null here (the superseded-grant path returned early
                // before the session started), so only the probe-refresh staleness check
                // remains between the live capture session and the dispatched cast.
                if (probeGen != pendingCaptureGen) {
                    Thread({ runCatching { captureHub.release() } }, "capture-hub-cancel").apply { isDaemon = true; start() }
                    appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "CAPTURE", "Probe refreshed during consent — action cancelled"))
                    Toast.makeText(this, "Probe refreshed during consent — action cancelled", Toast.LENGTH_SHORT).show()
                } else {
                    dispatchLaunchAction(action)
                }
            }
        }, "capture-hub-init").apply { isDaemon = true; start() }
    }

    private fun buildSettingsCallbacks(): SettingsDebugPane.Callbacks = object : SettingsDebugPane.Callbacks {
        override fun onOpenOsWifiSettings() {
            wifiManager.openOsWifiSettings(this@MainActivity)
        }

        override fun onOpenSystemCastSettings() {
            val opened = runCatching {
                startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
                true
            }.getOrDefault(false)
            if (!opened) {
                runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                Toast.makeText(this@MainActivity, "Open System Cast / Wireless Display in Android Settings", Toast.LENGTH_SHORT).show()
            }
        }

        override fun onProbeManualIp(host: String) {
            probeSpecificHost(host, label = host, extraPorts = if (host == lastLanHost) lastLanPorts else emptySet())
        }

        override fun onScanLanReceivers() {
            runLanDiscoveryOnly(silent = false)
        }

        override fun onPickLanReceiver(rx: LanReceiver) {
            lastLanHost = rx.hostIp
            lastLanPorts = rx.ports
            settingsPane.setHostText(rx.hostIp)
            probeSpecificHost(
                host = rx.hostIp,
                label = "${rx.name} (${rx.hostIp})",
                extraPorts = rx.ports,
                knownAirPlayPort = rx.airPlayPort,
                knownMdnsTxt = rx.txtAttributes
            )
        }

        override fun onToggleCaptureSource() {
            val next = if (conduit.getCaptureSource() == CaptureSource.LIVE_SCREEN) {
                CaptureSource.TEST_PATTERN
            } else {
                CaptureSource.LIVE_SCREEN
            }
            lastConduitUi = conduit.setCaptureSource(next)
            settingsPane.refreshCaptureSource(next)
            refreshWorkbench()
            refreshHomeStage()
        }

        override fun onToggleTsDiskCapture() {
            val next = !SessionTimeline.tsDiskCaptureEnabled
            SessionTimeline.tsDiskCaptureEnabled = next
            settingsPane.refreshTsDiskCapture(next)
            appendLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.INFO,
                    "DIAG",
                    "TS 2MB disk dump ${if (next) "ENABLED (/Downloads)" else "DISABLED (zero flash I/O jitter)"}"
                )
            )
        }

        override fun onManualCastMode(mode: CastStreamHandler.Mode) {
            onManualLaneClicked(mode)
        }

        override fun onOpenHandshake() {
            onOsWifiLinkSynced(wifiManager.inspectActiveWifiLink(), fromCallback = false)
            val h = settingsPane.getHostText()
            if (h.isEmpty() || h == "0.0.0.0" || h == "255.255.255.255" || h.any { it.isWhitespace() }) {
                Toast.makeText(this@MainActivity, "Enter or select a valid target IP first", Toast.LENGTH_SHORT).show()
                return
            }
            val vec = conduit.currentVector()
            val discoveredPort = if (vec != null && vec.targetHost == h && vec.avTransportControlUrl.isNotBlank()) {
                runCatching {
                    val u = URL(vec.avTransportControlUrl)
                    when {
                        u.port > 0 -> u.port
                        u.protocol.equals("https", ignoreCase = true) -> 443
                        else -> 80
                    }
                }.getOrDefault(60099)
            } else 60099
            showTrackedDialog(HandshakeConsoleDialog.show(this@MainActivity, h, discoveredPort))
        }

        override fun onToggleSink() {
            if (sinkServer.isRunning()) {
                sinkServer.stopReceiver()
                appendLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "SINK", "Receiver mode disabled"))
                settingsPane.refreshSinkButton(false)
            } else {
                sinkServer.startReceiver(null, 5004) {
                    postUi { settingsPane.refreshSinkButton(sinkServer.isRunning()) }
                }
                settingsPane.refreshSinkButton(sinkServer.isRunning())
            }
        }

        override fun onToggleAirPlayD1() {
            airPlayStreamer.useQ3232Timestamps = !airPlayStreamer.useQ3232Timestamps
            settingsPane.refreshAirPlayConfig(airPlayStreamer.useQ3232Timestamps, airPlayStreamer.videoProfile)
        }

        override fun onCycleAirPlayD8() {
            val presets = AirPlayVideoProfile.PRESETS
            val idx = presets.indexOfFirst { it.id == airPlayStreamer.videoProfile.id }.coerceAtLeast(0)
            airPlayStreamer.videoProfile = presets[(idx + 1) % presets.size]
            settingsPane.refreshAirPlayConfig(airPlayStreamer.useQ3232Timestamps, airPlayStreamer.videoProfile)
        }

        override fun onWorkbenchCastSelected() {
            requestLaunchAction(PendingCaptureAction.Workbench)
        }

        override fun onWorkbenchNextCandidate() {
            val snap = conduit.stepCandidate(1)
            if (snap != null) {
                lastConduitUi = snap
                refreshWorkbench()
                Toast.makeText(this@MainActivity, "Candidate ${snap.selectedRank}/${snap.candidateCount}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "No alternate candidate to step to", Toast.LENGTH_SHORT).show()
            }
        }

        override fun onWorkbenchSealCurrent() {
            if (conduit.currentVector() == null) {
                Toast.makeText(this@MainActivity, "Probe a target first", Toast.LENGTH_SHORT).show()
                return
            }
            // R3-M15: seal persists (atomic write + .prev rotation + chamber/glovebox
            // merge) under the coordinator lock — never on the main thread.
            Thread({
                val snap = conduit.sealCurrentManual()
                postUi {
                    if (snap != null) {
                        lastConduitUi = snap
                        refreshWorkbench()
                        refreshHomeStage()
                        Toast.makeText(this@MainActivity, "Sealed adapter for ${snap.label}", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Failed saving sealed adapter", Toast.LENGTH_SHORT).show()
                    }
                }
            }, "workbench-seal").apply { isDaemon = true; start() }
        }

        override fun onWorkbenchRollback() {
            Thread({
                val result = conduit.rollbackPrevious()
                postUi {
                    when (result) {
                        is ConduitRollbackResult.Restored -> {
                            lastConduitUi = result.snapshot
                            refreshWorkbench()
                            refreshHomeStage()
                            Toast.makeText(this@MainActivity, "Restored .prev adapter", Toast.LENGTH_SHORT).show()
                        }
                        is ConduitRollbackResult.Refused -> {
                            // R4-9: the old toast said "No .prev rollback saved" for every
                            // refusal — false for the second-tap refusal (the file exists
                            // and holds the adapter the user just rejected) and for a
                            // failed write. The store now says which one it was.
                            Toast.makeText(this@MainActivity, "Rollback refused: ${result.reason}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }, "workbench-rollback").apply { isDaemon = true; start() }
        }

        override fun onWorkbenchResetChamber() {
            Thread({
                val snap = conduit.resetChamber()
                postUi {
                    if (snap != null) {
                        lastConduitUi = snap
                        refreshWorkbench()
                        refreshHomeStage()
                        Toast.makeText(this@MainActivity, "Cleared quarantines & self-heals", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Probe a target first", Toast.LENGTH_SHORT).show()
                    }
                }
            }, "workbench-reset").apply { isDaemon = true; start() }
        }

        override fun onSaveCustomCastAppId(appId: String) {
            if (conduit.currentVector() == null) {
                Toast.makeText(this@MainActivity, "Probe a Cast receiver first", Toast.LENGTH_SHORT).show()
                return
            }
            // R3-Low17: the App ID travels inside the Cast v2 receiver-launch message —
            // a typo'd value silently breaks every later Cast launch, so validate the
            // 8-hex-character form (or the blank reset) before persisting it.
            val trimmed = appId.trim()
            if (trimmed.isNotEmpty() && !trimmed.matches(Regex("^[0-9A-Fa-f]{8}$"))) {
                Toast.makeText(this@MainActivity, "App ID must be 8 hex characters (e.g. 84912283)", Toast.LENGTH_SHORT).show()
                return
            }
            Thread({
                val snap = conduit.saveCustomCastAppId(trimmed)
                postUi {
                    lastConduitUi = snap
                    refreshWorkbench()
                    refreshHomeStage()
                    Toast.makeText(
                        this@MainActivity,
                        if (trimmed.isBlank()) "Reset Cast App ID to DashCast (84912283)" else "Cast App ID set: $trimmed",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }, "workbench-appid").apply { isDaemon = true; start() }
        }

        override fun onTvMarkerLog(entry: ProbeLogEntry) {
            appendLog(entry)
        }

        override fun onTvMarkerRecorded(stateName: String, kb: String) {
            val launch = activeLaunch ?: return
            val detail = if (kb.isNotBlank()) "kb=$kb" else stateName
            val fp = launch.ir.fingerprint
            val adapterKey = launch.adapter.adapterKey
            Thread({
                val ui = conduit.onVisualFeedback(stateName, detail, expectedFingerprint = fp, expectedAdapterKey = adapterKey)
                if (ui != null) {
                    postUi {
                        lastConduitUi = ui
                        refreshWorkbench()
                        refreshHomeStage()
                    }
                }
            }, "tv-marker-feedback").apply { isDaemon = true; start() }
        }

        override fun onOpenLocationSettings() {
            runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        }

        override fun onRefreshLink() {
            wifiManager.bindToActiveWifiForLan()
            onOsWifiLinkSynced(wifiManager.inspectActiveWifiLink(), fromCallback = false)
        }

        override fun onSaveMasterLog() {
            Toast.makeText(this@MainActivity, "Saving master log...", Toast.LENGTH_SHORT).show()
            autoAppendToMasterLog("MANUAL_EXPORT", getFullLogText())
        }
    }

    private fun onManualLaneClicked(mode: CastStreamHandler.Mode) {
        wifiManager.bindToActiveWifiForLan()
        onOsWifiLinkSynced(wifiManager.inspectActiveWifiLink(), fromCallback = false)
        if (castHandler.isRunning(mode) || castHandler.pendingMode() == mode) {
            SessionTimeline.setButton("${mode.label}:STOP")
            val claimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf("ui")
            Toast.makeText(this, "Stopping ${mode.label}...", Toast.LENGTH_SHORT).show()
            Thread({
                try {
                    castHandler.stopMode(mode, "${mode.label} manual stop")
                    if (castHandler.activeMode() == null && castHandler.pendingMode() == null) {
                        captureHub.release()
                    }
                } finally {
                    if (claimToken != 0L && castHandler.activeMode() == null && castHandler.pendingMode() == null) {
                        ActiveCastArbiter.PROCESS.release("ui", claimToken)
                    }
                }
            }, "manual-lane-stop").apply { isDaemon = true; start() }
            return
        }
        val host = settingsPane.getHostText()
        if (host.isEmpty() || host == "0.0.0.0" || host == "255.255.255.255" || host.any { it.isWhitespace() }) {
            Toast.makeText(this, "Enter or select a valid target IP first", Toast.LENGTH_SHORT).show()
            return
        }
        SessionTimeline.setButton("MANUAL_${mode.label}")
        val probedVec = conduit.currentVector()?.takeIf { it.targetHost == host }
        if (mode == CastStreamHandler.Mode.AIRPLAY) {
            if (probedVec != null && !probedVec.hasAirPlayPorts) {
                Toast.makeText(this, "No unencrypted AirPlay port detected on $host", Toast.LENGTH_LONG).show()
                return
            }
            requestLaunchAction(PendingCaptureAction.ManualAirPlay(host))
            return
        }
        activeLaunch = null
        activeBrowserQrUrl = null
        if (homeStage == HomeStage.FEEDBACK || homeStage == HomeStage.SEALED_ACTIVE) {
            homeStage = if (lastConduitUi.solved) HomeStage.DECK else HomeStage.IDLE
            refreshHomeStage()
        }
        // R3-M12: AUDIT polls the same AVTransport control endpoints as the HLS/TS lanes —
        // without the probe-resolved URL it falls back to the Andowl-default :60099 and
        // misreports every non-Andowl receiver (the M-17 fix ended one gate short of here).
        val dlnaUrl = if (
            mode == CastStreamHandler.Mode.HLS || mode == CastStreamHandler.Mode.MPEGTS ||
            mode == CastStreamHandler.Mode.AUDIT
        ) {
            probedVec?.avTransportControlUrl?.takeIf { it.isNotBlank() }
        } else null
        // R3-M6: manual lanes claim the single-cast arbiter too — a manual UI cast and a
        // bridge cast must cleanly preempt each other instead of colliding on the capture
        // foreground service and the fixed local ports.
        claimUiCastArbiter()
        val claimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf("ui")
        val accepted = castLauncher.startCast(mode, host, settingsPane.getLinkInfoText().toString(), dlnaControlUrl = dlnaUrl)
        if (!accepted && claimToken != 0L) {
            ActiveCastArbiter.PROCESS.release("ui", claimToken)
        }
        Toast.makeText(this, if (accepted) "Starting ${mode.label}..." else "${mode.label} start refused", Toast.LENGTH_SHORT).show()
    }

    private fun runLanDiscoveryOnly(silent: Boolean) {
        wifiManager.bindToActiveWifiForLan()
        if (!silent) settingsPane.setLanStatus("Scanning LAN receivers...")
        lanScanner.scan { foundLan, lanNote ->
            postUi {
                if (lanNote != "LAN scan already running") {
                    val link = wifiManager.inspectActiveWifiLink()
                    val excludeGw = RouterGuardPolicy.excludeGatewayIp(wifiManager.isCurrentLinkSoftAp(), link.gatewayIp)
                    for (rx in foundLan) knownDisplays.remember(rx, excludeGatewayIp = excludeGw)
                    val enriched = knownDisplays.enrichWithStoredWarnings(
                        foundLan, link.phoneIp, excludeGatewayIp = excludeGw, prefixLen = wifiManager.activeLinkPrefixLength()
                    )
                    lanReceivers = enriched
                    settingsPane.renderLanReceivers(enriched)
                }
                settingsPane.setLanStatus(lanNote)
                refreshPrimaryButton()
            }
        }
    }

    private fun refreshCastControls() {
        val active = castHandler.activeMode()
        val pending = castHandler.pendingMode()
        topStopBtn.visibility = if (active != null || pending != null) View.VISIBLE else View.GONE
        settingsPane.refreshCastButtons(active, pending)
    }

    private fun refreshWorkbench() {
        settingsPane.updateWorkbenchText(conduit.causalLedgerSummary())
        settingsPane.setCustomCastAppId(conduit.currentVector()?.customCastAppId.orEmpty())
    }

    private fun onOsWifiLinkSynced(link: ActiveWifiLink, fromCallback: Boolean) {
        val sig = "${link.connected}|${link.ssid}|${link.phoneIp}|${link.gatewayIp}|${link.internetClaimed}|${link.hasInternet}"
        val changed = sig != lastLinkSig
        val subnetChanged = link.phoneIp.isNotBlank() &&
            lastPhoneIp.isNotBlank() &&
            !wifiManager.isSameSubnet(lastPhoneIp, link.phoneIp, wifiManager.activeLinkPrefixLength())

        if (subnetChanged) {
            settingsPane.setHostText("")
            lastLanHost = ""
            lastLanPorts = emptySet()
            lanReceivers = emptyList()
            settingsPane.renderLanReceivers(emptyList())
            settingsPane.setLanStatus("Wi-Fi switched — tap Run Probe or Scan LAN")
            if (!castHandler.isBusy() && !probingNow) {
                activeLaunch = null
                // R5-16: honest label on this null path too — the R4-6 identity gate
                // drops any late outcome that follows, so the previous label must not
                // stick.
                statusLabel.text = "Wi-Fi network switched — stopped"
                probeGen++
                lastConduitUi = conduit.clearCurrentTarget(link.ssid.ifBlank { "OS Wi-Fi synced" })
                homeStage = HomeStage.IDLE
                refreshHomeStage()
                refreshWorkbench()
                refreshPrimaryButton()
            }
        }

        // Only auto-fill gateway IP on true no-internet-CLAIM SoftAP dongles; a WLAN that
        // claims internet (even unvalidated — captive portal / outage) never pre-fills its
        // router gateway (R6-H2), and any transient dongle prefill clears the moment the
        // claim appears.
        if (link.connected && link.internetClaimed && link.gatewayIp.isNotBlank()) {
            if (settingsPane.getHostText().equals(link.gatewayIp, ignoreCase = true)) {
                settingsPane.setHostText("")
            }
        } else if (link.connected && !link.internetClaimed && link.gatewayIp.isNotBlank() && settingsPane.getHostText().isBlank()) {
            val hasRememberedWlanDisplays = link.phoneIp.isNotBlank() &&
                knownDisplays.recentHostsForPhoneIp(
                    link.phoneIp, excludeGatewayIp = link.gatewayIp, prefixLen = wifiManager.activeLinkPrefixLength()
                ).isNotEmpty()
            if (!hasRememberedWlanDisplays) {
                settingsPane.setHostText(link.gatewayIp)
            }
        }

        // Update Home OS Wi-Fi strip
        homeWifiDot.background = DatumDrawables.squarePip(
            this,
            if (link.connected) DatumTokens.PROVEN else DatumTokens.CAUTION
        )
        homeWifiText.text = when {
            !link.connected -> "Wi-Fi: Not connected (tap Switch Wi-Fi)"
            !link.internetClaimed && link.gatewayIp.isNotBlank() ->
                "Direct Wi-Fi: ${link.ssid} · ${link.gatewayIp}"
            else ->
                "WLAN: ${link.ssid} · ${link.phoneIp}"
        }
        homeWifiText.setTextColor(if (link.connected) DatumTokens.INK else DatumTokens.CAUTION)

        // Update Settings OS Wi-Fi summary & Diagnostics link block
        val osSummary = if (link.connected) {
            // R6-H2: three-way kind label — the claim decides WLAN vs SoftAP; validation
            // only refines the WLAN label (honest about captive portals / outages).
            val modeLabel = when {
                link.internetClaimed && link.hasInternet -> "WLAN (internet)"
                link.internetClaimed -> "WLAN (unvalidated/no internet)"
                else -> "Direct SoftAP (no internet)"
            }
            "SSID: ${link.ssid} · $modeLabel\nPhone: ${link.phoneIp} · Gateway: ${link.gatewayIp.ifBlank { "-" }}"
        } else {
            "Not connected to Wi-Fi.\nTap Switch Wi-Fi in OS Settings to connect."
        }
        settingsPane.updateOsWifiSummary(osSummary)

        // R8-M1: the stored diagnostics block is exported VERBATIM into the public
        // /Downloads master log on two paths (manual export snapshot + audit ENV header),
        // so the SSID is redacted at the source (M-20). The raw SSID stays visible one
        // line up in the on-screen OS Wi-Fi summary, which is display-only.
        val diagTextStr = buildLinkInfoBlock(
            link = link,
            redactSsid = true,
            permsLine = "Perms: fine=${wifiManager.hasFineLocation()} · nearby=${wifiManager.hasNearbyWifi()} · loc=${wifiManager.isLocationServiceEnabled()}"
        )
        settingsPane.updateLinkInfo(diagTextStr)

        if (changed) {
            val hadPrevious = lastLinkSig.isNotBlank()
            lastLinkSig = sig
            if (link.phoneIp.isNotBlank()) lastPhoneIp = link.phoneIp
            if (fromCallback || hadPrevious) {
                val msg = if (link.connected) {
                    // R6-H2: the claim decides the kind; validation only refines the label.
                    val kind = when {
                        link.internetClaimed && link.hasInternet -> "WLAN"
                        link.internetClaimed -> "WLAN (unvalidated)"
                        else -> "Direct SoftAP"
                    }
                    // SSID is personal and reaches the public Downloads master log; log presence only (M-20).
                    "OS Wi-Fi synced ($kind): ssid=${if (link.ssid.isBlank()) "-" else "<redacted>"} ip=${link.phoneIp} gw=${link.gatewayIp.ifBlank { "-" }}"
                } else {
                    "OS Wi-Fi disconnected"
                }
                SessionTimeline.state("WIFI_SYNC", msg)
                appendLog(ProbeLogEntry(System.currentTimeMillis(), if (link.connected) ProbeLevel.OK else ProbeLevel.WARN, "LINK", msg))
            }
        }
    }

    private fun inspectEncoders() {
        // MediaCodecList(ALL_CODECS) is a heavyweight cross-process query; never run it on the main thread.
        Thread({
            val best = CodecToolbox.discoverVideoEncoders(CodecToolbox.MIME_AVC, 1280, 720).firstOrNull()
            val txt = if (best != null) {
                val tag = if (best.isHardware) "HW" else "SW"
                "H.264 $tag: ${best.name} (hw=${best.isHardware}, lowLat=${best.isLowLatency})"
            } else "H.264: no encoder reported by MediaCodecList"
            postUi { settingsPane.updateEncoderInfo(txt) }
        }, "encoder-inspect").apply { isDaemon = true; start() }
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
        consoleLog.buildSnapshot(settingsPane.getLinkInfoText(), settingsPane.getEncoderInfoText())

    private fun appendLog(entry: ProbeLogEntry) {
        consoleLog.append(entry, audit, diagText, diagScroll)
    }

    companion object {
        private const val ACTION_OPEN_PICKER = "com.entropic.cast.action.OPEN_PICKER"
        private const val REQ_WIFI_PERM = 4101
        private const val REQ_MEDIA_PROJECTION = 4102
    }
}
