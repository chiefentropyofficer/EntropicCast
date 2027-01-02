package com.entropic.cast.bridge

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.capture.ScreenCapturePermission
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.CastConduitCoordinator
import com.entropic.cast.conduit.PreparedLaunch
import com.entropic.cast.conduit.SavedCastProfile
import com.entropic.cast.conduit.SavedCastStore
import com.entropic.cast.conduit.SinkProbeSnapshot
import com.entropic.cast.diag.AuditRunner
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.net.WifiTargetManager
import com.entropic.cast.probe.AirPlayRtspClient
import com.entropic.cast.probe.CastProbeEngine
import com.entropic.cast.probe.KnownLanDisplayStore
import com.entropic.cast.probe.LanReceiver
import com.entropic.cast.probe.LanReceiverScanner
import com.entropic.cast.probe.WarningSeverity
import com.entropic.cast.stream.AirPlayUdpStreamer
import com.entropic.cast.stream.CastLauncher
import com.entropic.cast.stream.CastStreamHandler
import com.entropic.cast.stream.TestStreamServer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class CastBridgeState(
    val phase: String = CastBridgeContract.PHASE_IDLE,
    val activeTarget: String = "",
    val activePack: String = "",
    val sealed: Boolean = false,
    val verifiedLive: Boolean = false,
    // P-5: bitrate/fps/last-write telemetry fields removed — nothing ever produced them.
    val activeSsid: String = "",
    val activeFingerprint: String = "",
    val activeAdapterKey: String = "",
    val activeHostIp: String = "",
    val activeShortLabel: String = "",
    val activeServices: List<String> = emptyList(),
    val errorCode: String = "",
    val errorTitle: String = "",
    val errorExplanation: String = "",
    val errorFixAction: String = "",
    val errorFixLabel: String = ""
)

/**
 * Headless runtime powering EntropicUI's seamless 7-step Cast dropdown without launching
 * EntropicCast's full Activity or exposing shell logs.
 */
object CastBridgeRuntime {
    /** Stable requestCode for the screen-capture consent PendingIntent handed to EntropicUI (P-2). */
    private const val PERMISSION_PI_REQUEST_CODE = 0x4550

    /**
     * Intent extra carrying the start intent's epoch token into the consent trampoline
     * (R4-4). Same-process handoff (the trampoline Activity and this runtime share the
     * cast process), so the extra never crosses the bridge IPC contract — it exists so
     * the grant resolves against the epoch IT was captured under, not against the
     * shared pendingStartToken slot.
     */
    const val EXTRA_START_TOKEN = "bridge_start_token"

    /**
     * R5-1: how long a start intent may sit awaiting its consent grant before a newer
     * startCast force-takes-over the consent window. The trampoline's onDestroy echo
     * resolves the normal abandonment paths; this TTL is the belt for paths that never
     * reach the trampoline (a PendingIntent EntropicUI never fires) or whose echo is
     * lost — without it the in-flight flag wedges true and every future startCast
     * returns START_ALREADY_PENDING forever.
     */
    private const val CONSENT_FLOW_TTL_MS = 60_000L

    /** Owner tag this runtime registers under the shared single-cast arbiter (M-24). */
    private const val BRIDGE_OWNER_TAG = "bridge"

