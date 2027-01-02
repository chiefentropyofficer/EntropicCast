package com.entropic.cast.stream

import android.content.Context
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-time AirPlay UDP / Classic TCP 7100 Video Streamer (AirPlay mirroring packet format).
 * TCP 7100 writes run on a dedicated [AirPlayMirrorWriter] thread with bounded drop-to-IDR (D5),
 * reusable packet slabs from [SessionBufferPool] (D6), parameterized [AirPlayVideoProfile] (D8),
 * and optional shared [ScreenCaptureHub] for zero-reprompt candidate switching.
 *
 * LIVE_SCREEN runs demand an active hub: API 29+ consent tokens are single-use, so the
 * Intent behind the run was already consumed by ScreenCaptureHub.startSession() and no
 * second projection can ever be created from it. When the hub is inactive at stream
 * start (projection revoked mid-handshake) the run fails fast and honestly as
 * projection-revoked — no foreground-service restart, no notification flash (M-21).
 */
class AirPlayUdpStreamer(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "airplay-video-tx").apply { isDaemon = true }
    }
    private val startLock = Any()
    private val runGen = AtomicLong(0)
    @Volatile private var activeRun: StreamRun? = null

    /** Default Phase A timestamp mode for the next stream run (D1). */
    @Volatile var useQ3232Timestamps: Boolean = false

    /** Default encoder recipe for the next stream run (D8). */
    @Volatile var videoProfile: AirPlayVideoProfile = AirPlayVideoProfile.DEFAULT_720P

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private class StreamRun(
        val gen: Long,
        val host: String,
        val port: Int,
        val mirror: ClassicMirrorClient.MirrorLink?,
        val captureHub: ScreenCaptureHub?,
        val useQ3232: Boolean,
        val profile: AirPlayVideoProfile,
        val heartbeatMs: Long,
        val queueDepth: Int,
        val payloadCipher: ((ByteArray, Int, Int) -> Unit)?,
        val onCloseTransport: (() -> Unit)?,
        val onStopped: ((reason: String) -> Unit)?,
        val stopFlag: AtomicBoolean = AtomicBoolean(false),
        var totalPacketsSent: Long = 0L,
        var totalBytesSent: Long = 0L,
        var videoFramesSent: Long = 0L,
        var keyframesSent: Long = 0L,
        var droppedPackets: Long = 0L
    )

    fun isRunning(): Boolean {
        val run = activeRun ?: return false
        return !run.stopFlag.get()
    }

    fun startStreaming(
        host: String,
        port: Int,
        mirror: ClassicMirrorClient.MirrorLink? = null,
        useQ3232Override: Boolean? = null,
        videoProfileOverride: AirPlayVideoProfile? = null,
        onCloseTransport: (() -> Unit)? = null,
        onStopped: ((reason: String) -> Unit)? = null,
        captureHub: ScreenCaptureHub? = null,
        heartbeatMs: Long = 1000L,
        queueDepth: Int = 2,
        payloadCipher: ((ByteArray, Int, Int) -> Unit)? = null
    ) {
        val run: StreamRun
        synchronized(startLock) {
            val current = activeRun
            if (current != null && !current.stopFlag.get()) {
                log(ProbeLevel.WARN, "AIRPLAY_UDP", "Streamer is already running")
                return
            }
            run = StreamRun(
                gen = runGen.incrementAndGet(),
                host = host,
                port = port,
                mirror = mirror,
                captureHub = captureHub,
                useQ3232 = useQ3232Override ?: useQ3232Timestamps,
                profile = videoProfileOverride ?: videoProfile,
                heartbeatMs = heartbeatMs.coerceIn(500L, 5000L),
                queueDepth = queueDepth.coerceIn(1, 6),
                payloadCipher = payloadCipher,
                onCloseTransport = onCloseTransport,
                onStopped = onStopped
            )
            activeRun = run
        }

        runCatching {
            executor.execute { runStreamingLoop(run) }
        }.onFailure { t ->
            synchronized(startLock) {
                if (activeRun === run) activeRun = null
            }
            log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Could not launch streamer: ${t.message}")
            run.onCloseTransport?.invoke()
            run.onStopped?.invoke("executor_rejected:${t.javaClass.simpleName}")
        }
    }

    fun stopStreaming() {
        val stopped = synchronized(startLock) {
            val current = activeRun
            if (current != null && !current.stopFlag.getAndSet(true)) {
                true
            } else {
                false
            }
        }
        if (stopped) {
            log(ProbeLevel.INFO, "AIRPLAY_UDP", "Stopping UDP live stream...")
        }
    }

    fun shutdown() {
        stopStreaming()
        executor.shutdownNow()
    }

    private fun runStreamingLoop(run: StreamRun) {
        val host = run.host
        val port = run.port
        val mirror = run.mirror
        val connId = mirror?.connId ?: 0
        val captureHub = run.captureHub
        // Non-null only while this mirror run has a live projection to feed from. The dead
        // direct-projection fallback is gone (M-21): single-use consent tokens can never be
        // re-consumed, so an inactive hub at stream start means "projection revoked".
        val liveHub: ScreenCaptureHub? = if (mirror != null) captureHub?.takeIf { it.isActive() } else null
        val useRealScreen = liveHub != null
        val profile = run.profile
        val tsMode = if (run.useQ3232) "q3232" else "bootUs"

        log(ProbeLevel.STEP, "AIRPLAY_UDP", "Starting AirPlay stream to $host:$port (tsMode=$tsMode, profile=${profile.id})...")

        val width = profile.width
        val height = profile.height
        val fps = profile.fps
        val targetBitrate = profile.bitrateBps

        var socket: DatagramSocket? = null
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var attachedToHub = false
        var writer: AirPlayMirrorWriter? = null
        var targetAddr: InetAddress? = null
        val pool = SessionBufferPool()
        var auScratch = ByteArray(64 * 1024)

        var avcCSent = false
        var lastHeartbeatMs = 0L
        var udpHeartbeatsSent = 0L
        var buffersLogged = 0
        var ptsOffsetLogs = 0
        var udpWindowMaxWriteMs = 0L
        var udpSessionMaxWriteMs = 0L
        val stopReason = AtomicReference("user_stop")

        if (mirror != null && captureHub != null && liveHub == null) {
            // M-21: this run was launched as LIVE_SCREEN, so the consent Intent behind it
            // was already consumed once by ScreenCaptureHub.startSession() — API 29+ tokens
            // are single-use and a second getMediaProjection() from the same Intent can
            // never succeed. An inactive hub at stream start means the projection was
            // revoked mid-handshake: fail fast and honestly as projection-revoked (no FGS
            // restart, no notification flash, no test-pattern stand-in) instead of feeding
            // the dead token to a direct-projection path that always threw.
            stopReason.compareAndSet("user_stop", "projection_revoked")
            SessionTimeline.err(
                "AIRPLAY_STREAM",
                "Projection revoked before the video stream started — restart the cast to re-consent",
                connId = connId
            )
            log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Screen projection revoked — restart the cast to re-consent")
            // R3-H1: a bare `return` here bypasses the big try/finally below — the only
            // place that clears stopFlag/activeRun and invokes onStopped — which wedged
            // the streamer singleton (isRunning() true forever; every later startStreaming
            // refused with "already running") and left the AIRPLAY mode live so the UI and
            // the bridge's verify reported CASTING with zero video. Mirror the
            // executor-rejection cleanup so the fail-fast honors the teardown contract.
            run.stopFlag.set(true)
            synchronized(startLock) {
                if (activeRun === run) activeRun = null
            }
            run.onCloseTransport?.invoke()
            run.onStopped?.invoke("projection_revoked")
            return
        }

        fun wireTimestamp(bootUs: Long): Long =
            if (run.useQ3232) AirPlayPacketFramer.toNtpQ3232(bootUs) else bootUs

        fun sendPooledPacket(buf: ByteArray, pktLen: Int, type: Int, isKey: Boolean): Boolean {
            val w = writer
            if (w != null) {
                return w.enqueue(buf, pktLen, type, isKey)
            }
            try {
                val s = socket ?: return false
                val addr = targetAddr ?: return false
                if (pktLen > AirPlayPacketFramer.MAX_DATAGRAM_BYTES) {
                    run.droppedPackets++
                    log(ProbeLevel.WARN, "AIRPLAY_UDP", "Packet of ${pktLen}B exceeds ${AirPlayPacketFramer.MAX_DATAGRAM_BYTES}B UDP limit - dropped")
                    return false
                }
                val wStart = SystemClock.elapsedRealtime()
                return try {
                    s.send(DatagramPacket(buf, pktLen, addr, port))
                    val wMs = SystemClock.elapsedRealtime() - wStart
                    if (wMs > udpWindowMaxWriteMs) udpWindowMaxWriteMs = wMs
                    if (wMs > udpSessionMaxWriteMs) udpSessionMaxWriteMs = wMs
                    run.totalPacketsSent++
                    run.totalBytesSent += pktLen
                    if (type == AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO) {
                        run.videoFramesSent++
                        if (isKey) run.keyframesSent++
                    } else if (type == AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT) {
                        udpHeartbeatsSent++
                    }
                    true
                } catch (_: Throwable) {
                    run.droppedPackets++
                    false
                }
            } finally {
                pool.release(buf)
            }
        }

        fun sendCopyPacket(payload: ByteArray, type: Int, tsUs: Long): Boolean {
            val pktLen = AirPlayPacketFramer.HEADER_SIZE + payload.size
            val buf = pool.borrow(pktLen)
            AirPlayPacketFramer.writeHeader(buf, payload.size, type, wireTimestamp(tsUs))
            if (payload.isNotEmpty()) {
                System.arraycopy(payload, 0, buf, AirPlayPacketFramer.HEADER_SIZE, payload.size)
            }
            return sendPooledPacket(buf, pktLen, type, isKey = false)
        }

        try {
            if (mirror != null) {
                val w = AirPlayMirrorWriter(
                    out = mirror.out,
                    pool = pool,
                    connId = connId,
                    stopFlag = run.stopFlag,
                    onWriteError = { t ->
                        stopReason.compareAndSet("user_stop", "write_error:${t.javaClass.simpleName}:${t.message}")
                        SessionTimeline.err("AIRPLAY_STREAM", "Streaming write error ($host:$port)", t, connId)
                        log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Streaming write error ($host:$port): ${t.message}")
                    },
                    maxPendingVideo = run.queueDepth,
                    payloadCipher = run.payloadCipher
                )
                writer = w
                w.start()
                SessionTimeline.state(
                    "AIRPLAY_START",
                    "lane=classic_tcp_7100 src=${if (useRealScreen) "screen" else "pattern"} target=$host:$port ${width}x${height}@${fps} bitrate=$targetBitrate profile=${profile.id} tsMode=$tsMode",
                    connId
                )
                log(ProbeLevel.OK, "AIRPLAY_UDP", "Mirroring TCP stream -> $host:$port (classic 7100, src=${if (useRealScreen) "screen" else "pattern"}, profile=${profile.id})")
            } else {
                socket = DatagramSocket()
                socket.sendBufferSize = 512 * 1024
                targetAddr = InetAddress.getByName(host)
                SessionTimeline.state(
                    "AIRPLAY_START",
                    "lane=udp src=pattern target=$host:$port ${width}x${height}@${fps} bitrate=$targetBitrate profile=${profile.id} tsMode=$tsMode",
                    connId
                )
            }

            fun buildAirPlayFormat(lowLatencyExtras: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, profile.iFrameIntervalSec)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, profile.bitrateMode)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    if (lowLatencyExtras) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                    } else {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    profile.avcProfile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
                    profile.avcLevel?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
                    if (useRealScreen) {
                        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, profile.repeatPreviousFrameAfterUs)
                        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                    }
                }

            var enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            try {
                enc.configure(buildAirPlayFormat(lowLatencyExtras = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Throwable) {
                runCatching { enc.release() }
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec = enc
                enc.configure(buildAirPlayFormat(lowLatencyExtras = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val activeCodec = enc
            val surf = activeCodec.createInputSurface()
            inputSurface = surf
            activeCodec.start()

            if (useRealScreen) {
                val ok = liveHub.attachOutputSurface(
                    targetSurface = surf,
                    width = width,
                    height = height,
                    fps = fps,
                    steadyPacing = false,
                    connId = connId
                ) {
                    if (!run.stopFlag.get()) {
                        stopReason.compareAndSet("user_stop", "capture_revoked")
                        run.stopFlag.set(true)
                    }
                }
                attachedToHub = ok
                if (!ok) {
                    stopReason.compareAndSet("user_stop", "capture_hub_attach_failed")
                    log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Shared screen capture attach failed")
                    return
                }
            }

            SessionTimeline.state("ENC_FMT", "lane=${if (mirror != null) "7100" else "udp"} src=${if (useRealScreen) "screen" else "pattern"} profile=${profile.id} input=${activeCodec.inputFormat} output=${activeCodec.outputFormat}", connId)
            log(ProbeLevel.OK, "AIRPLAY_UDP", "Hardware encoder active. Streaming ${if (useRealScreen) "REAL SCREEN (TCP 7100)" else if (mirror != null) "test pattern (TCP 7100)" else "test pattern (UDP)"} -> $host:$port")

            val bufferInfo = MediaCodec.BufferInfo()
            var localSeq = 0L
            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

            var lastStatsTime = SystemClock.elapsedRealtime()
            var lastBytes = 0L
            var lastFrames = 0L

            fun emitHeartbeatAndStatsIfDue() {
                val beatNowMs = SystemClock.elapsedRealtime()
                if (beatNowMs - lastHeartbeatMs >= run.heartbeatMs) {
                    lastHeartbeatMs = beatNowMs
                    sendCopyPacket(ByteArray(0), AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT, beatNowMs * 1000L)
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatsTime
                if (dt >= 1000L) {
                    val w = writer
                    val totalBytes = w?.totalBytesSent?.get() ?: run.totalBytesSent
                    val totalPkts = w?.totalPacketsSent?.get() ?: run.totalPacketsSent
                    val frames = w?.videoFramesSent?.get() ?: run.videoFramesSent
                    val keys = w?.keyframesSent?.get() ?: run.keyframesSent
                    val hbs = w?.heartbeatsSent?.get() ?: udpHeartbeatsSent
                    val drops = w?.droppedPackets?.get() ?: run.droppedPackets
                    val maxWr = w?.drainWindowMaxWriteMs() ?: udpWindowMaxWriteMs.also { udpWindowMaxWriteMs = 0L }

                    val bytesDelta = totalBytes - lastBytes
                    val framesDelta = frames - lastFrames
                    val currentFps = (framesDelta * 1000f) / dt
                    val currentMbps = (bytesDelta * 8f) / (dt * 1000f)
                    val totalKb = totalBytes / 1024L
                    val statsTag = if (mirror != null) "AIRPLAY_7100_STATS" else "AIRPLAY_UDP_STATS"
                    val fpsStr = String.format(Locale.US, "%.1f", currentFps)
                    val mbpsStr = String.format(Locale.US, "%.2f", currentMbps)

                    SessionTimeline.tx(
                        statsTag,
                        "fps=$fpsStr mbps=$mbpsStr " +
                            "windowBytes=$bytesDelta totalKB=$totalKb pkts=$totalPkts " +
                            "frames=$frames keys=$keys hb=$hbs " +
                            "drops=$drops maxBlockedWriteMs=$maxWr",
                        connId
                    )
                    log(
                        ProbeLevel.OK,
                        "AIRPLAY_UDP_STATS",
                        "-> $host:$port | FPS: $fpsStr | Rate: $mbpsStr Mbps | " +
                            "Total: ${totalKb}KB ($totalPkts pkts) | Frames: $frames (Keys: $keys) | " +
                            "HB: $hbs | MaxWr: ${maxWr}ms | Drops: $drops"
                    )
                    lastStatsTime = now
                    lastBytes = totalBytes
                    lastFrames = frames
                }
            }

            while (!run.stopFlag.get()) {
                val tStart = SystemClock.elapsedRealtime()

                if (!useRealScreen) {
                    localSeq++
                    val canvas = surf.lockHardwareCanvas()
                    AirPlayTestPattern.draw(canvas, width, height, localSeq, renderPaint, timeFmt, mirror != null, port)
                    surf.unlockCanvasAndPost(canvas)
                }

                val dequeueTimeoutUs = if (useRealScreen) 20_000L else 10_000L
                var drained = false
                while (!drained && !run.stopFlag.get()) {
                    val outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, dequeueTimeoutUs)
                    if (outIndex >= 0) {
                        val outBuf = activeCodec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            if (buffersLogged < 100) {
                                buffersLogged++
                                SessionTimeline.state(
                                    "ENC_BUF",
                                    "#$buffersLogged flags=${bufferInfo.flags} size=${bufferInfo.size} ptsUs=${bufferInfo.presentationTimeUs} cfg=$isConfig key=$isKey",
                                    connId
                                )
                            }

                            if (isConfig) {
                                SessionTimeline.state("ENC_CFG", "Skipped BUFFER_FLAG_CODEC_CONFIG (${bufferInfo.size}B)", connId)
                            } else {
                                val auSize = bufferInfo.size
                                if (auScratch.size < auSize) {
                                    auScratch = ByteArray(maxOf(auSize, auScratch.size * 2))
                                }
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + auSize)
                                outBuf.get(auScratch, 0, auSize)

                                val bootNs = SystemClock.elapsedRealtimeNanos()
                                val frameTsUs = (bootNs / 1_000_000L) * 1_000L
                                if (ptsOffsetLogs < 5) {
                                    ptsOffsetLogs++
                                    val monoUs = System.nanoTime() / 1_000L
                                    val ptsNs = bufferInfo.presentationTimeUs * 1_000L
                                    val bootMinusPtsMs = (bootNs - ptsNs) / 1_000_000L
                                    val monoMinusPtsMs = (monoUs - bufferInfo.presentationTimeUs) / 1_000L
                                    SessionTimeline.state(
                                        "ENC_PTS_OFFSET",
                                        "#$ptsOffsetLogs ptsUs=${bufferInfo.presentationTimeUs} bootUs=$frameTsUs monoUs=$monoUs bootMinusPtsMs=$bootMinusPtsMs monoMinusPtsMs=$monoMinusPtsMs",
                                        connId
                                    )
                                }

                                if (!avcCSent && isKey) {
                                    val nals = AirPlayPacketFramer.splitAnnexBNals(auScratch.copyOf(auSize))
                                    val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
                                    val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
                                    if (sps != null && pps != null) {
                                        val avcC = AirPlayPacketFramer.buildAvcC(sps, pps)
                                        if (avcC.isNotEmpty() && sendCopyPacket(avcC, AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA, frameTsUs)) {
                                            avcCSent = true
                                            SessionTimeline.tx("AIRPLAY_CODEC", "type=1 avcC src=idr sps=${sps.size}B pps=${pps.size}B", connId)
                                            log(ProbeLevel.OK, "AIRPLAY_UDP", "Queued codec data packet (type 1, avcC from IDR: ${sps.size}B SPS + ${pps.size}B PPS)")
                                        }
                                    }
                                }

                                var pktBuf = pool.borrow(AirPlayPacketFramer.maxAvccPacketBytes(auSize))
                                var payloadLen = AirPlayPacketFramer.writeLengthPrefixedAnnexB(
                                    auScratch, auSize, pktBuf, AirPlayPacketFramer.HEADER_SIZE
                                )
                                if (payloadLen < 0) {
                                    pool.release(pktBuf)
                                    pktBuf = pool.borrow(AirPlayPacketFramer.HEADER_SIZE + auSize * 2 + 256)
                                    payloadLen = AirPlayPacketFramer.writeLengthPrefixedAnnexB(
                                        auScratch, auSize, pktBuf, AirPlayPacketFramer.HEADER_SIZE
                                    )
                                }
                                if (payloadLen > 0) {
                                    AirPlayPacketFramer.writeHeader(
                                        pktBuf, payloadLen, AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO, wireTimestamp(frameTsUs)
                                    )
                                    sendPooledPacket(pktBuf, AirPlayPacketFramer.HEADER_SIZE + payloadLen, AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO, isKey)
                                } else {
                                    pool.release(pktBuf)
                                }
                            }
                        }
                        activeCodec.releaseOutputBuffer(outIndex, false)
                        emitHeartbeatAndStatsIfDue()
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val newFmt = activeCodec.outputFormat
                        SessionTimeline.state("ENC_FMT", "INFO_OUTPUT_FORMAT_CHANGED $newFmt", connId)
                        val sps = AirPlayPacketFramer.extractNalFromCsd(newFmt, "csd-0")
                        val pps = AirPlayPacketFramer.extractNalFromCsd(newFmt, "csd-1")
                        if (sps != null && pps != null) {
                            val avcC = AirPlayPacketFramer.buildAvcC(sps, pps)
                            if (avcC.isNotEmpty()) {
                                val reconfig = avcCSent
                                val tsUs = SystemClock.elapsedRealtime() * 1000L
                                if (sendCopyPacket(avcC, AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA, tsUs)) {
                                    avcCSent = true
                                    SessionTimeline.tx("AIRPLAY_CODEC", "type=1 avcC src=csd reconfig=$reconfig sps=${sps.size}B pps=${pps.size}B", connId)
                                    log(ProbeLevel.OK, "AIRPLAY_UDP", "Queued codec data packet (type 1, avcC from csd, reconfig=$reconfig: ${sps.size}B SPS + ${pps.size}B PPS)")
                                }
                            }
                        }
                    } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        drained = true
                    }
                }

                emitHeartbeatAndStatsIfDue()

                if (!useRealScreen && !run.stopFlag.get()) {
                    val elapsed = SystemClock.elapsedRealtime() - tStart
                    val frameMs = (1000L / profile.fps.coerceAtLeast(1)).coerceAtLeast(1L)
                    val sleepTime = (frameMs - elapsed).coerceAtLeast(1L)
                    runCatching { Thread.sleep(sleepTime) }
                }
            }
        } catch (t: Throwable) {
            stopReason.compareAndSet("user_stop", "error:${t.javaClass.simpleName}:${t.message}")
            SessionTimeline.err("AIRPLAY_STREAM", "Streaming error ($host:$port)", t, connId)
            log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Streaming error ($host:$port): ${t.message}")
        } finally {
            run.stopFlag.set(true)
            if (attachedToHub) {
                runCatching { captureHub?.detachOutputSurface(inputSurface, connId) }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            // D5: drain/join writer BEFORE closing TCP 7100; force-close only if kernel write wedges past grace period.
            val transportClosed = java.util.concurrent.atomic.AtomicBoolean(false)
            val closeTransportOnce = {
                if (transportClosed.compareAndSet(false, true)) {
                    run.onCloseTransport?.invoke()
                }
            }
            writer?.closeAndJoin(graceMs = 800L, onForceClose = closeTransportOnce)
            closeTransportOnce()
            runCatching { socket?.close() }
            pool.clear()
            synchronized(startLock) {
                if (activeRun === run) activeRun = null
            }
            val w = writer
            val totalBytes = w?.totalBytesSent?.get() ?: run.totalBytesSent
            val totalPkts = w?.totalPacketsSent?.get() ?: run.totalPacketsSent
            val frames = w?.videoFramesSent?.get() ?: run.videoFramesSent
            val keys = w?.keyframesSent?.get() ?: run.keyframesSent
            val hbs = w?.heartbeatsSent?.get() ?: udpHeartbeatsSent
            val drops = w?.droppedPackets?.get() ?: run.droppedPackets
            val sessionMaxWr = w?.getSessionMaxWriteMs() ?: udpSessionMaxWriteMs
            val reason = stopReason.get()
            SessionTimeline.state(
                "AIRPLAY_STOP",
                "reason=$reason profile=${profile.id} totalBytes=$totalBytes pkts=$totalPkts " +
                    "frames=$frames keys=$keys hb=$hbs drops=$drops sessionMaxWriteMs=$sessionMaxWr",
                connId
            )
            log(ProbeLevel.INFO, "AIRPLAY_UDP", "AirPlay Streamer stopped ($reason). Total bytes: $totalBytes")
            run.onStopped?.invoke(reason)
        }
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
