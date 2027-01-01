package com.entropic.cast.stream

import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.conduit.CastPipelineIR
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Pure-Kotlin OpenScreen / Google Cast Streaming (`0F5096E8`) native mirroring engine.
 *
 * Targets stock Chromecasts, Xiaomi Mi TV Stick / Mi Box, Android TV, and Google TV devices
 * with ZERO receiver APK installs and ZERO external DashCast servers:
 *  1. Negotiates `LAUNCH 0F5096E8` + `OFFER`/`ANSWER` on `:8009` (`urn:x-cast:com.google.cast.webrtc`).
 *  2. Captures live screen via hardware `MediaCodec` H.264 Annex-B (0 B-frames, 1s GOP, instant PLI IDR).
 *  3. Encrypts each access unit with OpenScreen AES-128-CTR (`CastStreamingCrypto`).
 *  4. Streams Cast RTP packets over UDP (`CastStreamingPacketizer`) with bounded `CastRetransmitRing`
 *     NACK recovery, periodic RTCP Sender Reports, and real-time `CAST` ACK/NACK/PLI feedback processing.
 */
class CastStreamingEngine(
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val castClient = GoogleCastClient(onLog)
    private val running = AtomicBoolean(false)
    private val receivedAckOrRr = AtomicBoolean(false)
    private val pliRequested = AtomicBoolean(false)
    private val lastAckedFrameLow8 = AtomicInteger(-1)
    private val txFrames = AtomicLong(0L)
    private val txPackets = AtomicLong(0L)
    private val txOctets = AtomicLong(0L)
    private val txRetransmits = AtomicLong(0L)
    private val txSendErrors = AtomicLong(0L)

    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var encoderThread: Thread? = null
    @Volatile private var rtcpRxThread: Thread? = null

    /**
     * R8-L7: per-start session epoch. stop()'s thread joins are TIMEOUTS, not barriers —
     * an old encoder thread can outlive its join budget and land its finally AFTER a new
     * start() has re-set `running`/`udpSocket` on the SAME engine instance, closing the
     * NEW session's UDP socket and disconnecting its Cast TLS session. The epoch makes
     * a late thread's cleanup a no-op whenever any newer session took over. Today each
     * launch builds a fresh engine (CastLauncher), so this is hardening, not a behavior
     * change — one wiring change away from being load-bearing.
     */
    private val sessionEpoch = AtomicLong(0L)

    /** ElapsedRealtime ms of the last received RTCP feedback of any kind (ACK/NACK/RR/PLI) — inactivity clock (M-1b). */
    @Volatile private var lastRtcpRxMs: Long = 0L

    fun isRunning(): Boolean = running.get()
    fun hasReceiverAck(): Boolean = receivedAckOrRr.get()

    /**
     * Launches `0F5096E8` on [ir.link.targetHost], negotiates `OFFER`/`ANSWER`, and begins
     * streaming encrypted H.264 Cast RTP over UDP. Returns `(ok, detail)`.
     */
    fun start(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub?,
        drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
        isStillValid: () -> Boolean = { true },
        onEnded: ((reason: String) -> Unit)? = null
    ): Pair<Boolean, String> {
        stop()
        val myEpoch = sessionEpoch.incrementAndGet()
        val host = ir.link.targetHost
        val width = ir.video.width.coerceIn(640, 1920)
        val height = ir.video.height.coerceIn(360, 1080)
        val fps = ir.video.fps.coerceIn(15, 60)
        val maxBitrate = ir.video.bitrateBps.coerceIn(1_500_000, 8_000_000)
        val targetDelayMs = ir.sustain.mirrorLatencyMs.coerceIn(100, 400)
        val connId = SessionTimeline.nextConnId()

        val rng = SecureRandom()
        val aesKey = ByteArray(16).also { rng.nextBytes(it) }
        val aesIvMask = ByteArray(16).also { rng.nextBytes(it) }
        val videoSsrc = 500_001 + Random.nextInt(0, 400_000)
        val offerJson = CastV2Protocol.castStreamingOfferJson(
            seqNum = 1,
            videoSsrc = videoSsrc,
            width = width,
            height = height,
            fps = fps,
            maxBitrateBps = maxBitrate,
            targetDelayMs = targetDelayMs,
            aesKeyHex = CastStreamingCrypto.toUpperHex(aesKey),
            aesIvMaskHex = CastStreamingCrypto.toUpperHex(aesIvMask),
            includeSilentOpusAudio = false
        )

        val answer = castClient.launchCastStreamingMirror(
            host = host,
            offerJson = offerJson,
            isStillValid = isStillValid
        )
        if (!answer.ok || answer.udpPort !in 1..65535 || answer.sendIndexes.isEmpty()) {
            SessionTimeline.err("CAST_RTP", "0F5096E8 OFFER/ANSWER failed: ${answer.detail}", connId = connId)
            return false to answer.detail
        }
        if (!isStillValid()) {
            castClient.disconnect(stopApp = true)
            return false to "Cast Streaming cancelled"
        }

        val targetAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: run {
                castClient.disconnect(stopApp = true)
                return false to "Could not resolve $host for Cast RTP UDP"
            }
        val sock = runCatching {
            DatagramSocket().apply {
                soTimeout = 1_000
                sendBufferSize = 256 * 1024
                receiveBufferSize = 128 * 1024
            }
        }.getOrElse { t ->
            castClient.disconnect(stopApp = true)
            return false to "UDP socket open failed: ${t.message}"
        }

        udpSocket = sock
        running.set(true)
        receivedAckOrRr.set(false)
        pliRequested.set(false)
        lastAckedFrameLow8.set(-1)
        txFrames.set(0L)
        txPackets.set(0L)
        txOctets.set(0L)
        txRetransmits.set(0L)
        txSendErrors.set(0L)
        lastRtcpRxMs = SystemClock.elapsedRealtime()

        val ring = CastRetransmitRing(capacityFrames = 64)
        val udpSendLock = Any()

        // Returns true only when the datagram was actually sent; failures are counted so a dead UDP
        // path shows up in the periodic CAST_RTP_STAT line instead of being silently swallowed (M-2).
        fun sendUdp(bytes: ByteArray): Boolean {
            if (!running.get() || sock.isClosed) return false
            synchronized(udpSendLock) {
                val sent = runCatching {
                    sock.send(DatagramPacket(bytes, bytes.size, targetAddr, answer.udpPort))
                }.isSuccess
                if (!sent) txSendErrors.incrementAndGet()
                return sent
            }
        }

        // RTCP receiver thread: handles CAST ACK/NACK retransmissions + sets atomic PLI flag for encoderThread
        rtcpRxThread = Thread({
            val buf = ByteArray(2048)
            while (running.get() && !sock.isClosed) {
                try {
                    val dp = DatagramPacket(buf, buf.size)
                    sock.receive(dp)
                    val fb = CastRtcpCodec.parseFeedbackCompound(dp.data, dp.length, expectedMediaSsrc = videoSsrc)
                    if (!fb.hasCastFeedback && !fb.hasReceiverReport && !fb.requestPli && fb.nacks.isEmpty()) continue
                    // Any ACK/NACK/RR/PLI counts as receiver liveness for the inactivity watchdog (M-1b).
                    lastRtcpRxMs = SystemClock.elapsedRealtime()
                    if (fb.hasCastFeedback || fb.hasReceiverReport) {
                        val first = receivedAckOrRr.compareAndSet(false, true)
                        if (first) {
                            SessionTimeline.rx(
                                "CAST_RTP_ACK",
                                "First receiver RTCP feedback ack=${fb.ackFrameIdLow8} delay=${fb.targetDelayMs}ms",
                                connId
                            )
                            log(ProbeLevel.OK, "CAST_RTP", "Receiver locked Cast RTP stream (ack=${fb.ackFrameIdLow8}, targetDelay=${fb.targetDelayMs}ms)")
                        }
                    }
                    if (fb.hasCastFeedback && fb.ackFrameIdLow8 >= 0) {
                        lastAckedFrameLow8.set(fb.ackFrameIdLow8)
                    }
                    if (fb.requestPli) {
                        pliRequested.set(true)
                        SessionTimeline.rx("CAST_RTP_PLI", "Receiver requested PLI -> queued IDR sync frame", connId)
                    }
                    for (nack in fb.nacks) {
                        val resend = ring.packetsForNack(nack)
                        for (pkt in resend) {
                            if (sendUdp(pkt)) txRetransmits.incrementAndGet()
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // Normal poll timeout
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "cast-rtp-rtcp-rx").apply { isDaemon = true; start() }

        // Hardware H.264 encoder -> AES-128-CTR -> Cast RTP UDP streaming loop
        encoderThread = Thread({
            runEncoderLoop(
                ir = ir,
                width = width,
                height = height,
                fps = fps,
                bitrate = maxBitrate,
                targetDelayMs = targetDelayMs,
                videoSsrc = videoSsrc,
                aesKey = aesKey,
                aesIvMask = aesIvMask,
                ring = ring,
                sendUdp = ::sendUdp,
                captureHub = captureHub,
                drawPattern = drawPattern,
                connId = connId,
                sessionEpoch = myEpoch,
                onEnded = onEnded
            )
        }, "cast-rtp-enc").apply { isDaemon = true; start() }

        val summary = "Cast Streaming (0F5096E8) -> $host:${answer.udpPort} (${width}x${height}@${fps} H.264 AES-CTR RTP)"
        SessionTimeline.state("CAST_RTP_START", summary, connId)
        log(ProbeLevel.OK, "CAST_RTP", summary)
        return true to summary
    }

    /** Graceful stop: tells Cast receiver `STOP` first while UDP is alive, then tears down encoder & socket. */
    fun stop() {
        val wasRunning = running.getAndSet(false)
        if (wasRunning) {
            runCatching { castClient.disconnect(stopApp = true) }
        } else {
            runCatching { castClient.disconnect(stopApp = false) }
        }
        runCatching { udpSocket?.close() }
        udpSocket = null
        val cur = Thread.currentThread()
        val rx = rtcpRxThread
        val enc = encoderThread
        if (rx != null && rx !== cur) runCatching { rx.join(400L) }
        if (enc != null && enc !== cur) runCatching { enc.join(800L) }
        rtcpRxThread = null
        encoderThread = null
        if (wasRunning) {
            log(ProbeLevel.INFO, "CAST_RTP", "Cast Streaming stopped (frames=${txFrames.get()}, pkts=${txPackets.get()}, retx=${txRetransmits.get()})")
        }
    }

    private fun requestSyncFrameOnOwner(enc: MediaCodec) {
        runCatching {
            enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    private fun runEncoderLoop(
        ir: CastPipelineIR,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        targetDelayMs: Int,
        videoSsrc: Int,
        aesKey: ByteArray,
        aesIvMask: ByteArray,
        ring: CastRetransmitRing,
        sendUdp: (ByteArray) -> Boolean,
        captureHub: ScreenCaptureHub?,
        drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
        connId: Int,
        sessionEpoch: Long,
        onEnded: ((String) -> Unit)?
    ) {
        val wantScreen = ir.video.captureSource == CaptureSource.LIVE_SCREEN && captureHub?.isActive() == true
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var attachedToHub = false
        val revoked = AtomicBoolean(false)
        var exitReason = "Cast Streaming ended"

        try {
            fun buildFormat(extras: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    if (extras) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        val prof = ir.video.avcProfile ?: MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                        val lvl = if (width > 1280 || height > 720) {
                            MediaCodecInfo.CodecProfileLevel.AVCLevel41
                        } else {
                            MediaCodecInfo.CodecProfileLevel.AVCLevel31
                        }
                        setInteger(MediaFormat.KEY_PROFILE, prof)
                        setInteger(MediaFormat.KEY_LEVEL, lvl)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 26)
                            setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 28)
                        }
                    }
                    if (wantScreen) {
                        val repeatUs = ir.video.repeatPreviousFrameAfterUs.coerceIn(33_000L, 250_000L)
                        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, repeatUs)
                        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                    }
                }

            var enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            try {
                enc.configure(buildFormat(extras = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Throwable) {
                runCatching { enc.release() }
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec = enc
                enc.configure(buildFormat(extras = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surf = enc.createInputSurface()
            inputSurface = surf
            enc.start()

            val useRealScreen = if (wantScreen && captureHub != null) {
                val ok = captureHub.attachOutputSurface(
                    targetSurface = surf,
                    width = width,
                    height = height,
                    fps = fps,
                    steadyPacing = true,
                    connId = connId
                ) { revoked.set(true) }
                attachedToHub = ok
                ok
            } else {
                false
            }

            val bufInfo = MediaCodec.BufferInfo()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val t0 = SystemClock.elapsedRealtime()
            val anchorUnixMs = System.currentTimeMillis()
            var lastSrMs = 0L
            var lastStatMs = t0
            var lastOctetsStat = 0L
            var patternSeq = 0L
            var csdAnnexB: ByteArray? = null
            var frameId = 0
            var rtpSeq = Random.nextInt(1000, 30_000)
            var basePtsUs = -1L
            val baseRtpTs = Random.nextInt(10_000, 900_000).toLong()
            var sentFirstKey = false
            var firstVideoTxMs = 0L
            var sentNoAckNudge = false
            var warnedNoAck = false

            while (running.get() && castClient.isConnected() && !revoked.get()) {
                if (!useRealScreen) {
                    val due = t0 + (1000L * patternSeq) / fps
                    val waitMs = due - SystemClock.elapsedRealtime()
                    if (waitMs > 0) runCatching { Thread.sleep(waitMs) }
                    if (!running.get()) break
                    patternSeq++
                    val canvas = surf.lockHardwareCanvas()
                    drawPattern(canvas, width, height, patternSeq, paint)
                    surf.unlockCanvasAndPost(canvas)
                }

                if (pliRequested.compareAndSet(true, false)) {
                    requestSyncFrameOnOwner(enc)
                }

                // Drain ALL ready codec output buffers (prevents CSD/FORMAT_CHANGED from lagging test-pattern frames)
                var pollTimeoutUs = 20_000L
                while (running.get()) {
                    val outIdx = enc.dequeueOutputBuffer(bufInfo, pollTimeoutUs)
                    pollTimeoutUs = 0L
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = enc.outputFormat
                            val sps = AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-0")
                            val pps = AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-1")
                            if (sps != null && pps != null) {
                                csdAnnexB = buildAnnexBPrefix(sps, pps)
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = enc.getOutputBuffer(outIdx)
                            if (outBuf != null && bufInfo.size > 0) {
                                val isConfig = (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKey = (bufInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                outBuf.position(bufInfo.offset)
                                outBuf.limit(bufInfo.offset + bufInfo.size)
                                val raw = ByteArray(bufInfo.size)
                                outBuf.get(raw)

                                if (isConfig) {
                                    csdAnnexB = raw
                                } else if (sentFirstKey || isKey) {
                                    sentFirstKey = true
                                    val csd = csdAnnexB
                                    val au = if (isKey && csd != null && !containsSpsNal(raw)) {
                                        ByteArrayOutputStream(csd.size + raw.size).apply {
                                            write(csd)
                                            write(raw)
                                        }.toByteArray()
                                    } else {
                                        raw
                                    }

                                    if (basePtsUs < 0L) basePtsUs = bufInfo.presentationTimeUs
                                    val relUs = (bufInfo.presentationTimeUs - basePtsUs).coerceAtLeast(0L)
                                    val rtpTs = (baseRtpTs + (relUs * 90L) / 1000L) and 0xFFFFFFFFL

                                    val refFrame = if (isKey) frameId else (frameId - 1).coerceAtLeast(0)
                                    val encrypted = CastStreamingCrypto.encryptFrame(au, aesKey, aesIvMask, frameId)
                                    val (packets, nextSeq) = CastStreamingPacketizer.packetizeFrame(
                                        encryptedAccessUnit = encrypted,
                                        frameId = frameId,
                                        referenceFrameId = refFrame,
                                        isKeyFrame = isKey,
                                        rtpTimestamp90k = rtpTs,
                                        ssrc = videoSsrc,
                                        startSeqNum = rtpSeq,
                                        adaptiveLatencyMs = if (isKey) targetDelayMs else 0
                                    )
                                    rtpSeq = nextSeq
                                    ring.storeFrame(frameId, packets)

                                    val nowMs = SystemClock.elapsedRealtime()
                                    if (firstVideoTxMs == 0L) firstVideoTxMs = nowMs
                                    if (nowMs - lastSrMs >= 500L) {
                                        val monoUnixMs = anchorUnixMs + (nowMs - t0)
                                        val sr = CastRtcpCodec.buildSenderReport(
                                            senderSsrc = videoSsrc,
                                            unixTimeMs = monoUnixMs,
                                            rtpTimestamp90k = rtpTs,
                                            packetCount = txPackets.get(),
                                            octetCount = txOctets.get()
                                        )
                                        sendUdp(sr)
                                        lastSrMs = nowMs
                                    }

                                    for (pkt in packets) {
                                        if (sendUdp(pkt)) {
                                            txPackets.incrementAndGet()
                                            txOctets.addAndGet(pkt.size.toLong())
                                        }
                                    }
                                    txFrames.incrementAndGet()
                                    frameId++
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                        }
                        else -> break
                    }
                }

                val now = SystemClock.elapsedRealtime()
                // Receiver-ACK watchdog: at 2.5s nudge with an IDR + SR; at 5s log CAST_STREAM_ERR so Master Log Self-Heal diagnoses silent failure
                if (firstVideoTxMs > 0L && !receivedAckOrRr.get()) {
                    val sinceFirstTx = now - firstVideoTxMs
                    if (!sentNoAckNudge && sinceFirstTx >= 2_500L) {
                        sentNoAckNudge = true
                        pliRequested.set(true)
                        lastSrMs = 0L
                        SessionTimeline.state("CAST_RTP_WATCHDOG", "No RTCP ACK after 2.5s — forcing IDR + SR nudge", connId)
                    } else if (!warnedNoAck && sinceFirstTx >= 5_000L) {
                        warnedNoAck = true
                        val msg = "No RTCP ACK/RR from receiver after 5s (sent=${txFrames.get()} frames -> target=${ir.link.targetHost}); receiver may have rejected stream/crypto"
                        SessionTimeline.err("CAST_RTP", msg, connId = connId)
                        log(ProbeLevel.WARN, "CAST_RTP", msg)
                    }
                }

                // Inactivity watchdog (M-1b): once at least one frame was transmitted, total RTCP
                // silence (no ACK/NACK/RR/PLI) for 15s — even after earlier ACKs — means the
                // receiver is gone; stop the engine instead of streaming into a void.
                if (firstVideoTxMs > 0L && now - maxOf(lastRtcpRxMs, firstVideoTxMs) >= 15_000L) {
                    exitReason = "no RTCP for 15s — receiver gone"
                    SessionTimeline.err(
                        "CAST_RTP",
                        "Stopping Cast Streaming: $exitReason (frames=${txFrames.get()} -> ${ir.link.targetHost})",
                        connId = connId
                    )
                    log(ProbeLevel.FAIL, "CAST_RTP", "Stopping Cast Streaming: $exitReason")
                    break
                }

                val dt = now - lastStatMs
                if (dt >= 2_000L) {
                    val deltaB = txOctets.get() - lastOctetsStat
                    val mbps = (deltaB * 8.0) / (dt * 1000.0)
                    SessionTimeline.tx(
                        "CAST_RTP_STAT",
                        "frames=${txFrames.get()} pkts=${txPackets.get()} retx=${txRetransmits.get()} txErr=${txSendErrors.get()} ack=${lastAckedFrameLow8.get()} rateMbps=${"%.2f".format(Locale.US, mbps)}",
                        connId
                    )
                    lastStatMs = now
                    lastOctetsStat = txOctets.get()
                }
            }
            if (revoked.get()) {
                exitReason = "Screen capture revoked during Cast Streaming"
            } else if (!castClient.isConnected()) {
                exitReason = "Cast TLS control channel disconnected"
            }
        } catch (t: Throwable) {
            exitReason = "Cast Streaming encoder error: ${t.message}"
            if (running.get()) {
                SessionTimeline.err("CAST_RTP_ENC", "Cast Streaming encoder error", t, connId)
                log(ProbeLevel.FAIL, "CAST_RTP", "Cast Streaming encoder ended: ${t.message}")
            }
        } finally {
            if (attachedToHub) {
                runCatching { captureHub?.detachOutputSurface(inputSurface, connId) }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            ring.clear()
            // Guaranteed cleanup + upward notification if loop exited unexpectedly (prevents zombie session!)
            // R8-L7: epoch-gated — a stale thread whose stop() join timed out must NOT close
            // the successor session's socket/disconnect its TLS session or fire its onEnded.
            if (this.sessionEpoch.get() == sessionEpoch && running.compareAndSet(true, false)) {
                runCatching { udpSocket?.close() }
                udpSocket = null
                runCatching { castClient.disconnect(stopApp = false) }
                log(ProbeLevel.WARN, "CAST_RTP", "Cast Streaming terminated: $exitReason")
                runCatching { onEnded?.invoke(exitReason) }
            } else if (this.sessionEpoch.get() != sessionEpoch && running.get()) {
                SessionTimeline.state("CAST_RTP", "Superseded encoder thread exited (epoch guard held, R8-L7)", connId)
            }
        }
    }

    private fun buildAnnexBPrefix(sps: ByteArray, pps: ByteArray): ByteArray =
        ByteArrayOutputStream(8 + sps.size + pps.size).apply {
            write(byteArrayOf(0, 0, 0, 1))
            write(sps)
            write(byteArrayOf(0, 0, 0, 1))
            write(pps)
        }.toByteArray()

    private fun containsSpsNal(annexB: ByteArray): Boolean =
        AirPlayPacketFramer.splitAnnexBNals(annexB).any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }
}
