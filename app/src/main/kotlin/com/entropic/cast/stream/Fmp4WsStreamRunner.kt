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
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.VideoPlan
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Low-latency live H.264 -> fragmented MP4 (fMP4) -> WebSocket streaming runner
 * targeting stock TV browsers (e.g. Samsung Tizen `org.tizen.browser` Chromium M56+ MSE).
 *
 * Key design choices for sub-300 ms glass-to-glass latency & crisp 1080p text:
 *  - Zero B-frames (`KEY_MAX_B_FRAMES = 0`), `KEY_LATENCY = 1`, High Profile L4.1, Android 12+ QP cap (26/28).
 *  - Steady 30 fps EGL14 GPU pacing (`steadyPacing = true`) paired with exact gapless 3000-tick
 *    `tfdt`/`trun` timestamps so Chromium MSE never stalls on frame-interval gaps.
 *  - Dedicated WebSocket TX thread with bounded drop-to-IDR queue (depth 4) so transient Wi-Fi
 *    jitter never builds latency queues.
 */
object Fmp4WsStreamRunner {

    private data class WsChunk(
        val isText: Boolean,
        val bytes: ByteArray,
        val isKeyframe: Boolean,
        val critical: Boolean = false
    )

    fun serve(
        sock: Socket,
        input: InputStream,
        out: OutputStream,
        secWebSocketKey: String,
        remote: String,
        connId: Int,
        isServerRunning: () -> Boolean,
        drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
        onLog: (ProbeLogEntry) -> Unit,
        videoPlan: VideoPlan? = null,
        captureHub: ScreenCaptureHub? = null
    ) {
        WebSocketServerUtil.writeHandshakeResponse(out, secWebSocketKey)
        SessionTimeline.tx("WS_MSE", "101 Switching Protocols remote=$remote", connId)
        runCatching {
            sock.soTimeout = 0
            sock.tcpNoDelay = true
        }

        val width = videoPlan?.width ?: 1920
        val height = videoPlan?.height ?: 1080
        val fps = (videoPlan?.fps ?: 30).coerceIn(15, 60)
        val bitrate = videoPlan?.bitrateBps ?: 8_000_000
        val iFrameSec = videoPlan?.iFrameIntervalSec ?: 2
        val wantScreen = (videoPlan == null || videoPlan.captureSource == CaptureSource.LIVE_SCREEN) &&
            captureHub?.isActive() == true
        val frameTicks = (Fmp4Muxer.TIMESCALE / fps).coerceAtLeast(1)

        val defaultProfile = videoPlan?.avcProfile ?: MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        val defaultLevel = videoPlan?.avcLevel ?: if (width > 1280 || height > 720) {
            MediaCodecInfo.CodecProfileLevel.AVCLevel41
        } else {
            MediaCodecInfo.CodecProfileLevel.AVCLevel31
        }

        val stopped = AtomicBoolean(false)
        val revoked = AtomicBoolean(false)
        val writeLock = ReentrantLock()
        val queueLock = ReentrantLock()
        val queueCond = queueLock.newCondition()
        val txQueue = ArrayDeque<WsChunk>(8)
        var txDropped = 0L
        var txBytesSent = 0L
        var txFramesSent = 0L
        val needIdrAfterDrop = AtomicBoolean(false)

        val bufferedOut = BufferedOutputStream(out, 32 * 1024)

        // Dedicated RX thread handles browser Ping -> Pong, Close, and optional client telemetry
        val rxThread = Thread({
            try {
                while (!stopped.get() && isServerRunning() && !sock.isClosed) {
                    val frame = WebSocketServerUtil.readFrame(input) ?: break
                    when (frame.opcode) {
                        WebSocketServerUtil.OPCODE_PING -> {
                            writeLock.withLock {
                                runCatching { WebSocketServerUtil.writePongFrame(bufferedOut, frame.payload) }
                            }
                        }
                        WebSocketServerUtil.OPCODE_CLOSE -> {
                            SessionTimeline.rx("WS_MSE", "Browser sent WebSocket Close", connId)
                            stopped.set(true)
                            break
                        }
                        WebSocketServerUtil.OPCODE_TEXT -> {
                            val msg = String(frame.payload, Charsets.UTF_8).take(200)
                            SessionTimeline.rx("WS_MSE_CLIENT", msg, connId)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Socket closed
            } finally {
                stopped.set(true)
                queueLock.withLock { queueCond.signalAll() }
            }
        }, "ws-mse-rx-c$connId").apply { isDaemon = true; start() }

        // Dedicated TX thread drains fMP4 fragments without blocking MediaCodec output dequeue
        val txThread = Thread({
            try {
                while (!stopped.get() && isServerRunning() && !sock.isClosed) {
                    val item = queueLock.withLock {
                        while (txQueue.isEmpty() && !stopped.get() && isServerRunning()) {
                            runCatching { queueCond.await(150L, TimeUnit.MILLISECONDS) }
                        }
                        if (txQueue.isEmpty()) null else txQueue.removeFirst()
                    } ?: continue

                    writeLock.withLock {
                        if (item.isText) {
                            WebSocketServerUtil.writeServerFrame(bufferedOut, WebSocketServerUtil.OPCODE_TEXT, item.bytes)
                        } else {
                            WebSocketServerUtil.writeServerFrame(bufferedOut, WebSocketServerUtil.OPCODE_BINARY, item.bytes)
                        }
                    }
                    txBytesSent += item.bytes.size
                    if (!item.isText) txFramesSent++
                }
            } catch (t: Throwable) {
                if (!stopped.get() && isServerRunning()) {
                    SessionTimeline.state("WS_MSE", "TX closed: ${t.javaClass.simpleName}: ${t.message}", connId)
                }
            } finally {
                stopped.set(true)
            }
        }, "ws-mse-tx-c$connId").apply { isDaemon = true; start() }

        fun enqueue(chunk: WsChunk) {
            queueLock.withLock {
                if (stopped.get()) return
                if (!chunk.critical) {
                    if (needIdrAfterDrop.get() && !chunk.isKeyframe) {
                        txDropped++
                        return
                    }
                    if (chunk.isKeyframe) needIdrAfterDrop.set(false)
                    if (txQueue.size >= MAX_QUEUE_DEPTH) {
                        // Drop oldest non-critical media frames to stay at live edge
                        var removed = 0
                        while (txQueue.size >= MAX_QUEUE_DEPTH) {
                            val dropIdx = txQueue.indexOfFirst { !it.critical }
                            if (dropIdx < 0) break
                            txQueue.removeAt(dropIdx)
                            txDropped++
                            removed++
                        }
                        if (removed > 0 && !chunk.isKeyframe) {
                            needIdrAfterDrop.set(true)
                            txDropped++
                            return
                        }
                    }
                }
                txQueue.addLast(chunk)
                queueCond.signalAll()
            }
        }

        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var attachedToHub = false

        try {
            fun buildFormat(lowLatencyExtras: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    if (lowLatencyExtras) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_PROFILE, defaultProfile)
                        setInteger(MediaFormat.KEY_LEVEL, defaultLevel)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 26)
                            setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 28)
                        }
                    } else {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    if (wantScreen) {
                        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000L)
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
                    "WS_MSE_ENC",
                    "src=${if (useRealScreen) "screen" else "pattern"} ${width}x${height}@${fps} bps=$bitrate fmt=${enc.outputFormat}",
                    connId
                )
            }
            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.OK,
                    "BROWSER_MSE",
                    "Browser MSE client connected ($remote) — streaming ${width}x${height}@${fps}fps (${bitrate / 1000}k)"
                )
            )

            val bufferInfo = MediaCodec.BufferInfo()
            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val syncReqBundle = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            val t0 = SystemClock.elapsedRealtime()
            var lastStatMs = t0
            var lastBytesStat = 0L
            var patternFrameIdx = 0L
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            var initSent = false
            var fragSeq = 0
            var emittedFrames = 0L
            var firstPtsUs = -1L
            var lastDecodeTicks = -1L

            fun trySendInit() {
                val curSps = sps ?: return
                val curPps = pps ?: return
                if (initSent) return
                val codecStr = Fmp4Muxer.codecStringFromSps(curSps)
                val initSeg = Fmp4Muxer.buildInitSegment(width, height, curSps, curPps, defaultFps = fps)
                val metaJson = """{"type":"init","codec":"$codecStr","w":$width,"h":$height,"fps":$fps}"""
                enqueue(WsChunk(isText = true, bytes = metaJson.toByteArray(Charsets.UTF_8), isKeyframe = true, critical = true))
                enqueue(WsChunk(isText = false, bytes = initSeg, isKeyframe = true, critical = true))
                initSent = true
                SessionTimeline.tx("WS_MSE_INIT", "codec=$codecStr initBytes=${initSeg.size} ${width}x$height", connId)
            }

            while (!stopped.get() && isServerRunning() && !sock.isClosed && !revoked.get()) {
                if (!useRealScreen) {
                    val dueAt = t0 + (1000L * patternFrameIdx) / fps
                    val waitMs = dueAt - SystemClock.elapsedRealtime()
                    if (waitMs > 0) runCatching { Thread.sleep(waitMs) }
                    if (stopped.get() || !isServerRunning()) break
                    patternFrameIdx++
                    val canvas = surf.lockHardwareCanvas()
                    drawPattern(canvas, width, height, patternFrameIdx, renderPaint)
                    surf.unlockCanvasAndPost(canvas)
                }

                if (needIdrAfterDrop.get()) {
                    runCatching { enc.setParameters(syncReqBundle) }
                }

                val outIndex = enc.dequeueOutputBuffer(bufferInfo, 20_000L)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = enc.outputFormat
                        SessionTimeline.state("WS_MSE_FMT", "$fmt", connId)
                        AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-0")?.let { sps = it }
                        AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-1")?.let { pps = it }
                        trySendInit()
                    }
                    outIndex >= 0 -> {
                        val outBuf = enc.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val raw = ByteArray(bufferInfo.size)
                            outBuf.get(raw)

                            if (isConfig || isKey) {
                                val (foundSps, foundPps) = Fmp4Muxer.extractSpsPps(raw)
                                if (foundSps != null) sps = foundSps
                                if (foundPps != null) pps = foundPps
                                trySendInit()
                            }

                            if (!isConfig && initSent && (emittedFrames > 0L || isKey)) {
                                val avcc = Fmp4Muxer.annexBToAvccSample(raw)
                                if (avcc.isNotEmpty()) {
                                    fragSeq++
                                    val decodeTicks = if (useRealScreen) {
                                        if (firstPtsUs < 0L) firstPtsUs = bufferInfo.presentationTimeUs
                                        val relUs = (bufferInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                        val rawTicks = (relUs * Fmp4Muxer.TIMESCALE.toLong()) / 1_000_000L
                                        if (lastDecodeTicks >= 0L && rawTicks <= lastDecodeTicks) {
                                            lastDecodeTicks + 1L
                                        } else {
                                            rawTicks
                                        }
                                    } else {
                                        emittedFrames * frameTicks.toLong()
                                    }
                                    val sampleDur = if (lastDecodeTicks >= 0L && useRealScreen) {
                                        (decodeTicks - lastDecodeTicks).toInt().coerceIn(frameTicks / 2, frameTicks * 4)
                                    } else {
                                        frameTicks
                                    }
                                    lastDecodeTicks = decodeTicks
                                    val frag = Fmp4Muxer.buildMediaFragment(
                                        seqNumber = fragSeq,
                                        decodeTimeTicks = decodeTicks,
                                        sampleDurationTicks = sampleDur,
                                        avccSampleBytes = avcc,
                                        isKeyframe = isKey
                                    )
                                    enqueue(WsChunk(isText = false, bytes = frag, isKeyframe = isKey))
                                    emittedFrames++
                                }
                            }
                        }
                        enc.releaseOutputBuffer(outIndex, false)
                    }
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatMs
                if (dt >= 2000L) {
                    val deltaBytes = txBytesSent - lastBytesStat
                    val mbps = (deltaBytes * 8.0) / (dt * 1000.0)
                    SessionTimeline.tx(
                        "WS_MSE_STAT",
                        "frames=$txFramesSent dropped=$txDropped rateMbps=${"%.2f".format(Locale.US, mbps)} totalBytes=$txBytesSent",
                        connId
                    )
                    lastStatMs = now
                    lastBytesStat = txBytesSent
                }
            }
        } catch (t: Throwable) {
            SessionTimeline.err("WS_MSE", "Browser MSE stream ended ($remote)", t, connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "BROWSER_MSE", "Stream ended: ${t.message}"))
        } finally {
            stopped.set(true)
            queueLock.withLock { queueCond.signalAll() }
            writeLock.withLock { runCatching { WebSocketServerUtil.writeCloseFrame(bufferedOut) } }
            runCatching { sock.close() }
            runCatching { rxThread.join(400L) }
            runCatching { txThread.join(400L) }
            if (attachedToHub) {
                runCatching { captureHub?.detachOutputSurface(inputSurface, connId) }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            SessionTimeline.state("WS_MSE_CLOSE", "remote=$remote frames=$txFramesSent dropped=$txDropped bytes=$txBytesSent", connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "BROWSER_MSE", "Browser MSE closed ($remote, frames=$txFramesSent, dropped=$txDropped)"))
        }
    }

    private const val MAX_QUEUE_DEPTH = 4
}
