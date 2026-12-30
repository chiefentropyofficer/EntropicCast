package com.entropic.cast.stream

import android.os.SystemClock
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.capture.ScreenCapturePermission
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.CastPipelineIR
import com.entropic.cast.conduit.CastPipelineIrCompiler
import com.entropic.cast.conduit.CompiledCastAdapter
import com.entropic.cast.conduit.PackContainer
import com.entropic.cast.conduit.SinkGlovebox
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.conduit.TalkProtocol
import com.entropic.cast.diag.AuditRunner
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.AirPlayRtspClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Launches every cast mode through [CastStreamHandler], executing compiled 7-slot
 * [CastPipelineIR] assemblies (as well as preserving legacy manual Debug/Audit paths).
 */
class CastLauncher(
    private val handler: CastStreamHandler,
    private val rtspClient: AirPlayRtspClient,
    private val udpStreamer: AirPlayUdpStreamer,
    private val streamServer: TestStreamServer,
    private val audit: AuditRunner,
    private val onMasterLog: (tag: String, message: String) -> Unit,
    private val onProbeLog: (ProbeLogEntry) -> Unit
) {
    /** Executes a compiled 7-slot [CastPipelineIR] through the single-active-cast mutex. */
    fun startPipeline(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub? = null,
        captureFallback: ScreenCapturePermission? = null,
        onTransientCooldown: ((reason: String, detail: String) -> Unit)? = null,
        onTizenTokenReceived: ((token: String) -> Unit)? = null,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)? = null
    ): Boolean {
        val host = ir.link.targetHost
        return when (ir.talk.protocol) {
            TalkProtocol.AIRPLAY_CLASSIC -> startAirPlay(
                host = host,
                capture = if (ir.video.captureSource == CaptureSource.LIVE_SCREEN) captureFallback else null,
                captureHub = if (ir.video.captureSource == CaptureSource.LIVE_SCREEN) captureHub else null,
                useQ3232Override = ir.pack.useQ3232Timestamps,
                videoProfileOverride = ir.video.airPlayProfile,
                mirrorLatencyMs = ir.sustain.mirrorLatencyMs,
                rtspPort = ir.talk.rtspPort,
                mirrorPort = ir.talk.mirrorPort,
                rtspMaxAttempts = ir.talk.rtspMaxAttempts,
                rtspCooldownMs = ir.talk.rtspCooldownMs,
                heartbeatMs = ir.sustain.heartbeatMs,
                keepAliveMs = ir.sustain.rtspKeepAliveMs,
                queueDepth = ir.send.queueDepth,
                onTransientCooldown = onTransientCooldown,
                onStartOutcome = onStartOutcome
            )
            TalkProtocol.AIRPLAY_DYNAMIC -> startAirPlayDynamic(
                ir = ir,
                capture = if (ir.video.captureSource == CaptureSource.LIVE_SCREEN) captureFallback else null,
                captureHub = if (ir.video.captureSource == CaptureSource.LIVE_SCREEN) captureHub else null,
                onStartOutcome = onStartOutcome
            )
            TalkProtocol.TIZEN_BROWSER_MSE -> startBrowserMsePipeline(
                ir = ir,
                captureHub = captureHub,
                onTizenTokenReceived = onTizenTokenReceived,
                onStartOutcome = onStartOutcome
            )
            TalkProtocol.UPNP_AVTRANSPORT -> {
                val mode = if (ir.pack.container == PackContainer.HLS_LIVE) {
                    CastStreamHandler.Mode.HLS
                } else {
                    CastStreamHandler.Mode.MPEGTS
                }
                startDlnaPipeline(ir, mode, captureHub, onStartOutcome)
            }
        }
    }

    /** Convenience bridge compiling and launching a [CompiledCastAdapter]. */
    fun startAdapter(
        adapter: CompiledCastAdapter,
        host: String,
        glovebox: SinkGlovebox,
        capture: ScreenCapturePermission? = null,
        vec: SinkVector? = null,
        captureHub: ScreenCaptureHub? = null,
        captureSource: CaptureSource = CaptureSource.LIVE_SCREEN,
        onTransientCooldown: ((reason: String, detail: String) -> Unit)? = null,
        onTizenTokenReceived: ((token: String) -> Unit)? = null,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)? = null
    ): Boolean {
        val effectiveVec = vec ?: SinkVector(
            fingerprint = adapter.fingerprint,
            displayLabel = host,
            targetHost = host,
            avTransportControlUrl = adapter.compiledParams["controlUrl"].orEmpty()
        )
        val ir = CastPipelineIrCompiler.compileIr(adapter, effectiveVec, glovebox, captureSource)
        return startPipeline(
            ir = ir,
            captureHub = captureHub,
            captureFallback = capture,
            onTransientCooldown = onTransientCooldown,
            onTizenTokenReceived = onTizenTokenReceived,
            onStartOutcome = onStartOutcome
        )
    }

    /** Legacy manual / debug launcher preserved intact. */
    fun startCast(
        mode: CastStreamHandler.Mode,
        host: String,
        linkInfo: String = "",
        capture: ScreenCapturePermission? = null,
        dlnaControlUrl: String? = null,
        captureHub: ScreenCaptureHub? = null
    ): Boolean = when (mode) {
        CastStreamHandler.Mode.AIRPLAY -> startAirPlay(host, capture, captureHub = captureHub)
        CastStreamHandler.Mode.BROWSER_MSE -> {
            handler.emit(ProbeLevel.INFO, "BROWSER_MSE", "Use ConduitCube on Probe home to launch Tizen Browser MSE")
            false
        }
        CastStreamHandler.Mode.HLS -> startDlna(host, "hls", CastStreamHandler.Mode.HLS, dlnaControlUrl)
        CastStreamHandler.Mode.MPEGTS -> startDlna(host, MuxProfile.MPEG_TS.modeKey, CastStreamHandler.Mode.MPEGTS, dlnaControlUrl)
        CastStreamHandler.Mode.AUDIT -> startAudit(host, linkInfo)
    }

    private fun validateTargetHost(host: String, tag: String): Boolean {
        val h = host.trim()
        if (h.isEmpty() || h == "0.0.0.0" || h == "255.255.255.255" || h.any { it.isWhitespace() }) {
            handler.emit(ProbeLevel.FAIL, tag, "Invalid target IP '$host' — bind or enter the display IP first")
            return false
        }
        return true
    }

    private fun startAirPlay(
        host: String,
        capture: ScreenCapturePermission?,
        captureHub: ScreenCaptureHub? = null,
        useQ3232Override: Boolean? = null,
        videoProfileOverride: AirPlayVideoProfile? = null,
        mirrorLatencyMs: Int = 90,
        rtspPort: Int = 7000,
        mirrorPort: Int = ClassicMirrorClient.MIRROR_PORT,
        rtspMaxAttempts: Int = 3,
        rtspCooldownMs: Long = 5_000L,
        heartbeatMs: Long = 1_000L,
        keepAliveMs: Long = 3_000L,
        queueDepth: Int = 2,
        onTransientCooldown: ((reason: String, detail: String) -> Unit)? = null,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)? = null
    ): Boolean {
        if (!validateTargetHost(host, "AIRPLAY")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.AIRPLAY, "AirPlay start") ?: return false
        val mirrorClient = ClassicMirrorClient(onProbeLog)
        val useQ3232 = useQ3232Override ?: udpStreamer.useQ3232Timestamps
        val videoProfile = videoProfileOverride ?: udpStreamer.videoProfile
        val maxTry = rtspMaxAttempts.coerceIn(1, 5)
        val cooldown = rtspCooldownMs.coerceIn(1_000L, 15_000L)
        Thread({
            var responder: AirPlayTimingResponder? = null
            var mirrorNtp: AirPlayTimingResponder? = null
            var mirror: ClassicMirrorClient.MirrorLink? = null
            try {
                Thread.sleep(350)
                if (!ticket.stillValid) return@Thread
                val bootClock = { SystemClock.elapsedRealtimeNanos() }
                val r = AirPlayTimingResponder(clock = bootClock, onLog = onProbeLog)
                responder = r
                if (!r.start()) {
                    handler.abandon(ticket, "timing/control ports unavailable")
                    onStartOutcome?.invoke(false, "timing/control ports unavailable")
                    return@Thread
                }
                val mn = AirPlayTimingResponder(
                    timingPort = AirPlayPorts.MIRROR_TIMING,
                    controlPort = null,
                    clock = bootClock,
                    onLog = onProbeLog
                )
                mirrorNtp = mn
                if (!mn.start()) {
                    r.stop()
                    handler.abandon(ticket, "mirror NTP port ${AirPlayPorts.MIRROR_TIMING} unavailable")
                    onStartOutcome?.invoke(false, "mirror NTP port unavailable")
                    return@Thread
                }

                val tsMode = if (useQ3232) "q3232" else "bootUs"
                val cfgSummary = "tsMode=$tsMode rtspPort=$rtspPort mirrorPort=$mirrorPort profile=${videoProfile.id}"
                handler.emit(ProbeLevel.INFO, "PHASE_A_CONFIG", cfgSummary)
                onMasterLog("PHASE_A_CONFIG", cfgSummary)

                var res = rtspClient.executeRtspHandshake(host, rtspPort)
                var rtspAttempt = 1
                while (!(res.success && res.serverUdpPort > 0) && rtspAttempt < maxTry && ticket.stillValid) {
                    val isRefused = res.summary.contains("ECONNREFUSED", ignoreCase = true)
                    handler.emit(
                        ProbeLevel.WARN, "AIRPLAY",
                        if (isRefused) {
                            "RTSP port $rtspPort closed (ECONNREFUSED, attempt $rtspAttempt/$maxTry) - retrying in ${cooldown / 1000}s"
                        } else {
                            "RTSP handshake attempt $rtspAttempt refused - retry ${rtspAttempt + 1}/$maxTry in ${cooldown / 1000}s"
                        }
                    )
                    var slept = 0L
                    while (slept < cooldown && ticket.stillValid) {
                        Thread.sleep(100L)
                        slept += 100L
                    }
                    if (!ticket.stillValid) { r.stop(); mn.stop(); return@Thread }
                    res = rtspClient.executeRtspHandshake(host, rtspPort)
                    rtspAttempt++
                }
                onMasterLog("AIRPLAY_RTSP", res.summary)
                if (!(res.success && res.serverUdpPort > 0)) {
                    r.stop(); mn.stop()
                    val isRefused = res.summary.contains("ECONNREFUSED", ignoreCase = true)
                    if (isRefused) {
                        onTransientCooldown?.invoke("ECONNREFUSED_$rtspPort", "after $rtspAttempt attempt(s)")
                    }
                    val failMsg = if (isRefused) {
                        "RTSP port $rtspPort closed (ECONNREFUSED) after $rtspAttempt attempt(s)"
                    } else {
                        "RTSP handshake failed after $rtspAttempt attempt(s): ${res.summary}"
                    }
                    handler.abandon(ticket, failMsg)
                    onStartOutcome?.invoke(false, failMsg)
                    return@Thread
                }
                if (!ticket.stillValid) {
                    r.stop(); mn.stop()
                    return@Thread
                }
                val sessionRef = java.util.concurrent.atomic.AtomicReference<AirPlaySession?>(null)
                val link = mirrorClient.start(host, port = mirrorPort, latencyMs = mirrorLatencyMs) { reason ->
                    sessionRef.get()?.onTransportLost(reason)
                }
                if (link == null) {
                    r.stop(); mn.stop()
                    if (ticket.stillValid) rtspClient.disconnect()
                    handler.abandon(ticket, "classic mirroring link ($mirrorPort) failed")
                    onStartOutcome?.invoke(false, "classic mirroring link ($mirrorPort) failed")
                    return@Thread
                }
                mirror = link
                val session = AirPlaySession(
                    handler = handler,
                    rtsp = rtspClient,
                    udp = udpStreamer,
                    responder = r,
                    mirrorNtp = mn,
                    mirrorClient = mirrorClient,
                    mirror = link,
                    mirrorPort = mirrorPort,
                    useQ3232 = useQ3232,
                    videoProfile = videoProfile,
                    heartbeatMs = heartbeatMs,
                    keepAliveMs = keepAliveMs,
                    queueDepth = queueDepth
                )
                sessionRef.set(session)
                if (!handler.activate(ticket, session)) {
                    mirrorClient.stop(link); r.stop(); mn.stop()
                    if (ticket.stillValid) rtspClient.disconnect()
                    return@Thread
                }
                session.start(host, capture, captureHub)
                onStartOutcome?.invoke(true, "AirPlay mirroring active ($host:$mirrorPort)")
            } catch (t: Throwable) {
                mirrorClient.stop(mirror)
                responder?.stop()
                mirrorNtp?.stop()
                if (ticket.stillValid) rtspClient.disconnect()
                handler.abandon(ticket, "AirPlay start error: ${t.message}")
                onStartOutcome?.invoke(false, "AirPlay start error: ${t.message}")
            }
        }, "airplay-launcher").apply { isDaemon = true; start() }
        return true
    }

    private fun startAirPlayDynamic(
        ir: CastPipelineIR,
        capture: ScreenCapturePermission?,
        captureHub: ScreenCaptureHub?,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)?
    ): Boolean {
        val host = ir.link.targetHost
        if (!validateTargetHost(host, "AIRPLAY_DYN")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.AIRPLAY, "Dynamic AirPlay open-crypto start") ?: return false
        val dynClient = AirPlayDynamicClient(onProbeLog)
        Thread({
            var mirrorNtp: AirPlayTimingResponder? = null
            var mirrorLink: ClassicMirrorClient.MirrorLink? = null
            try {
                Thread.sleep(250)
                if (!ticket.stillValid) return@Thread
                val bootClock = { SystemClock.elapsedRealtimeNanos() }
                val mn = AirPlayTimingResponder(
                    timingPort = AirPlayPorts.MIRROR_TIMING,
                    controlPort = null,
                    clock = bootClock,
                    onLog = onProbeLog
                )
                mirrorNtp = mn
                if (!mn.start()) {
                    handler.abandon(ticket, "mirror NTP port ${AirPlayPorts.MIRROR_TIMING} unavailable")
                    onStartOutcome?.invoke(false, "mirror NTP port unavailable")
                    return@Thread
                }

                val localIp = streamServer.getLocalIpAddressForTarget(host)
                val sessionRef = java.util.concurrent.atomic.AtomicReference<DynamicAirPlaySession?>(null)
                val res = dynClient.connectAndNegotiate(
                    host = host,
                    rtspPort = ir.talk.rtspPort,
                    localIp = localIp,
                    preferHapTransient = ir.talk.airPlayPreferHap,
                    encryptVideo = ir.talk.airPlayEncryptVideo,
                    latencyMs = ir.sustain.mirrorLatencyMs,
                    onDataClosed = { reason -> sessionRef.get()?.onTransportLost(reason) }
                )
                onMasterLog("AIRPLAY_DYN", res.summary)
                if (!res.success || res.mirrorLink == null) {
                    mn.stop()
                    dynClient.disconnect()
                    handler.abandon(ticket, res.summary)
                    onStartOutcome?.invoke(false, res.summary)
                    return@Thread
                }
                mirrorLink = res.mirrorLink
                if (!ticket.stillValid) {
                    runCatching { mirrorLink.socket.close() }
                    mn.stop()
                    dynClient.disconnect()
                    return@Thread
                }
                val session = DynamicAirPlaySession(
                    handler = handler,
                    dynClient = dynClient,
                    udp = udpStreamer,
                    mirrorNtp = mn,
                    mirror = res.mirrorLink,
                    dataPort = res.dataPort,
                    payloadCipher = res.payloadCipher,
                    useQ3232 = ir.pack.useQ3232Timestamps,
                    videoProfile = ir.video.airPlayProfile,
                    heartbeatMs = ir.sustain.heartbeatMs,
                    keepAliveMs = ir.sustain.rtspKeepAliveMs,
                    queueDepth = ir.send.queueDepth
                )
                sessionRef.set(session)
                if (!handler.activate(ticket, session)) {
                    runCatching { mirrorLink.socket.close() }
                    mn.stop()
                    dynClient.disconnect()
                    return@Thread
                }
                session.start(host, capture, captureHub)
                onStartOutcome?.invoke(true, res.summary)
            } catch (t: Throwable) {
                runCatching { mirrorLink?.socket?.close() }
                mirrorNtp?.stop()
                if (ticket.stillValid) dynClient.disconnect()
                handler.abandon(ticket, "Dynamic AirPlay start error: ${t.message}")
                onStartOutcome?.invoke(false, "Dynamic AirPlay start error: ${t.message}")
            }
        }, "airplay-dyn-launcher").apply { isDaemon = true; start() }
        return true
    }

    private fun startBrowserMsePipeline(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub?,
        onTizenTokenReceived: ((token: String) -> Unit)?,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)?
    ): Boolean {
        val host = ir.link.targetHost
        if (!validateTargetHost(host, "BROWSER_MSE")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.BROWSER_MSE, "Browser MSE mirror start") ?: return false
        Thread({
            try {
                Thread.sleep(250)
                if (!ticket.stillValid) return@Thread
                val prepared = streamServer.prepareBrowserMseServer(ir, captureHub)
                if (prepared == null) {
                    val msg = "Could not start local HTTP/WS server for Browser MSE"
                    handler.abandon(ticket, msg)
                    onStartOutcome?.invoke(false, msg)
                    return@Thread
                }
                val (castUrl, serverGen) = prepared
                val session = BrowserMseSession(
                    server = streamServer,
                    targetHost = host,
                    useTls8002 = ir.talk.tizenTokenAuth,
                    initialToken = ir.talk.tizenAuthToken,
                    serverGen = serverGen,
                    onProbeLog = onProbeLog
                )
                if (!handler.activate(ticket, session)) {
                    streamServer.stopServerIfGen(serverGen)
                    return@Thread
                }
                handler.emit(ProbeLevel.INFO, "BROWSER_MSE", "Mirror page ready at $castUrl")
                val res = SamsungTizenLauncher.launchBrowser(
                    host = host,
                    castUrl = castUrl,
                    useTls8002 = ir.talk.tizenTokenAuth,
                    savedToken = ir.talk.tizenAuthToken,
                    isStillValid = { !session.wasKilled() },
                    onTokenReceived = { tok ->
                        session.updateToken(tok)
                        onTizenTokenReceived?.invoke(tok)
                    },
                    onLog = onProbeLog
                )
                if (session.wasKilled()) return@Thread
                if (res.ok) {
                    session.markBrowserLaunched()
                    handler.emit(ProbeLevel.OK, "BROWSER_MSE", res.detail)
                    onMasterLog("BROWSER_MSE", res.detail)
                    onStartOutcome?.invoke(true, res.detail)
                } else {
                    handler.emit(ProbeLevel.WARN, "BROWSER_MSE", "${res.detail} (server stays up at $castUrl)")
                    onMasterLog("BROWSER_MSE", res.detail)
                    onStartOutcome?.invoke(false, res.detail)
                }
            } catch (t: Throwable) {
                handler.abandon(ticket, "Browser MSE start error: ${t.message}")
                onStartOutcome?.invoke(false, "Browser MSE start error: ${t.message}")
            }
        }, "browser-mse-launcher").apply { isDaemon = true; start() }
        return true
    }

    private fun startDlnaPipeline(
        ir: CastPipelineIR,
        mode: CastStreamHandler.Mode,
        captureHub: ScreenCaptureHub?,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)?
    ): Boolean {
        val host = ir.link.targetHost
        if (!validateTargetHost(host, "CAST")) return false
        val ticket = handler.beginStart(mode, "${mode.label} pipeline start") ?: return false
        Thread({
            try {
                Thread.sleep(300)
                if (!ticket.stillValid) return@Thread
                val ctrlUrl = ir.talk.avTransportControlUrl.takeIf { it.isNotBlank() }
                val session = DlnaSession(mode, streamServer, host, ctrlUrl)
                if (!handler.activate(ticket, session)) return@Thread
                session.startPipeline(ir, captureHub) { ok, msg ->
                    if (session.wasKilled()) return@startPipeline
                    handler.emit(if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg)
                    onMasterLog(if (mode == CastStreamHandler.Mode.HLS) "DLNA_HLS" else "DLNA_MPEGTS", msg)
                    onStartOutcome?.invoke(ok, msg)
                    if (!ok) handler.stopMode(mode, "cast start failed: $msg")
                }
            } catch (t: Throwable) {
                handler.abandon(ticket, "${mode.label} start error: ${t.message}")
                onStartOutcome?.invoke(false, "${mode.label} start error: ${t.message}")
            }
        }, "dlna-pipeline-launcher").apply { isDaemon = true; start() }
        return true
    }

    private fun startDlna(
        host: String,
        modeKey: String,
        mode: CastStreamHandler.Mode,
        controlUrlOverride: String? = null
    ): Boolean {
        if (!validateTargetHost(host, "CAST")) return false
        val ticket = handler.beginStart(mode, "${mode.label} start") ?: return false
        Thread({
            try {
                Thread.sleep(400)
                if (!ticket.stillValid) return@Thread
                val session = DlnaSession(mode, streamServer, host, controlUrlOverride)
                if (!handler.activate(ticket, session)) return@Thread
                session.start(modeKey) { ok, msg ->
                    if (session.wasKilled()) return@start
                    handler.emit(if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg)
                    onMasterLog(if (modeKey == "hls") "DLNA_HLS" else "DLNA_MPEGTS", msg)
                    if (!ok) handler.stopMode(mode, "cast start failed")
                }
            } catch (t: Throwable) {
                handler.abandon(ticket, "${mode.label} start error: ${t.message}")
            }
        }, "dlna-launcher").apply { isDaemon = true; start() }
        return true
    }

    private fun startAudit(host: String, linkInfo: String): Boolean {
        if (!validateTargetHost(host, "AUDIT")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.AUDIT, "audit run") ?: return false
        Thread({
            try {
                Thread.sleep(600)
                if (!ticket.stillValid) return@Thread
                val session = AuditSession(audit)
                if (!handler.activate(ticket, session)) return@Thread
                audit.run(host, linkInfo)
                if (!audit.isBusy()) handler.stopMode(CastStreamHandler.Mode.AUDIT, "audit refused to start (busy or empty target)")
            } catch (t: Throwable) {
                handler.abandon(ticket, "audit start error: ${t.message}")
            }
        }, "audit-launcher").apply { isDaemon = true; start() }
        return true
    }
}

