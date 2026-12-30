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
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HTTP/1.1 + CORS chunked live fragmented MP4 (`video/mp4`) runner for `/live.mp4`.
 *
 * Targets Google Cast Default Media Receiver (`CC1AD845`, which rejects `video/mp2t`
 * with `LOAD_FAILED` but natively plays CORS `video/mp4` fMP4) and modern MP4-capable
 * UPnP/DLNA MediaRenderers.
 */
object LiveFmp4HttpRunner {

    fun serve(
        sock: Socket,
        out: OutputStream,
        isHeadOnly: Boolean,
        remote: String,
        connId: Int,
        isServerRunning: () -> Boolean,
        drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
        onLog: (ProbeLogEntry) -> Unit,
        videoPlan: VideoPlan? = null,
        captureHub: ScreenCaptureHub? = null
    ) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: video/mp4\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Expose-Headers: Content-Type, Content-Length\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "TransferMode.dlna.org: Streaming\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()
        SessionTimeline.tx("FMP4_HTTP", "200 OK chunked video/mp4 remote=$remote head=$isHeadOnly", connId)
        if (isHeadOnly) return

        runCatching {
            sock.soTimeout = 0
            sock.tcpNoDelay = true
        }

        val width = (videoPlan?.width ?: 1280).coerceIn(640, 1920)
        val height = (videoPlan?.height ?: 720).coerceIn(360, 1080)
        val fps = (videoPlan?.fps ?: 30).coerceIn(15, 60)
        val bitrate = (videoPlan?.bitrateBps ?: 4_500_000).coerceIn(1_500_000, 8_000_000)
        val iFrameSec = (videoPlan?.iFrameIntervalSec ?: 1).coerceIn(1, 2)
        val wantScreen = (videoPlan == null || videoPlan.captureSource == CaptureSource.LIVE_SCREEN) &&
            captureHub?.isActive() == true
        val frameTicks = (Fmp4Muxer.TIMESCALE / fps).coerceAtLeast(1)

        val bufferedOut = BufferedOutputStream(out, 32 * 1024)
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var attachedToHub = false
        val revoked = AtomicBoolean(false)
        var totalBytes = 0L
        var emittedFrames = 0L

        fun writeHttpChunk(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            val prefix = "${Integer.toHexString(bytes.size)}\r\n".toByteArray(Charsets.US_ASCII)
            bufferedOut.write(prefix)
            bufferedOut.write(bytes)
            bufferedOut.write(CRLF)
            bufferedOut.flush()
            totalBytes += bytes.size
        }

        try {
            fun buildFormat(extras: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    if (extras) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        val prof = videoPlan?.avcProfile ?: MediaCodecInfo.CodecProfileLevel.AVCProfileMain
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
                        val repeatUs = (videoPlan?.repeatPreviousFrameAfterUs ?: 200_000L).coerceIn(33_000L, 250_000L)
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

            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.OK,
                    "FMP4_HTTP",
                    "Serving live fMP4 /live.mp4 (${width}x${height}@${fps}, video-only H.264) to $remote"
                )
            )

            val bufInfo = MediaCodec.BufferInfo()
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val t0 = SystemClock.elapsedRealtime()
            var lastStatMs = t0
            var lastStatBytes = 0L
            var patternSeq = 0L
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            var initSent = false
            var fragSeq = 0
            var firstPtsUs = -1L
            var lastDecodeTicks = -1L

            fun tryWriteInit() {
                val s = sps ?: return
                val p = pps ?: return
                if (initSent) return
                val initSeg = Fmp4Muxer.buildInitSegment(width, height, s, p, defaultFps = fps)
                writeHttpChunk(initSeg)
                initSent = true
                SessionTimeline.tx("FMP4_HTTP_INIT", "bytes=${initSeg.size} codec=${Fmp4Muxer.codecStringFromSps(s)}", connId)
            }

            while (isServerRunning() && !sock.isClosed && !revoked.get()) {
                if (!useRealScreen) {
                    val due = t0 + (1000L * patternSeq) / fps
                    val waitMs = due - SystemClock.elapsedRealtime()
                    if (waitMs > 0) runCatching { Thread.sleep(waitMs) }
                    if (!isServerRunning()) break
                    patternSeq++
                    val canvas = surf.lockHardwareCanvas()
                    drawPattern(canvas, width, height, patternSeq, paint)
                    surf.unlockCanvasAndPost(canvas)
                }

                // Drain ALL ready codec output buffers so CSD/FORMAT_CHANGED never stalls test-pattern frames
                var pollTimeoutUs = 20_000L
                while (isServerRunning() && !sock.isClosed) {
                    val outIdx = enc.dequeueOutputBuffer(bufInfo, pollTimeoutUs)
                    pollTimeoutUs = 0L
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = enc.outputFormat
                            AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-0")?.let { sps = it }
                            AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-1")?.let { pps = it }
                            tryWriteInit()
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

                                if (isConfig || isKey) {
                                    val (foundSps, foundPps) = Fmp4Muxer.extractSpsPps(raw)
                                    if (foundSps != null) sps = foundSps
                                    if (foundPps != null) pps = foundPps
                                    tryWriteInit()
                                }

                                if (!isConfig && initSent && (emittedFrames > 0L || isKey)) {
                                    val avcc = Fmp4Muxer.annexBToAvccSample(raw)
                                    if (avcc.isNotEmpty()) {
                                        fragSeq++
                                        val decodeTicks = if (useRealScreen) {
                                            if (firstPtsUs < 0L) firstPtsUs = bufInfo.presentationTimeUs
                                            val relUs = (bufInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                            val rawTicks = (relUs * Fmp4Muxer.TIMESCALE.toLong()) / 1_000_000L
                                            if (lastDecodeTicks >= 0L && rawTicks <= lastDecodeTicks) lastDecodeTicks + 1L else rawTicks
                                        } else {
                                            emittedFrames * frameTicks.toLong()
                                        }
                                        val dur = if (lastDecodeTicks >= 0L && useRealScreen) {
                                            (decodeTicks - lastDecodeTicks).toInt().coerceIn(frameTicks / 2, Fmp4Muxer.TIMESCALE / 2)
                                        } else {
                                            frameTicks
                                        }
                                        lastDecodeTicks = decodeTicks
                                        val frag = Fmp4Muxer.buildMediaFragment(
                                            seqNumber = fragSeq,
                                            decodeTimeTicks = decodeTicks,
                                            sampleDurationTicks = dur,
                                            avccSampleBytes = avcc,
                                            isKeyframe = isKey
                                        )
                                        writeHttpChunk(frag)
                                        emittedFrames++
                                    }
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                        }
                        else -> break
                    }
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatMs
                if (dt >= 2_000L) {
                    val deltaB = totalBytes - lastStatBytes
                    val mbps = (deltaB * 8.0) / (dt * 1000.0)
                    SessionTimeline.tx(
                        "FMP4_HTTP_STAT",
                        "frames=$emittedFrames rateMbps=${"%.2f".format(Locale.US, mbps)} totalBytes=$totalBytes",
                        connId
                    )
                    lastStatMs = now
                    lastStatBytes = totalBytes
                }
            }
            runCatching {
                bufferedOut.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                bufferedOut.flush()
            }
        } catch (t: Throwable) {
            SessionTimeline.err("FMP4_HTTP", "fMP4 HTTP stream ended ($remote)", t, connId)
        } finally {
            if (attachedToHub) {
                runCatching { captureHub?.detachOutputSurface(inputSurface, connId) }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "FMP4_HTTP", "fMP4 HTTP closed ($remote, frames=$emittedFrames)"))
        }
    }

    private val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)
}
