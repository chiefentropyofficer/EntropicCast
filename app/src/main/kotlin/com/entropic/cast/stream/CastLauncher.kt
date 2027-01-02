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
 * Launches every cast mode through [CastStreamHandler], executing compiled 8-slot
 * [CastPipelineIR] assemblies via composable [ConduitSession] / [ControlDriver] pairs
 * (plus native AirPlay Classic/Dynamic, OpenScreen Cast Streaming `0F5096E8`, and UPnP DLNA).
 */
class CastLauncher(
    private val handler: CastStreamHandler,
    private val rtspClient: AirPlayRtspClient,
    private val udpStreamer: AirPlayUdpStreamer,
    private val streamServer: TestStreamServer,
    private val audit: AuditRunner,
    private val onMasterLog: (tag: String, message: String) -> Unit,
    private val onProbeLog: (ProbeLogEntry) -> Unit,
    // R4-10: bound-Wi-Fi Network provider for launch-lane control fetches (Roku ECP
    // POST / channel query / Home exit). Null (default) keeps the legacy process-bind
    // behavior; when supplied, the launch path no longer depends on the process bind
    // surviving (which fails silently without a resolvable network), the same H-3
    // discipline the probe layer already enforces.
    private val wifiNetworkProvider: (() -> android.net.Network?)? = null
) {
    private fun launchWifiNetwork(): android.net.Network? = runCatching { wifiNetworkProvider?.invoke() }.getOrElse { t ->
        // R5-11: a provider failure used to fall back to the (possibly VPN-tunneled)
        // default route with zero diagnostic — the exact mis-route R4-10 exists to
        // prevent, undetected. Log it; the legit null case (no Wi-Fi found) stays
        // silent because it is the documented legacy fallback.
        onProbeLog(
            ProbeLogEntry(
                System.currentTimeMillis(), ProbeLevel.WARN, "ROKU_ECP",
                "Wi-Fi network lookup failed (${t.message}); launch request uses the default route"
            )
        )
        null
    }
    /** Executes a compiled 8-slot [CastPipelineIR] through the single-active-cast mutex. */
    fun startPipeline(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub? = null,
        captureFallback: ScreenCapturePermission? = null,
        onTransientCooldown: ((reason: String, detail: String) -> Unit)? = null,
        onTizenTokenReceived: ((token: String) -> Unit)? = null,
        onWebOsClientKeyReceived: ((key: String) -> Unit)? = null,
        onBrowserUrlReady: ((url: String, title: String) -> Unit)? = null,
        onOpenMiracastSettings: (() -> Unit)? = null,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)? = null
    ): Boolean {
        val host = ir.link.targetHost
        return when (ir.talk.protocol) {
            TalkProtocol.GOOGLE_CAST_STREAMING -> startCastStreamingPipeline(
                ir = ir,
                captureHub = captureHub,
                onStartOutcome = onStartOutcome
            )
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
            TalkProtocol.TIZEN_BROWSER_MSE -> {
                val activeToken = java.util.concurrent.atomic.AtomicReference(ir.talk.tizenAuthToken)
                val driver = object : ControlDriver {
                    override val mode = CastStreamHandler.Mode.BROWSER_MSE
                    override val tag = "BROWSER_MSE"
                    override fun open(streamUrl: String, isStillValid: () -> Boolean): Pair<Boolean, String> {
                        val res = SamsungTizenLauncher.launchBrowser(
                            host = host,
                            castUrl = streamUrl,
                            useTls8002 = ir.talk.tizenTokenAuth,
                            savedToken = activeToken.get(),
                            isStillValid = isStillValid,
                            onTokenReceived = { tok ->
                                if (tok.isNotBlank()) activeToken.set(tok)
                                onTizenTokenReceived?.invoke(tok)
                            },
                            onLog = onProbeLog
                        )
                        return res.ok to res.detail
                    }
                    override fun close() {
                        SamsungTizenLauncher.closeBrowser(host, ir.talk.tizenTokenAuth, activeToken.get(), onProbeLog)
                    }
                }
                startUrlDrivenPipeline(ir, captureHub, isBrowserSurface = true, driver = driver, onStartOutcome = onStartOutcome)
            }
            TalkProtocol.LG_WEBOS_SSAP -> {
                val activeKey = java.util.concurrent.atomic.AtomicReference(ir.talk.webOsClientKey)
                val usedTls = java.util.concurrent.atomic.AtomicBoolean(ir.talk.webOsPreferTls)
                val driver = object : ControlDriver {
                    override val mode = CastStreamHandler.Mode.WEBOS
                    override val tag = "WEBOS"
                    override fun open(streamUrl: String, isStillValid: () -> Boolean): Pair<Boolean, String> {
                        val res = LgWebOsLauncher.launchBrowser(
                            host = host,
                            castUrl = streamUrl,
                            savedClientKey = activeKey.get(),
                            preferTls = usedTls.get(),
                            isStillValid = isStillValid,
                            onClientKeyReceived = { key ->
                                if (key.isNotBlank()) activeKey.set(key)
                                onWebOsClientKeyReceived?.invoke(key)
                            },
                            onLog = onProbeLog
                        )
                        usedTls.set(res.usedTls)
                        return res.ok to res.detail
                    }
                    override fun close() {
                        LgWebOsLauncher.closeBrowser(host, activeKey.get(), usedTls.get(), onProbeLog)
                    }
                }
                startUrlDrivenPipeline(ir, captureHub, isBrowserSurface = true, driver = driver, onStartOutcome = onStartOutcome)
            }
            TalkProtocol.HISENSE_VIDAA_MQTT -> {
                val driver = object : ControlDriver {
                    override val mode = CastStreamHandler.Mode.VIDAA
                    override val tag = "VIDAA"
                    override fun open(streamUrl: String, isStillValid: () -> Boolean): Pair<Boolean, String> {
                        val res = HisenseVidaaLauncher.launchBrowser(host, streamUrl, onLog = onProbeLog)
                        return res.ok to res.detail
                    }
                    override fun close() {
                        HisenseVidaaLauncher.closeBrowser(host, onLog = onProbeLog)
                    }
                }
                startUrlDrivenPipeline(ir, captureHub, isBrowserSurface = true, driver = driver, onStartOutcome = onStartOutcome)
            }
            TalkProtocol.GOOGLE_CAST_V2 -> {
                val castClient = GoogleCastClient(onProbeLog)
                val isBrowserSurface = ir.pack.container == PackContainer.DIRECT_FRAME_WS ||
                    ir.pack.container == PackContainer.FMP4_WS_MSE ||
                    ir.pack.container == PackContainer.MJPEG_LIVE
                val driver = object : ControlDriver {
                    override val mode = CastStreamHandler.Mode.GOOGLE_CAST
                    override val tag = "CAST_V2"
                    override fun open(streamUrl: String, isStillValid: () -> Boolean): Pair<Boolean, String> {
                        val outcome = if (isBrowserSurface) {
                            val appId = ir.talk.castAppId.ifBlank { CastV2Protocol.APP_DASHCAST }
                            handler.emit(ProbeLevel.STEP, "CAST_V2", "Launching Cast Web Receiver ($appId) -> $streamUrl")
                            castClient.launchWebUrl(host, streamUrl, appId = appId, isStillValid = isStillValid)
                        } else {
                            handler.emit(ProbeLevel.STEP, "CAST_V2", "Launching Default Media Receiver (CC1AD845) -> $streamUrl (${ir.pack.mimeType})")
                            castClient.launchDefaultMedia(
                                host = host,
                                streamUrl = streamUrl,
                                contentType = ir.pack.mimeType,
                                isHlsTs = ir.pack.container == PackContainer.HLS_LIVE,
                                isStillValid = isStillValid
                            )
                        }
                        return outcome.ok to outcome.detail
                    }
                    override fun close() {
                        castClient.disconnect(stopApp = true)
                    }
                    override fun isControlAlive(): Boolean = castClient.isConnected()
                }
                startUrlDrivenPipeline(ir, captureHub, isBrowserSurface = isBrowserSurface, driver = driver, onStartOutcome = onStartOutcome)
            }
            TalkProtocol.ROKU_ECP -> {
                val chList = ir.talk.rokuChannelId.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
                val driver = object : ControlDriver {
                    override val mode = CastStreamHandler.Mode.ROKU
                    override val tag = "ROKU_ECP"
                    override fun open(streamUrl: String, isStillValid: () -> Boolean): Pair<Boolean, String> {
                        val res = RokuEcpLauncher.launchStream(host, streamUrl, preferredChannelIds = chList, onLog = onProbeLog, wifiNetwork = launchWifiNetwork())
                        return res.ok to res.detail
                    }
                    override fun close() {
                        RokuEcpLauncher.sendHomeExit(host, onLog = onProbeLog, wifiNetwork = launchWifiNetwork())
                    }
                }
                startUrlDrivenPipeline(ir, captureHub, isBrowserSurface = false, driver = driver, onStartOutcome = onStartOutcome)
            }
            TalkProtocol.UNIVERSAL_BROWSER_QR -> {
                val driver = object : ControlDriver {
                    override val mode = CastStreamHandler.Mode.UNIVERSAL_BROWSER
                    override val tag = "UNIVERSAL_QR"
                    override fun open(streamUrl: String, isStillValid: () -> Boolean): Pair<Boolean, String> {
                        val msg = "Open $streamUrl on any TV, Fire Stick Silk, or PC browser (MJPEG fallback: ${streamUrl.substringBeforeLast('/')}/live.mjpeg)"
                        onBrowserUrlReady?.invoke(streamUrl, "Universal Browser Mirror")
                        return true to msg
                    }
                    override fun close() {}
                }
                startUrlDrivenPipeline(ir, captureHub, isBrowserSurface = true, driver = driver, requireTargetHost = false, onStartOutcome = onStartOutcome)
            }
            TalkProtocol.MIRACAST_OS_HANDOFF -> {
                handler.stopAll("opening Android OS Wireless Display")
                handler.emit(ProbeLevel.OK, "MIRACAST", "Opening Android OS Wireless Display / Miracast settings...")
                onMasterLog("MIRACAST", "Handed off to Android OS Cast Settings (Miracast / WFD)")
                onOpenMiracastSettings?.invoke()
                onStartOutcome?.invoke(true, "Opened Android Wireless Display settings")
                true
            }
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
        onWebOsClientKeyReceived: ((key: String) -> Unit)? = null,
        onBrowserUrlReady: ((url: String, title: String) -> Unit)? = null,
        onOpenMiracastSettings: (() -> Unit)? = null,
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
            onWebOsClientKeyReceived = onWebOsClientKeyReceived,
            onBrowserUrlReady = onBrowserUrlReady,
            onOpenMiracastSettings = onOpenMiracastSettings,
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
        CastStreamHandler.Mode.GOOGLE_CAST,
        CastStreamHandler.Mode.BROWSER_MSE,
        CastStreamHandler.Mode.WEBOS,
        CastStreamHandler.Mode.VIDAA,
        CastStreamHandler.Mode.ROKU,
        CastStreamHandler.Mode.UNIVERSAL_BROWSER,
        CastStreamHandler.Mode.MIRACAST_OS -> {
            handler.emit(ProbeLevel.INFO, mode.name, "Use ConduitCube on Probe home to launch ${mode.label}")
            false
        }
        CastStreamHandler.Mode.HLS -> startDlna(host, "hls", CastStreamHandler.Mode.HLS, dlnaControlUrl)
        CastStreamHandler.Mode.MPEGTS -> startDlna(host, MuxProfile.MPEG_TS.modeKey, CastStreamHandler.Mode.MPEGTS, dlnaControlUrl)
        CastStreamHandler.Mode.AUDIT -> startAudit(host, linkInfo, dlnaControlUrl)
    }

    private fun validateTargetHost(host: String, tag: String): Boolean {
        val h = host.trim()
        if (h.isEmpty() || h == "0.0.0.0" || h == "255.255.255.255" || h.any { it.isWhitespace() }) {
            handler.emit(ProbeLevel.FAIL, tag, "Invalid target IP '$host' — bind or enter the display IP first")
            return false
        }
        return true
    }

    /** Unified launcher for ALL URL-driven Control Drivers (Tizen, webOS, VIDAA, Cast v2 Web/Media, Roku, Universal QR). */
    private fun startUrlDrivenPipeline(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub?,
        isBrowserSurface: Boolean,
        driver: ControlDriver,
        requireTargetHost: Boolean = true,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)?
    ): Boolean {
        val host = ir.link.targetHost
        if (requireTargetHost && !validateTargetHost(host, driver.tag)) return false
        val ticket = handler.beginStart(driver.mode, "${driver.mode.label} start") ?: return false
        Thread({
            var serverGen = -1L
            var activated = false
            try {
                Thread.sleep(200)
                if (!ticket.stillValid) return@Thread
                val prepared = if (isBrowserSurface) {
                    streamServer.prepareBrowserMseServer(ir, captureHub)
                } else {
                    streamServer.prepareMediaPullServer(ir, captureHub)
                }
                if (prepared == null) {
                    val msg = "Could not start local LAN stream server for ${driver.mode.label}"
                    handler.abandon(ticket, msg)
                    onStartOutcome?.invoke(false, msg)
                    return@Thread
                }
                val (streamUrl, gen) = prepared
                serverGen = gen
                val session = ConduitSession(streamServer, driver, gen)
                if (!handler.activate(ticket, session)) {
                    streamServer.stopServerIfGen(gen)
                    return@Thread
                }
                activated = true
                handler.emit(ProbeLevel.INFO, driver.tag, "Local stream ready at $streamUrl")
                // Low-6: claim the launch under the session's launch-decision lock BEFORE
                // opening the TV control channel — if a concurrent stop() already decided
                // the control-channel close, this aborts without ever touching the
                // receiver (the stop side owns the close decision).
                if (!session.tryMarkLaunched()) return@Thread
                val (ok, detail) = driver.open(streamUrl) { !session.wasKilled() }
                if (session.wasKilled()) {
                    // ConduitSession.stop() already owns driver.close() once tryMarkLaunched() returned true.
                    return@Thread
                }
                onMasterLog(driver.tag, detail)
                if (ok) {
                    handler.emit(ProbeLevel.OK, driver.tag, detail)
                    onStartOutcome?.invoke(true, detail)
                } else {
                    handler.emit(ProbeLevel.FAIL, driver.tag, detail)
                    handler.stopMode(driver.mode, "${driver.tag} launch failed: $detail")
                    onStartOutcome?.invoke(false, detail)
                }
            } catch (t: Throwable) {
                val msg = "${driver.mode.label} start error: ${t.message}"
                if (activated) {
                    handler.stopMode(driver.mode, msg)
                } else {
                    handler.abandon(ticket, msg)
                }
                runCatching { driver.close() }
                if (serverGen >= 0L) streamServer.stopServerIfGen(serverGen)
                onStartOutcome?.invoke(false, msg)
            }
        }, "conduit-${driver.tag.lowercase()}").apply { isDaemon = true; start() }
        return true
    }

    /** Native OpenScreen Google Cast Streaming (`0F5096E8`) UDP AES-128-CTR RTP launcher. */
    private fun startCastStreamingPipeline(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub?,
        onStartOutcome: ((ok: Boolean, detail: String) -> Unit)?
    ): Boolean {
        val host = ir.link.targetHost
        if (!validateTargetHost(host, "CAST_RTP")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.GOOGLE_CAST, "Cast Streaming 0F5096E8 start") ?: return false
        val engine = CastStreamingEngine(onProbeLog)
        Thread({
            var activated = false
            try {
                Thread.sleep(200)
                if (!ticket.stillValid) return@Thread
                val session = CastStreamingSession(engine, handler)
                if (!handler.activate(ticket, session)) return@Thread
                activated = true
                val (ok, detail) = engine.start(
                    ir = ir,
                    captureHub = captureHub,
                    drawPattern = { c, w, h, seq, p -> streamServer.drawTestPattern(c, w, h, seq, p) },
                    isStillValid = { !session.wasKilled() },
                    onEnded = { reason ->
                        if (!session.wasKilled()) {
                            handler.stopMode(CastStreamHandler.Mode.GOOGLE_CAST, reason)
                        }
                    }
                )
                session.markStartFinished()
                if (session.wasKilled()) {
                    engine.stop()
                    return@Thread
                }
                onMasterLog("CAST_RTP", detail)
                if (ok) {
                    handler.emit(ProbeLevel.OK, "CAST_RTP", detail)
                    onStartOutcome?.invoke(true, detail)
                } else {
                    handler.emit(ProbeLevel.FAIL, "CAST_RTP", detail)
                    handler.stopMode(CastStreamHandler.Mode.GOOGLE_CAST, "Cast Streaming failed: $detail")
                    onStartOutcome?.invoke(false, detail)
                }
            } catch (t: Throwable) {
                val msg = "Cast Streaming start error: ${t.message}"
                if (activated) {
                    handler.stopMode(CastStreamHandler.Mode.GOOGLE_CAST, msg)
                } else {
                    handler.abandon(ticket, msg)
                }
                engine.stop()
                onStartOutcome?.invoke(false, msg)
            }
        }, "cast-rtp-launcher").apply { isDaemon = true; start() }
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
            val sessionRef = java.util.concurrent.atomic.AtomicReference<AirPlaySession?>(null)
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

                var res = rtspClient.executeRtspHandshake(host, rtspPort, wifiNetwork = launchWifiNetwork())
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
                    res = rtspClient.executeRtspHandshake(host, rtspPort, wifiNetwork = launchWifiNetwork())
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
                // R4-3: the streamer's fail-fast (projection revoked mid-handshake) stops
                // the session from its executor thread and can land while session.start()
                // is returning. Mirror the DLNA path's wasKilled gate so a dead session
                // never publishes a live outcome — the bridge's PROBING-phase correction
                // only acts on CASTING, so a late ok=true wedged the dropdown at "casting"
                // with activeMode == null and zero video. The stop path owns the state.
                if (session.wasKilled()) {
                    return@Thread
                }
                onStartOutcome?.invoke(true, "AirPlay mirroring active ($host:$mirrorPort)")
            } catch (t: Throwable) {
                val msg = "AirPlay start error: ${t.message}"
                if (sessionRef.get() != null) {
                    handler.stopMode(CastStreamHandler.Mode.AIRPLAY, msg)
                } else {
                    handler.abandon(ticket, msg)
                }
                mirrorClient.stop(mirror)
                responder?.stop()
                mirrorNtp?.stop()
                if (ticket.stillValid) rtspClient.disconnect()
                onStartOutcome?.invoke(false, msg)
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
            val sessionRef = java.util.concurrent.atomic.AtomicReference<DynamicAirPlaySession?>(null)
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
                // R5-5: mirror the classic lane's R4-3 gate. The dynamic session wires
                // the SAME AirPlayUdpStreamer fail-fast — projection revoked mid-handshake
                // stops the session from its executor thread while start() is returning —
                // and the bridge's corrections only act on CASTING, so an un-gated ok=true
                // from a dead session wedged the dropdown at "casting" with zero video.
                if (session.wasKilled()) {
                    return@Thread
                }
                onStartOutcome?.invoke(true, res.summary)
            } catch (t: Throwable) {
                val msg = "Dynamic AirPlay start error: ${t.message}"
                if (sessionRef.get() != null) {
                    handler.stopMode(CastStreamHandler.Mode.AIRPLAY, msg)
                } else {
                    handler.abandon(ticket, msg)
                }
                runCatching { mirrorLink?.socket?.close() }
                mirrorNtp?.stop()
                if (ticket.stillValid) dynClient.disconnect()
                onStartOutcome?.invoke(false, msg)
            }
        }, "airplay-dyn-launcher").apply { isDaemon = true; start() }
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
            var activated = false
            try {
                Thread.sleep(300)
                if (!ticket.stillValid) return@Thread
                val ctrlUrl = ir.talk.avTransportControlUrl.takeIf { it.isNotBlank() }
                val session = DlnaSession(mode, streamServer, host, ctrlUrl)
                if (!handler.activate(ticket, session)) return@Thread
                activated = true
                session.startPipeline(ir, captureHub) { ok, msg ->
                    if (session.wasKilled()) return@startPipeline
                    handler.emit(if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg)
                    val logTag = when (ir.pack.container) {
                        PackContainer.HLS_LIVE -> "DLNA_HLS"
                        PackContainer.RTSP_RTP_H264 -> "DLNA_RTSP"
                        PackContainer.FMP4_HTTP_LIVE -> "DLNA_FMP4"
                        else -> "DLNA_MPEGTS"
                    }
                    onMasterLog(logTag, msg)
                    if (!ok) handler.stopMode(mode, "cast start failed: $msg")
                    onStartOutcome?.invoke(ok, msg)
                }
            } catch (t: Throwable) {
                val msg = "${mode.label} start error: ${t.message}"
                if (activated) handler.stopMode(mode, msg) else handler.abandon(ticket, msg)
                onStartOutcome?.invoke(false, msg)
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
            var activated = false
            try {
                Thread.sleep(400)
                if (!ticket.stillValid) return@Thread
                val session = DlnaSession(mode, streamServer, host, controlUrlOverride)
                if (!handler.activate(ticket, session)) return@Thread
                activated = true
                session.start(modeKey) { ok, msg ->
                    if (session.wasKilled()) return@start
                    handler.emit(if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg)
                    onMasterLog(if (modeKey == "hls") "DLNA_HLS" else "DLNA_MPEGTS", msg)
                    if (!ok) handler.stopMode(mode, "cast start failed")
                }
            } catch (t: Throwable) {
                val msg = "${mode.label} start error: ${t.message}"
                if (activated) handler.stopMode(mode, msg) else handler.abandon(ticket, msg)
            }
        }, "dlna-launcher").apply { isDaemon = true; start() }
        return true
    }

    private fun startAudit(host: String, linkInfo: String, dlnaControlUrl: String? = null): Boolean {
        if (!validateTargetHost(host, "AUDIT")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.AUDIT, "audit run") ?: return false
        Thread({
            var activated = false
            try {
                Thread.sleep(600)
                if (!ticket.stillValid) return@Thread
                val session = AuditSession(audit)
                if (!handler.activate(ticket, session)) return@Thread
                activated = true
                // M-17: forward the probe-resolved AVTransport control URL (if any) so the
                // audit's TS/HLS steps and Stop target the actual control endpoint instead
                // of the hardcoded Andowl Q-713 :60099 default.
                audit.run(host, linkInfo, dlnaControlUrl)
                if (!audit.isBusy()) handler.stopMode(CastStreamHandler.Mode.AUDIT, "audit refused to start (busy or empty target)")
            } catch (t: Throwable) {
                val msg = "audit start error: ${t.message}"
                if (activated) handler.stopMode(CastStreamHandler.Mode.AUDIT, msg) else handler.abandon(ticket, msg)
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

    /**
     * R4-3: true once the streamer's fail-fast (projection revoked mid-handshake) or any
     * stop path has killed this session — the caller gates its ok=true publish on this
     * exactly like the DLNA lane does, so a session that died while start() was returning
     * never reports a live mirroring outcome.
     */
    fun wasKilled(): Boolean = killed.get()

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

    /**
     * R5-5: true once any stop path — or the streamer's fail-fast (projection revoked
     * mid-handshake) — has killed this session. Gates the dynamic lane's ok=true
     * publish exactly like the classic lane's R4-3 gate: a session that died while
     * start() was returning must never report mirroring active.
     */
    fun wasKilled(): Boolean = killed.get()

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
    private val ownedServerGen = java.util.concurrent.atomic.AtomicLong(-1L)

    // H-2: the RTSP listener + hardware encoder generation owned by this session (RTSP
    // pipelines only; -1 while unknown). Recorded at RTSP setup via onRtspGenOwned —
    // NEVER piggybacked on the HTTP server lease, which can still be at its pre-start
    // value when the HTTP server never started.
    private val ownedRtspGen = java.util.concurrent.atomic.AtomicLong(-1L)
    private val startDeadlineMs = System.currentTimeMillis() + START_GRACE_MS

    fun wasKilled(): Boolean = killed.get()

    fun startPipeline(ir: CastPipelineIR, captureHub: ScreenCaptureHub?, onDone: (Boolean, String) -> Unit) {
        if (killed.get()) return
        server.pushPipelineCast(
            ir = ir,
            captureHub = captureHub,
            onServerGenOwned = { gen -> ownedServerGen.set(gen) },
            onRtspGenOwned = { gen -> ownedRtspGen.set(gen) },
            onDone = onDone
        )
    }

    fun start(modeKey: String, onDone: (Boolean, String) -> Unit) {
        if (killed.get()) return
        server.pushDlnaTestCast(
            targetHost = targetHost,
            mode = modeKey,
            controlUrlOverride = controlUrlOverride,
            onServerGenOwned = { gen -> ownedServerGen.set(gen) },
            onDone = onDone
        )
    }

    override fun stop() {
        if (!killed.compareAndSet(false, true)) return
        server.stopDlnaMonitoringOnly()
        val doStopSoap = abortSent.compareAndSet(false, true)
        Thread({
            if (doStopSoap) {
                runCatching { server.sendDlnaStopSync(targetHost, controlUrlOverride = controlUrlOverride, bumpGen = false) }
                runCatching { Thread.sleep(120L) }
            }
            // C-1/H-2: stop ONLY what this session's tokens own, each read after the
            // owning start returned. A preempted session's tokens are stale by then (the
            // successor acquired strictly newer generations at its own setup), so these
            // no-op instead of killing the successor's live cast; if no callback ever
            // fired the DLNA task's own isMine guards already self-stopped its servers,
            // so there is deliberately no currentGen fallback here.
            val rtspGen = ownedRtspGen.get()
            if (rtspGen >= 0L) server.stopRtspIfGen(rtspGen)
            val httpGen = ownedServerGen.get()
            if (httpGen >= 0L) server.stopServerIfGen(httpGen)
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

private class AuditSession(private val audit: AuditRunner) : CastStreamHandler.ManagedStream {
    override val mode = CastStreamHandler.Mode.AUDIT
    override fun stop() = audit.requestStop()
    override fun isAlive() = audit.isBusy()
}
