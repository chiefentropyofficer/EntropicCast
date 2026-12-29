package com.entropic.cast.stream

import android.os.SystemClock
import com.entropic.cast.capture.ScreenCapturePermission
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.CompiledCastAdapter
import com.entropic.cast.conduit.SinkGlovebox
import com.entropic.cast.diag.AuditRunner
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.AirPlayRtspClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Launches every cast mode through [CastStreamHandler], so the app has a
 * single race-free path from button to running stream.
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
    /** Launches a ConduitCube-compiled adapter using the exact same race-free handler path. */
    fun startAdapter(
        adapter: CompiledCastAdapter,
        host: String,
        glovebox: SinkGlovebox,
        capture: ScreenCapturePermission? = null,
        onTransientCooldown: ((reason: String, detail: String) -> Unit)? = null
    ): Boolean {
        val lane = adapter.laneKey()
        return when {
            lane == "airplay" -> {
                val vidProfile = adapter.recipes[CastSlot.VIDEO]?.videoProfile ?: udpStreamer.videoProfile
                val useQ32 = adapter.recipes[CastSlot.PACK]?.useQ3232Timestamps ?: udpStreamer.useQ3232Timestamps
                startAirPlay(
                    host = host,
                    capture = capture,
                    useQ3232Override = useQ32,
                    videoProfileOverride = vidProfile,
                    mirrorLatencyMs = glovebox.mirrorLatencyMs,
                    onTransientCooldown = onTransientCooldown
                )
            }
            adapter.recipes[CastSlot.PACK]?.muxProfile != null -> {
                val ctrlUrl = adapter.compiledParams["controlUrl"]?.takeIf { it.isNotBlank() }
                    ?: glovebox.avTransportControlUrl.takeIf { it.isNotBlank() }
                startDlna(host, MuxProfile.MPEG_TS.modeKey, CastStreamHandler.Mode.MPEGTS, ctrlUrl)
            }
            adapter.compiledParams["path"] == "/live.m3u8" -> {
                val ctrlUrl = adapter.compiledParams["controlUrl"]?.takeIf { it.isNotBlank() }
                    ?: glovebox.avTransportControlUrl.takeIf { it.isNotBlank() }
                startDlna(host, "hls", CastStreamHandler.Mode.HLS, ctrlUrl)
            }
            else -> {
                handler.emit(ProbeLevel.WARN, "CONDUIT_EXEC", "Unsupported adapter lane '$lane'")
                false
            }
        }
    }

    /** True when a start was authorized; false = the handler refused (same-mode start already pending). */
    fun startCast(
        mode: CastStreamHandler.Mode,
        host: String,
        linkInfo: String = "",
        capture: ScreenCapturePermission? = null,
        dlnaControlUrl: String? = null
    ): Boolean = when (mode) {
        CastStreamHandler.Mode.AIRPLAY -> startAirPlay(host, capture)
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
        useQ3232Override: Boolean? = null,
        videoProfileOverride: AirPlayVideoProfile? = null,
        mirrorLatencyMs: Int = 90,
        onTransientCooldown: ((reason: String, detail: String) -> Unit)? = null
    ): Boolean {
        if (!validateTargetHost(host, "AIRPLAY")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.AIRPLAY, "AirPlay start") ?: return false
        val mirrorClient = ClassicMirrorClient(onProbeLog)
        val useQ3232 = useQ3232Override ?: udpStreamer.useQ3232Timestamps
        val videoProfile = videoProfileOverride ?: udpStreamer.videoProfile
        Thread({
            var responder: AirPlayTimingResponder? = null
            var mirrorNtp: AirPlayTimingResponder? = null
            var mirror: ClassicMirrorClient.MirrorLink? = null
            try {
                Thread.sleep(400)
                if (!ticket.stillValid) return@Thread
                val bootClock = { SystemClock.elapsedRealtimeNanos() }
                val r = AirPlayTimingResponder(clock = bootClock, onLog = onProbeLog)
                responder = r
                if (!r.start()) {
                    handler.abandon(ticket, "timing/control ports unavailable")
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
                    return@Thread
                }

                val tsMode = if (useQ3232) "q3232" else "bootUs"
                val cfgSummary = "tsMode=$tsMode rtsp7000=required profile=${videoProfile.id}"
                handler.emit(ProbeLevel.INFO, "PHASE_A_CONFIG", cfgSummary)
                onMasterLog("PHASE_A_CONFIG", cfgSummary)

                // D4 confirmed on Q-713: TCP 7100 HTTP handler stays inactive until RTSP 7000 completes.
                var res = rtspClient.executeRtspHandshake(host, 7000)
                var rtspAttempt = 1
                while (!(res.success && res.serverUdpPort > 0) && rtspAttempt < 3 && ticket.stillValid) {
                    val isRefused = res.summary.contains("ECONNREFUSED", ignoreCase = true)
                    handler.emit(
                        ProbeLevel.WARN, "AIRPLAY",
                        if (isRefused) {
                            "Dongle RTSP port 7000 is closed (ECONNREFUSED, attempt $rtspAttempt/3) - retrying in 5s"
                        } else {
                            "RTSP handshake attempt $rtspAttempt refused - retry ${rtspAttempt + 1}/3 in 5s"
                        }
                    )
                    var slept = 0L
                    while (slept < 5000L && ticket.stillValid) {
                        Thread.sleep(100L)
                        slept += 100L
                    }
                    if (!ticket.stillValid) { r.stop(); mn.stop(); return@Thread }
                    res = rtspClient.executeRtspHandshake(host, 7000)
                    rtspAttempt++
                }
                onMasterLog("AIRPLAY_RTSP", res.summary)
                if (!(res.success && res.serverUdpPort > 0)) {
                    r.stop(); mn.stop()
                    val isRefused = res.summary.contains("ECONNREFUSED", ignoreCase = true)
                    if (isRefused) {
                        onTransientCooldown?.invoke("ECONNREFUSED_7000", "after $rtspAttempt attempt(s)")
                    }
                    handler.abandon(
                        ticket,
                        if (isRefused) {
                            "dongle RTSP port 7000 is closed (ECONNREFUSED) after $rtspAttempt attempt(s) - wait a minute or power-cycle the receiver"
                        } else {
                            "RTSP handshake failed after $rtspAttempt attempt(s) - receiver may still be tearing down; wait a minute"
                        }
                    )
                    return@Thread
                }
                if (!ticket.stillValid) {
                    r.stop(); mn.stop()
                    return@Thread
                }
                val sessionRef = java.util.concurrent.atomic.AtomicReference<AirPlaySession?>(null)
                val link = mirrorClient.start(host, latencyMs = mirrorLatencyMs) { reason ->
                    sessionRef.get()?.onTransportLost(reason)
                }
                if (link == null) {
                    r.stop(); mn.stop()
                    if (ticket.stillValid) rtspClient.disconnect()
                    handler.abandon(ticket, "classic mirroring link (7100) failed")
                    return@Thread
                }
                mirror = link
                val session = AirPlaySession(handler, rtspClient, udpStreamer, r, mn, mirrorClient, link, useQ3232, videoProfile)
                sessionRef.set(session)
                if (!handler.activate(ticket, session)) {
                    mirrorClient.stop(link); r.stop(); mn.stop()
                    if (ticket.stillValid) rtspClient.disconnect()
                    return@Thread
                }
                session.start(host, capture)
            } catch (t: Throwable) {
                mirrorClient.stop(mirror)
                responder?.stop()
                mirrorNtp?.stop()
                if (ticket.stillValid) rtspClient.disconnect()
                handler.abandon(ticket, "AirPlay start error: ${t.message}")
            }
        }, "airplay-launcher").apply { isDaemon = true; start() }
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

/**
 * AirPlay cast: RTSP 7000 control link + TCP 7100 video stream + keep-alive watchdog.
 * TCP 7100 socket close is deferred until the video writer thread drains/exits (D5).
 */
private class AirPlaySession(
    private val handler: CastStreamHandler,
    private val rtsp: AirPlayRtspClient,
    private val udp: AirPlayUdpStreamer,
    private val responder: AirPlayTimingResponder?,
    private val mirrorNtp: AirPlayTimingResponder,
    private val mirrorClient: ClassicMirrorClient,
    private val mirror: ClassicMirrorClient.MirrorLink,
    private val useQ3232: Boolean = false,
    private val videoProfile: AirPlayVideoProfile = AirPlayVideoProfile.DEFAULT_720P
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
        // Fail-safe order: only send RTSP TEARDOWN after TCP 7100 is closed.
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

    fun start(host: String, capture: ScreenCapturePermission?) {
        val shouldStart = synchronized(sessionLock) {
            if (killed.get() || udpStarted) {
                false
            } else {
                udpStarted = true
                udp.startStreaming(
                    host = host,
                    port = ClassicMirrorClient.MIRROR_PORT,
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
                    }
                )
                true
            }
        }
        if (!shouldStart) {
            if (killed.get()) closeMirrorOnce()
            return
        }
        val wt = Thread({
            while (udp.isRunning() && rtsp.isConnected() && !killed.get()) {
                try {
                    Thread.sleep(3000)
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
                        handler.emit(ProbeLevel.FAIL, "AIRPLAY", "Control link lost - AirPlay session stopped (see RTSP_CLOSE for the reason)")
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
        // If start() never handed ownership to udp, close TCP 7100 now (which triggers TEARDOWN).
        // Otherwise udp closes TCP 7100 after writer join, and closeMirrorOnce() triggers TEARDOWN.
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

/** DLNA cast (HLS / MPEG-TS): local HTTP server. Fail-safe sends UPnP Stop on any exit. */
private class DlnaSession(
    override val mode: CastStreamHandler.Mode,
    private val server: TestStreamServer,
    private val targetHost: String,
    private val controlUrlOverride: String? = null
) : CastStreamHandler.ManagedStream {
    private val killed = AtomicBoolean(false)
    private val abortSent = AtomicBoolean(false)

    /**
     * The server bind is async (startServer + settle sleep inside
     * pushDlnaTestCast), so a plain isAlive() reports false for the first few
     * hundred milliseconds of a perfectly healthy cast - the handler's prune
     * query then logged "ended on its own", dropped the session from the
     * registry, and left the cast running but unstoppable. Alive until the
     * deadline unless explicitly killed.
     */
    private val startDeadlineMs = System.currentTimeMillis() + START_GRACE_MS

    /** True once stop() latched; a start callback arriving after that is moot (superseded). */
    fun wasKilled(): Boolean = killed.get()

    fun start(modeKey: String, onDone: (Boolean, String) -> Unit) {
        if (killed.get()) return // stop() already ran before start(): never come alive
        server.pushDlnaTestCast(targetHost, mode = modeKey, controlUrlOverride = controlUrlOverride, onDone = onDone)
    }

    override fun stop() {
        killed.set(true)
        server.stopServer()
        sendAbortToReceiver("stop")
    }

    override fun sendAbortToReceiver(reason: String) {
        if (abortSent.compareAndSet(false, true)) {
            server.sendDlnaStop(targetHost, controlUrlOverride = controlUrlOverride) // cut the receiver side too, not just our HTTP server
        }
    }

    override fun isAlive(): Boolean =
        !killed.get() && (server.isRunning() || System.currentTimeMillis() < startDeadlineMs)

    companion object {
        private const val START_GRACE_MS = 5000L
    }
}

/** Audit run: occupies the same exclusivity domain because its steps cast too. */
private class AuditSession(private val audit: AuditRunner) : CastStreamHandler.ManagedStream {
    override val mode = CastStreamHandler.Mode.AUDIT
    override fun stop() = audit.requestStop()
    override fun isAlive() = audit.isBusy()
}