private class AirPlaySession(
    private val handler: CastStreamHandler,
    private val rtsp: AirPlayRtspClient,
    private val udp: AirPlayUdpStreamer,
    private val responder: AirPlayTimingResponder?,
    private val mirrorNtp: AirPlayTimingResponder,
    private val mirrorClient: ClassicMirrorClient,
    private val mirror: ClassicMirrorClient.MirrorLink,
    private val mirrorPort: Int = ClassicMirrorClient.MIRROR_PORT,
    private val useQ3232: Boolean = false,
    private val videoProfile: AirPlayVideoProfile = AirPlayVideoProfile.DEFAULT_720P,
    private val heartbeatMs: Long = 1_000L,
    private val keepAliveMs: Long = 3_000L,
    private val queueDepth: Int = 2
) : CastStreamHandler.ManagedStream {
    override val mode = CastStreamHandler.Mode.AIRPLAY
    private val sessionLock = Any()
    private val killed = AtomicBoolean(false)
    private var udpStarted = false
    private val mirrorClosed = AtomicBoolean(false)
    private val abortSent = AtomicBoolean(false)
    @Volatile private var lastStopReason: String = "session_ended"
    @Volatile private var watchdogThread: Thread? = null

    private fun closeMirrorOnly() {
        if (mirrorClosed.compareAndSet(false, true)) {
            mirrorClient.stop(mirror)
        }
    }

    private fun closeMirrorOnce() {
        closeMirrorOnly()
        sendAbortOnce(lastStopReason)
    }

    private fun sendAbortOnce(reason: String) {
        if (abortSent.compareAndSet(false, true)) {
            handler.emit(ProbeLevel.INFO, "ABORT", "Fail-safe abort -> receiver ($mode, reason=$reason)")
            rtsp.disconnect()
            responder?.stop()
            mirrorNtp.stop()
        }
    }

    fun onTransportLost(reason: String) {
        if (killed.get()) return
        lastStopReason = reason
        handler.emit(ProbeLevel.FAIL, "AIRPLAY", "Transport ended: $reason - stopping session")
        handler.stopMode(mode, reason)
    }

    fun start(host: String, capture: ScreenCapturePermission?, captureHub: ScreenCaptureHub?) {
        val shouldStart = synchronized(sessionLock) {
            if (killed.get() || udpStarted) {
                false
            } else {
                udpStarted = true
                udp.startStreaming(
                    host = host,
                    port = mirrorPort,
                    mirror = mirror,
                    capture = capture,
                    useQ3232Override = useQ3232,
                    videoProfileOverride = videoProfile,
                    onCloseTransport = ::closeMirrorOnly,
                    onStopped = { reason ->
                        lastStopReason = reason
                        closeMirrorOnce()
                        if (!killed.get()) {
                            handler.emit(ProbeLevel.INFO, "AIRPLAY", "Video stream stopped ($reason) - cleaning up session")
                            handler.stopMode(mode, "video stopped: $reason")
                        }
                    },
                    captureHub = captureHub,
                    heartbeatMs = heartbeatMs,
                    queueDepth = queueDepth
                )
                true
            }
        }
        if (!shouldStart) {
            if (killed.get()) closeMirrorOnce()
            return
        }
        val sleepKa = keepAliveMs.coerceIn(1_000L, 10_000L)
        val wt = Thread({
            while (udp.isRunning() && rtsp.isConnected() && !killed.get()) {
                try {
                    Thread.sleep(sleepKa)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (killed.get()) return@Thread
                if (!udp.isRunning()) {
                    handler.stopMode(mode, "AirPlay video streamer exited")
                    return@Thread
                }
                if (rtsp.isConnected() && !rtsp.sendKeepAlive()) {
                    if (!killed.get()) {
                        handler.emit(ProbeLevel.FAIL, "AIRPLAY", "Control link lost - AirPlay session stopped")
                        handler.stopMode(mode, "AirPlay control link lost")
                    }
                    return@Thread
                }
            }
            if (!killed.get()) {
                handler.stopMode(mode, "AirPlay session ended")
            }
        }, "airplay-watchdog").apply { isDaemon = true }
        val startWatchdog = synchronized(sessionLock) {
            if (killed.get()) {
                false
            } else {
                watchdogThread = wt
                true
            }
        }
        if (startWatchdog) wt.start()
    }

    override fun stop() {
        val shouldCloseNow: Boolean
        val wt: Thread?
        synchronized(sessionLock) {
            killed.set(true)
            wt = watchdogThread
            watchdogThread = null
            udp.stopStreaming()
            shouldCloseNow = !udpStarted
        }
        wt?.interrupt()
        if (shouldCloseNow) {
            closeMirrorOnce()
        }
    }

    override fun sendAbortToReceiver(reason: String) {
        lastStopReason = reason
        if (mirrorClosed.get()) {
            sendAbortOnce(reason)
        }
    }

    override fun isAlive() = !killed.get() && (udp.isRunning() || rtsp.isConnected())
}

private class DynamicAirPlaySession(
    private val handler: CastStreamHandler,
    private val dynClient: AirPlayDynamicClient,
    private val udp: AirPlayUdpStreamer,
    private val mirrorNtp: AirPlayTimingResponder,
    private val mirror: ClassicMirrorClient.MirrorLink,
    private val dataPort: Int,
    private val payloadCipher: ((ByteArray, Int, Int) -> Unit)?,
    private val useQ3232: Boolean = false,
    private val videoProfile: AirPlayVideoProfile = AirPlayVideoProfile.DEFAULT_1080P,
    private val heartbeatMs: Long = 1_000L,
    private val keepAliveMs: Long = 2_000L,
    private val queueDepth: Int = 2
) : CastStreamHandler.ManagedStream {
    override val mode = CastStreamHandler.Mode.AIRPLAY
    private val sessionLock = Any()
    private val killed = AtomicBoolean(false)
    private var udpStarted = false
    private val mirrorClosed = AtomicBoolean(false)
    private val abortSent = AtomicBoolean(false)
    @Volatile private var lastStopReason: String = "session_ended"
    @Volatile private var watchdogThread: Thread? = null

    private fun closeMirrorOnly() {
        if (mirrorClosed.compareAndSet(false, true)) {
            runCatching { mirror.socket.close() }
        }
    }

    private fun closeMirrorOnce() {
        closeMirrorOnly()
        sendAbortOnce(lastStopReason)
    }

    private fun sendAbortOnce(reason: String) {
        if (abortSent.compareAndSet(false, true)) {
            handler.emit(ProbeLevel.INFO, "ABORT", "Fail-safe abort -> dynamic AirPlay receiver (reason=$reason)")
            dynClient.disconnect()
            mirrorNtp.stop()
        }
    }

    fun onTransportLost(reason: String) {
        if (killed.get()) return
        lastStopReason = reason
        handler.emit(ProbeLevel.FAIL, "AIRPLAY_DYN", "Transport ended: $reason - stopping session")
        handler.stopMode(mode, reason)
    }

    fun start(host: String, capture: ScreenCapturePermission?, captureHub: ScreenCaptureHub?) {
        val shouldStart = synchronized(sessionLock) {
            if (killed.get() || udpStarted) {
                false
            } else {
                udpStarted = true
                udp.startStreaming(
                    host = host,
                    port = dataPort,
                    mirror = mirror,
                    capture = capture,
                    useQ3232Override = useQ3232,
                    videoProfileOverride = videoProfile,
                    onCloseTransport = ::closeMirrorOnly,
                    onStopped = { reason ->
                        lastStopReason = reason
                        closeMirrorOnce()
                        if (!killed.get()) {
                            handler.emit(ProbeLevel.INFO, "AIRPLAY_DYN", "Dynamic AirPlay video stopped ($reason)")
                            handler.stopMode(mode, "video stopped: $reason")
                        }
                    },
                    captureHub = captureHub,
                    heartbeatMs = heartbeatMs,
                    queueDepth = queueDepth,
                    payloadCipher = payloadCipher
                )
                true
            }
        }
        if (!shouldStart) {
            if (killed.get()) closeMirrorOnce()
            return
        }
        val sleepKa = keepAliveMs.coerceIn(1_000L, 10_000L)
        val wt = Thread({
            while (udp.isRunning() && dynClient.isConnected() && !killed.get()) {
                try {
                    Thread.sleep(sleepKa)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (killed.get()) return@Thread
                if (!udp.isRunning()) {
                    handler.stopMode(mode, "Dynamic AirPlay video exited")
                    return@Thread
                }
                if (dynClient.isConnected() && !dynClient.sendKeepAlive()) {
                    if (!killed.get()) {
                        handler.emit(ProbeLevel.FAIL, "AIRPLAY_DYN", "Control link lost - Dynamic AirPlay stopped")
                        handler.stopMode(mode, "Dynamic AirPlay control link lost")
                    }
                    return@Thread
                }
            }
            if (!killed.get()) {
                handler.stopMode(mode, "Dynamic AirPlay session ended")
            }
        }, "airplay-dyn-watchdog").apply { isDaemon = true }
        val startWatchdog = synchronized(sessionLock) {
            if (killed.get()) false else {
                watchdogThread = wt
                true
            }
        }
        if (startWatchdog) wt.start()
    }

    override fun stop() {
        val shouldCloseNow: Boolean
        val wt: Thread?
        synchronized(sessionLock) {
            killed.set(true)
            wt = watchdogThread
            watchdogThread = null
            udp.stopStreaming()
            shouldCloseNow = !udpStarted
        }
        wt?.interrupt()
        if (shouldCloseNow) {
            closeMirrorOnce()
        }
    }

    override fun sendAbortToReceiver(reason: String) {
        lastStopReason = reason
        if (mirrorClosed.get()) {
            sendAbortOnce(reason)
        }
    }

    override fun isAlive() = !killed.get() && (udp.isRunning() || dynClient.isConnected())
}

private class DlnaSession(
    override val mode: CastStreamHandler.Mode,
    private val server: TestStreamServer,
    private val targetHost: String,
    private val controlUrlOverride: String? = null
) : CastStreamHandler.ManagedStream {
    private val killed = AtomicBoolean(false)
    private val abortSent = AtomicBoolean(false)
    private val startDeadlineMs = System.currentTimeMillis() + START_GRACE_MS

    fun wasKilled(): Boolean = killed.get()

    fun startPipeline(ir: CastPipelineIR, captureHub: ScreenCaptureHub?, onDone: (Boolean, String) -> Unit) {
        if (killed.get()) return
        server.pushPipelineCast(ir, captureHub, onDone)
    }

    fun start(modeKey: String, onDone: (Boolean, String) -> Unit) {
        if (killed.get()) return
        server.pushDlnaTestCast(targetHost, mode = modeKey, controlUrlOverride = controlUrlOverride, onDone = onDone)
    }

    override fun stop() {
        if (!killed.compareAndSet(false, true)) return
        val stopGen = server.currentServerGen()
        server.stopDlnaMonitoringOnly()
        val doStopSoap = abortSent.compareAndSet(false, true)
        // Send UPnP AVTransport#Stop FIRST while the HTTP socket is still alive so TVs like Samsung Tizen
        // exit cleanly to STOPPED instead of seeing a mid-stream TCP RST ("Check your Network Information").
        Thread({
            if (doStopSoap) {
                runCatching { server.sendDlnaStopSync(targetHost, controlUrlOverride = controlUrlOverride) }
                runCatching { Thread.sleep(120L) }
            }
            server.stopServerIfGen(stopGen)
        }, "dlna-graceful-stop").apply { isDaemon = true; start() }
    }

    override fun sendAbortToReceiver(reason: String) {
        if (abortSent.compareAndSet(false, true)) {
            server.sendDlnaStop(targetHost, controlUrlOverride = controlUrlOverride)
        }
    }

    override fun isAlive(): Boolean =
        !killed.get() && (server.isRunning() || System.currentTimeMillis() < startDeadlineMs)

    companion object {
        private const val START_GRACE_MS = 5000L
    }
}

private class BrowserMseSession(
    private val server: TestStreamServer,
    private val targetHost: String,
    private val useTls8002: Boolean,
    initialToken: String,
    private val serverGen: Long,
    private val onProbeLog: (ProbeLogEntry) -> Unit
) : CastStreamHandler.ManagedStream {
    override val mode = CastStreamHandler.Mode.BROWSER_MSE
    private val killed = AtomicBoolean(false)
    private val abortSent = AtomicBoolean(false)
    private val browserLaunched = AtomicBoolean(false)
    @Volatile private var activeToken: String = initialToken

    fun wasKilled(): Boolean = killed.get()

    fun updateToken(token: String) {
        if (token.isNotBlank()) activeToken = token
    }

    fun markBrowserLaunched() {
        browserLaunched.set(true)
    }

    override fun stop() {
        if (!killed.compareAndSet(false, true)) return
        val shouldExitBrowser = browserLaunched.get() && abortSent.compareAndSet(false, true)
        val tok = activeToken
        Thread({
            if (shouldExitBrowser) {
                runCatching { SamsungTizenLauncher.closeBrowser(targetHost, useTls8002, tok, onProbeLog) }
            }
            server.stopServerIfGen(serverGen)
        }, "tizen-graceful-stop").apply { isDaemon = true; start() }
    }

    override fun sendAbortToReceiver(reason: String) {
        if (browserLaunched.get() && abortSent.compareAndSet(false, true)) {
            val tok = activeToken
            Thread({
                runCatching { SamsungTizenLauncher.closeBrowser(targetHost, useTls8002, tok, onProbeLog) }
            }, "tizen-abort").apply { isDaemon = true; start() }
        }
    }

    override fun isAlive(): Boolean = !killed.get() && server.isRunning()
}

private class AuditSession(private val audit: AuditRunner) : CastStreamHandler.ManagedStream {
    override val mode = CastStreamHandler.Mode.AUDIT
    override fun stop() = audit.requestStop()
    override fun isAlive() = audit.isBusy()
}
