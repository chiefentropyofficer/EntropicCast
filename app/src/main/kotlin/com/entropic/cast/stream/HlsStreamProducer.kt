package com.entropic.cast.stream

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Live HLS 2-second segment generator and HTTP playlist/segment responder.
 * Extracted from TestStreamServer (Spec v5 D7) for modularity and readability (aiming for ~500 lines as a guideline, not a hard limit).
 */
class HlsStreamProducer(
    private val executor: ExecutorService,
    private val isServerRunning: () -> Boolean,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val startLock = Any()
    private val sessionGen = AtomicLong(0)
    private val hlsActive = AtomicBoolean(false)
    @Volatile private var activeDoneLatch: CountDownLatch? = null
    @Volatile private var hlsSeq = 0
    private val hlsSegments = ConcurrentHashMap<Int, ByteArray>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun reset() {
        synchronized(startLock) {
            sessionGen.incrementAndGet()
            hlsSeq = 0
            hlsSegments.clear()
        }
    }

    fun stop() {
        synchronized(startLock) {
            sessionGen.incrementAndGet()
            hlsActive.set(false)
        }
    }

    fun ensureStarted() {
        synchronized(startLock) {
            if (!hlsActive.get()) {
                val myGen = sessionGen.incrementAndGet()
                val prevLatch = activeDoneLatch
                val myLatch = CountDownLatch(1)
                activeDoneLatch = myLatch
                hlsActive.set(true)
                startEncoder(myGen, prevLatch, myLatch)
            }
        }
    }

    fun waitForLiveStartWindow() {
        var waited = 0
        while (isServerRunning() && hlsActive.get() && hlsSeq < LIVE_START_SEGMENTS && waited++ < WAIT_STEPS_BUDGET) {
            runCatching { Thread.sleep(100) }
        }
    }

    fun servePlaylist(out: OutputStream, connId: Int = 0, isHeadOnly: Boolean = false) {
        val cur = hlsSeq
        if (cur < LIVE_START_SEGMENTS) {
            val header = "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Type: application/vnd.apple.mpegurl\r\n" +
                "Content-Length: 0\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Retry-After: 1\r\n" +
                "Connection: close\r\n\r\n"
            SessionTimeline.tx("HTTP_RESP", "playlist withheld cur=$cur headers=[$header]", connId)
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()
            log(ProbeLevel.INFO, "HLS", "Live-start: only $cur segment(s) ready - playlist withheld, receiver retries")
            return
        }
        val windowSize = 5
        val startSeq = (cur - windowSize + 1).coerceAtLeast(1)
        val playlist = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:3")
            appendLine("#EXT-X-MEDIA-SEQUENCE:$startSeq")
            for (s in startSeq..cur) {
                appendLine("#EXTINF:2.0,")
                appendLine("segment_$s.ts")
            }
        }
        val bytes = playlist.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/vnd.apple.mpegurl\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "Expires: 0\r\n" +
            "Connection: close\r\n\r\n"
        SessionTimeline.tx("HTTP_RESP", "playlist startSeq=$startSeq cur=$cur headers=[$header]", connId)
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "HLS", "Served live.m3u8 (startSeq=$startSeq, cur=$cur)")
    }

    fun serveSegment(path: String, out: OutputStream, isHeadOnly: Boolean, connId: Int = 0) {
        val match = SEGMENT_RX.find(path)
        val num = match?.groupValues?.get(1)?.toIntOrNull()
        if (num == null) {
            val header = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            SessionTimeline.tx("HTTP_RESP", "seg=invalid path=$path headers=[$header]", connId)
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }
        var waited = 0
        var bytes = hlsSegments[num]
        while (bytes == null && num >= hlsSeq - 30 && isServerRunning() && waited++ < 30) {
            runCatching { Thread.sleep(100) }
            bytes = hlsSegments[num]
        }
        if (bytes == null) {
            val header = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            SessionTimeline.tx("HTTP_RESP", "seg=$num headers=[$header]", connId)
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()
            log(ProbeLevel.WARN, "HLS", "segment_$num.ts requested but unavailable - 404")
            return
        }
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: video/mp2t\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: public, max-age=10\r\n" +
            "Connection: close\r\n\r\n"
        SessionTimeline.tx("HTTP_RESP", "seg=$num headers=[$header]", connId)
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly && bytes.isNotEmpty()) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "HLS", "Served segment_$num.ts (${bytes.size}B)")
    }

    fun drawLiveTestPattern(canvas: Canvas, w: Int, h: Int, seq: Long, paint: Paint) {
        canvas.drawColor(Color.parseColor("#111214"))
        val barColors = intArrayOf(
            Color.parseColor("#191B1E"), Color.parseColor("#E05A2B"), Color.parseColor("#7DA678"),
            Color.parseColor("#D4A14A"), Color.parseColor("#C94A4A"), Color.parseColor("#4A7FB5"), Color.parseColor("#2A2D32")
        )
        val barWidth = w.toFloat() / barColors.size
        for (i in barColors.indices) {
            paint.color = barColors[i]
            canvas.drawRect(i * barWidth, 0f, (i + 1) * barWidth, 120f, paint)
        }
        val sweepX = ((seq % 60) / 60f) * w
        paint.color = Color.parseColor("#E05A2B"); paint.strokeWidth = 8f
        canvas.drawLine(sweepX, 120f, sweepX, h.toFloat(), paint)

        paint.typeface = Typeface.MONOSPACE
        paint.color = Color.parseColor("#ECEAE4"); paint.textSize = 46f
        canvas.drawText("ENTROPIC-CAST LIVE HLS", 70f, 240f, paint)
        paint.color = Color.parseColor("#E05A2B"); paint.textSize = 34f
        val timeStr = synchronized(timeFmt) { timeFmt.format(Date()) }
        canvas.drawText("FRAME #$seq | CLOCK: $timeStr", 70f, 320f, paint)
        paint.color = Color.parseColor("#7DA678"); paint.textSize = 28f
        canvas.drawText("1280x720 @ 30 FPS | 2.0s Segments | Monotonic PTS", 70f, 400f, paint)
    }

    private fun startEncoder(myGen: Long, prevLatch: CountDownLatch?, myLatch: CountDownLatch) {
        runCatching {
            executor.execute {
                val isCurrent = { isServerRunning() && hlsActive.get() && sessionGen.get() == myGen }
                var codec: MediaCodec? = null
                var inputSurface: Surface? = null
                try {
                    if (prevLatch != null) {
                        val released = runCatching { prevLatch.await(3_000, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                        if (!released) {
                            log(ProbeLevel.FAIL, "HLS", "Previous HLS encoder still releasing after 3s - aborting duplicate start")
                            return@execute
                        }
                    }
                    if (!isCurrent()) return@execute

                    log(ProbeLevel.STEP, "HLS", "Starting live HLS 2-second segment generator with 30fps pacing & monotonic PTS...")
                    val width = 1280; val height = 720; val fps = 30
                    val segmentDurationSec = 2
                    val framesPerSegment = fps * segmentDurationSec

                    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
                        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, segmentDurationSec)
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                        setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    }
                    val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    codec = enc
                    enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    inputSurface = enc.createInputSurface()
                    enc.start()

                    val bufferInfo = MediaCodec.BufferInfo()
                    var localSeq = 0L
                    var globalVideoPts = 0L
                    var globalAudioPtsF = 0L
                    var globalCcVideo = 0
                    var globalCcAudio = 0
                    val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                    val t0 = SystemClock.elapsedRealtime()
                    var frameIndex = 0L
                    var audioIndex = 0L

                    while (isCurrent()) {
                        val segStream = ByteArrayOutputStream()
                        val muxer = MpegTsMuxer(
                            segStream,
                            initialVideoPts = globalVideoPts,
                            initialAudioPtsF = globalAudioPtsF,
                            initialCcVideo = globalCcVideo,
                            initialCcAudio = globalCcAudio
                        ).apply { writePatAndPmt() }

                        for (f in 0 until framesPerSegment) {
                            if (!isCurrent()) break
                            val dueAt = t0 + (1000L * frameIndex) / fps
                            val waitMs = dueAt - SystemClock.elapsedRealtime()
                            if (waitMs > 0) runCatching { Thread.sleep(waitMs) }
                            if (!isCurrent()) break
                            frameIndex++
                            val audioNowMs = SystemClock.elapsedRealtime()
                            while (MpegTsMuxer.audioFrameDueMs(t0, audioIndex) <= audioNowMs) {
                                muxer.writeSilentAudioFrame()
                                audioIndex++
                            }
                            localSeq++
                            val canvas = inputSurface.lockHardwareCanvas()
                            drawLiveTestPattern(canvas, width, height, localSeq, renderPaint)
                            inputSurface.unlockCanvasAndPost(canvas)

                            var drained = false
                            while (!drained && isCurrent()) {
                                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 5_000)
                                when {
                                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                        SessionTimeline.state("HLS_ENC_FMT", "${codec.outputFormat}")
                                    }
                                    outIndex >= 0 -> {
                                        val outBuf = codec.getOutputBuffer(outIndex)
                                        if (outBuf != null && bufferInfo.size > 0) {
                                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                            if (!isConfig) {
                                                outBuf.position(bufferInfo.offset)
                                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                                val nalData = ByteArray(bufferInfo.size)
                                                outBuf.get(nalData)
                                                val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                                if (isKey) muxer.writePatAndPmt()
                                                muxer.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps)
                                            }
                                        }
                                        codec.releaseOutputBuffer(outIndex, false)
                                    }
                                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> drained = true
                                }
                            }
                        }

                        if (!isCurrent()) break
                        globalVideoPts = muxer.currentVideoPts
                        globalAudioPtsF = muxer.currentAudioPtsF
                        globalCcVideo = muxer.currentCcVideo
                        globalCcAudio = muxer.currentCcAudio

                        val segBytes = segStream.toByteArray()
                        synchronized(startLock) {
                            if (sessionGen.get() == myGen) {
                                val curSeq = ++hlsSeq
                                hlsSegments[curSeq] = segBytes
                                if (hlsSegments.size > 30) hlsSegments.remove(curSeq - 30)
                                log(ProbeLevel.OK, "HLS", "Generated segment_$curSeq.ts (${segBytes.size}B, PTS: $globalVideoPts)")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    SessionTimeline.err("HLS", "HLS Generator error", t)
                    log(ProbeLevel.FAIL, "HLS", "HLS Generator error: ${t.message}")
                } finally {
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    runCatching { inputSurface?.release() }
                    synchronized(startLock) {
                        if (sessionGen.get() == myGen) {
                            hlsActive.set(false)
                        }
                        if (activeDoneLatch === myLatch) {
                            activeDoneLatch = null
                        }
                    }
                    myLatch.countDown()
                }
            }
        }.onFailure { t ->
            synchronized(startLock) {
                if (sessionGen.get() == myGen) hlsActive.set(false)
                if (activeDoneLatch === myLatch) activeDoneLatch = null
            }
            myLatch.countDown()
            log(ProbeLevel.FAIL, "HLS", "Failed to start HLS encoder: ${t.message}")
        }
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        /** 6 x 2 s segments = 12 s live-start cushion before advertising the playlist. */
        private const val LIVE_START_SEGMENTS = 6
        private const val WAIT_STEPS_BUDGET = 300
        private val SEGMENT_RX = Regex("segment_(\\d+)\\.ts")
    }
}
