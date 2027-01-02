package com.entropic.cast.stream

import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.conduit.CastPipelineIR
import com.entropic.cast.conduit.DidlMode
import com.entropic.cast.conduit.PackContainer
import com.entropic.cast.diag.DlnaMonitor
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.util.concurrent.ExecutorService

/**
 * DLNA/UPnP AVTransport controller driven by [CastPipelineIR] (with legacy pushDlnaTestCast preserved for Debug/Audit).
 */
class DlnaControl(
    private val executor: ExecutorService,
    private val isServerRunning: () -> Boolean,
    private val ensureServerRunning: (Int) -> Long,
    private val stopServerIfGen: (Long) -> Unit = {},
    private val acquireServerGen: () -> Long = { 0L },
    private val getLocalPort: () -> Int,
    private val getLocalIpForTarget: (String) -> String,
    private val getClientFetchCount: () -> Long,
    private val hls: HlsStreamProducer,
    private val onLog: (ProbeLogEntry) -> Unit,
    private val refreshAvTransportUrl: (String) -> String? = { null },
    private val startRtspServer: (String, Int, com.entropic.cast.conduit.VideoPlan, ScreenCaptureHub?) -> Pair<String, Long>? = { _, _, _, _ -> null },
    private val stopRtspIfGen: (Long) -> Unit = {},
    private val getRtspClientConnectCount: () -> Int = { 0 },
    /** R6 (H-3 discipline): Wi-Fi pinning provider handed to the DLNA monitor's GENA/SOAP I/O. */
    private val wifiNetwork: () -> android.net.Network? = { null }
) {
    private val dlnaMonitor = DlnaMonitor(onLog, wifiNetwork)
    private val dlnaGen = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var lastResolvedHost: String = ""
    @Volatile private var lastResolvedControlUrl: String? = null

    fun stopMonitoring() {
        dlnaGen.incrementAndGet()
        dlnaMonitor.stopMonitoring()
    }

    fun shutdown() {
        dlnaGen.incrementAndGet()
        dlnaMonitor.shutdown()
    }

    fun sendDlnaStopSync(
        targetHost: String,
        targetPort: Int = 60099,
        controlUrlOverride: String? = null,
        bumpGen: Boolean = true
    ) {
        if (bumpGen) {
            dlnaGen.incrementAndGet()
            dlnaMonitor.stopMonitoring()
        }
        val liveResolved = if (lastResolvedHost == targetHost) lastResolvedControlUrl else null
        val ctrlUrl = liveResolved?.takeIf { it.isNotBlank() }
            ?: controlUrlOverride?.takeIf { it.isNotBlank() }
            ?: "http://${com.entropic.cast.probe.hostHeader(targetHost, targetPort)}/AVTransport/control"
        dlnaMonitor.postSoapLogged(
            ctrlUrl,
            "urn:schemas-upnp-org:service:AVTransport:1#Stop",
            STOP_SOAP,
            "Stop"
        )
    }

    fun sendDlnaStop(targetHost: String, targetPort: Int = 60099, controlUrlOverride: String? = null) {
        dlnaGen.incrementAndGet()
        dlnaMonitor.stopMonitoring()
        val liveResolved = if (lastResolvedHost == targetHost) lastResolvedControlUrl else null
        val ctrlUrl = liveResolved?.takeIf { it.isNotBlank() }
            ?: controlUrlOverride?.takeIf { it.isNotBlank() }
            ?: "http://${com.entropic.cast.probe.hostHeader(targetHost, targetPort)}/AVTransport/control"
        Thread({
            dlnaMonitor.postSoapLogged(
                ctrlUrl,
                "urn:schemas-upnp-org:service:AVTransport:1#Stop",
                STOP_SOAP,
                "Stop"
            )
        }, "dlna-stop-soap").apply { isDaemon = true; start() }
    }

    /** Executes a compiled 8-slot [CastPipelineIR] over UPnP AVTransport (RTSP/RTP, Live MPEG-TS, Sized TS, fMP4, or HLS). */
    fun pushPipelineCast(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub?,
        onServerGenOwned: ((Long) -> Unit)? = null,
        onRtspGenOwned: ((Long) -> Unit)? = null,
        onDone: (Boolean, String) -> Unit
    ) {
        val targetHost = ir.link.targetHost
        val myGen = dlnaGen.incrementAndGet()
        val isMine = { dlnaGen.get() == myGen && isServerRunning() }
        val isRtsp = ir.pack.container == PackContainer.RTSP_RTP_H264
        runCatching {
            executor.execute {
                val connId = SessionTimeline.nextConnId()
                if (dlnaGen.get() != myGen) {
                    onDone(false, "Superseded by newer DLNA session")
                    return@execute
                }
                val phoneIp = getLocalIpForTarget(targetHost)
                if (phoneIp.isBlank()) {
                    log(ProbeLevel.FAIL, "DLNA_CAST", "Could not determine local phone IP on Wi-Fi link")
                    onDone(false, "No local IP")
                    return@execute
                }

                var rtspUrl: String? = null
                var myRtspGen = -1L
                var myHttpGen = -1L
                val rtspConnectsBefore = getRtspClientConnectCount()
                if (isRtsp) {
                    log(ProbeLevel.INFO, "DLNA_RTSP", "Starting Realtime RTSP/RTP H.264 server on $phoneIp:${ir.talk.rtspServerPort}")
                    // H-2: take the HTTP server lease FIRST — without starting the HTTP
                    // server — so any preempted session's deferred stopServerIfGen no-ops
                    // BEFORE our :8554 listener even exists (stopServer() force-stops
                    // RTSP), while our own deferred stop still owns the HTTP lifecycle.
                    // (R6 note: the isMine() gate below keys on isServerRunning(), whose
                    // TestStreamServer wiring is `HTTP running || RTSP listener running` —
                    // for this pure-RTSP branch it is satisfied by the :8554 listener we
                    // just started, NOT by an HTTP server; no HTTP server needs to exist.)
                    myHttpGen = acquireServerGen()
                    val rtspStart = startRtspServer(phoneIp, ir.talk.rtspServerPort, ir.video, captureHub)
                    if (rtspStart == null) {
                        stopServerIfGen(myHttpGen)
                        // R4-7: null also covers "a stop raced our start and legitimately
                        // cancelled it" (start's post-bind gen guard abandons the socket) —
                        // say both honestly instead of diagnosing a bind failure that did
                        // not happen. Either way the outcome is correct: this cast aborts.
                        log(ProbeLevel.FAIL, "DLNA_RTSP", "Local RTSP server did not start (bind failure, or a stop/preemption raced the start)")
                        onDone(false, "RTSP server failed to start or was superseded")
                        return@execute
                    }
                    // H-2 + R3-M1: the RTSP listener carries its OWN generation token (the
                    // HTTP lease can still be at its pre-start value when the HTTP server
                    // never started). The token comes from start()'s RETURN value —
                    // re-reading the current gen here could capture a rival session's
                    // token after a start/stop interleave and make our deferred stop kill
                    // the rival's listener + hardware encoder.
                    rtspUrl = rtspStart.first
                    myRtspGen = rtspStart.second
                    onRtspGenOwned?.invoke(myRtspGen)
                    onServerGenOwned?.invoke(myHttpGen)
                    if (!isMine()) {
                        stopRtspIfGen(myRtspGen)
                        stopServerIfGen(myHttpGen)
                        onDone(false, "RTSP session superseded")
                        return@execute
                    }
                } else {
                    log(ProbeLevel.INFO, "DLNA_CAST", "URL host $phoneIp picked for target $targetHost (httpPort=${ir.send.httpPort})")
                    val ownedHttpGen = ensureServerRunning(ir.send.httpPort)
                    onServerGenOwned?.invoke(ownedHttpGen)
                    if (!isMine()) {
                        stopServerIfGen(ownedHttpGen)
                        onDone(false, "Stream server failed to start or superseded")
                        return@execute
                    }
                    if (ir.pack.container == PackContainer.HLS_LIVE) {
                        hls.ensureStarted(
                            videoPlan = ir.video,
                            segmentDurationSec = ir.pack.hlsSegmentSec,
                            startSegments = ir.pack.hlsStartSegments,
                            windowSize = ir.pack.hlsWindowSize,
                            captureHub = captureHub
                        )
                        hls.waitForLiveStartWindow()
                        if (!isMine()) {
                            stopServerIfGen(ownedHttpGen)
                            onDone(false, "Cast stopped during HLS warm-up")
                            return@execute
                        }
                    }
                }

                val path = ir.pack.streamPath
                val mime = ir.pack.mimeType
                val mux = ir.pack.muxProfile
                val isTsMime = mime.equals("video/mpeg", ignoreCase = true) ||
                    mime.equals("video/mp2t", ignoreCase = true) ||
                    mime.equals("video/vnd.dlna.mpeg-tts", ignoreCase = true)
                val protocolInfo = when {
                    isRtsp -> "rtsp-rtp-udp:*:video/H264:*"
                    mux != null -> mux.didlProtocolInfo()
                    ir.pack.didlMode == DidlMode.LIVE_NO_PN || !isTsMime ->
                        "http-get:*:$mime:DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                    else ->
                        "http-get:*:$mime:DLNA.ORG_PN=AVC_TS_MP_HD_AAC_MULT5;DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01500000000000000000000000000000"
                }
                val resExtraAttrs = if (!isRtsp && ir.pack.didlMode == DidlMode.WITH_PN_SIZED) {
                    mux?.didlResSizeAndDurationAttrs().orEmpty()
                } else {
                    ""
                }
                val port = getLocalPort()
                val streamUrl = if (isRtsp) rtspUrl!! else "http://${com.entropic.cast.probe.hostHeader(phoneIp, port)}$path"
                val safeStreamUrl = xmlEscape(streamUrl)
                val didlStreamUrl = xmlEscape(safeStreamUrl)
                var ctrlUrl = ir.talk.avTransportControlUrl.takeIf { it.isNotBlank() }
                    ?: "http://${com.entropic.cast.probe.hostHeader(targetHost, 60099)}/AVTransport/control"
                lastResolvedHost = targetHost
                lastResolvedControlUrl = ctrlUrl

                val didl = if (ir.pack.didlMode == DidlMode.EMPTY_METADATA) {
                    ""
                } else {
                    """&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="entropic_1" parentID="0" restricted="1"&gt;&lt;dc:title&gt;EntropicCast Live&lt;/dc:title&gt;&lt;upnp:class&gt;object.item.videoItem&lt;/upnp:class&gt;&lt;res protocolInfo="$protocolInfo"$resExtraAttrs&gt;$didlStreamUrl&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"""
                }

                if (ir.talk.stopBeforeSetUri) {
                    val stopReply = dlnaMonitor.postSoapLogged(
                        ctrlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1#Stop",
                        STOP_SOAP,
                        "PreStop",
                        connId
                    )
                    if (!stopReply.ok && (stopReply.status <= 0 || stopReply.status == 404)) {
                        val fresh = refreshAvTransportUrl(targetHost)
                        if (!fresh.isNullOrBlank() && fresh != ctrlUrl) {
                            log(ProbeLevel.OK, "DLNA_REFRESH", "Port hop recovered during PreStop: $ctrlUrl -> $fresh")
                            ctrlUrl = fresh
                            lastResolvedControlUrl = fresh
                        }
                    }
                    runCatching { Thread.sleep(ir.talk.settleDelayMs) }
                    if (!isMine()) {
                        if (isRtsp) stopRtspIfGen(myRtspGen)
                        onDone(false, "Cast stopped during pre-stop settle")
                        return@execute
                    }
                }

                val fetchesBefore = getClientFetchCount()
                log(ProbeLevel.STEP, "DLNA_CAST", "Pipeline IR [${ir.irHash}] -> $ctrlUrl ($streamUrl, mime=$mime, didl=${ir.pack.didlMode.name})")
                val setUriSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><CurrentURI>$safeStreamUrl</CurrentURI><CurrentURIMetaData>$didl</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>"""
                var reply = dlnaMonitor.postSoapLogged(
                    ctrlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                    setUriSoap,
                    "SetAVTransportURI",
                    connId
                )

                // Recover immediately from ephemeral UPnP port hops (e.g. Android Cling / CyberLink)
                if (!reply.ok && (reply.status <= 0 || reply.status == 404) && isMine()) {
                    SessionTimeline.state("DLNA_REFRESH", "Endpoint unreachable ($ctrlUrl status=${reply.status}) — running SSDP port refresh", connId)
                    log(ProbeLevel.WARN, "DLNA_REFRESH", "UPnP endpoint unreachable ($ctrlUrl) — refreshing SSDP port for $targetHost...")
                    val freshUrl = refreshAvTransportUrl(targetHost)
                    if (!freshUrl.isNullOrBlank()) {
                        ctrlUrl = freshUrl
                        lastResolvedControlUrl = freshUrl
                        SessionTimeline.state("DLNA_REFRESH", "Refreshed AVTransport controlURL -> $freshUrl", connId)
                        log(ProbeLevel.OK, "DLNA_REFRESH", "Updated AVTransport URL -> $freshUrl; retrying SetAVTransportURI")
                        if (!isMine()) {
                            if (isRtsp) stopRtspIfGen(myRtspGen)
                            onDone(false, "SetAVTransportURI aborted")
                            return@execute
                        }
                        reply = dlnaMonitor.postSoapLogged(
                            ctrlUrl,
                            "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                            setUriSoap,
                            "SetAVTransportURI",
                            connId
                        )
                    } else if (reply.status <= 0) {
                        if (isRtsp) stopRtspIfGen(myRtspGen)
                        val offlineMsg = "DLNA renderer offline on $targetHost (TV app closed UPnP service — return to TV home screen or re-probe)"
                        SessionTimeline.state("DLNA_OFFLINE", offlineMsg, connId)
                        log(ProbeLevel.FAIL, "DLNA_CAST", offlineMsg)
                        onDone(false, offlineMsg)
                        return@execute
                    }
                }

                var uriAttempt = 1
                while (!reply.ok && uriAttempt < 2) {
                    if (!isMine()) {
                        if (isRtsp) stopRtspIfGen(myRtspGen)
                        onDone(false, "SetAVTransportURI aborted - superseded")
                        return@execute
                    }
                    log(ProbeLevel.WARN, "SOAP", "SetAVTransportURI failed (err=${reply.errorCode ?: reply.status}) - retrying once in 1.5s")
                    runCatching { Thread.sleep(1500) }
                    if (!isMine()) {
                        if (isRtsp) stopRtspIfGen(myRtspGen)
                        onDone(false, "SetAVTransportURI aborted")
                        return@execute
                    }
                    reply = dlnaMonitor.postSoapLogged(
                        ctrlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                        setUriSoap,
                        "SetAVTransportURI",
                        connId
                    )
                    uriAttempt++
                }
                if (!reply.ok) {
                    if (isRtsp) {
                        stopRtspIfGen(myRtspGen)
                        SessionTimeline.state("RTSP_NO_CLIENT", "TV DLNA rejected rtsp:// URI (HTTP ${reply.status} err=${reply.errorCode})", connId)
                    }
                    onDone(false, "SetAVTransportURI rejected (HTTP ${reply.status}, err=${reply.errorCode ?: "none"})")
                    return@execute
                }
                runCatching { Thread.sleep(ir.talk.settleDelayMs) }
                if (!isMine()) {
                    if (isRtsp) stopRtspIfGen(myRtspGen)
                    onDone(false, "Play aborted - cast stopped")
                    return@execute
                }
                val playSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play></s:Body></s:Envelope>"""
                var playReply = dlnaMonitor.postSoapLogged(
                    ctrlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#Play",
                    playSoap,
                    "Play",
                    connId
                )

                // Samsung Tizen (e.g. UA40N5300) often returns 500/701 ("Transition not available") while
                // still probing the URL after SetAVTransportURI. Retry Play and check GetTransportInfo /
                // live HTTP or RTSP connects instead of slamming the server shut mid-pull!
                var playOk = playReply.ok
                if (!playOk && isMine()) {
                    val backoffs = longArrayOf(600L, 900L, 1200L, 1500L)
                    for ((idx, waitMs) in backoffs.withIndex()) {
                        if (!isMine()) break
                        val infoReply = dlnaMonitor.postSoapLogged(
                            ctrlUrl,
                            "urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo",
                            GET_TRANSPORT_INFO_SOAP,
                            "GetTransportInfo",
                            connId
                        )
                        val bodyUpper = infoReply.body.uppercase(java.util.Locale.ROOT)
                        if (infoReply.ok && ("PLAYING" in bodyUpper || "TRANSITIONING" in bodyUpper)) {
                            SessionTimeline.state("DLNA_PLAY_AUTO", "TV already PLAYING/TRANSITIONING after Play ${playReply.errorCode ?: playReply.status}", connId)
                            log(ProbeLevel.OK, "SOAP", "TV is already transitioning/playing stream — keeping server active")
                            playOk = true
                            break
                        }
                        log(ProbeLevel.WARN, "SOAP", "Play returned ${playReply.errorCode ?: playReply.status} — retry ${idx + 1}/${backoffs.size} in ${waitMs}ms")
                        runCatching { Thread.sleep(waitMs) }
                        if (!isMine()) break
                        playReply = dlnaMonitor.postSoapLogged(
                            ctrlUrl,
                            "urn:schemas-upnp-org:service:AVTransport:1#Play",
                            playSoap,
                            "Play",
                            connId
                        )
                        if (playReply.ok) {
                            playOk = true
                            break
                        }
                    }
                    // Final safety net: if the TV actively fetched HTTP or connected to RTSP during retries, keep alive!
                    val activePull = if (isRtsp) {
                        getRtspClientConnectCount() > rtspConnectsBefore
                    } else {
                        getClientFetchCount() > fetchesBefore
                    }
                    if (!playOk && isMine() && activePull) {
                        SessionTimeline.state("DLNA_PLAY_FETCHING", "TV actively connected despite Play ${playReply.errorCode ?: playReply.status}; keeping cast alive", connId)
                        log(ProbeLevel.OK, "DLNA_CAST", "TV is pulling stream directly — keeping session active")
                        playOk = true
                    }
                }

                // For Realtime RTSP over DLNA, verify TV actually connected to rtsp:// within 4.5s;
                // if the renderer ignores rtsp:// schemes, fail cleanly so ConduitCube advances to Live MPEG-TS!
                if (isRtsp && playOk && isMine()) {
                    var waitedMs = 0L
                    while (waitedMs < 4_500L && isMine() && getRtspClientConnectCount() <= rtspConnectsBefore) {
                        runCatching { Thread.sleep(200L) }
                        waitedMs += 200L
                    }
                    if (isMine() && getRtspClientConnectCount() <= rtspConnectsBefore) {
                        val noRtspMsg = "TV DLNA did not connect to $streamUrl within 4.5s — advance to Live MPEG-TS"
                        SessionTimeline.state("RTSP_NO_CLIENT", noRtspMsg, connId)
                        log(ProbeLevel.WARN, "DLNA_RTSP", noRtspMsg)
                        stopRtspIfGen(myRtspGen)
                        runCatching {
                            dlnaMonitor.postSoapLogged(
                                ctrlUrl,
                                "urn:schemas-upnp-org:service:AVTransport:1#Stop",
                                STOP_SOAP,
                                "RtspTimeoutStop",
                                connId
                            )
                        }
                        onDone(false, noRtspMsg)
                        return@execute
                    } else if (isMine()) {
                        log(ProbeLevel.OK, "DLNA_RTSP", "Receiver connected to $streamUrl — realtime RTP/H.264 mirror live!")
                    }
                } else if (isRtsp && !playOk) {
                    stopRtspIfGen(myRtspGen)
                    SessionTimeline.state("RTSP_NO_CLIENT", "TV DLNA Play rejected rtsp:// (HTTP ${playReply.status} err=${playReply.errorCode})", connId)
                }

                if (playOk && isMine()) {
                    dlnaMonitor.startMonitoring(
                        targetHost = targetHost,
                        targetPort = 60099,
                        localIp = phoneIp,
                        connId = connId,
                        controlUrlOverride = ctrlUrl,
                        connectionManagerUrlOverride = ir.talk.connectionManagerControlUrl.takeIf { it.isNotBlank() },
                        eventSubUrlOverride = ir.talk.avTransportEventSubUrl.takeIf { it.isNotBlank() },
                        pollIntervalMs = ir.sustain.avTransportPollMs,
                        enableGenaSubscribe = ir.sustain.useGenaSubscribe
                    )
                    if (!isRtsp) {
                        scheduleNoFetchWatchdog(myGen, fetchesBefore, streamUrl, ir.sustain.noFetchTimeoutMs, connId)
                    }
                }
                onDone(
                    playOk,
                    if (playOk) {
                        if (isRtsp) "DLNA Realtime RTSP active ($streamUrl)" else "DLNA Cast active (${ir.pack.container.name})"
                    } else {
                        "Play rejected (HTTP ${playReply.status}, err=${playReply.errorCode ?: "none"})"
                    }
                )
            }
        }.onFailure { t ->
            // The executor rejected the task before it ran, so no server generation was
            // ever acquired on our behalf — force-stopping the shared RTSP listener here
            // could kill a successor's live cast (H-2).
            onDone(false, "DLNA executor unavailable: ${t.message}")
        }
    }

    private fun scheduleNoFetchWatchdog(
        myGen: Long,
        fetchesBefore: Long,
        streamUrl: String,
        timeoutMs: Long,
        connId: Int
    ) {
        val wait = timeoutMs.coerceIn(4_000L, 20_000L)
        runCatching {
            executor.execute {
                var slept = 0L
                while (slept < wait && dlnaGen.get() == myGen && isServerRunning()) {
                    runCatching { Thread.sleep(250L) }
                    slept += 250L
                    if (getClientFetchCount() > fetchesBefore) return@execute
                }
                if (dlnaGen.get() == myGen && isServerRunning() && getClientFetchCount() == fetchesBefore) {
                    SessionTimeline.state("DLNA_NO_FETCH", "Receiver did not fetch $streamUrl within ${wait}ms after Play 200", connId)
                    log(ProbeLevel.WARN, "DLNA_CAST", "Receiver did not fetch $streamUrl within ${wait / 1000}s after Play 200")
                }
            }
        }
    }

    /** Legacy manual / audit DLNA trigger preserved intact. */
    fun pushDlnaTestCast(
        targetHost: String,
        targetPort: Int = 60099,
        mode: String = "hls",
        controlUrlOverride: String? = null,
        onServerGenOwned: ((Long) -> Unit)? = null,
        onDone: (Boolean, String) -> Unit
    ) {
        val myGen = dlnaGen.incrementAndGet()
        val isMine = { dlnaGen.get() == myGen && isServerRunning() }
        runCatching {
            executor.execute {
                val connId = SessionTimeline.nextConnId()
                if (dlnaGen.get() != myGen) {
                    onDone(false, "Superseded by newer DLNA session")
                    return@execute
                }
                val phoneIp = getLocalIpForTarget(targetHost)
                if (phoneIp.isBlank()) {
                    log(ProbeLevel.FAIL, "DLNA_CAST", "Could not determine local phone IP on Wi-Fi link")
                    onDone(false, "No local IP")
                    return@execute
                }
                log(ProbeLevel.INFO, "DLNA_CAST", "URL host $phoneIp picked for target subnet $targetHost")
                // C-1: the generation is read AFTER startServer returns (same-port reuse
                // bumps the lease), recorded for the session's deferred stop, and the
                // server self-stops when the session is superseded right after start.
                val ownedGen = ensureServerRunning(8088)
                onServerGenOwned?.invoke(ownedGen)
                if (!isMine()) {
                    stopServerIfGen(ownedGen)
                    onDone(false, "Stream server failed to start or superseded")
                    return@execute
                }
                if (mode == "hls") {
                    hls.ensureStarted(segmentDurationSec = 2, startSegments = 4, windowSize = 6)
                    hls.waitForLiveStartWindow()
                    if (!isMine()) {
                        stopServerIfGen(ownedGen)
                        onDone(false, "Cast stopped during HLS warm-up")
                        return@execute
                    }
                }

                val tsProfile = when (mode) {
                    MuxProfile.MPEG_TS.modeKey -> MuxProfile.MPEG_TS
                    MuxProfile.MPEG_TS_LIVE.modeKey -> MuxProfile.MPEG_TS_LIVE
                    else -> null
                }
                val path = when {
                    mode == "hls" -> "/live.m3u8"
                    tsProfile != null -> tsProfile.streamPath
                    else -> "/photo.jpg"
                }
                val mime = when {
                    mode == "hls" -> "application/vnd.apple.mpegurl"
                    tsProfile != null -> tsProfile.mimeType
                    else -> "image/jpeg"
                }
                val isPhotoFallback = mode != "hls" && tsProfile == null
                val itemClass = if (isPhotoFallback) "object.item.imageItem.photo" else "object.item.videoItem"
                val dlnaProfile = when {
                    tsProfile != null -> tsProfile.didlProtocolInfo()
                    isPhotoFallback -> "http-get:*:$mime:DLNA.ORG_PN=JPEG_LARGE;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                    else -> "http-get:*:$mime:DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                }
                val resExtraAttrs = tsProfile?.didlResSizeAndDurationAttrs().orEmpty()
                val port = getLocalPort()
                val streamUrl = "http://${com.entropic.cast.probe.hostHeader(phoneIp, port)}$path"
                val safeStreamUrl = xmlEscape(streamUrl)
                val didlStreamUrl = xmlEscape(safeStreamUrl)
                var ctrlUrl = controlUrlOverride?.takeIf { it.isNotBlank() } ?: "http://${com.entropic.cast.probe.hostHeader(targetHost, targetPort)}/AVTransport/control"
                lastResolvedHost = targetHost
                lastResolvedControlUrl = ctrlUrl

                log(ProbeLevel.STEP, "DLNA_CAST", "Initiating DLNA test cast (mode=$mode) -> $ctrlUrl ($streamUrl)")
                val didl = """&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="entropic_1" parentID="0" restricted="1"&gt;&lt;dc:title&gt;EntropicCast Live&lt;/dc:title&gt;&lt;upnp:class&gt;$itemClass&lt;/upnp:class&gt;&lt;res protocolInfo="$dlnaProfile"$resExtraAttrs&gt;$didlStreamUrl&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"""

                val setUriSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><CurrentURI>$safeStreamUrl</CurrentURI><CurrentURIMetaData>$didl</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>"""
                var reply = dlnaMonitor.postSoapLogged(
                    ctrlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                    setUriSoap,
                    "SetAVTransportURI",
                    connId
                )
                if (!reply.ok && (reply.status <= 0 || reply.status == 404) && isMine()) {
                    val fresh = refreshAvTransportUrl(targetHost)
                    if (!fresh.isNullOrBlank()) {
                        ctrlUrl = fresh
                        lastResolvedControlUrl = fresh
                        log(ProbeLevel.OK, "DLNA_REFRESH", "Updated AVTransport URL -> $fresh")
                        reply = dlnaMonitor.postSoapLogged(
                            ctrlUrl,
                            "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                            setUriSoap,
                            "SetAVTransportURI",
                            connId
                        )
                    }
                }
                var uriOk = reply.ok
                var uriAttempt = 1
                while (!uriOk && uriAttempt < 3) {
                    if (!isMine()) {
                        onDone(false, "SetAVTransportURI aborted - superseded")
                        return@execute
                    }
                    log(ProbeLevel.WARN, "SOAP", "SetAVTransportURI attempt $uriAttempt failed - retry ${uriAttempt + 1}/3 in 5s")
                    runCatching { Thread.sleep(5000) }
                    if (!isMine()) {
                        onDone(false, "SetAVTransportURI aborted - cast stopped while retrying")
                        return@execute
                    }
                    uriOk = dlnaMonitor.postSoapLogged(
                        ctrlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                        setUriSoap,
                        "SetAVTransportURI",
                        connId
                    ).ok
                    uriAttempt++
                }
                if (!uriOk) {
                    onDone(false, "SetAVTransportURI failed after $uriAttempt attempt(s)")
                    return@execute
                }
                runCatching { Thread.sleep(300) }
                if (!isMine()) {
                    onDone(false, "Play aborted - cast stopped")
                    return@execute
                }
                val playSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play></s:Body></s:Envelope>"""
                val okPlay = dlnaMonitor.postSoapLogged(
                    ctrlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#Play",
                    playSoap,
                    "Play",
                    connId
                ).ok
                if (okPlay && isMine()) dlnaMonitor.startMonitoring(targetHost, targetPort, phoneIp, connId, ctrlUrl)
                onDone(okPlay, if (okPlay) "DLNA Cast active ($mode)" else "Play command rejected")
            }
        }.onFailure { t ->
            onDone(false, "DLNA executor unavailable: ${t.message}")
        }
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    /** L-23: minimal XML escaping for text interpolated into SOAP bodies (CurrentURI). */
    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    companion object {
        private const val STOP_SOAP = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:Stop></s:Body></s:Envelope>"""
        private const val GET_TRANSPORT_INFO_SOAP = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:GetTransportInfo xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:GetTransportInfo></s:Body></s:Envelope>"""
    }
}
