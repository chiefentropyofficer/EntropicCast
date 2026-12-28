package com.entropic.cast.stream

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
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
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real-time AirPlay UDP Video Streamer (AirPlay mirroring packet format).
 *
 * Grounded in the AirPlay screen-mirroring spec (openairplay) and the
 * RPiPlay/UxPlay receiver implementations:
 * - Every packet = 128-byte header (fields little-endian) + payload:
 *     0-3 payload size, 4-5 payload type, 6-7 option (0x1e for heartbeat),
 *     8-15 64-bit microsecond-since-boot timestamp (presentation time).
 * - Type 0 = video bitstream: payload is one H.264 access unit in
 *   length-prefixed (AVCC) NAL form - NOT Annex-B start codes.
 * - Type 1 = codec data (avcC record with SPS/PPS), sent before any video.
 * - Type 2 = heartbeat, sent every second; receivers reset the session
 *   after ~15 s without one.
 * - Direct transmission to the negotiated server UDP video port, or - for the
 *   classic mirroring dialect (AppleTV3,2 / Airplay/220.68 receivers) - to the
 *   TCP link opened by ClassicMirrorClient on port 7100, where the same
 *   128-byte-header records are written as one continuous stream.
 * - Hardware acceleration via MediaCodec (720p @ 30 FPS).
 * - Emits detailed 1-second transmission telemetry (FPS, bitrate, packet loss, drops).
 */
