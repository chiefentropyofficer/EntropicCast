package com.entropic.cast.stream

import com.entropic.cast.capture.ScreenCapturePermission
import com.entropic.cast.diag.AuditRunner
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.AirPlayRtspClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Launches every cast mode through [CastStreamHandler], so the app has a
 * single race-free path from button to running stream.
 *
 * Each start: beginStart() (kills all casts, refuses duplicates) -> grace wait
 * for the previous mode's encoder to release -> mode-specific setup ->
 * activate() -> session.start(). Every path ends in activate() or abandon();
 * a session whose activate() was refused never starts a thread, encoder or
 * socket. Every session latches "killed" in stop(), so a stop that lands
 * BEFORE start() still prevents the cast from ever coming alive.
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
    /** Phase A runtime toggle (D4): skip RTSP 7000 handshake and open TCP 7100 directly. */
    @Volatile var skipRtsp7000: Boolean = false

    /** True when a start was authorized; false = the handler refused (same-mode start already pending). */
    fun startCast(
        mode: CastStreamHandler.Mode,
        host: String,
        linkInfo: String = "",
        capture: ScreenCapturePermission? = null
    ): Boolean = when (mode) {
        CastStreamHandler.Mode.AIRPLAY -> startAirPlay(host, capture)
        CastStreamHandler.Mode.HLS -> startDlna(host, "hls", CastStreamHandler.Mode.HLS)
        CastStreamHandler.Mode.MPEGTS -> startDlna(host, MuxProfile.MPEG_TS.modeKey, CastStreamHandler.Mode.MPEGTS)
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

    private fun startAirPlay(host: String, capture: ScreenCapturePermission?): Boolean {
        if (!validateTargetHost(host, "AIRPLAY")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.AIRPLAY, "AirPlay start") ?: return false
        val mirrorClient = ClassicMirrorClient(onProbeLog)
        Thread {
            var responder: AirPlayTimingResponder? = null      // 42031/42030 (SETUP-advertised)
            var mirrorNtp: AirPlayTimingResponder? = null      // 7010 (classic mirroring clock)
            var mirror: ClassicMirrorClient.MirrorLink? = null
            try {
                Thread.sleep(400) // let the previous mode's encoder finish releasing
                if (!ticket.stillValid) return@Thread
                // Bind the advertised timing/control ports BEFORE the SETUP goes out:
                // the receiver's timing burst starts immediately after SETUP/RECORD.
                val r = AirPlayTimingResponder(onLog = onProbeLog)
                responder = r
                if (!r.start()) {
                    handler.abandon(ticket, "timing/control ports unavailable")
                    return@Thread
                }
                // Classic mirroring: the receiver NTP-polls our 7010 as soon as it
                // has the POST /stream request (openairplay spec 8.3) - so the
                // mirror clock is up before any connection to the receiver.
                val mn = AirPlayTimingResponder(
                    timingPort = AirPlayPorts.MIRROR_TIMING, controlPort = null, onLog = onProbeLog
                )
                mirrorNtp = mn
                if (!mn.start()) {
                    r.stop()
                    handler.abandon(ticket, "mirror NTP port ${AirPlayPorts.MIRROR_TIMING} unavailable")
                    return@Thread
                }
                // WS6: after a long mirror session the dongle's 7000 listener can
                // refuse connections for a while (12:29-12:31: ECONNREFUSED burst).
                // Bounded retry turns a first refused touch into a self-heal and
                // logs every attempt; the ticket dies if anything else intervenes.
                val skip7000 = skipRtsp7000
                val tsMode = if (udpStreamer.useQ3232Timestamps) "q3232" else "bootUs"
                val cfgSummary = "tsMode=$tsMode skipRtsp7000=$skip7000"
                handler.emit(ProbeLevel.INFO, "PHASE_A_CONFIG", cfgSummary)
                onMasterLog("PHASE_A_CONFIG", cfgSummary)

                if (skip7000) {
                    onMasterLog("AIRPLAY_RTSP", "skipped (D4 isolated test)")
                } else {
                    var res = rtspClient.executeRtspHandshake(host, 7000)
                    var rtspAttempt = 1
                    while (!(res.success && res.serverUdpPort > 0) && rtspAttempt < 3 && ticket.stillValid) {
                        handler.emit(ProbeLevel.WARN, "AIRPLAY", "RTSP handshake attempt $rtspAttempt refused - retry ${rtspAttempt + 1}/3 in 5s")
                        Thread.sleep(5000)
                        if (!ticket.stillValid) { r.stop(); mn.stop(); return@Thread }
                        res = rtspClient.executeRtspHandshake(host, 7000)
                        rtspAttempt++
                    }
                    onMasterLog("AIRPLAY_RTSP", res.summary)
                    if (!(res.success && res.serverUdpPort > 0)) {
                        r.stop(); mn.stop() // handshake failed: never leave advertised ports bound
                        handler.abandon(ticket, "RTSP handshake failed after $rtspAttempt attempt(s) - receiver may still be tearing down; wait a minute")
                        return@Thread
                    }
                }
                // Classic mirroring video link (openairplay spec 8.1): TCP 7100,
                // GET /stream.xml then POST /stream; after that the same
                // connection becomes the raw 128-byte-header video stream.
                val link = mirrorClient.start(host)
                if (link == null) {
                    r.stop(); mn.stop()
                    handler.abandon(ticket, "classic mirroring link (7100) failed")
                    return@Thread
                }
                mirror = link
                val session = AirPlaySession(handler, rtspClient, udpStreamer, r, mn, mirrorClient, link, skip7000)
                if (!handler.activate(ticket, session)) { // superseded: start nothing
                    mirrorClient.stop(link); r.stop(); mn.stop()
                    return@Thread
                }
                session.start(host, capture)
            } catch (t: Throwable) {
                mirrorClient.stop(mirror)
                responder?.stop()
                mirrorNtp?.stop()
                handler.abandon(ticket, "AirPlay start error: ${t.message}")
            }
        }.start()
        return true
    }

    private fun startDlna(host: String, modeKey: String, mode: CastStreamHandler.Mode): Boolean {
        if (!validateTargetHost(host, "CAST")) return false
        val ticket = handler.beginStart(mode, "${mode.label} start") ?: return false
        Thread {
            try {
                Thread.sleep(400) // let the previous mode's encoder finish releasing
                if (!ticket.stillValid) return@Thread
                val session = DlnaSession(mode, streamServer, host)
                if (!handler.activate(ticket, session)) return@Thread // superseded: start nothing
                session.start(modeKey) { ok, msg ->
                    // A killed session's late onDone (retry aborted by a stop or a
                    // newer cast) is moot - and must never stopMode the NEW live cast.
                    if (session.wasKilled()) return@start
                    handler.emit(if (ok) ProbeLevel.OK else ProbeLevel.FAIL, "CAST", msg)
                    onMasterLog(if (modeKey == "hls") "DLNA_HLS" else "DLNA_MPEGTS", msg)
                    if (!ok) handler.stopMode(mode, "cast start failed")
                }
            } catch (t: Throwable) {
                handler.abandon(ticket, "${mode.label} start error: ${t.message}")
            }
        }.start()
        return true
    }

    private fun startAudit(host: String, linkInfo: String): Boolean {
        if (!validateTargetHost(host, "AUDIT")) return false
        val ticket = handler.beginStart(CastStreamHandler.Mode.AUDIT, "audit run") ?: return false
        Thread {
            try {
                Thread.sleep(600) // let the previous mode's encoder finish releasing
                if (!ticket.stillValid) return@Thread
                val session = AuditSession(audit)
                if (!handler.activate(ticket, session)) return@Thread // superseded: start nothing
                audit.run(host, linkInfo)
                if (!audit.isBusy()) handler.stopMode(CastStreamHandler.Mode.AUDIT, "audit refused to start (busy or empty target)")
            } catch (t: Throwable) {
                handler.abandon(ticket, "audit start error: ${t.message}")
            }
        }.start()
        return true
    }
}