    private val lock = Any()
    private val epochGate = EpochGate()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cast-bridge-rt").apply { isDaemon = true }
    }

    @Volatile
    private var appCtx: Context? = null
    @Volatile
    private var wifiManager: WifiTargetManager? = null
    @Volatile
    private var knownDisplays: KnownLanDisplayStore? = null
    @Volatile
    private var captureHub: ScreenCaptureHub? = null
    @Volatile
    private var castHandler: CastStreamHandler? = null
    @Volatile
    private var castLauncher: CastLauncher? = null
    @Volatile
    private var conduit: CastConduitCoordinator? = null
    @Volatile
    private var lanScanner: LanReceiverScanner? = null

    @Volatile
    private var state = CastBridgeState()

    @Volatile
    private var lastPrepared: PreparedLaunch? = null

    @Volatile
    private var pendingStartLabel: String = ""

    /** Claim token returned by [ActiveCastArbiter.PROCESS.claim] for the current bridge cast. */
    @Volatile
    private var activeArbiterClaimToken: Long = -1L

    /** Epoch token captured by the start intent currently in flight (M-22). */
    @Volatile
    private var pendingStartToken: Long = 0L

    // R4-4: the consent-window dedup. The single pendingStartToken slot was
    // overwritten by every startCast, so both consents of a double-tap read the
    // same latest token and both passed every M-22 gate. While a start intent is
    // awaiting its screen-capture grant (or is mid-direct-launch), a second
    // startCast is refused outright (the R3-H3 UI dedup pattern) instead of
    // stamping a second token over the first.
    private val startIntentInFlight = AtomicBoolean(false)

    /** R5-1: when the in-flight start intent captured the consent window (CAS timestamp). */
    @Volatile
    private var pendingStartAtMs = 0L

    @Volatile
    private var cachedPermission: ScreenCapturePermission? = null

    // Binder re-entrancy guards: a second scan/probe call while one is still running returns
    // a structured BUSY error instead of stacking another multi-second block on the binder pool.
    private val scanInFlight = AtomicBoolean(false)
    private val probeInFlight = AtomicBoolean(false)

    @Volatile
    private var initialized: Boolean = false

    private val detachingForRestart = AtomicBoolean(false)

    @Volatile
    private var verifyRunnable: Runnable? = null

    fun currentState(): CastBridgeState = state

    private fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val ctx = context.applicationContext
            appCtx = ctx
            SessionTimeline.init(ctx)
            val wifi = WifiTargetManager(ctx)
            val known = KnownLanDisplayStore(ctx)
            val hub = ScreenCaptureHub(ctx)
            val handler = CastStreamHandler { /* headless: keep silent */ }
            // P-1: fold stream lifecycle back into bridge state. Without these, a bridge-started
            // cast that died on its own (TV powered off, socket death, receiver-initiated
            // teardown) left the dropdown at PHASE_CASTING with verifiedLive=true forever.
            // The handler manages exactly one live stream, so "the stream ended while we
            // believe we're CASTING" is authoritative; other phases (PROBING/ERROR) keep
            // their more specific state. Mirrors MainActivity's registration of the same
            // two callbacks.
            handler.onCastStopped = { _, _ ->
                val ctx2 = appCtx
                if (ctx2 != null && !detachingForRestart.get()) {
                    var transitionedFrom: String? = null
                    updateState(ctx2) { cur ->
                        when (cur.phase) {
                            CastBridgeContract.PHASE_CASTING -> {
                                transitionedFrom = CastBridgeContract.PHASE_CASTING
                                cur.copy(phase = CastBridgeContract.PHASE_IDLE, verifiedLive = false)
                            }
                            CastBridgeContract.PHASE_PROBING -> {
                                transitionedFrom = CastBridgeContract.PHASE_PROBING
                                cur.copy(
                                    phase = CastBridgeContract.PHASE_ERROR,
                                    verifiedLive = false,
                                    errorCode = "START_ABORTED",
                                    errorTitle = "Cast Stopped During Startup",
                                    errorExplanation = "The connection to the display dropped while the cast was starting. Tap Cast to retry.",
                                    errorFixAction = CastBridgeContract.FIX_RETRY,
                                    errorFixLabel = "Retry"
                                )
                            }
                            else -> cur
                        }
                    }
                    if (transitionedFrom != null) {
                        cancelVerify()
                        ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, activeArbiterClaimToken)
                    }
                }
            }
            handler.onActiveModeChanged = { active ->
                val ctx2 = appCtx
                if (ctx2 != null && active == null && !detachingForRestart.get()) {
                    var transitionedFrom: String? = null
                    updateState(ctx2) { cur ->
                        when (cur.phase) {
                            CastBridgeContract.PHASE_CASTING -> {
                                transitionedFrom = CastBridgeContract.PHASE_CASTING
                                cur.copy(phase = CastBridgeContract.PHASE_IDLE, verifiedLive = false)
                            }
                            CastBridgeContract.PHASE_PROBING -> {
                                transitionedFrom = CastBridgeContract.PHASE_PROBING
                                cur.copy(
                                    phase = CastBridgeContract.PHASE_ERROR,
                                    verifiedLive = false,
                                    errorCode = "START_ABORTED",
                                    errorTitle = "Cast Stopped During Startup",
                                    errorExplanation = "The connection to the display dropped while the cast was starting. Tap Cast to retry.",
                                    errorFixAction = CastBridgeContract.FIX_RETRY,
                                    errorFixLabel = "Retry"
                                )
                            }
                            else -> cur
                        }
                    }
                    if (transitionedFrom != null) {
                        cancelVerify()
                        ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, activeArbiterClaimToken)
                    }
                }
            }
            val testServer = TestStreamServer(ctx, wifiNetworkProvider = { wifi.findActiveWifiNetwork() }) { /* headless */ }
            val audit = AuditRunner(testServer, {}, {
                handler.stopMode(CastStreamHandler.Mode.AUDIT, "audit finished")
            })
            val rtsp = AirPlayRtspClient { /* headless */ }
            val udp = AirPlayUdpStreamer(ctx) { /* headless */ }
            val launcher = CastLauncher(
                handler = handler,
                rtspClient = rtsp,
                udpStreamer = udp,
                streamServer = testServer,
                audit = audit,
                onMasterLog = { _, _ -> },
                onProbeLog = {},
                // R4-10: bound-Wi-Fi provider for the Roku launch lane (mirrors the
                // scanner/probe lanes above).
                wifiNetworkProvider = { wifi.findActiveWifiNetwork() }
            )
            val coord = CastConduitCoordinator(ctx) { /* headless */ }
            val scanner = LanReceiverScanner(
                context = ctx,
                wifiManager = wifi.wifiManager,
                wifiNetworkProvider = { wifi.findActiveWifiNetwork() },
                knownHostsProvider = {
                    val link = wifi.inspectActiveWifiLink()
                    if (link.connected && link.phoneIp.isNotBlank()) {
                        known.recentHostsForPhoneIp(
                            phoneIp = link.phoneIp,
                            excludeGatewayIp = com.entropic.cast.probe.RouterGuardPolicy.excludeGatewayIp(
                                wifi.isCurrentLinkSoftAp(), link.gatewayIp
                            ),
                            prefixLen = wifi.activeLinkPrefixLength()
                        )
                    } else {
                        emptyList()
                    }
                },
                onLog = {}
            )

            hub.setGlobalRevokeListener {
                handler.stopAll("screen capture revoked")
                cachedPermission = null
                cancelVerify()
                // The projection (and with it the bridge cast) is gone: hand the
                // single-cast claim back (M-24, token-checked release).
                ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, activeArbiterClaimToken)
                updateState(ctx) {
                    it.copy(
                        phase = CastBridgeContract.PHASE_IDLE,
                        verifiedLive = false,
                        errorCode = "",
                        errorTitle = "",
                        errorExplanation = "",
                        errorFixAction = "",
                        errorFixLabel = ""
                    )
                }
            }

            wifiManager = wifi
            knownDisplays = known
            captureHub = hub
            castHandler = handler
            castLauncher = launcher
            conduit = coord
            lanScanner = scanner
            initialized = true
        }
    }

    fun stateBundle(context: Context): Bundle {
        ensureInitialized(context)
        val s = state
        return Bundle().apply {
            putBoolean(CastBridgeContract.KEY_OK, true)
            putString(CastBridgeContract.KEY_PHASE, s.phase)
            putString(CastBridgeContract.KEY_ACTIVE_TARGET, s.activeTarget)
            putString(CastBridgeContract.KEY_ACTIVE_PACK, s.activePack)
            putBoolean(CastBridgeContract.KEY_SEALED, s.sealed)
            putBoolean(CastBridgeContract.KEY_VERIFIED_LIVE, s.verifiedLive)
            putString(CastBridgeContract.KEY_ACTIVE_SSID, s.activeSsid)
            putString(CastBridgeContract.KEY_ACTIVE_FINGERPRINT, s.activeFingerprint)
            putString(CastBridgeContract.KEY_ACTIVE_ADAPTER_KEY, s.activeAdapterKey)
            putString(CastBridgeContract.KEY_ACTIVE_HOST_IP, s.activeHostIp)
            putString(CastBridgeContract.KEY_ACTIVE_SHORT_LABEL, s.activeShortLabel)
            putString(CastBridgeContract.KEY_ERROR_CODE, s.errorCode)
            putString(CastBridgeContract.KEY_ERROR_TITLE, s.errorTitle)
            putString(CastBridgeContract.KEY_ERROR_EXPLANATION, s.errorExplanation)
            putString(CastBridgeContract.KEY_ERROR_FIX_ACTION, s.errorFixAction)
            putString(CastBridgeContract.KEY_ERROR_FIX_LABEL, s.errorFixLabel)
        }
    }

    fun checkWifi(context: Context): Bundle {
        ensureInitialized(context)
        val wifi = wifiManager!!
        val link = wifi.inspectActiveWifiLink()
        val vpn = wifi.isVpnActive()
        val savedJson = JSONArray().apply {
            if (link.connected) {
                SavedCastStore.findForSsid(context, link.ssid).forEach { put(it.toJson()) }
            }
        }
        return Bundle().apply {
            putBoolean(CastBridgeContract.KEY_OK, link.connected)
            putBoolean(CastBridgeContract.KEY_CONNECTED, link.connected)
            putString(CastBridgeContract.KEY_ACTIVE_SSID, link.ssid)
            putBoolean(CastBridgeContract.KEY_HAS_INTERNET, link.hasInternet)
            putBoolean(CastBridgeContract.KEY_VPN_ACTIVE, vpn)
            putString(CastBridgeContract.KEY_PHONE_IP, link.phoneIp)
            putString(CastBridgeContract.KEY_GATEWAY_IP, link.gatewayIp)
            putString(CastBridgeContract.KEY_SAVED_CASTS_JSON, savedJson.toString())
            if (!link.connected) {
                putError(
                    code = "WIFI_DISCONNECTED",
                    title = "Wi-Fi Required",
                    explanation = "Connect to the same Wi-Fi network as your display to discover and cast.",
                    fixAction = CastBridgeContract.FIX_OPEN_WIFI,
                    fixLabel = "Open Wi-Fi"
                )
            } else if (vpn) {
                putError(
                    code = "VPN_ACTIVE",
                    title = "VPN May Block Discovery",
                    explanation = "A VPN is active on this device. If your display does not appear, pause the VPN and try again.",
                    fixAction = CastBridgeContract.FIX_DISABLE_VPN,
                    fixLabel = "Open Network Settings"
                )
            }
        }
    }

    fun scanDevices(context: Context, timeoutMs: Long): Bundle {
        ensureInitialized(context)
        if (!scanInFlight.compareAndSet(false, true)) {
            return errorBundle(
                code = "SCAN_BUSY",
                title = "Scan Already Running",
                explanation = "Another scan is still running. Wait a moment and retry.",
                fixAction = CastBridgeContract.FIX_RETRY,
                fixLabel = "Retry"
            )
        }
        try {
            val wifi = wifiManager!!
            val link = wifi.inspectActiveWifiLink()
            if (!link.connected) {
                return errorBundle(
                    code = "WIFI_DISCONNECTED",
                    title = "Wi-Fi Required",
                    explanation = "Connect to Wi-Fi before scanning for nearby displays.",
                    fixAction = CastBridgeContract.FIX_OPEN_WIFI,
                    fixLabel = "Open Wi-Fi"
                )
            }
            wifi.bindToActiveWifiForLan()
            val scanner = lanScanner!!
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<List<LanReceiver>>(emptyList())
            val statusRef = AtomicReference("")
            val nsdMs = timeoutMs.coerceIn(1500L, 6000L)
            scanner.scan(nsdMs) { list, msg ->
                resultRef.set(list)
                statusRef.set(msg)
                latch.countDown()
            }
            // R8-M2: the latch is a SAFETY CAP, not a result deadline — the scanner fires
            // onResult exactly once (success, error, or "unavailable"), and its real wall
            // time is dominated by fixed phases the caller's timeoutMs does NOT size:
            // SSDP 2800 ms + mDNS 1600 ms + NSD tail 1200 ms + sequential friendly-name
            // fetches (up to ~3 s per SSDP responder — on small LANs every responder is
            // fetched). The old budget (nsdMs + 1500 ms, ~5 s at the default) expired
            // first, so scan_devices returned ok=true with an EMPTY list (plus a bogus
            // VPN_BLOCKING_SCAN error) for healthy LANs. Await the real composition.
            val completed = latch.await(nsdMs + SCAN_WALL_BUDGET_MS, TimeUnit.MILLISECONDS)
            if (!completed) {
                return errorBundle(
                    code = "SCAN_TIMEOUT",
                    title = "Scan Timed Out",
                    explanation = "LAN discovery did not finish in time. Check your Wi-Fi connection and retry.",
                    fixAction = CastBridgeContract.FIX_RETRY,
                    fixLabel = "Retry"
                )
            }
            if (statusRef.get() == "LAN scan already running") {
                // R8-L7: the scanner itself is busy (typically the app-side scan) — say so
                // instead of returning an empty ok list for it.
                return errorBundle(
                    code = "SCAN_BUSY",
                    title = "Scan Already Running",
                    explanation = "Another LAN scan is still running. Wait a moment and retry.",
                    fixAction = CastBridgeContract.FIX_RETRY,
                    fixLabel = "Retry"
                )
            }

            val savedForSsid = SavedCastStore.findForSsid(context, link.ssid)
            val devicesArr = JSONArray()
            for (rx in resultRef.get()) {
                val saved = SavedCastStore.findByHostOnSsid(context, link.ssid, rx.hostIp)
                devicesArr.put(
                    JSONObject().apply {
                        put("ip", rx.hostIp)
                        put("name", saved?.shortLabel ?: rx.name.ifBlank { rx.hostIp })
                        put("raw_name", rx.name.ifBlank { rx.hostIp })
                        put("services", JSONArray(rx.services.toList()))
                        put("airplay_port", rx.airPlayPort)
                        put("warning_severity", rx.warningSeverity.name)
                        put("warning_badge", rx.warningBadge)
                        put("warning_detail", rx.warningDetail)
                        put("saved_label", saved?.shortLabel.orEmpty())
                        put("saved_fingerprint", saved?.deviceFingerprint.orEmpty())
                        put("saved_adapter_key", saved?.adapterKey.orEmpty())
                    }
                )
            }
            val savedArr = JSONArray().apply {
                savedForSsid.forEach { put(it.toJson()) }
            }
            return Bundle().apply {
                putBoolean(CastBridgeContract.KEY_OK, true)
                putString(CastBridgeContract.KEY_ACTIVE_SSID, link.ssid)
                putString(CastBridgeContract.KEY_DEVICES_JSON, devicesArr.toString())
                putString(CastBridgeContract.KEY_SAVED_CASTS_JSON, savedArr.toString())
                if (devicesArr.length() == 0 && wifi.isVpnActive()) {
                    putError(
                        code = "VPN_BLOCKING_SCAN",
                        title = "No Displays Found (VPN Active)",
                        explanation = "Your VPN may be blocking local network discovery. Pause the VPN and retry.",
                        fixAction = CastBridgeContract.FIX_DISABLE_VPN,
                        fixLabel = "Open Network Settings"
                    )
                }
            }
        } finally {
            scanInFlight.set(false)
        }
    }

    fun probeAndSolve(context: Context, hostIp: String, airPlayPort: Int): Bundle {
        ensureInitialized(context)
        if (!probeInFlight.compareAndSet(false, true)) {
            return errorBundle(
                code = "PROBE_BUSY",
                title = "Probe Already Running",
                explanation = "Another probe is still running. Wait a moment and retry.",
                fixAction = CastBridgeContract.FIX_RETRY,
                fixLabel = "Retry"
            )
        }
        try {
            val host = hostIp.trim()
            if (host.isBlank()) {
                return errorBundle(
                    code = "MISSING_HOST",
                    title = "No Display Selected",
                    explanation = "Pick a display from the list before probing.",
                    fixAction = CastBridgeContract.FIX_RETRY,
                    fixLabel = "Retry"
                )
            }
            val wifi = wifiManager!!
            val link = wifi.inspectActiveWifiLink()
            if (!link.connected) {
                return errorBundle(
                    code = "WIFI_DISCONNECTED",
                    title = "Wi-Fi Disconnected",
                    explanation = "Reconnect to Wi-Fi to reach $host.",
                    fixAction = CastBridgeContract.FIX_OPEN_WIFI,
                    fixLabel = "Open Wi-Fi"
                )
            }

            updateState(context) {
                it.copy(
                    phase = CastBridgeContract.PHASE_PROBING,
                    activeTarget = host,
                    activeHostIp = host,
                    activeSsid = link.ssid,
                    verifiedLive = false,
                    errorCode = "",
                    errorTitle = "",
                    errorExplanation = "",
                    errorFixAction = "",
                    errorFixLabel = ""
                )
            }

            wifi.bindToActiveWifiForLan()
            val snapRef = AtomicReference<SinkProbeSnapshot?>(null)
            val latch = CountDownLatch(1)
            val probe = CastProbeEngine(
                wifiManager = wifi.wifiManager,
                onLog = {},
                onVectorUpdate = {},
                onSinkSnapshot = { snap ->
                    snapRef.set(snap)
                    latch.countDown()
                },
                wifiNetworkProvider = { wifi.findActiveWifiNetwork() }
            )
            try {
                probe.runFullProbe(
                    targetHost = host,
                    forceRestart = true,
                    knownAirPlayPort = airPlayPort.coerceAtLeast(0)
                )
                // R8-M2: the probe engine fires onSinkSnapshot exactly once (completion or
                // crash); a flat 14 s await fired PROBE_TIMEOUT for healthy rich TVs whose
                // real probe takes 18-28 s. Await the engine's own documented worst-case.
                val completed = latch.await(CastProbeEngine.PROBE_WALL_BUDGET_MS, TimeUnit.MILLISECONDS)
                val snap = snapRef.get()
                if (!completed || snap == null) {
                    val vpn = wifi.isVpnActive()
                    val title = if (vpn) "VPN Blocked Probe" else "Display Did Not Respond"
                    val explain = if (vpn) {
                        "Your VPN appears to be blocking direct communication with $host. Pause the VPN and retry."
                    } else {
                        "$host did not finish responding in time. Make sure it is awake and on the same Wi-Fi network."
                    }
                    val fix = if (vpn) CastBridgeContract.FIX_DISABLE_VPN else CastBridgeContract.FIX_RETRY
                    val fixLabel = if (vpn) "Open Network Settings" else "Retry"
                    updateState(context) {
                        it.copy(
                            phase = CastBridgeContract.PHASE_ERROR,
                            errorCode = if (vpn) "VPN_BLOCKED_PROBE" else "PROBE_TIMEOUT",
                            errorTitle = title,
                            errorExplanation = explain,
                            errorFixAction = fix,
                            errorFixLabel = fixLabel
                        )
                    }
                    return errorBundle(
                        code = if (vpn) "VPN_BLOCKED_PROBE" else "PROBE_TIMEOUT",
                        title = title,
                        explanation = explain,
                        fixAction = fix,
                        fixLabel = fixLabel
                    )
                }

                val coord = conduit!!
                coord.onProbeSnapshot(snap, link)
                val solvedUi = coord.solveTopCandidates(maxCount = 1)
                val best = solvedUi.deck.firstOrNull()
                val prepared = if (best != null) {
                    coord.prepareDeckLaunch(0)
                } else if (solvedUi.hasSealedPrimary) {
                    coord.prepareSealedLaunch()
                } else {
                    null
                }

                if (prepared == null) {
                    val isVpn = solvedUi.proxyIntercepted || wifi.isVpnActive()
                    val isDrm = solvedUi.blockedByDrmWall || solvedUi.warningSeverity == WarningSeverity.BLOCKED
                    val code: String
                    val title: String
                    val explain: String
                    val fix: String
                    val fixLabel: String
                    when {
                        isVpn -> {
                            code = "VPN_INTERCEPTED"
                            title = "VPN or Proxy Intercepted Link"
                            explain = "A VPN or local proxy is blocking the streaming path to this display. Pause it and retry."
                            fix = CastBridgeContract.FIX_DISABLE_VPN
                            fixLabel = "Open Network Settings"
                        }
                        isDrm -> {
                            code = "DRM_OR_AUTH_BLOCKED"
                            title = "Display Requires Encrypted Pairing"
                            explain = solvedUi.warningDetail.ifBlank {
                                solvedUi.blockerReason.ifBlank {
                                    "This display rejected unencrypted local casting. Open EntropicCast for pairing options."
                                }
                            }
                            fix = CastBridgeContract.FIX_OPEN_APP
                            fixLabel = "Open EntropicCast"
                        }
                        else -> {
                            code = "NO_COMPATIBLE_LINK"
                            title = "No Compatible Cast Path Found"
                            explain = solvedUi.blockerReason.ifBlank {
                                "EntropicCast could not find a working link for this display on the current Wi-Fi network."
                            }
                            fix = CastBridgeContract.FIX_RETRY
                            fixLabel = "Retry"
                        }
                    }
                    updateState(context) {
                        it.copy(
                            phase = CastBridgeContract.PHASE_ERROR,
                            errorCode = code,
                            errorTitle = title,
                            errorExplanation = explain,
                            errorFixAction = fix,
                            errorFixLabel = fixLabel
                        )
                    }
                    return errorBundle(code, title, explain, fix, fixLabel)
                }

                lastPrepared = prepared
                val savedMatch = SavedCastStore.findMatch(
                    context = context,
                    ssid = link.ssid,
                    deviceFingerprint = prepared.adapter.fingerprint,
                    adapterKey = prepared.adapter.adapterKey
                )
                val services = buildList {
                    if (snap.airPlayPort > 0) add("AirPlay")
                    if (snap.avTransportControlUrl.isNotBlank() || 60099 in snap.openPorts) add("DLNA")
                    if (snap.tizenOs.isNotBlank() || (8001 in snap.openPorts && 8002 in snap.openPorts)) add("Tizen")
                    if (snap.castTls8009Open || 8009 in snap.openPorts) add("Cast")
                    if (snap.webOsDetected || 3000 in snap.openPorts || 3001 in snap.openPorts) add("webOS")
                    if (snap.vidaaDetected || 36669 in snap.openPorts) add("VIDAA")
                    if (snap.msMice7250Open) add("MS-MICE")
                    if (snap.rokuModel.isNotBlank() || 8060 in snap.openPorts) add("Roku")
                }

                val packLabel = prepared.adapter.recipes.values
                    .joinToString(" · ") { it.title }
                    .take(48)
                val winnerJson = JSONObject().apply {
                    put("fingerprint", prepared.adapter.fingerprint)
                    put("adapter_key", prepared.adapter.adapterKey)
                    put("label", savedMatch?.shortLabel ?: solvedUi.label.ifBlank { host })
                    put("raw_label", solvedUi.label.ifBlank { host })
                    put("target_host", host)
                    put("stack_archetype", solvedUi.stackArchetype)
                    put("delivery_tier", prepared.adapter.deliveryTier.name)
                    put("latency_class", prepared.adapter.latencyClass.name)
                    put("summary", solvedUi.activeSummary)
                    put("active_pack", packLabel)
                    put("sealed", solvedUi.hasSealedPrimary)
                    put("is_hardware_decoded", prepared.adapter.isHardwareDecoded)
                    put("saved_label", savedMatch?.shortLabel.orEmpty())
                    put("services", JSONArray(services))
                }

                updateState(context) {
                    it.copy(
                        phase = CastBridgeContract.PHASE_IDLE,
                        activeTarget = savedMatch?.shortLabel ?: solvedUi.label.ifBlank { host },
                        activePack = packLabel,
                        sealed = solvedUi.hasSealedPrimary,
                        verifiedLive = false,
                        activeSsid = link.ssid,
                        activeFingerprint = prepared.adapter.fingerprint,
                        activeAdapterKey = prepared.adapter.adapterKey,
                        activeHostIp = host,
                        activeShortLabel = savedMatch?.shortLabel ?: solvedUi.label.ifBlank { host },
                        activeServices = services,
                        errorCode = "",
                        errorTitle = "",
                        errorExplanation = "",
                        errorFixAction = "",
                        errorFixLabel = ""
                    )
                }

                return Bundle().apply {
                    putBoolean(CastBridgeContract.KEY_OK, true)
                    putString(CastBridgeContract.KEY_ACTIVE_SSID, link.ssid)
                    putString(CastBridgeContract.KEY_WINNER_JSON, winnerJson.toString())
                }
            } finally {
                // A fresh engine (fixed 10-thread pool + :7236 listener socket) is created per call;
                // tear it down on every exit so the pool never leaks and :7236 stays free for the
                // app UI's long-lived engine.
                probe.shutdown()
            }
        } finally {
            probeInFlight.set(false)
        }
    }

    fun startCast(context: Context, shortLabel: String): Bundle {
        ensureInitialized(context)
        val prepared = lastPrepared
        if (prepared == null) {
            return errorBundle(
                code = "NO_PREPARED_LINK",
                title = "Select a Display First",
                explanation = "Scan and solve a connection before starting a cast.",
                fixAction = CastBridgeContract.FIX_RETRY,
                fixLabel = "Retry"
            )
        }
        val label = shortLabel.trim().ifBlank { state.activeTarget.ifBlank { prepared.ir.link.targetHost } }
        // R4-4 + R5-1: refuse a second start intent while the previous one is still
        // awaiting its consent grant. The old single-slot wiring let every startCast
        // stamp a fresh token over its predecessor's, so both consents of a double-tap
        // read the same latest token and both passed every M-22 gate. R5-1 bounds the
        // refusal: an in-flight intent older than CONSENT_FLOW_TTL_MS is treated as
        // abandoned (trampoline destroyed without a result, or a PendingIntent the
        // external UI never fired) — without the takeover, the flag wedged true and
        // every future startCast refused forever with a dead-loop Retry button. A late
        // grant for the abandoned intent carries a token that no longer matches the
        // slot and is dropped by the R4-4 mismatch branch.
        val startTakenOver: Boolean
        synchronized(lock) {
            if (!startIntentInFlight.compareAndSet(false, true)) {
                val stale = System.currentTimeMillis() - pendingStartAtMs > CONSENT_FLOW_TTL_MS
                if (!stale) {
                    return errorBundle(
                        code = "START_ALREADY_PENDING",
                        title = "Cast Start Already In Progress",
                        explanation = "A cast start is still waiting for the screen-capture prompt. Answer or dismiss the prompt (or stop the cast), then tap Cast again.",
                        fixAction = CastBridgeContract.FIX_RETRY,
                        fixLabel = "Retry"
                    )
                }
                // TTL takeover: force-clear the abandoned intent's flag, then re-CAS so two
                // racing takeovers still resolve to exactly one winner.
                startIntentInFlight.set(false)
                if (!startIntentInFlight.compareAndSet(false, true)) {
                    return errorBundle(
                        code = "START_ALREADY_PENDING",
                        title = "Cast Start Already In Progress",
                        explanation = "A cast start is still waiting for the screen-capture prompt. Answer or dismiss the prompt (or stop the cast), then tap Cast again.",
                        fixAction = CastBridgeContract.FIX_RETRY,
                        fixLabel = "Retry"
                    )
                }
                startTakenOver = true
            } else {
                startTakenOver = false
            }
            pendingStartAtMs = System.currentTimeMillis()
        }
        if (startTakenOver) {
            SessionTimeline.state("BRIDGE_START", "abandoned consent intent (>${CONSENT_FLOW_TTL_MS / 1000}s without a result) taken over by a new start")
        }
        pendingStartLabel = label
        // M-22: capture the epoch of THIS start intent. A stopCast() while the consent
        // dialog is up (or while the pipeline is starting) bumps the epoch and makes the
        // late grant/outcome publish nothing.
        val startToken = epochGate.begin()
        synchronized(lock) {
            pendingStartToken = startToken
        }
        val perm = cachedPermission
        if (perm == null) {
            // P-2: this runs inside ContentProvider.call() on a binder thread of a BACKGROUND
            // process — startActivity() here is a background-activity launch that Android 10+
            // (i.e. every device this app supports, minSdk 30) silently blocks without
            // throwing. Hand the FOREGROUND EntropicUI a PendingIntent instead: launching it
            // from a foreground process is always allowed, and the trampoline's
            // onActivityResult flow back into onMediaProjectionResult() is unchanged.
            val intent = Intent(context, CastPermissionTrampolineActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                // R4-4: stamp THIS start intent's token into the trampoline so the grant
                // resolves against the epoch it was captured under — not against whatever
                // happens to sit in the shared pendingStartToken slot when the user
                // finally answers the prompt.
                putExtra(EXTRA_START_TOKEN, startToken)
            }
            val pendingIntent = runCatching {
                android.app.PendingIntent.getActivity(
                    context,
                    PERMISSION_PI_REQUEST_CODE,
                    intent,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
            }.getOrNull()
            if (pendingIntent == null) {
                synchronized(lock) {
                    startIntentInFlight.set(false)
                    pendingStartToken = 0L
                }
                return errorBundle(
                    code = "PERMISSION_LAUNCH_FAILED",
                    title = "Screen Capture Permission Needed",
                    explanation = "EntropicCast could not open the screen capture prompt. Open EntropicCast to grant permission.",
                    fixAction = CastBridgeContract.FIX_OPEN_APP,
                    fixLabel = "Open EntropicCast"
                )
            }
            return Bundle().apply {
                putBoolean(CastBridgeContract.KEY_OK, true)
                putBoolean(CastBridgeContract.KEY_NEEDS_PERMISSION, true)
                putParcelable(CastBridgeContract.KEY_PERMISSION_PENDING_INTENT, pendingIntent)
                putString(CastBridgeContract.KEY_PHASE, CastBridgeContract.PHASE_PROBING)
            }
        }
        launchWithPermission(context, prepared, perm, label, startToken)
        return Bundle().apply {
            putBoolean(CastBridgeContract.KEY_OK, true)
            putBoolean(CastBridgeContract.KEY_NEEDS_PERMISSION, false)
            // Low-28: the pipeline outcome arrives seconds later via onStartOutcome; the
            // synchronous reply must stay at PROBING until the pipeline is confirmed live.
            putString(CastBridgeContract.KEY_PHASE, CastBridgeContract.PHASE_PROBING)
        }
    }

    fun onMediaProjectionResult(context: Context, perm: ScreenCapturePermission?, startTokenExtra: Long = 0L) {
        ensureInitialized(context)
        // R4-4: resolve the token of THIS grant. The trampoline echoes back the epoch
        // token stamped into its launching intent; the shared slot is only a fallback
        // for the legacy no-extra shape. A grant whose extra no longer matches the slot
        // belongs to a start intent that was already superseded or consumed — under the
        // old single-slot wiring both consents of a double-tap read the same latest
        // token and both passed every gate below; now the second is dropped here.
        val startToken: Long
        synchronized(lock) {
            val matched = when {
                startTokenExtra == 0L -> pendingStartToken
                startTokenExtra == pendingStartToken -> startTokenExtra
                else -> -1L
            }
            if (matched <= 0L) {
                // R5-3a/R5-4: this result belongs to a superseded, already-consumed, or
                // stopped intent — but a GRANT is still a fresh, unconsumed permission
                // (its start never launched, so nothing consumed the Intent). Cache it
                // so the next Cast tap direct-launches instead of re-prompting — the
                // base behavior R4-4's nulling dropped on the floor, which also erased
                // the permission a healthy live start had just cached when a duplicate
                // grant of the same PI arrived. When the current start already cached
                // the same grant this is a value no-op.
                if (perm != null && epochGate.isCurrent(startTokenExtra)) {
                    cachedPermission = perm
                }
                SessionTimeline.state("BRIDGE_START", "consent result ignored — its start intent was superseded, already consumed, or stopped mid-consent")
                return
            }
            // Consume the grant either way: exactly one onMediaProjectionResult call
            // resolves one start intent (R4-4). A denial, a drop, and a successful launch
            // all end the consent window — a duplicate grant for the same intent cannot
            // re-enter, and the next startCast begins a fresh token.
            startToken = matched
            pendingStartToken = 0L
            startIntentInFlight.set(false)
        }
        if (!epochGate.isCurrent(startToken)) {
            // M-22 race (a): the user stopped the cast while the system consent dialog was
            // up. The late grant/denial belongs to a cancelled start intent — drop it
            // instead of launching a cast that was explicitly stopped, and leave the
            // IDLE state the stop published untouched.
            cachedPermission = null
            SessionTimeline.state("BRIDGE_START", "consent result ignored — cast was stopped mid-consent")
            return
        }
        if (perm == null) {
            updateState(context) {
                it.copy(
                    phase = CastBridgeContract.PHASE_ERROR,
                    verifiedLive = false,
                    errorCode = "CAPTURE_DENIED",
                    errorTitle = "Screen Capture Cancelled",
                    errorExplanation = "Permission to share your screen was cancelled. Tap Cast again to retry.",
                    errorFixAction = CastBridgeContract.FIX_RETRY,
                    errorFixLabel = "Retry"
                )
            }
            return
        }
        cachedPermission = perm
        val prepared = lastPrepared ?: return
        val label = pendingStartLabel.ifBlank { state.activeTarget }
        launchWithPermission(context, prepared, perm, label, startToken)
    }

    private fun launchWithPermission(
        context: Context,
        prepared: PreparedLaunch,
        perm: ScreenCapturePermission,
        label: String,
        startToken: Long
    ) {
        // R4-4/R5-3b: the launch is underway — past the consent window. Clear the dedup
        // flag ONLY while this start's token still owns the slot: a stop (or a newer
        // start that took over) may have replaced the slot since, and an unconditional
        // clear would open the NEWER start's consent window to a third start.
        synchronized(lock) {
            if (pendingStartToken == startToken) {
                pendingStartToken = 0L
                startIntentInFlight.set(false)
            }
        }
        // M-22: a stop that already landed cancels this start before it touches the
        // arbiter or publishes PROBING — the stop path owns the state from here on.
        if (!epochGate.isCurrent(startToken)) return
        // M-24: single-cast arbitration against the app UI (and any other owner). A new
        // claimant runs the previous owner's hook synchronously; ours is a pure stop path
        // (stopBridgeCast — never claims again), so preemption cannot recurse.
        val arbiterClaimToken = ActiveCastArbiter.PROCESS.claim(BRIDGE_OWNER_TAG) {
            val hookCtx = appCtx
            if (hookCtx != null) {
                stopBridgeCast(hookCtx, "preempted by another cast owner")
            }
        }
        if (!epochGate.isCurrent(startToken)) {
            // R4-8: this stale start claimed the arbiter a moment ago and now brings
            // nothing live — release OUR claim (token-checked) instead of stranding it
            // on owner "bridge" with nothing behind it. The token check is the point: a
            // NEWER bridge start may have re-claimed the same tag while this one went
            // stale, and dropping ITS registration would leave its live cast unarbitrated.
            ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, arbiterClaimToken)
            return
        }
        synchronized(lock) {
            if (!epochGate.isCurrent(startToken)) {
                ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, arbiterClaimToken)
                return
            }
            if (arbiterClaimToken > activeArbiterClaimToken) {
                activeArbiterClaimToken = arbiterClaimToken
            }
            state = state.copy(
                phase = CastBridgeContract.PHASE_PROBING,
                activeTarget = label,
                activeShortLabel = label,
                verifiedLive = false,
                errorCode = "",
                errorTitle = "",
                errorExplanation = "",
                errorFixAction = "",
                errorFixLabel = ""
            )
        }
        runCatching {
            context.contentResolver.notifyChange(CastBridgeContract.STATE_URI, null)
        }
        worker.execute {
            val launcher = castLauncher ?: return@execute
            val hub = captureHub ?: return@execute
            // M-22: a stop that already landed makes this whole start a no-op — the stop
            // path owns the state from here on.
            if (!epochGate.isCurrent(startToken)) return@execute
            if (prepared.ir.video.captureSource == CaptureSource.LIVE_SCREEN && !hub.isActive()) {
                // Bridge-owned LIVE_SCREEN decks need the shared VirtualDisplay started here;
                // runners fall back to the test pattern whenever the hub is not active.
                // Mirror MainActivity's capture-hub-init path: abort on a failed session start.
                val hubStarted = hub.startSession(perm)
                if (!epochGate.isCurrent(startToken)) {
                    // M-22 race (b): a stop landed mid-startSession. stopBridgeCast's hub
                    // release saw null fields (they publish at the very end), so release
                    // whatever startSession just published — no orphan projection may
                    // survive a start the user already stopped.
                    runCatching { hub.release() }
                    cachedPermission = null
                    cancelVerify()
                    return@execute
                }
                if (!hubStarted) {
                    cachedPermission = null
                    cancelVerify()
                    ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, arbiterClaimToken)
                    updateState(context) {
                        it.copy(
                            phase = CastBridgeContract.PHASE_ERROR,
                            verifiedLive = false,
                            errorCode = "CAPTURE_START_FAILED",
                            errorTitle = "Screen Capture Failed",
                            errorExplanation = "The shared screen capture session could not start. Tap Cast to try again.",
                            errorFixAction = CastBridgeContract.FIX_RETRY,
                            errorFixLabel = "Retry"
                        )
                    }
                    return@execute
                }
            }
            detachingForRestart.set(true)
            val started = try {
                launcher.startPipeline(
                    ir = prepared.ir,
                    captureHub = hub,
                    onStartOutcome = { ok, detail ->
                    if (!epochGate.isCurrent(startToken)) {
                        // M-22 race (b): stopCast landed mid-startup. The stop path already
                        // set IDLE and stopped whatever was live when it ran; anything this
                        // start brought up after the stop must be torn back down, and no
                        // state field may be published from here.
                        runCatching { castHandler?.stopAll("bridge start cancelled by stop") }
                    } else if (ok) {
                        if (castHandler?.activeMode() == null) {
                            // R5-9: the kill chains (streamer fail-fast, transport loss,
                            // hub revoke) do NOT bump the epoch gate — a kill completing
                            // between the launcher's wasKilled() check and this publish
                            // still carried a live-looking ok here. Nothing active means
                            // nothing live: publish the honest startup error, never
                            // CASTING-with-zero-video (the R4-3/R5-5 wedge shape).
                            cancelVerify()
                            ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, arbiterClaimToken)
                            updateState(context) {
                                it.copy(
                                    phase = CastBridgeContract.PHASE_ERROR,
                                    verifiedLive = false,
                                    errorCode = "START_ABORTED",
                                    errorTitle = "Cast Stopped During Startup",
                                    errorExplanation = "The connection dropped while the cast was starting. Tap Cast to retry.",
                                    errorFixAction = CastBridgeContract.FIX_RETRY,
                                    errorFixLabel = "Retry"
                                )
                            }
                        } else {
                            updateState(context) {
                                it.copy(
                                    phase = CastBridgeContract.PHASE_CASTING,
                                    activeTarget = label,
                                    activeShortLabel = label,
                                    verifiedLive = false
                                )
                            }
                            scheduleTransmissionVerification(context, startToken)
                        }
                    } else {
                        // The consent Intent was consumed by this failed start; drop it so the
                        // next startCast re-opens the trampoline instead of reusing a dead token.
                        cachedPermission = null
                        cancelVerify()
                        ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, arbiterClaimToken)
                        updateState(context) {
                            it.copy(
                                phase = CastBridgeContract.PHASE_ERROR,
                                verifiedLive = false,
                                errorCode = "START_FAILED",
                                errorTitle = "Could Not Start Cast",
                                errorExplanation = detail.ifBlank {
                                    "The display accepted discovery but could not start receiving video."
                                },
                                errorFixAction = CastBridgeContract.FIX_RETRY,
                                errorFixLabel = "Retry"
                            )
                        }
                    }
                }
                )
            } finally {
                detachingForRestart.set(false)
            }
            if (!started) {
                if (epochGate.isCurrent(startToken)) {
                    // The launch was refused before consuming the consent Intent; drop the cached
                    // token anyway so the retry goes through a fresh trampoline instead of reusing
                    // an Intent that may already have been consumed or gone stale.
                    cachedPermission = null
                    cancelVerify()
                    ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, arbiterClaimToken)
                    updateState(context) {
                        it.copy(
                            phase = CastBridgeContract.PHASE_ERROR,
                            verifiedLive = false,
                            errorCode = "PIPELINE_BUSY",
                            errorTitle = "Cast Could Not Start",
                            errorExplanation = "Another stream may still be shutting down. Wait a moment and retry.",
                            errorFixAction = CastBridgeContract.FIX_RETRY,
                            errorFixLabel = "Retry"
                        )
                    }
                }
                // else: stale refusal after a stop — the stop path owns the state; publish nothing.
            } else if (!epochGate.isCurrent(startToken)) {
                // startPipeline accepted the launch but a stop landed right after it: the
                // pipeline is going live behind the stop's back — kill it now (M-22).
                runCatching { castHandler?.stopAll("bridge start cancelled by stop") }
            }
        }
    }

    private fun scheduleTransmissionVerification(context: Context, myEpoch: Long) {
        synchronized(lock) {
            cancelVerifyLocked()
            val r = Runnable {
                val alive = castHandler?.activeMode() != null
                if (!alive) return@Runnable
                var changed = false
                synchronized(lock) {
                    if (epochGate.isCurrent(myEpoch) && state.phase == CastBridgeContract.PHASE_CASTING && !state.verifiedLive) {
                        state = state.copy(verifiedLive = true)
                        changed = true
                    }
                }
                if (changed) {
                    runCatching { context.contentResolver.notifyChange(CastBridgeContract.STATE_URI, null) }
                }
            }
            verifyRunnable = r
            mainHandler.postDelayed(r, 2200L)
        }
    }

    private fun cancelVerify() {
        synchronized(lock) {
            cancelVerifyLocked()
        }
    }

    private fun cancelVerifyLocked() {
        verifyRunnable?.let { mainHandler.removeCallbacks(it) }
        verifyRunnable = null
    }

    fun stopCast(context: Context, reason: String = "Stopped by user"): Bundle {
        ensureInitialized(context)
        // R5-2: snapshot OUR claim token BEFORE the heavy teardown. A quick re-tap can
        // re-claim "bridge" (same-tag refresh, no hook dispatch) while stopAll joins for
        // up to ~1.5 s — the old tag-only release then dropped the NEW start's
        // registration and left its live cast unarbitrated (the M-24 violation). The
        // token-checked release only clears the registration this stop observed at
        // entry; NO_CLAIM (-1) is a safe no-op.
        val arbiterClaimToken = ActiveCastArbiter.PROCESS.currentClaimTokenOf(BRIDGE_OWNER_TAG)
        stopBridgeCast(context, reason)
        ActiveCastArbiter.PROCESS.release(BRIDGE_OWNER_TAG, arbiterClaimToken)
        return Bundle().apply {
            putBoolean(CastBridgeContract.KEY_OK, true)
            putString(CastBridgeContract.KEY_PHASE, CastBridgeContract.PHASE_IDLE)
        }
    }

    /**
     * The one bridge stop path, shared by the user stop ([stopCast]) and the preemption
     * hook (M-24). Bumps the epoch gate (M-22) so any in-flight start — mid-consent or
     * mid-startup — publishes nothing afterwards, then stops the stream, releases the
     * capture hub and lands the state at IDLE. Never claims the arbiter itself, so the
     * preemption hook cannot recurse.
     */
    private fun stopBridgeCast(context: Context, reason: String) {
        val stopEpoch = epochGate.bump()
        // R4-4: a stop consumes any start intent still awaiting its consent grant —
        // the in-flight refusal must not outlive the cast it was guarding, and a late
        // grant for the stopped intent is dropped by the M-22 gate below anyway.
        synchronized(lock) {
            startIntentInFlight.set(false)
            pendingStartToken = 0L
        }
        cancelVerify()
        runCatching { castHandler?.stopAll(reason) }
        if (!epochGate.isCurrent(stopEpoch)) return
        runCatching { captureHub?.release() }
        if (!epochGate.isCurrent(stopEpoch)) return
        cachedPermission = null
        var published = false
        synchronized(lock) {
            if (epochGate.isCurrent(stopEpoch)) {
                state = state.copy(
                    phase = CastBridgeContract.PHASE_IDLE,
                    verifiedLive = false,
                    errorCode = "",
                    errorTitle = "",
                    errorExplanation = "",
                    errorFixAction = "",
                    errorFixLabel = ""
                )
                published = true
            }
        }
        if (published) {
            runCatching { context.contentResolver.notifyChange(CastBridgeContract.STATE_URI, null) }
        }
    }

    fun saveCastProfile(context: Context, extras: Bundle?): Bundle {
        ensureInitialized(context)
        val s = state
        val ssid = extras?.getString(CastBridgeContract.ARG_SSID)?.ifBlank { null } ?: s.activeSsid
        val fp = extras?.getString(CastBridgeContract.ARG_FINGERPRINT)?.ifBlank { null } ?: s.activeFingerprint
        val adapterKey = extras?.getString(CastBridgeContract.ARG_ADAPTER_KEY)?.ifBlank { null } ?: s.activeAdapterKey
        val label = extras?.getString(CastBridgeContract.ARG_SHORT_LABEL)?.ifBlank { null } ?: s.activeShortLabel
        val hostIp = extras?.getString(CastBridgeContract.ARG_HOST_IP)?.ifBlank { null } ?: s.activeHostIp
        val servicesJson = extras?.getString(CastBridgeContract.ARG_SERVICES_JSON)
        val services = if (!servicesJson.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(servicesJson)
                (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
            }.getOrNull() ?: s.activeServices
        } else {
            s.activeServices
        }
        val saved = SavedCastStore.save(
            context = context,
            profile = SavedCastProfile(
                ssid = ssid,
                deviceFingerprint = fp,
                adapterKey = adapterKey,
                shortLabel = label,
                hostIp = hostIp,
                services = services
            )
        )
        if (saved) {
            updateState(context) { it.copy(activeTarget = label, activeShortLabel = label) }
        }
        return Bundle().apply {
            putBoolean(CastBridgeContract.KEY_OK, saved)
        }
    }

    private fun updateState(context: Context, transform: (CastBridgeState) -> CastBridgeState) {
        synchronized(lock) {
            state = transform(state)
        }
        runCatching {
            context.contentResolver.notifyChange(CastBridgeContract.STATE_URI, null)
        }
    }

    private fun Bundle.putError(
        code: String,
        title: String,
        explanation: String,
        fixAction: String,
        fixLabel: String
    ) {
        putString(CastBridgeContract.KEY_ERROR_CODE, code)
        putString(CastBridgeContract.KEY_ERROR_TITLE, title)
        putString(CastBridgeContract.KEY_ERROR_EXPLANATION, explanation)
        putString(CastBridgeContract.KEY_ERROR_FIX_ACTION, fixAction)
        putString(CastBridgeContract.KEY_ERROR_FIX_LABEL, fixLabel)
    }

    private fun errorBundle(
        code: String,
        title: String,
        explanation: String,
        fixAction: String,
        fixLabel: String
    ): Bundle = Bundle().apply {
        putBoolean(CastBridgeContract.KEY_OK, false)
        putError(code, title, explanation, fixAction, fixLabel)
    }

    /**
     * R8-M2: safety cap ADDED to the caller's NSD budget for the scan_devices latch —
     * covers the scanner's fixed SSDP 2.8 s + mDNS 1.6 s + NSD tail 1.2 s + up to ~8
     * sleepy-responder friendly-name fetches at ~3 s each (onResult always fires
     * exactly once, so this cap only guards a wedged scan).
     */
    private const val SCAN_WALL_BUDGET_MS = 30_000L
}
