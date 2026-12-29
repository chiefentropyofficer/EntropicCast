package com.entropic.cast.stream

import android.content.Context
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.capture.ScreenCaptureEngine
import com.entropic.cast.capture.ScreenCapturePermission
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.OutputStream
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

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private class StreamRun(
        val gen: Long,
        val host: String,
        val port: Int,
        val mirror: ClassicMirrorClient.MirrorLink?,
        val capture: ScreenCapturePermission?,
        val useQ3232: Boolean,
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
        capture: ScreenCapturePermission? = null,
        useQ3232Override: Boolean? = null,
        onStopped: ((reason: String) -> Unit)? = null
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
                capture = capture,
                useQ3232 = useQ3232Override ?: useQ3232Timestamps,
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
        val capturePerm = run.capture
        val useRealScreen = mirror != null && capturePerm != null

        log(ProbeLevel.STEP, "AIRPLAY_UDP", "Starting AirPlay stream to $host:$port (tsMode=${if (run.useQ3232) "q3232" else "bootUs"})...")

        val width = 1280
        val height = 720
        val fps = 30
        val targetBitrate = 4_000_000

        var socket: DatagramSocket? = null
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var captureEngine: ScreenCaptureEngine? = null
        var out: OutputStream? = null
        var targetAddr: InetAddress? = null

        var avcCSent = false
        var lastHeartbeatMs = 0L
        var heartbeatsSent = 0L
        var buffersLogged = 0
        var ptsOffsetLogs = 0
        var windowMaxWriteMs = 0L
        var sessionMaxWriteMs = 0L
        val stopReason = AtomicReference("user_stop")

        try {
            if (mirror != null) {
                out = mirror.out
                SessionTimeline.state(
                    "AIRPLAY_START",
                    "lane=classic_tcp_7100 src=${if (useRealScreen) "screen" else "pattern"} target=$host:$port ${width}x${height}@${fps} bitrate=$targetBitrate tsMode=${if (run.useQ3232) "q3232" else "bootUs"}",
                    connId
                )
                log(ProbeLevel.OK, "AIRPLAY_UDP", "Mirroring TCP stream -> $host:$port (classic 7100, src=${if (useRealScreen) "screen" else "pattern"})")
            } else {
                socket = DatagramSocket()
                socket.sendBufferSize = 512 * 1024
                targetAddr = InetAddress.getByName(host)
                SessionTimeline.state(
                    "AIRPLAY_START",
                    "lane=udp src=pattern target=$host:$port ${width}x${height}@${fps} bitrate=$targetBitrate tsMode=${if (run.useQ3232) "q3232" else "bootUs"}",
                    connId
                )
            }

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                if (useRealScreen) {
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                }
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()

            if (useRealScreen && capturePerm != null) {
                val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
                val engine = ScreenCaptureEngine(context)
                captureEngine = engine
                val ok = engine.start(
                    permission = capturePerm,
                    width = width,
                    height = height,
                    densityDpi = dpi,
                    targetSurface = inputSurface,
                    connId = connId,
                    onRevoked = {
                        stopReason.set("capture_revoked")
                        run.stopFlag.set(true)
                    }
                )
                if (!ok) {
                    stopReason.set("capture_start_failed")
                    log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Screen capture failed to start")
                    return
                }
            }

            SessionTimeline.state("ENC_FMT", "lane=${if (mirror != null) "7100" else "udp"} src=${if (useRealScreen) "screen" else "pattern"} input=${codec.inputFormat} output=${codec.outputFormat}", connId)
            log(ProbeLevel.OK, "AIRPLAY_UDP", "Hardware encoder active. Streaming ${if (useRealScreen) "REAL SCREEN (TCP 7100)" else if (mirror != null) "test pattern (TCP 7100)" else "test pattern (UDP)"} -> $host:$port")

            val bufferInfo = MediaCodec.BufferInfo()
            var localSeq = 0L
            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

            var lastStatsTime = SystemClock.elapsedRealtime()
            var lastBytes = 0L
            var lastFrames = 0L

            fun emitHeartbeatAndStatsIfDue() {
                val beatNowMs = SystemClock.elapsedRealtime()
                if (beatNowMs - lastHeartbeatMs >= 1000) {
                    lastHeartbeatMs = beatNowMs
                    val wStart = SystemClock.elapsedRealtime()
                    val sent = sendAirPlayPacket(run, socket, targetAddr, port, out, ByteArray(0), AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT, beatNowMs * 1000)
                    val wMs = SystemClock.elapsedRealtime() - wStart
                    if (wMs > windowMaxWriteMs) windowMaxWriteMs = wMs
                    if (wMs > sessionMaxWriteMs) sessionMaxWriteMs = wMs
                    if (sent) heartbeatsSent++
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatsTime
                if (dt >= 1000L) {
                    val bytesDelta = run.totalBytesSent - lastBytes
                    val framesDelta = run.videoFramesSent - lastFrames
                    val currentFps = (framesDelta * 1000f) / dt
                    val currentMbps = (bytesDelta * 8f) / (dt * 1000f)
                    val totalKb = run.totalBytesSent / 1024
                    val statsTag = if (mirror != null) "AIRPLAY_7100_STATS" else "AIRPLAY_UDP_STATS"
                    val fpsStr = String.format(Locale.US, "%.1f", currentFps)
                    val mbpsStr = String.format(Locale.US, "%.2f", currentMbps)

                    SessionTimeline.tx(
                        statsTag,
                        "fps=$fpsStr mbps=$mbpsStr " +
                            "windowBytes=$bytesDelta totalKB=$totalKb pkts=${run.totalPacketsSent} " +
                            "frames=${run.videoFramesSent} keys=${run.keyframesSent} hb=$heartbeatsSent " +
                            "drops=${run.droppedPackets} maxBlockedWriteMs=$windowMaxWriteMs",
                        connId
                    )
                    log(
                        ProbeLevel.OK,
                        "AIRPLAY_UDP_STATS",
                        "-> $host:$port | FPS: $fpsStr | Rate: $mbpsStr Mbps | " +
                            "Total: ${totalKb}KB (${run.totalPacketsSent} pkts) | Frames: ${run.videoFramesSent} (Keys: ${run.keyframesSent}) | " +
                            "HB: $heartbeatsSent | MaxWr: ${windowMaxWriteMs}ms | Drops: ${run.droppedPackets}"
                    )
                    lastStatsTime = now
                    lastBytes = run.totalBytesSent
                    lastFrames = run.videoFramesSent
                    windowMaxWriteMs = 0L
                }
            }

            while (!run.stopFlag.get()) {
                val tStart = SystemClock.elapsedRealtime()

                if (!useRealScreen) {
                    localSeq++
                    val canvas = inputSurface.lockHardwareCanvas()
                    AirPlayTestPattern.draw(canvas, width, height, localSeq, renderPaint, timeFmt, mirror != null, port)
                    inputSurface.unlockCanvasAndPost(canvas)
                }

                val dequeueTimeoutUs = if (useRealScreen) 20_000L else 10_000L
                var drained = false
                while (!drained && !run.stopFlag.get()) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, dequeueTimeoutUs)
                    if (outIndex >= 0) {
                        val outBuf = codec.getOutputBuffer(outIndex)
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
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val accessUnit = ByteArray(bufferInfo.size)
                                outBuf.get(accessUnit)

                                if (isKey) run.keyframesSent++

                                val frameTsUs = SystemClock.elapsedRealtime() * 1000
                                if (ptsOffsetLogs < 5) {
                                    ptsOffsetLogs++
                                    val ptsNs = bufferInfo.presentationTimeUs * 1_000L
                                    val bootNs = SystemClock.elapsedRealtimeNanos()
                                    val skewUs = frameTsUs - bufferInfo.presentationTimeUs
                                    val bootMinusPtsMs = (bootNs - ptsNs) / 1_000_000L
                                    SessionTimeline.state(
                                        "ENC_PTS_OFFSET",
                                        "#$ptsOffsetLogs ptsUs=${bufferInfo.presentationTimeUs} bootUs=$frameTsUs skewUs=$skewUs bootMinusPtsMs=$bootMinusPtsMs",
                                        connId
                                    )
                                }
                                val nals = AirPlayPacketFramer.splitAnnexBNals(accessUnit)

                                if (!avcCSent && isKey) {
                                    val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
                                    val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
                                    if (sps != null && pps != null) {
                                        val avcC = AirPlayPacketFramer.buildAvcC(sps, pps)
                                        if (avcC.isNotEmpty()) {
                                            val wStart = SystemClock.elapsedRealtime()
                                            val sent = sendAirPlayPacket(run, socket, targetAddr, port, out, avcC, AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA, frameTsUs)
                                            val wMs = SystemClock.elapsedRealtime() - wStart
                                            if (wMs > windowMaxWriteMs) windowMaxWriteMs = wMs
                                            if (wMs > sessionMaxWriteMs) sessionMaxWriteMs = wMs
                                            if (sent) {
                                                avcCSent = true
                                                SessionTimeline.tx("AIRPLAY_CODEC", "type=1 avcC src=idr sps=${sps.size}B pps=${pps.size}B writeMs=$wMs", connId)
                                                log(ProbeLevel.OK, "AIRPLAY_UDP", "Sent codec data packet (type 1, avcC from IDR: ${sps.size}B SPS + ${pps.size}B PPS)")
                                            }
                                        }
                                    }
                                }

                                val payload = AirPlayPacketFramer.lengthPrefixNals(nals)
                                if (payload.isNotEmpty()) {
                                    val wStart = SystemClock.elapsedRealtime()
                                    val sent = sendAirPlayPacket(run, socket, targetAddr, port, out, payload, AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO, frameTsUs)
                                    val wMs = SystemClock.elapsedRealtime() - wStart
                                    if (wMs > windowMaxWriteMs) windowMaxWriteMs = wMs
                                    if (wMs > sessionMaxWriteMs) sessionMaxWriteMs = wMs
                                    if (sent) run.videoFramesSent++
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        emitHeartbeatAndStatsIfDue()
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val newFmt = codec.outputFormat
                        SessionTimeline.state("ENC_FMT", "INFO_OUTPUT_FORMAT_CHANGED $newFmt", connId)
                        val sps = AirPlayPacketFramer.extractNalFromCsd(newFmt, "csd-0")
                        val pps = AirPlayPacketFramer.extractNalFromCsd(newFmt, "csd-1")
                        if (sps != null && pps != null) {
                            val avcC = AirPlayPacketFramer.buildAvcC(sps, pps)
                            if (avcC.isNotEmpty()) {
                                val reconfig = avcCSent
                                val tsUs = SystemClock.elapsedRealtime() * 1000
                                val wStart = SystemClock.elapsedRealtime()
                                val sent = sendAirPlayPacket(run, socket, targetAddr, port, out, avcC, AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA, tsUs)
                                val wMs = SystemClock.elapsedRealtime() - wStart
                                if (wMs > windowMaxWriteMs) windowMaxWriteMs = wMs
                                if (wMs > sessionMaxWriteMs) sessionMaxWriteMs = wMs
                                if (sent) {
                                    avcCSent = true
                                    SessionTimeline.tx("AIRPLAY_CODEC", "type=1 avcC src=csd reconfig=$reconfig sps=${sps.size}B pps=${pps.size}B writeMs=$wMs", connId)
                                    log(ProbeLevel.OK, "AIRPLAY_UDP", "Sent codec data packet (type 1, avcC from csd, reconfig=$reconfig: ${sps.size}B SPS + ${pps.size}B PPS)")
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
                    val sleepTime = (33L - elapsed).coerceAtLeast(1L)
                    runCatching { Thread.sleep(sleepTime) }
                }
            }
        } catch (t: Throwable) {
            stopReason.set("error:${t.javaClass.simpleName}:${t.message}")
            SessionTimeline.err("AIRPLAY_STREAM", "Streaming error ($host:$port)", t, connId)
            log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Streaming error ($host:$port): ${t.message}")
        } finally {
            val reason = stopReason.get()
            run.stopFlag.set(true)
            runCatching { captureEngine?.stop(connId) }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            runCatching { socket?.close() }
            synchronized(startLock) {
                if (activeRun === run) activeRun = null
            }
            SessionTimeline.state(
                "AIRPLAY_STOP",
                "reason=$reason totalBytes=${run.totalBytesSent} pkts=${run.totalPacketsSent} " +
                    "frames=${run.videoFramesSent} keys=${run.keyframesSent} hb=$heartbeatsSent " +
                    "drops=${run.droppedPackets} sessionMaxWriteMs=$sessionMaxWriteMs",
                connId
            )
            log(ProbeLevel.INFO, "AIRPLAY_UDP", "AirPlay Streamer stopped ($reason). Total bytes: ${run.totalBytesSent}")
            run.onStopped?.invoke(reason)
        }
    }

    private fun sendAirPlayPacket(
        run: StreamRun,
        socket: DatagramSocket?,
        addr: InetAddress?,
        port: Int,
        out: OutputStream?,
        payload: ByteArray,
        type: Int,
        tsUs: Long
    ): Boolean {
        val wireTs = if (run.useQ3232) AirPlayPacketFramer.toNtpQ3232(tsUs) else tsUs
        val pkt = AirPlayPacketFramer.buildPacket(payload, type, wireTs)
        if (out != null) {
            out.write(pkt)
            out.flush()
            run.totalPacketsSent++
            run.totalBytesSent += pkt.size
            return true
        }
        if (socket == null || addr == null) return false
        if (pkt.size > AirPlayPacketFramer.MAX_DATAGRAM_BYTES) {
            run.droppedPackets++
            log(ProbeLevel.WARN, "AIRPLAY_UDP", "Access unit of ${payload.size}B exceeds the ${AirPlayPacketFramer.MAX_DATAGRAM_BYTES}B UDP limit - packet dropped")
            return false
        }
        return try {
            socket.send(DatagramPacket(pkt, pkt.size, addr, port))
            run.totalPacketsSent++
            run.totalBytesSent += pkt.size
            true
        } catch (_: Throwable) {
            run.droppedPackets++
            false
        }
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