/**
 * AirPlay cast: RTSP control link + UDP video stream + keep-alive watchdog.
 * The watchdog runs inside the session, so killing the session kills the whole
 * tree; a dead control link tears the session down through the handler.
 */
private class AirPlaySession(
    private val handler: CastStreamHandler,
    private val rtsp: AirPlayRtspClient,
    private val udp: AirPlayUdpStreamer,
    private val responder: AirPlayTimingResponder?,
    private val mirrorNtp: AirPlayTimingResponder,
    private val mirrorClient: ClassicMirrorClient,
    private val mirror: ClassicMirrorClient.MirrorLink,
    private val skipRtsp7000: Boolean = false
) : CastStreamHandler.ManagedStream {
    override val mode = CastStreamHandler.Mode.AIRPLAY
    private val killed = AtomicBoolean(false)

    fun start(host: String, capture: ScreenCapturePermission?) {
        if (killed.get()) return // stop() already ran before start(): never come alive
        udp.startStreaming(host, ClassicMirrorClient.MIRROR_PORT, mirror, capture)
        if (!skipRtsp7000) {
            Thread {
                while (udp.isRunning() && rtsp.isConnected() && !killed.get()) {
                    Thread.sleep(3000)
                    if (udp.isRunning() && rtsp.isConnected() && !killed.get() && !rtsp.sendKeepAlive()) {
                        handler.emit(ProbeLevel.FAIL, "AIRPLAY", "Control link lost - AirPlay session stopped (see RTSP_CLOSE for the reason)")
                        handler.stopMode(mode, "AirPlay control link lost")
                        return@Thread
                    }
                }
            }.start()
        }
    }

    override fun stop() {
        killed.set(true)
        udp.stopStreaming()
        rtsp.disconnect()
        responder?.stop() // release the advertised timing/control ports with the session
        mirrorNtp.stop() // release the classic mirroring clock port
        mirrorClient.stop(mirror) // cut the 7100 video link
    }

    override fun isAlive() = udp.isRunning() || rtsp.isConnected()
}

/** DLNA cast (HLS / MPEG-TS): local HTTP server. Stop also stops the receiver side. */
private class DlnaSession(
    override val mode: CastStreamHandler.Mode,
    private val server: TestStreamServer,
    private val targetHost: String
) : CastStreamHandler.ManagedStream {
    private val killed = AtomicBoolean(false)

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
        server.pushDlnaTestCast(targetHost, mode = modeKey, onDone = onDone)
    }

    override fun stop() {
        killed.set(true)
        server.stopServer()
        server.sendDlnaStop(targetHost) // cut the receiver side too, not just our HTTP server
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
