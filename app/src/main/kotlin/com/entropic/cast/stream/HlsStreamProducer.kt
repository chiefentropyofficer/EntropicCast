package com.entropic.cast.stream

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.VideoPlan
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
 * Parameterized Live HLS segment producer supporting BOTH:
 *  - Real live screen capture via [ScreenCaptureHub] (VirtualDisplay -> GPU pacer -> MediaCodec Surface),
 *  - Test-pattern canvas mode (when CaptureSource.TEST_PATTERN or no live capture hub).
 * Honors PackPlan segment duration (1s fast vs 2s cushioned), start cushion (2 vs 4 segments),
 * and playlist window size (3 segs for modern TVs, 6 segs = 12s for legacy 5s-polling Android 4.x).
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

    /**
     * R6 (M-H): absolute, NEVER-regressing media sequence number (RFC 8216 §4.3.3.2 —
     * EXT-X-MEDIA-SEQUENCE must not decrease within a session). The old code zeroed it on
     * every reset/supersede, so a client already live at sequence N saw the number go
     * backward and its segment_(N+1).ts requests 404'd. A timeline break (parameter
     * supersede / server takeover reset) is now signaled with EXT-X-DISCONTINUITY instead.
     */
    @Volatile private var hlsSeq = 0

    /** First segment number of the CURRENT timeline; > 1 means a break happened before it. */
    @Volatile private var timelineFirstSeq = 1

    @Volatile private var activeSegmentSec = 2
    @Volatile private var activeStartSegments = 2
    @Volatile private var activeWindowSize = 3
    @Volatile private var activeVideoPlan: VideoPlan? = null
    @Volatile private var activeCaptureHub: ScreenCaptureHub? = null

    /** R6 (L-12): a segment's bytes plus its REAL produced duration (wall span of the cut). */
    private data class Seg(val bytes: ByteArray, val durationSec: Double)

    private val hlsSegments = ConcurrentHashMap<Int, Seg>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** Segments produced by the CURRENT timeline (0 right after a reset/supersede). */
    private fun producedThisTimeline(): Int = hlsSeq - timelineFirstSeq + 1

    private fun clearTimelineForRestart() {
        // Keep hlsSeq monotonic (see field KDoc); the new timeline starts at hlsSeq + 1.
        timelineFirstSeq = hlsSeq + 1
        hlsSegments.clear()
    }

    fun reset() {
        synchronized(startLock) {
            sessionGen.incrementAndGet()
            // M-10(a): a reset during an active encoder must clear the active flag too — the
            // generation-guarded encoder finally never clears it on a gen change, which wedged
            // ensureStarted() into a permanent no-op.
            hlsActive.set(false)
            clearTimelineForRestart()
        }
    }

    fun stop() {
        synchronized(startLock) {
            sessionGen.incrementAndGet()
            hlsActive.set(false)
        }
    }

    fun ensureStarted(
        videoPlan: VideoPlan? = null,
        segmentDurationSec: Int = 2,
        startSegments: Int = 2,
        windowSize: Int = 3,
        captureHub: ScreenCaptureHub? = null
    ) {
        synchronized(startLock) {
            if (hlsActive.get()) {
                val segSec = segmentDurationSec.coerceIn(1, 4)
                val win = windowSize.coerceIn(3, 8)
                if (segSec == activeSegmentSec && win == activeWindowSize &&
                    videoPlan == activeVideoPlan && captureHub === activeCaptureHub
                ) {
                    // M-10(b): identical parameters — keep today's no-op.
                    return
                }
                // M-10(b): supersede the stale loop with the new parameters. The generation
                // bump below makes the old loop observe staleness and exit; startEncoder then
                // gives it a brief moment to hand off via the previous done-latch.
            }
            activeVideoPlan = videoPlan
            activeCaptureHub = captureHub
            activeSegmentSec = segmentDurationSec.coerceIn(1, 4)
            activeStartSegments = startSegments.coerceIn(1, 6)
            activeWindowSize = windowSize.coerceIn(3, 8)
            // R6 (M-H): supersedes the previous timeline without regressing the media
            // sequence — the break is signaled with EXT-X-DISCONTINUITY in the playlist.
            clearTimelineForRestart()
            val myGen = sessionGen.incrementAndGet()
            val prevLatch = activeDoneLatch
            val myLatch = CountDownLatch(1)
            activeDoneLatch = myLatch
            hlsActive.set(true)
            startEncoder(myGen, prevLatch, myLatch, videoPlan, activeSegmentSec, captureHub)
        }
    }

    fun waitForLiveStartWindow() {
        var waited = 0
        val target = activeStartSegments.coerceIn(1, 6)
        // R6: gate on the CURRENT timeline's produced count — the absolute hlsSeq no
        // longer resets, so the old comparison would pass instantly after a restart.
        while (isServerRunning() && hlsActive.get() && producedThisTimeline() < target && waited++ < WAIT_STEPS_BUDGET) {
            runCatching { Thread.sleep(100) }
        }
    }

    fun servePlaylist(out: OutputStream, connId: Int = 0, isHeadOnly: Boolean = false) {
        val cur = hlsSeq
        val minStart = activeStartSegments.coerceIn(1, 6)
        val produced = producedThisTimeline()
        if (produced < minStart) {
            val header = "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Type: application/vnd.apple.mpegurl\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Content-Length: 0\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Retry-After: 1\r\n" +
                "Connection: close\r\n\r\n"
            SessionTimeline.tx("HTTP_RESP", "playlist withheld produced=$produced min=$minStart headers=[$header]", connId)
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()
            log(ProbeLevel.INFO, "HLS", "Live-start: $produced/$minStart segment(s) ready - playlist withheld, receiver retries")
            return
        }
        val windowSize = activeWindowSize.coerceIn(3, 8)
        // R6 (M-H): never advertise a segment from before the timeline break — the map
        // was cleared, so those numbers 404. The window floors at the timeline's first
        // segment and the break is signaled with a leading EXT-X-DISCONTINUITY while the
        // window still touches it.
        val startSeq = maxOf(cur - windowSize + 1, timelineFirstSeq)
        val segSec = activeSegmentSec.coerceIn(1, 4)
        val targetDur = segSec + 1
        val timelineBreakInWindow = timelineFirstSeq > 1 && startSeq <= timelineFirstSeq && cur >= timelineFirstSeq
        val playlist = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:$targetDur")
            appendLine("#EXT-X-MEDIA-SEQUENCE:$startSeq")
            if (timelineBreakInWindow) appendLine("#EXT-X-DISCONTINUITY")
            for (s in startSeq..cur) {
                // R6 (L-12): the REAL produced duration (a forced-cut segment can exceed
                // the nominal segSec by the overtime grace + one frame — the old fixed
                // `${segSec}.0` misstated it; TARGETDURATION=segSec+1 still bounds the
                // rounded worst case, verified for 1/2/4s targets).
                val dur = hlsSegments[s]?.durationSec ?: segSec.toDouble()
                appendLine("#EXTINF:${"%.3f".format(Locale.US, dur)},")
                appendLine("segment_$s.ts")
            }
        }
        val bytes = playlist.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/vnd.apple.mpegurl\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "Expires: 0\r\n" +
            "Connection: close\r\n\r\n"
        SessionTimeline.tx("HTTP_RESP", "playlist startSeq=$startSeq cur=$cur win=$windowSize segSec=$segSec headers=[$header]", connId)
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "HLS", "Served live.m3u8 (startSeq=$startSeq, cur=$cur, win=$windowSize, ${segSec}s segs)")
    }

    fun serveSegment(path: String, out: OutputStream, isHeadOnly: Boolean, connId: Int = 0) {
        val match = SEGMENT_RX.find(path)
        val num = match?.groupValues?.get(1)?.toIntOrNull()
        if (num == null) {
            val header = "HTTP/1.1 404 Not Found\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            SessionTimeline.tx("HTTP_RESP", "seg=invalid path=$path headers=[$header]", connId)
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }
        var waited = 0
        var seg = hlsSegments[num]
        while (seg == null && num >= timelineFirstSeq && num >= hlsSeq - 30 && isServerRunning() && waited++ < 30) {
            runCatching { Thread.sleep(100) }
            seg = hlsSegments[num]
        }
        if (seg == null) {
            val header = "HTTP/1.1 404 Not Found\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            SessionTimeline.tx("HTTP_RESP", "seg=$num headers=[$header]", connId)
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()
            log(ProbeLevel.WARN, "HLS", "segment_$num.ts requested but unavailable - 404")
            return
        }
        val bytes = seg.bytes
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: video/mp2t\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: public, max-age=10\r\n" +
            "Connection: close\r\n\r\n"
        SessionTimeline.tx("HTTP_RESP", "seg=$num headers=[$header]", connId)
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly && bytes.isNotEmpty()) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "HLS", "Served segment_$num.ts (${bytes.size}B, ${"%.2f".format(Locale.US, seg.durationSec)}s)")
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
        canvas.drawText("${w}x${h} @ 30 FPS | ${activeSegmentSec}s Segments | Monotonic PTS", 70f, 400f, paint)
    }

    private fun startEncoder(
        myGen: Long,
        prevLatch: CountDownLatch?,
        myLatch: CountDownLatch,
        videoPlan: VideoPlan?,
        segmentDurationSec: Int,
        captureHub: ScreenCaptureHub?
    ) {
        runCatching {
            executor.execute {
                val revoked = AtomicBoolean(false)
                val isCurrent = { isServerRunning() && hlsActive.get() && sessionGen.get() == myGen && !revoked.get() }
                var codec: MediaCodec? = null
                var inputSurface: Surface? = null
                var attachedToHub = false
                try {
                    if (prevLatch != null) {
                        val released = runCatching { prevLatch.await(3_000, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                        if (!released) {
                            log(ProbeLevel.FAIL, "HLS", "Previous HLS encoder still releasing after 3s - aborting duplicate start")
                            return@execute
                        }
                    }
                    if (!isCurrent()) return@execute

                    val width = videoPlan?.width ?: 1280
                    val height = videoPlan?.height ?: 720
                    val fps = videoPlan?.fps ?: 30
                    val bitrate = videoPlan?.bitrateBps ?: 5_000_000
                    val bitrateMode = videoPlan?.bitrateMode ?: MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    val wantScreen = (videoPlan == null || videoPlan.captureSource == CaptureSource.LIVE_SCREEN) &&
                        captureHub?.isActive() == true
                    val defaultLevel = if (width > 1280 || height > 720) {
                        MediaCodecInfo.CodecProfileLevel.AVCLevel41
                    } else {
                        MediaCodecInfo.CodecProfileLevel.AVCLevel31
                    }

                    fun buildFormat(lowLatencyExtras: Boolean): MediaFormat =
                        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, segmentDurationSec)
                            setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                            if (lowLatencyExtras) {
                                setInteger(MediaFormat.KEY_LATENCY, 1)
                                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                                setInteger(MediaFormat.KEY_PRIORITY, 0)
                                setInteger(
                                    MediaFormat.KEY_PROFILE,
                                    videoPlan?.avcProfile ?: MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                                )
                                setInteger(
                                    MediaFormat.KEY_LEVEL,
                                    videoPlan?.avcLevel ?: defaultLevel
                                )
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 26)
                                    setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 28)
                                }
                            } else {
                                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                                videoPlan?.avcProfile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
                                videoPlan?.avcLevel?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
                            }
                            if (wantScreen) {
                                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, maxOf(videoPlan?.repeatPreviousFrameAfterUs ?: 250_000L, 250_000L))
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
                            steadyPacing = true
                        ) {
                            revoked.set(true)
                        }
                        attachedToHub = ok
                        ok
                    } else {
                        false
                    }
                    log(
                        ProbeLevel.STEP,
                        "HLS",
                        "Starting live HLS (${if (useRealScreen) "REAL SCREEN" else "test pattern"}, ${width}x${height}, ${bitrate / 1000}k, ${segmentDurationSec}s segs, start=$activeStartSegments)..."
                    )

                    val bufferInfo = MediaCodec.BufferInfo()
                    var localSeq = 0L
                    var globalVideoPts = 0L
                    var globalAudioPtsF = 0L
                    var globalCcVideo = 0
                    var globalCcAudio = 0
                    var firstPtsUs = -1L
                    val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                    val t0 = SystemClock.elapsedRealtime()
                    var frameIndex = 0L
                    var audioIndex = 0L

                    if (useRealScreen) {
                        // Steady-paced live-screen HLS segmenter: requests sync frame at segTargetMs and cuts cleanly on IDR
                        var segStream = ByteArrayOutputStream()
                        var muxer = MpegTsMuxer(
                            segStream,
                            initialVideoPts = globalVideoPts,
                            initialAudioPtsF = globalAudioPtsF,
                            initialCcVideo = globalCcVideo,
                            initialCcAudio = globalCcAudio
                        ).apply { writePatAndPmt() }
                        var segStartMs = SystemClock.elapsedRealtime()
                        var audioBaseMs = -1L
                        var segFrames = 0
                        var syncRequestedForSeg = false
                        val segTargetMs = segmentDurationSec * 1000L
                        val syncReqBundle = Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        }
                        var cachedCodecConfig: ByteArray? = null
                        // M-3/R3-M2/R5-6/R5-7: the overtime segment finalizes WITHOUT the
                        // held video AUs (dropped at the forced cut), and the silent-audio
                        // appender is bounded by an in-window check (writes stop at the
                        // segment target) with skip-advances through the excluded spans, so
                        // audio neither inflates the segment (stall included — the bound
                        // does not depend on the hold engaging) nor falls behind wall-anchored
                        // video. Honest contract: a forced-cut segment's VIDEO span can reach
                        // target + OVERTIME_GRACE_MS + one frame, exceeding the declared
                        // EXTINF/TARGETDURATION by up to the grace on that rare encoder-starved
                        // path; the normal in-window IDR cut keeps every segment inside the
                        // declared window, and audio never exceeds target by more than a frame.
                        val cutPolicy = SegmentCutPolicy(segTargetMs, holdBoundFrames = fps * 2)
                        val overtimeHold = ArrayList<Triple<ByteArray, Long, Boolean>>()

                        fun finalizeSegment() {
                            if (segFrames <= 0) return
                            globalVideoPts = muxer.currentVideoPts
                            globalAudioPtsF = muxer.currentAudioPtsF
                            globalCcVideo = muxer.currentCcVideo
                            globalCcAudio = muxer.currentCcAudio
                            // R6 (L-12): the segment's REAL produced duration (wall span of
                            // the cut, clamped to the forced-cut worst case the SegmentCutPolicy
                            // KDoc documents) — served as the honest EXTINF value.
                            val segDurSec = ((SystemClock.elapsedRealtime() - segStartMs).coerceIn(
                                100L, segTargetMs + 1_250L
                            )) / 1000.0
                            val segBytes = segStream.toByteArray()
                            synchronized(startLock) {
                                if (sessionGen.get() == myGen) {
                                    val curSeq = ++hlsSeq
                                    hlsSegments[curSeq] = Seg(segBytes, segDurSec)
                                    if (hlsSegments.size > 30) hlsSegments.remove(curSeq - 30)
                                    log(ProbeLevel.OK, "HLS", "Generated screen segment_$curSeq.ts (${segBytes.size}B, frames=$segFrames, ${"%.2f".format(Locale.US, segDurSec)}s)")
                                }
                            }
                            segStream = ByteArrayOutputStream()
                            muxer = MpegTsMuxer(
                                segStream,
                                initialVideoPts = globalVideoPts,
                                initialAudioPtsF = globalAudioPtsF,
                                initialCcVideo = globalCcVideo,
                                initialCcAudio = globalCcAudio
                            ).apply { writePatAndPmt() }
                            segStartMs = SystemClock.elapsedRealtime()
                            segFrames = 0
                            syncRequestedForSeg = false
                        }

                        while (isCurrent()) {
                            val nowMs = SystemClock.elapsedRealtime()
                            if (audioBaseMs > 0L) {
                                // R5-7 + R5-6 (the R3-M2 duration half, done right):
                                //  - Capture video PTS is WALL-anchored (explicitPts from the
                                //    encoder's presentationTimeUs), so a held/dropped frame
                                //    batch leaves a PTS gap the audio timeline must cross —
                                //    the R4-15 index-only advance froze the accumulator and
                                //    permanently offset audio behind video by every hold
                                //    duration, cumulative. skipSilentAudioFrame() advances
                                //    the exact accumulator without writing bytes, keeping
                                //    A/V locked through the gap.
                                //  - The in-window bound stops WRITES at the segment target:
                                //    `holding` only engages on a drained AU, so an encoder
                                //    zero-output stall (the encBufs=0 class) used to append
                                //    unbounded silent audio while the hold never engaged.
                                //    The span bound must not depend on the hold.
                                val holdingNow = cutPolicy.isHolding
                                while (MpegTsMuxer.audioFrameDueMs(audioBaseMs, audioIndex) <= nowMs) {
                                    val dueMs = MpegTsMuxer.audioFrameDueMs(audioBaseMs, audioIndex)
                                    val inWindow = dueMs - segStartMs <= segTargetMs
                                    if (inWindow && !holdingNow) muxer.writeSilentAudioFrame() else muxer.skipSilentAudioFrame()
                                    audioIndex++
                                }
                            }
                            if ((segFrames > 0 || cutPolicy.isHolding) && !syncRequestedForSeg && (nowMs - segStartMs) >= (segTargetMs - 80L).coerceAtLeast(200L)) {
                                syncRequestedForSeg = true
                                runCatching { enc.setParameters(syncReqBundle) }
                            }
                            val outIndex = enc.dequeueOutputBuffer(bufferInfo, 25_000)
                            when {
                                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    SessionTimeline.state("HLS_ENC_FMT", "src=screen ${enc.outputFormat}")
                                }
                                outIndex >= 0 -> {
                                    val outBuf = enc.getOutputBuffer(outIndex)
                                    if (outBuf != null && bufferInfo.size > 0) {
                                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                        if (isConfig) {
                                            // M-9(a): cache CSD like TsStreamRunner so IDR AUs lacking
                                            // in-band SPS/PPS can be repaired before muxing.
                                            outBuf.position(bufferInfo.offset)
                                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                            cachedCodecConfig = ByteArray(bufferInfo.size).also { outBuf.get(it) }
                                        } else {
                                            val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                            val elapsedSegMs = SystemClock.elapsedRealtime() - segStartMs
                                            if (firstPtsUs < 0L) {
                                                firstPtsUs = bufferInfo.presentationTimeUs
                                                audioBaseMs = SystemClock.elapsedRealtime()
                                                segStartMs = audioBaseMs
                                            }
                                            val relUs = (bufferInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                            val explicitPts = (relUs * 90L) / 1000L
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
                                            // M-9(b)/M-2/M-3: a segment must never begin with a non-key AU;
                                            // the cut decision is delegated to the pure SegmentCutPolicy so
                                            // the capture and test-pattern paths share identical semantics.
                                            var muxThisAu = true
                                            when (cutPolicy.decide(isKey, elapsedSegMs, segFrames)) {
                                                SegmentCutPolicy.Plan.MUX -> {}
                                                SegmentCutPolicy.Plan.HOLD -> {
                                                    muxThisAu = false
                                                    overtimeHold.add(Triple(nalData, explicitPts, isKey))
                                                }
                                                SegmentCutPolicy.Plan.CUT_THEN_MUX -> finalizeSegment()
                                                SegmentCutPolicy.Plan.CUT_DROP_HELD_THEN_MUX -> {
                                                    // R3-M2: the overtime segment finalizes WITHOUT the held
                                                    // frames, and they are DROPPED — they reference the old
                                                    // segment's GOP, so muxing them into the new segment (in
                                                    // any position) yields undecodable AUs and, ahead of the
                                                    // anchor, starts the segment with non-key AUs. This IDR
                                                    // anchors the new segment.
                                                    if (overtimeHold.isNotEmpty()) {
                                                        SessionTimeline.state(
                                                            "HLS_CUT",
                                                            "forced cut: dropped ${overtimeHold.size} held pre-IDR AUs at segment boundary"
                                                        )
                                                        overtimeHold.clear()
                                                    }
                                                    finalizeSegment()
                                                }
                                                SegmentCutPolicy.Plan.DROP_HELD_THEN_MUX -> {
                                                    // Segment already cut at the hold bound: these pre-IDR
                                                    // AUs are orphaned mid-GOP frames — drop.
                                                    overtimeHold.clear()
                                                }
                                                SegmentCutPolicy.Plan.CUT_DROP_HELD_KEEP_HOLDING -> {
                                                    // No IDR within the ~2s bound: drop held mid-GOP frames,
                                                    // cut, and keep holding so the next segment stays empty
                                                    // until a keyframe starts it.
                                                    overtimeHold.clear()
                                                    finalizeSegment()
                                                }
                                                SegmentCutPolicy.Plan.DROP_HELD_KEEP_HOLDING -> overtimeHold.clear()
                                            }
                                            if (muxThisAu) {
                                                if (isKey) muxer.writePatAndPmt()
                                                muxer.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps, explicitPtsTick = explicitPts)
                                                segFrames++
                                            }
                                        }
                                    }
                                    enc.releaseOutputBuffer(outIndex, false)
                                }
                            }
                        }
                    } else {
                        // M-2: the test-pattern path cuts segments on IDR-anchored MUXED
                        // frame counts through the same [SegmentCutPolicy] as the capture
                        // path (keyframe-anchored cut window + bounded forced-cut hold),
                        // NOT on the raw draw-iteration count — an encoder burst or lag can
                        // no longer shift the cut point off the encoder's IDR phase and
                        // start a published segment mid-GOP.
                        var segStream = ByteArrayOutputStream()
                        var muxer = MpegTsMuxer(
                            segStream,
                            initialVideoPts = globalVideoPts,
                            initialAudioPtsF = globalAudioPtsF,
                            initialCcVideo = globalCcVideo,
                            initialCcAudio = globalCcAudio
                        ).apply { writePatAndPmt() }
                        var segStartMs = SystemClock.elapsedRealtime()
                        var segFrames = 0
                        var syncRequestedForSeg = false
                        val segTargetMs = segmentDurationSec * 1000L
                        val syncReqBundle = Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        }
                        val cutPolicy = SegmentCutPolicy(segTargetMs, holdBoundFrames = fps * 2)
                        val heldAus = ArrayList<Pair<ByteArray, Boolean>>()

                        fun finalizeSegment() {
                            if (segFrames <= 0) return
                            globalVideoPts = muxer.currentVideoPts
                            globalAudioPtsF = muxer.currentAudioPtsF
                            globalCcVideo = muxer.currentCcVideo
                            globalCcAudio = muxer.currentCcAudio
                            // R6 (L-12): same honest-duration treatment as the capture path.
                            val segDurSec = ((SystemClock.elapsedRealtime() - segStartMs).coerceIn(
                                100L, segTargetMs + 1_250L
                            )) / 1000.0
                            val segBytes = segStream.toByteArray()
                            synchronized(startLock) {
                                if (sessionGen.get() == myGen) {
                                    val curSeq = ++hlsSeq
                                    hlsSegments[curSeq] = Seg(segBytes, segDurSec)
                                    if (hlsSegments.size > 30) hlsSegments.remove(curSeq - 30)
                                    log(ProbeLevel.OK, "HLS", "Generated segment_$curSeq.ts (${segBytes.size}B, PTS: $globalVideoPts, ${"%.2f".format(Locale.US, segDurSec)}s)")
                                }
                            }
                            segStream = ByteArrayOutputStream()
                            muxer = MpegTsMuxer(
                                segStream,
                                initialVideoPts = globalVideoPts,
                                initialAudioPtsF = globalAudioPtsF,
                                initialCcVideo = globalCcVideo,
                                initialCcAudio = globalCcAudio
                            ).apply { writePatAndPmt() }
                            segStartMs = SystemClock.elapsedRealtime()
                            segFrames = 0
                            syncRequestedForSeg = false
                        }

                        while (isCurrent()) {
                            val dueAt = t0 + (1000L * frameIndex) / fps
                            val waitMs = dueAt - SystemClock.elapsedRealtime()
                            if (waitMs > 0) runCatching { Thread.sleep(waitMs) }
                            if (!isCurrent()) break
                            frameIndex++
                            val audioNowMs = SystemClock.elapsedRealtime()
                            // R5-6 + R5-7: same in-window span bound as the capture path —
                            // an encoder stall can no longer inflate the segment (the hold
                            // never engages without a drained AU, so the bound must not
                            // depend on it). The SKIP differs from the capture path
                            // deliberately: pattern video PTS is MUXED-COUNT-anchored
                            // (writeAccessUnit advances it per written frame), so dropped
                            // video and index-only-advanced audio lag the wall EQUALLY and
                            // stay locked — advancing the accumulator here would desync the
                            // pattern path in the opposite direction.
                            val holdingNow = cutPolicy.isHolding
                            while (MpegTsMuxer.audioFrameDueMs(t0, audioIndex) <= audioNowMs) {
                                val dueMs = MpegTsMuxer.audioFrameDueMs(t0, audioIndex)
                                val inWindow = dueMs - segStartMs <= segTargetMs
                                if (inWindow && !holdingNow) muxer.writeSilentAudioFrame()
                                audioIndex++
                            }
                            localSeq++
                            val canvas = surf.lockHardwareCanvas()
                            drawLiveTestPattern(canvas, width, height, localSeq, renderPaint)
                            surf.unlockCanvasAndPost(canvas)

                            if ((segFrames > 0 || cutPolicy.isHolding) && !syncRequestedForSeg &&
                                (audioNowMs - segStartMs) >= (segTargetMs - 80L).coerceAtLeast(200L)
                            ) {
                                syncRequestedForSeg = true
                                runCatching { enc.setParameters(syncReqBundle) }
                            }

                            var drained = false
                            while (!drained && isCurrent()) {
                                val outIndex = enc.dequeueOutputBuffer(bufferInfo, 5_000)
                                when {
                                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                        SessionTimeline.state("HLS_ENC_FMT", "${enc.outputFormat}")
                                    }
                                    outIndex >= 0 -> {
                                        val outBuf = enc.getOutputBuffer(outIndex)
                                        if (outBuf != null && bufferInfo.size > 0) {
                                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                            if (!isConfig) {
                                                outBuf.position(bufferInfo.offset)
                                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                                val nalData = ByteArray(bufferInfo.size)
                                                outBuf.get(nalData)
                                                val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                                val elapsedSegMs = SystemClock.elapsedRealtime() - segStartMs
                                                var muxThisAu = true
                                                when (cutPolicy.decide(isKey, elapsedSegMs, segFrames)) {
                                                    SegmentCutPolicy.Plan.MUX -> {}
                                                    SegmentCutPolicy.Plan.HOLD -> {
                                                        muxThisAu = false
                                                        heldAus.add(nalData to isKey)
                                                    }
                                                    SegmentCutPolicy.Plan.CUT_THEN_MUX -> finalizeSegment()
                                                    SegmentCutPolicy.Plan.CUT_DROP_HELD_THEN_MUX -> {
                                                        // R3-M2: finalize the overtime segment without the
                                                        // held frames and DROP them (old-GOP P-frames are
                                                        // undecodable in the new segment); this IDR anchors
                                                        // the new segment.
                                                        if (heldAus.isNotEmpty()) {
                                                            SessionTimeline.state(
                                                                "HLS_CUT",
                                                                "forced cut: dropped ${heldAus.size} held pre-IDR AUs at segment boundary"
                                                            )
                                                            heldAus.clear()
                                                        }
                                                        finalizeSegment()
                                                    }
                                                    SegmentCutPolicy.Plan.DROP_HELD_THEN_MUX -> heldAus.clear()
                                                    SegmentCutPolicy.Plan.CUT_DROP_HELD_KEEP_HOLDING -> {
                                                        heldAus.clear()
                                                        finalizeSegment()
                                                    }
                                                    SegmentCutPolicy.Plan.DROP_HELD_KEEP_HOLDING -> heldAus.clear()
                                                }
                                                if (muxThisAu) {
                                                    if (isKey) muxer.writePatAndPmt()
                                                    muxer.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps)
                                                    segFrames++
                                                }
                                            }
                                        }
                                        enc.releaseOutputBuffer(outIndex, false)
                                    }
                                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> drained = true
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    SessionTimeline.err("HLS", "HLS Generator error", t)
                    log(ProbeLevel.FAIL, "HLS", "HLS Generator error: ${t.message}")
                } finally {
                    if (attachedToHub) {
                        runCatching { captureHub?.detachOutputSurface(inputSurface) }
                    }
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    runCatching { inputSurface?.release() }
                    synchronized(startLock) {
                        // M-10: also clear hlsActive when this loop exits on a generation change
                        // (reset/supersede), but only while this session still owns the done-latch
                        // so a superseding session's freshly-set flag survives.
                        if (sessionGen.get() == myGen || activeDoneLatch === myLatch) {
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

    /** M-9(a): ported from TsStreamRunner — true when the AU already carries an in-band SPS NAL. */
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

    companion object {
        private const val WAIT_STEPS_BUDGET = 250
        private val SEGMENT_RX = Regex("segment_(\\d+)\\.ts")
    }
}
