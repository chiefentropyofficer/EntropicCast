package com.entropic.cast.stream

import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.VideoPlan
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Profile- and VideoPlan-driven MPEG-TS HTTP streaming runner.
 * Supports BOTH:
 *  - Real live screen capture via [ScreenCaptureHub] (VirtualDisplay -> MediaCodec Surface -> 90 kHz PTS),
 *  - Test-pattern canvas mode (when CaptureSource.TEST_PATTERN or no live capture hub).
 * Preserves MuxProfile.MPEG_TS (1,799,999,984 B Andowl Q-713 baseline) verbatim while
 * supporting MuxProfile.MPEG_TS_LIVE (endless strict-TV live TS at up to 1080p High + QP cap).
 */
object TsStreamRunner {

    /**
     * Computes the zero-byte padding (0..187) needed after a mid-stream HTTP Range offset
     * so the next MPEG-TS 0x47 sync byte lands on an exact 188-byte packet boundary.
     */
    fun tsAlignmentPadBytes(rangeStart: Long): Int {
        if (rangeStart <= 0L) return 0
        return ((188L - (rangeStart % 188L)) % 188L).toInt()
    }

    fun serve(
        sock: Socket,
        out: OutputStream,
        isHeadOnly: Boolean,
        remote: String,
        connId: Int,
        profile: MuxProfile,
        isServerRunning: () -> Boolean,
        drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
        onLog: (ProbeLogEntry) -> Unit,
        videoPlan: VideoPlan? = null,
        captureHub: ScreenCaptureHub? = null,
        rangeStart: Long = 0L
    ) {
        val declaredLen = profile.declaredContentLengthBytes
        val isPartialResume = rangeStart > 0L && declaredLen != null && rangeStart < declaredLen
        val header = if (isPartialResume && declaredLen != null) {
            val remainingLen = declaredLen - rangeStart
            "HTTP/1.1 206 Partial Content\r\n" +
                "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
                "Content-Type: ${profile.mimeType}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                "Content-Range: bytes $rangeStart-${declaredLen - 1L}/$declaredLen\r\n" +
                "Content-Length: $remainingLen\r\n" +
                "Accept-Ranges: ${profile.acceptRanges}\r\n" +
                "TransferMode.dlna.org: Streaming\r\n" +
                "contentFeatures.dlna.org: ${profile.dlnaContentFeatures()}\r\n" +
                "Connection: close\r\n\r\n"
        } else {
            val contentLengthLine = declaredLen?.let { "Content-Length: $it\r\n" } ?: ""
            "HTTP/1.1 200 OK\r\n" +
                "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
                "Content-Type: ${profile.mimeType}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                contentLengthLine +
                "Accept-Ranges: ${profile.acceptRanges}\r\n" +
                "TransferMode.dlna.org: Streaming\r\n" +
                "contentFeatures.dlna.org: ${profile.dlnaContentFeatures()}\r\n" +
                "Connection: close\r\n\r\n"
        }

        SessionTimeline.tx("HTTP_RESP", "profile=${profile.id} rangeStart=$rangeStart remote=$remote headers=[$header]", connId)
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()
        if (isHeadOnly) return

        val capture = SessionTimeline.openTsCapture(connId, profile.id)
        val firstCloser = AtomicReference("unknown")
        val rxStopped = AtomicBoolean(false)

        runCatching { sock.soTimeout = 0 }

        val rxThread = Thread({
            val buf = ByteArray(1024)
            try {
                while (!rxStopped.get() && !sock.isClosed) {
                    val n = sock.getInputStream().read(buf)
                    if (n < 0) {
                        firstCloser.compareAndSet("unknown", "receiver_FIN")
                        SessionTimeline.rx("TCP_RX", "Receiver sent FIN (EOF)", connId)
                        break
                    }
                    if (n > 0) {
                        SessionTimeline.rx("TCP_RX", SessionTimeline.formatHexAndText(buf, 0, n), connId)
                    }
                }
            } catch (se: SocketException) {
                if (!rxStopped.get()) {
                    firstCloser.compareAndSet("unknown", "receiver_RST")
                    SessionTimeline.rx("TCP_RX", "Receiver socket exception: ${se.javaClass.simpleName}: ${se.message}", connId)
                }
            } catch (t: Throwable) {
                if (!rxStopped.get()) {
                    firstCloser.compareAndSet("unknown", "receiver_ERR")
                    SessionTimeline.err("TCP_RX", "Input reader error", t, connId)
                }
            }
        }, "ts-rx-c$connId").apply { isDaemon = true; start() }

        val bufferedOut = BufferedOutputStream(out, 16 * 1024)
        val countingOut = InstrumentedOutputStream(bufferedOut, capture)
        if (isPartialResume) {
            // Low-3: the 206 promises exactly (declaredLen - rangeStart) body bytes — the
            // 188-byte alignment pad is part of that promise, so clamp it too.
            val pad = minOf(tsAlignmentPadBytes(rangeStart).toLong(), declaredLen - rangeStart).toInt()
            if (pad > 0) {
                countingOut.write(ByteArray(pad))
            }
            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.OK,
                    "MPEG_TS",
                    "Resuming live MPEG-TS via 206 Partial Content @ bytes=$rangeStart- (188B sync pad=$pad B) for $remote"
                )
            )
        }
        val rawWidth = videoPlan?.width ?: 1280
        val rawHeight = videoPlan?.height ?: 720
        // Keep legacy declared-length 4 Mbps CBR TS strictly at <=720p & 3 Mbps so Android 4.1 decoders never choke
        val width = if (profile.declareLength) minOf(rawWidth, 1280) else rawWidth
        val height = if (profile.declareLength) minOf(rawHeight, 720) else rawHeight
        val fps = videoPlan?.fps ?: 30
        val rawBitrate = videoPlan?.bitrateBps ?: 5_000_000
        val bitrate = if (profile.declareLength) minOf(rawBitrate, 3_000_000) else rawBitrate
        val iFrameSec = videoPlan?.iFrameIntervalSec ?: 1
        val bitrateMode = if (profile.declareLength) {
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        } else {
            videoPlan?.bitrateMode ?: MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        }
        val wantScreen = (videoPlan == null || videoPlan.captureSource == CaptureSource.LIVE_SCREEN) &&
            captureHub?.isActive() == true
        val defaultProfile = if (profile.declareLength) {
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain
        } else {
            videoPlan?.avcProfile ?: MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        }
        val defaultLevel = when {
            profile.declareLength -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
            videoPlan?.avcLevel != null -> videoPlan.avcLevel
            width > 1280 || height > 720 -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
        }

        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var attachedToHub = false
        var muxer: MpegTsMuxer? = null
        val revoked = AtomicBoolean(false)

        try {
            fun buildFormat(lowLatencyExtras: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    if (lowLatencyExtras) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_PROFILE, defaultProfile)
                        setInteger(MediaFormat.KEY_LEVEL, defaultLevel)
                        if (!profile.declareLength && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 26)
                            setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 28)
                        }
                    } else {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        if (profile.declareLength) {
                            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                        } else {
                            videoPlan?.avcProfile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
                            videoPlan?.avcLevel?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
                        }
                    }
                    if (wantScreen) {
                        val minRepeat = if (profile.declareLength) 250_000L else 100_000L
                        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, maxOf(videoPlan?.repeatPreviousFrameAfterUs ?: minRepeat, minRepeat))
                        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                    }
                }

            var enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            try {
                enc.configure(buildFormat(lowLatencyExtras = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Throwable) {
                runCatching { enc.release() }
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec = enc
                enc.configure(buildFormat(lowLatencyExtras = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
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
                ) {
                    revoked.set(true)
                }
                attachedToHub = ok
                ok
            } else {
                false
            }

            runCatching {
                SessionTimeline.state(
                    "ENC_FMT",
                    "profile=${profile.id} src=${if (useRealScreen) "screen" else "pattern"} ${width}x${height}@${fps} bps=$bitrate input=${enc.inputFormat} output=${enc.outputFormat}",
                    connId
                )
            }

            val m = MpegTsMuxer(countingOut, profile = profile).apply { writePatAndPmt() }
            muxer = m
            val bufferInfo = MediaCodec.BufferInfo()
            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val t0 = SystemClock.elapsedRealtime()
            var audioStartMs = if (profile.declareLength && !useRealScreen) t0 else -1L
            var frameIndex = 0L
            var audioIndex = 0L
            var firstPtsUs = -1L
            var lastPatMs = t0
            var sawFirstIdr = false
            var cachedCodecConfig: ByteArray? = null
            var buffersLogged = 0
            var buffersSinceStat = 0
            var lastStatMs = t0
            var lastBytesForStat = 0L
            var lastNullsForStat = 0L
            var lastPacketsForStat = 0L
            // Low-3: on a 206 partial resume the write loop (video AUs, null-packet CBR
            // filler and all) is capped at the bytes the 206 PROMISED —
            // (declaredLen - rangeStart) minus the alignment pad already written — never
            // at the full declared length, which overran the 206 by rangeStart + pad bytes
            // at end-of-hour. The steady-state 200 path is unchanged.
            val targetTotalBytes = if (isPartialResume) {
                (declaredLen - rangeStart - tsAlignmentPadBytes(rangeStart)).coerceAtLeast(0L)
            } else {
                profile.declaredContentLengthBytes ?: Long.MAX_VALUE
            }

            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.OK,
                    "MPEG_TS",
                    "Started ${profile.id} (${if (useRealScreen) "REAL SCREEN" else "test pattern"}, ${width}x${height}, ${bitrate / 1000}k) for $remote (conn=c$connId)"
                )
            )

            var streaming = true
            while (isServerRunning() && streaming && !sock.isClosed && !revoked.get()) {
                if (!useRealScreen) {
                    val dueAt = profile.videoFrameDueMs(t0, frameIndex, fps)
                    val waitMs = dueAt - SystemClock.elapsedRealtime()
                    if (waitMs > 0) runCatching { Thread.sleep(waitMs) }
                    if (!isServerRunning()) break
                    frameIndex++
                }

                if (audioStartMs > 0L) {
                    val audioNowMs = SystemClock.elapsedRealtime()
                    while (MpegTsMuxer.audioFrameDueMs(audioStartMs, audioIndex) <= audioNowMs) {
                        if (m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE > targetTotalBytes) {
                            firstCloser.compareAndSet("unknown", "sender_EOF_declared_length")
                            streaming = false; break
                        }
                        m.writeSilentAudioFrame()
                        audioIndex++
                    }
                }
                if (!streaming) break

                if (!useRealScreen) {
                    val canvas = surf.lockHardwareCanvas()
                    drawPattern(canvas, width, height, frameIndex, renderPaint)
                    surf.unlockCanvasAndPost(canvas)
                }

                val dequeueTimeoutUs = if (useRealScreen) 20_000L else 10_000L
                var drained = false
                while (!drained && streaming && isServerRunning() && !revoked.get()) {
                    val outIndex = enc.dequeueOutputBuffer(bufferInfo, dequeueTimeoutUs)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            SessionTimeline.state("ENC_FMT", "INFO_OUTPUT_FORMAT_CHANGED ${enc.outputFormat}", connId)
                        }
                        outIndex >= 0 -> {
                            val outBuf = enc.getOutputBuffer(outIndex)
                            if (outBuf != null && bufferInfo.size > 0) {
                                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (buffersLogged < 100) {
                                    buffersLogged++
                                    SessionTimeline.state("ENC_BUF", "#$buffersLogged flags=${bufferInfo.flags} size=${bufferInfo.size} ptsUs=${bufferInfo.presentationTimeUs} cfg=$isConfig key=$isKey", connId)
                                }
                                buffersSinceStat++

                                if (isConfig && (profile.filterCodecConfig || useRealScreen)) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    cachedCodecConfig = ByteArray(bufferInfo.size).also { outBuf.get(it) }
                                    SessionTimeline.state("ENC_CFG", "Cached BUFFER_FLAG_CODEC_CONFIG (${bufferInfo.size}B) for ${profile.id}", connId)
                                } else if ((!profile.declareLength || useRealScreen) && !sawFirstIdr && !isKey && !isConfig) {
                                    // Live streams start strictly on first IDR so TV/dongle decoders lock cleanly
                                } else {
                                    if (isKey) {
                                        sawFirstIdr = true
                                        if (audioStartMs < 0L) audioStartMs = SystemClock.elapsedRealtime()
                                    }
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    var nalData = ByteArray(bufferInfo.size)
                                    outBuf.get(nalData)
                                    val csd = cachedCodecConfig
                                    if (isKey && csd != null && !hasSpsNal(nalData)) {
                                        nalData = ByteArray(csd.size + nalData.size).also {
                                            System.arraycopy(csd, 0, it, 0, csd.size)
                                            System.arraycopy(nalData, 0, it, csd.size, nalData.size)
                                        }
                                    }
                                    val explicitPts: Long? = if (useRealScreen && !isConfig) {
                                        if (firstPtsUs < 0L) firstPtsUs = bufferInfo.presentationTimeUs
                                        val relUs = (bufferInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                        (relUs * 90L) / 1000L
                                    } else {
                                        null
                                    }
                                    runCatching {
                                        val estTsPackets = (nalData.size + 14 + 183) / 184 + (if (isKey) 2 else 0) + 1
                                        val estTsBytes = estTsPackets * MpegTsMuxer.TS_PACKET_SIZE
                                        if (profile.declareLength && m.totalBytesSent + estTsBytes > targetTotalBytes) {
                                            while (m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE <= targetTotalBytes) {
                                                m.writeNullPacket()
                                            }
                                            firstCloser.compareAndSet("unknown", "sender_EOF_declared_length")
                                            streaming = false
                                        } else {
                                            val nowPat = SystemClock.elapsedRealtime()
                                            if (isKey || (!profile.declareLength && nowPat - lastPatMs >= 150L)) {
                                                m.writePatAndPmt()
                                                lastPatMs = nowPat
                                            }
                                            m.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps, explicitPtsTick = explicitPts)
                                            if (profile.declareLength) {
                                                val desired = profile.targetBytesForElapsedMs(SystemClock.elapsedRealtime() - t0)
                                                while (m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE <= desired &&
                                                    m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE <= targetTotalBytes
                                                ) {
                                                    m.writeNullPacket()
                                                }
                                                if (m.totalBytesSent >= targetTotalBytes) {
                                                    firstCloser.compareAndSet("unknown", "sender_EOF_declared_length")
                                                    streaming = false
                                                }
                                            }
                                        }
                                        countingOut.flush()
                                    }.onFailure { t ->
                                        val prior = firstCloser.get()
                                        val expected = prior == "receiver_FIN" || prior == "receiver_RST" || !isServerRunning()
                                        firstCloser.compareAndSet("unknown", if (!isServerRunning()) "sender_stop" else "sender_write_error")
                                        if (expected) {
                                            SessionTimeline.state("TCP_TX", "Write stopped after $prior for ${profile.id}: ${t.javaClass.simpleName}: ${t.message}", connId)
                                        } else {
                                            SessionTimeline.err("TCP_TX", "Write failed for ${profile.id}", t, connId)
                                        }
                                        streaming = false
                                        drained = true
                                    }
                                }
                            }
                            enc.releaseOutputBuffer(outIndex, false)
                        }
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> drained = true
                    }
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatMs
                if (dt >= 1000L) {
                    val bytesDelta = m.totalBytesSent - lastBytesForStat
                    val pktDelta = (m.totalPacketsSent - lastPacketsForStat).coerceAtLeast(1L)
                    val nullDelta = m.nullPacketsSent - lastNullsForStat
                    val mbps = (bytesDelta * 8.0) / (dt * 1000.0)
                    val nullPct = (nullDelta * 100.0) / pktDelta
                    val vPts = m.lastVideoPtsTick
                    val aPts = m.lastAudioPtsTick
                    val pcr = m.lastPcrTick
                    val maxBlockMs = countingOut.drainMaxBlockedWriteMs()

                    SessionTimeline.tx(
                        "TCP_STAT",
                        "profile=${profile.id} bytesPerSec=$bytesDelta maxBlockedWriteMs=$maxBlockMs totalBytes=${m.totalBytesSent} encBufs=$buffersSinceStat",
                        connId
                    )
                    SessionTimeline.state(
                        "MUX_STAT",
                        "profile=${profile.id} pcr=$pcr vPts=$vPts aPts=$aPts vMinusPcr=${vPts - pcr} aMinusPcr=${aPts - pcr} vMinusA=${vPts - aPts} nullPct=${"%.1f".format(Locale.US, nullPct)} rateMbps=${"%.2f".format(Locale.US, mbps)}",
                        connId
                    )
                    lastStatMs = now
                    lastBytesForStat = m.totalBytesSent
                    lastNullsForStat = m.nullPacketsSent
                    lastPacketsForStat = m.totalPacketsSent
                    buffersSinceStat = 0
                }
            }
            if (firstCloser.get() == "sender_EOF_declared_length" || !isServerRunning()) {
                runCatching { bufferedOut.flush() }
            }
            if (!isServerRunning()) firstCloser.compareAndSet("unknown", "sender_stop")
        } catch (t: Throwable) {
            firstCloser.compareAndSet("unknown", "sender_exception")
            SessionTimeline.err("MPEG_TS", "Stream ended (${profile.id}, $remote)", t, connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "MPEG_TS", "${profile.id} ended ($remote): ${t.javaClass.simpleName}: ${t.message}"))
        } finally {
            rxStopped.set(true)
            runCatching { rxThread.interrupt() }
            if (attachedToHub) {
                runCatching { captureHub?.detachOutputSurface(inputSurface, connId) }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            capture.close()
            SessionTimeline.state("TCP_CLOSE", "profile=${profile.id} firstCloser=${firstCloser.get()} totalBytes=${muxer?.totalBytesSent ?: 0} nullPkts=${muxer?.nullPacketsSent ?: 0}", connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "MPEG_TS", "${profile.id} stopped (closer=${firstCloser.get()}, sent=${muxer?.totalBytesSent ?: 0}B)"))
        }
    }

    private class InstrumentedOutputStream(
        private val delegate: OutputStream,
        private val capture: SessionTimeline.TsCaptureSink
    ) : OutputStream() {
        @Volatile private var maxBlockedMs = 0L

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            capture.write(b, off, len)
            val t0 = SystemClock.elapsedRealtime()
            delegate.write(b, off, len)
            val dt = SystemClock.elapsedRealtime() - t0
            if (dt > maxBlockedMs) maxBlockedMs = dt
        }

        override fun flush() {
            val t0 = SystemClock.elapsedRealtime()
            delegate.flush()
            val dt = SystemClock.elapsedRealtime() - t0
            if (dt > maxBlockedMs) maxBlockedMs = dt
        }

        fun drainMaxBlockedWriteMs(): Long {
            val v = maxBlockedMs
            maxBlockedMs = 0L
            return v
        }
    }

    private fun hasSpsNal(data: ByteArray): Boolean {
        var i = 0
        // R6: bound is size-3, not size-4 — a 3-byte start code (00 00 01) at position
        // size-4 has its NAL header as the buffer's FINAL byte; the old bound never
        // examined it (4-byte start codes stay covered by the hdrIdx bounds check).
        while (i < data.size - 3) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                val hdrIdx = when {
                    data[i + 2] == 1.toByte() -> i + 3
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> i + 4
                    else -> -1
                }
                if (hdrIdx in data.indices) {
                    val nalType = data[hdrIdx].toInt() and 0x1F
                    if (nalType == 7) return true
                    i = hdrIdx + 1
                    continue
                }
            }
            i++
        }
        return false
    }
}