class AirPlayUdpStreamer(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val isStreaming = AtomicBoolean(false)

    @Volatile private var targetHost: String = ""
    @Volatile private var targetPort: Int = 0

    /** Classic mirroring TCP link (port 7100); null = the UDP path. */
    @Volatile private var mirrorLink: ClassicMirrorClient.MirrorLink? = null

    /** One-shot MediaProjection consent for real-screen mirroring; null = test pattern. */
    @Volatile private var capturePermission: ScreenCapturePermission? = null

    // Transmission telemetry (fields so the packet sender can account for them)
    private var totalPacketsSent = 0L
    private var totalBytesSent = 0L
    private var videoFramesSent = 0L
    private var keyframesSent = 0L
    private var droppedPackets = 0L

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun isRunning(): Boolean = isStreaming.get()

    fun startStreaming(
        host: String,
        port: Int,
        mirror: ClassicMirrorClient.MirrorLink? = null,
        capture: ScreenCapturePermission? = null
    ) {
        if (isStreaming.getAndSet(true)) {
            log(ProbeLevel.WARN, "AIRPLAY_UDP", "Streamer is already running")
            return
        }
        targetHost = host
        targetPort = port
        mirrorLink = mirror
        capturePermission = capture

        executor.execute {
            runStreamingLoop(host, port)
        }
    }

    fun stopStreaming() {
        if (isStreaming.getAndSet(false)) {
            log(ProbeLevel.INFO, "AIRPLAY_UDP", "Stopping UDP live stream...")
        }
    }

    private fun runStreamingLoop(host: String, port: Int) {
        log(ProbeLevel.STEP, "AIRPLAY_UDP", "Starting AirPlay RTP/UDP live stream to $host:$port ...")

        totalPacketsSent = 0
        totalBytesSent = 0
        videoFramesSent = 0
        keyframesSent = 0
        droppedPackets = 0

        val width = 1280
        val height = 720
        val fps = 30
        val targetBitrate = 3_000_000

        var socket: DatagramSocket? = null
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var captureEngine: ScreenCaptureEngine? = null

        // Classic mirroring rides the TCP link; the UDP path keeps its own socket.
        val mirror = mirrorLink
        val connId = mirror?.connId ?: 0
        val capturePerm = capturePermission
        val useRealScreen = mirror != null && capturePerm != null
        var out: OutputStream? = null
        var targetAddr: InetAddress? = null

        var avcCSent = false
        var lastHeartbeatMs = 0L
        var heartbeatsSent = 0L
        var buffersLogged = 0
        var windowMaxWriteMs = 0L
        var sessionMaxWriteMs = 0L
        var stopReason = "user_stop"

        try {
            if (mirror != null) {
                out = mirror.out
                SessionTimeline.state(
                    "AIRPLAY_START",
                    "lane=classic_tcp_7100 src=${if (useRealScreen) "screen" else "pattern"} target=$host:$port ${width}x${height}@${fps} bitrate=$targetBitrate",
                    connId
                )
                log(ProbeLevel.OK, "AIRPLAY_UDP", "Mirroring TCP stream -> $host:$port (classic 7100, src=${if (useRealScreen) "screen" else "pattern"})")
            } else {
                socket = DatagramSocket()
                socket.sendBufferSize = 512 * 1024
                targetAddr = InetAddress.getByName(host)
                SessionTimeline.state("AIRPLAY_START", "lane=udp src=pattern target=$host:$port ${width}x${height}@${fps} bitrate=$targetBitrate", connId)
            }

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                if (useRealScreen) {
                    // D11 (Spec v7 Phase 3A): let the encoder refine a still picture after rotation/idle.
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                    // D13 (Spec v7 Phase 3C): cap frames entering the encoder at 30 fps.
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
                        stopReason = "capture_revoked"
                        isStreaming.set(false)
                    }
                )
                if (!ok) {
                    stopReason = "capture_start_failed"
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

            // D12 (Spec v7 Phase 3B): run heartbeat and 1 Hz stats from inside the drain
            // loop so continuous 60 fps output cannot starve them; stays on this thread so
            // TCP records never interleave.
            fun emitHeartbeatAndStatsIfDue() {
                val beatNowMs = SystemClock.elapsedRealtime()
                if (beatNowMs - lastHeartbeatMs >= 1000) {
                    lastHeartbeatMs = beatNowMs
                    val wStart = SystemClock.elapsedRealtime()
                    val sent = sendAirPlayPacket(socket, targetAddr, port, out, ByteArray(0), PAYLOAD_TYPE_HEARTBEAT, beatNowMs * 1000)
                    val wMs = SystemClock.elapsedRealtime() - wStart
                    if (wMs > windowMaxWriteMs) windowMaxWriteMs = wMs
                    if (wMs > sessionMaxWriteMs) sessionMaxWriteMs = wMs
                    if (sent) heartbeatsSent++
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatsTime
                if (dt >= 1000L) {
                    val bytesDelta = totalBytesSent - lastBytes
                    val framesDelta = videoFramesSent - lastFrames
                    val currentFps = (framesDelta * 1000f) / dt
                    val currentMbps = (bytesDelta * 8f) / (dt * 1000f)
                    val totalKb = totalBytesSent / 1024
                    val statsTag = if (mirror != null) "AIRPLAY_7100_STATS" else "AIRPLAY_UDP_STATS"
                    val fpsStr = String.format(Locale.US, "%.1f", currentFps)
                    val mbpsStr = String.format(Locale.US, "%.2f", currentMbps)

                    SessionTimeline.tx(
                        statsTag,
                        "fps=$fpsStr mbps=$mbpsStr " +
                            "windowBytes=$bytesDelta totalKB=$totalKb pkts=$totalPacketsSent " +
                            "frames=$videoFramesSent keys=$keyframesSent hb=$heartbeatsSent " +
                            "drops=$droppedPackets maxBlockedWriteMs=$windowMaxWriteMs",
                        connId
                    )
                    log(
                        ProbeLevel.OK,
                        "AIRPLAY_UDP_STATS",
                        "-> $host:$port | FPS: $fpsStr | Rate: $mbpsStr Mbps | " +
                            "Total: ${totalKb}KB ($totalPacketsSent pkts) | Frames: $videoFramesSent (Keys: $keyframesSent) | " +
                            "HB: $heartbeatsSent | MaxWr: ${windowMaxWriteMs}ms | Drops: $droppedPackets"
                    )
                    lastStatsTime = now
                    lastBytes = totalBytesSent
                    lastFrames = videoFramesSent
                    windowMaxWriteMs = 0L
                }
            }

            while (isStreaming.get()) {
                val tStart = SystemClock.elapsedRealtime()

                if (!useRealScreen) {
                    localSeq++
                    // Render live test pattern directly to Surface
                    val canvas = inputSurface.lockHardwareCanvas()
                    drawLiveTestPattern(canvas, width, height, localSeq, renderPaint)
                    inputSurface.unlockCanvasAndPost(canvas)
                }

                // Drain output from encoder (longer wait when capturing real screen so static frames stay idle)
                val dequeueTimeoutUs = if (useRealScreen) 20_000L else 10_000L
                var drained = false
                while (!drained && isStreaming.get()) {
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

                            // D2: never forward BUFFER_FLAG_CODEC_CONFIG as a type 0 video record.
                            if (isConfig) {
                                SessionTimeline.state("ENC_CFG", "Skipped BUFFER_FLAG_CODEC_CONFIG (${bufferInfo.size}B)", connId)
                            } else {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val accessUnit = ByteArray(bufferInfo.size)
                                outBuf.get(accessUnit)

                                if (isKey) keyframesSent++

                                // AirPlay stream clock: microseconds since boot - what the
                                // mirroring receivers convert as presentation time.
                                val frameTsUs = SystemClock.elapsedRealtime() * 1000
                                val nals = splitAnnexBNals(accessUnit)

                                // Fallback if csd-0/csd-1 were not emitted on INFO_OUTPUT_FORMAT_CHANGED.
                                if (!avcCSent && isKey) {
                                    val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
                                    val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
                                    if (sps != null && pps != null) {
                                        val wStart = SystemClock.elapsedRealtime()
                                        val sent = sendAirPlayPacket(socket, targetAddr, port, out, buildAvcC(sps, pps), PAYLOAD_TYPE_CODEC_DATA, frameTsUs)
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

                                // Video (type 0): one packet per access unit; payload is the
                                // access unit in length-prefixed (AVCC) NAL form, not Annex-B.
                                val payload = lengthPrefixNals(nals)
                                if (payload.isNotEmpty()) {
                                    val wStart = SystemClock.elapsedRealtime()
                                    val sent = sendAirPlayPacket(socket, targetAddr, port, out, payload, PAYLOAD_TYPE_VIDEO, frameTsUs)
                                    val wMs = SystemClock.elapsedRealtime() - wStart
                                    if (wMs > windowMaxWriteMs) windowMaxWriteMs = wMs
                                    if (wMs > sessionMaxWriteMs) sessionMaxWriteMs = wMs
                                    if (sent) videoFramesSent++
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        emitHeartbeatAndStatsIfDue()
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val newFmt = codec.outputFormat
                        SessionTimeline.state("ENC_FMT", "INFO_OUTPUT_FORMAT_CHANGED $newFmt", connId)
                        // D2: send type 1 avcC directly from csd-0/csd-1 on format change (including rotation).
                        val sps = extractNalFromCsd(newFmt, "csd-0")
                        val pps = extractNalFromCsd(newFmt, "csd-1")
                        if (sps != null && pps != null) {
                            val reconfig = avcCSent
                            val tsUs = SystemClock.elapsedRealtime() * 1000
                            val wStart = SystemClock.elapsedRealtime()
                            val sent = sendAirPlayPacket(socket, targetAddr, port, out, buildAvcC(sps, pps), PAYLOAD_TYPE_CODEC_DATA, tsUs)
                            val wMs = SystemClock.elapsedRealtime() - wStart
                            if (wMs > windowMaxWriteMs) windowMaxWriteMs = wMs
                            if (wMs > sessionMaxWriteMs) sessionMaxWriteMs = wMs
                            if (sent) {
                                avcCSent = true
                                SessionTimeline.tx("AIRPLAY_CODEC", "type=1 avcC src=csd reconfig=$reconfig sps=${sps.size}B pps=${pps.size}B writeMs=$wMs", connId)
                                log(ProbeLevel.OK, "AIRPLAY_UDP", "Sent codec data packet (type 1, avcC from csd, reconfig=$reconfig: ${sps.size}B SPS + ${pps.size}B PPS)")
                            }
                        }
                    } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        drained = true
                    }
                }

                // Also tick while idle (no output buffers arriving on a static screen).
                emitHeartbeatAndStatsIfDue()

                if (!useRealScreen) {
                    val elapsed = SystemClock.elapsedRealtime() - tStart
                    val sleepTime = (33L - elapsed).coerceAtLeast(1L)
                    Thread.sleep(sleepTime)
                }
            }
        } catch (t: Throwable) {
            stopReason = "error:${t.javaClass.simpleName}:${t.message}"
            SessionTimeline.err("AIRPLAY_STREAM", "Streaming error ($host:$port)", t, connId)
            log(ProbeLevel.FAIL, "AIRPLAY_UDP", "Streaming error ($host:$port): ${t.message}")
        } finally {
            runCatching { captureEngine?.stop(connId) }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            runCatching { socket?.close() }
            capturePermission = null
            isStreaming.set(false)
            SessionTimeline.state(
                "AIRPLAY_STOP",
                "reason=$stopReason totalBytes=$totalBytesSent pkts=$totalPacketsSent " +
                    "frames=$videoFramesSent keys=$keyframesSent hb=$heartbeatsSent " +
                    "drops=$droppedPackets sessionMaxWriteMs=$sessionMaxWriteMs",
                connId
            )
            log(ProbeLevel.INFO, "AIRPLAY_UDP", "AirPlay Streamer stopped ($stopReason). Total bytes: $totalBytesSent")
        }
    }

    /**
     * Sends one AirPlay mirroring packet: a 128-byte header (fields little-endian
     * per the AirPlay spec and RPiPlay/UxPlay receivers) followed by the payload.
     * Over TCP there is no datagram size limit; a broken link throws so the
     * streaming loop tears down through its error path.
     */
    private fun sendAirPlayPacket(socket: DatagramSocket?, addr: InetAddress?, port: Int, out: OutputStream?, payload: ByteArray, type: Int, tsUs: Long): Boolean {
        val pkt = ByteArray(HEADER_SIZE + payload.size)
        writeLeInt(pkt, 0, payload.size)   // bytes 0-3: payload size
        writeLeShort(pkt, 4, type)          // bytes 4-5: payload type
        writeLeShort(pkt, 6, if (type == PAYLOAD_TYPE_HEARTBEAT) 0x1e else 6) // bytes 6-7: option
        for (i in 0 until 7) pkt[8 + i] = ((tsUs shr (8 * i)) and 0xFF).toByte() // bytes 8-15: 64-bit LE timestamp
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, pkt, HEADER_SIZE, payload.size)
        if (out != null) {
            out.write(pkt)   // classic mirroring: same record framing, TCP transport
            out.flush()
            totalPacketsSent++
            totalBytesSent += pkt.size
            return true
        }
        if (socket == null || addr == null) return false
        if (pkt.size > MAX_DATAGRAM_BYTES) {
            droppedPackets++
            log(ProbeLevel.WARN, "AIRPLAY_UDP", "Access unit of ${payload.size}B exceeds the ${MAX_DATAGRAM_BYTES}B UDP limit - packet dropped (lower the bitrate or shorten the GOP)")
            return false
        }
        return try {
            socket.send(DatagramPacket(pkt, pkt.size, addr, port))
            totalPacketsSent++
            totalBytesSent += pkt.size
            true
        } catch (e: Throwable) {
            droppedPackets++
            false
        }
    }

    private fun writeLeInt(b: ByteArray, off: Int, v: Int) {
        for (i in 0 until 4) b[off + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    private fun writeLeShort(b: ByteArray, off: Int, v: Int) {
        for (i in 0 until 2) b[off + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    /** Extracts a single raw NAL unit from a MediaFormat csd buffer (strips Annex-B start code). */
    private fun extractNalFromCsd(format: MediaFormat, key: String): ByteArray? {
        if (!format.containsKey(key)) return null
        val buf = format.getByteBuffer(key) ?: return null
        val dup = buf.duplicate()
        val raw = ByteArray(dup.remaining())
        dup.get(raw)
        if (raw.isEmpty()) return null
        val nals = splitAnnexBNals(raw)
        return nals.firstOrNull { it.isNotEmpty() } ?: raw
    }

    /**
     * Converts an Annex-B access unit into length-prefixed (AVCC) NAL form:
     * each NAL preceded by its 4-byte big-endian size, as AirPlay expects.
     */
    private fun lengthPrefixNals(nals: List<ByteArray>): ByteArray {
        if (nals.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            if (nal.isEmpty()) continue
            out.write((nal.size shr 24) and 0xFF)
            out.write((nal.size shr 16) and 0xFF)
            out.write((nal.size shr 8) and 0xFF)
            out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    /** Builds the avcC (NALUnitLength-size-4) record from raw SPS and PPS NALs. */
    private fun buildAvcC(sps: ByteArray, pps: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(1)                               // version
        out.write(sps[1].toInt() and 0xFF)         // profile
        out.write(sps[2].toInt() and 0xFF)         // compatibility
        out.write(sps[3].toInt() and 0xFF)         // level
        out.write(0xFF)                            // 6 reserved bits + NAL length size - 1 (=3)
        out.write(0xE1)                            // 3 reserved bits + SPS count (=1)
        out.write((sps.size shr 8) and 0xFF); out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(0x01)                            // PPS count
        out.write((pps.size shr 8) and 0xFF); out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }

    /** Splits an Annex-B byte stream into individual raw NAL units (without start code). */
    private fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val nals = mutableListOf<ByteArray>()
        var i = 0
        var start = -1
        while (i < data.size - 3) {
            val is4 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            val is3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            if (is4 || is3) {
                if (start != -1) {
                    val nal = ByteArray(i - start)
                    System.arraycopy(data, start, nal, 0, nal.size)
                    nals.add(nal)
                }
                start = if (is4) i + 4 else i + 3
                i = start
            } else {
                i++
            }
        }
        if (start != -1 && start < data.size) {
            val nal = ByteArray(data.size - start)
            System.arraycopy(data, start, nal, 0, nal.size)
            nals.add(nal)
        }
        return nals
    }

    private fun drawLiveTestPattern(canvas: Canvas, w: Int, h: Int, seq: Long, paint: Paint) {
        canvas.drawColor(Color.parseColor("#090D12"))

        // Color bars top section
        val barColors = intArrayOf(
            Color.parseColor("#18212E"),
            Color.parseColor("#00E5FF"),
            Color.parseColor("#10B981"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#EF4444"),
            Color.parseColor("#3B82F6"),
            Color.parseColor("#233042")
        )
        val barWidth = w.toFloat() / barColors.size
        for (i in barColors.indices) {
            paint.color = barColors[i]
            canvas.drawRect(i * barWidth, 0f, (i + 1) * barWidth, 120f, paint)
        }

        // Sweeping cyan pulse bar
        val t = (seq % 60) / 60f
        val sweepX = t * w
        paint.color = Color.parseColor("#00E5FF")
        paint.strokeWidth = 8f
        canvas.drawLine(sweepX, 120f, sweepX, h.toFloat(), paint)

        // Live HUD
        paint.typeface = Typeface.MONOSPACE
        paint.color = Color.parseColor("#F1F5F9")
        paint.textSize = 46f
        canvas.drawText("AIRPLAY MIRRORING LIVE", 70f, 240f, paint)

        paint.color = Color.parseColor("#00E5FF")
        paint.textSize = 34f
        val timeStr = timeFmt.format(Date())
        canvas.drawText("FRAME #$seq | CLOCK: $timeStr", 70f, 320f, paint)

        paint.color = Color.parseColor("#10B981")
        paint.textSize = 28f
        canvas.drawText(
            if (mirrorLink != null) "1280x720 @ 30 FPS | HW: c2.qti.avc.encoder | TCP 7100 CLASSIC MIRROR"
            else "1280x720 @ 30 FPS | HW: c2.qti.avc.encoder | UDP Port: $targetPort", 70f, 400f, paint
        )
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val HEADER_SIZE = 128
        private const val MAX_DATAGRAM_BYTES = 65507

        /** AirPlay mirroring payload types (see class docs). */
        private const val PAYLOAD_TYPE_VIDEO = 0
        private const val PAYLOAD_TYPE_CODEC_DATA = 1
        private const val PAYLOAD_TYPE_HEARTBEAT = 2
    }
}
