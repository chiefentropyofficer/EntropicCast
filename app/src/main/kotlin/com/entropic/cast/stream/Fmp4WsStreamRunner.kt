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
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
        val defaultFrameTicks = (Fmp4Muxer.TIMESCALE / fps).coerceAtLeast(1)
        val timeline = Fmp4Muxer.ContiguousTimeline(fps = fps, maxDurationTicks = defaultFrameTicks * 4)

        val defaultProfile = videoPlan?.avcProfile ?: MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        val defaultLevel = videoPlan?.avcLevel ?: if (width > 1280 || height > 720) {
            MediaCodecInfo.CodecProfileLevel.AVCLevel41
        } else {
            MediaCodecInfo.CodecProfileLevel.AVCLevel31
        }

        val stopped = AtomicBoolean(false)
        val revoked = AtomicBoolean(false)
        val oversizedFrame = AtomicBoolean(false)
        // R8-L12: a Close with a status code has already gone out on a fragmentation
        // protocol error — the serve() finally must NOT write a second, empty Close frame
        // after it (RFC 6455 §5.5.1: one close handshake per connection).
        val closeStatusSent = AtomicBoolean(false)
        val writeLock = ReentrantLock()
        val queueLock = ReentrantLock()
        val queueCond = queueLock.newCondition()
        val txQueue = ArrayDeque<WsChunk>(8)

        // Low-4: stats counters are written from the TX thread and the encoder thread and
        // read from the stat/close paths — AtomicLong keeps the WS_MSE_STAT output from
        // tearing (visibility-only race; no protocol behavior depends on these).
        val txDropped = AtomicLong(0L)
        val txBytesSent = AtomicLong(0L)
        val txFramesSent = AtomicLong(0L)
        val needIdrAfterDrop = AtomicBoolean(false)

        val bufferedOut = BufferedOutputStream(out, 32 * 1024)

        // Dedicated RX thread handles browser Ping -> Pong, Close, and optional client telemetry
        val rxThread = Thread({
            // Low-10: reassemble fragmented data messages (RFC 6455 §5.4) — accumulate
            // OPCODE_CONTINUATION payloads until FIN and dispatch the assembled message
            // with the FIRST fragment's opcode.
            var fragOpcode = -1
            var fragBuf: ByteArrayOutputStream? = null

            fun dispatchDataMessage(opcode: Int, payload: ByteArray) {
                when (opcode) {
                    WebSocketServerUtil.OPCODE_TEXT -> {
                        val msg = String(payload, Charsets.UTF_8).take(200)
                        SessionTimeline.rx("WS_MSE_CLIENT", msg, connId)
                        // Client flushed its own jitter queue: force an IDR on the next encode,
                        // exactly like the server-side needIdrAfterDrop drop path.
                        if (msg.contains("\"type\":\"idr\"")) needIdrAfterDrop.set(true)
                    }
                    // Binary client frames carry no MSE control meaning — ignored, whole or fragmented.
                }
            }

            fun protocolError() {
                SessionTimeline.state("WS_MSE", "RX protocol error (RFC 6455 §5.4 fragmentation): closing 1002", connId)
                writeLock.withLock {
                    runCatching { WebSocketServerUtil.writeCloseFrame(bufferedOut, 1002, "Fragmentation protocol error") }
                    closeStatusSent.set(true)
                }
                stopped.set(true)
            }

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
                        WebSocketServerUtil.OPCODE_TEXT, WebSocketServerUtil.OPCODE_BINARY -> {
                            if (frame.fin) {
                                dispatchDataMessage(frame.opcode, frame.payload)
                            } else if (fragBuf != null) {
                                // A new data message while another is still fragmented is
                                // illegal per RFC 6455 §5.4 (no interleaving).
                                protocolError()
                                break
                            } else {
                                fragOpcode = frame.opcode
                                fragBuf = ByteArrayOutputStream().apply { write(frame.payload) }
                            }
                        }
                        WebSocketServerUtil.OPCODE_CONTINUATION -> {
                            val pending = fragBuf
                            if (pending == null || fragOpcode < 0) {
                                // Continuation without a pending first fragment: protocol error.
                                protocolError()
                                break
                            }
                            if (pending.size() + frame.payload.size > MAX_RX_ASSEMBLY_BYTES) {
                                oversizedFrame.set(true)
                                stopped.set(true)
                                break
                            }
                            pending.write(frame.payload)
                            if (frame.fin) {
                                val complete = pending.toByteArray()
                                fragBuf = null
                                val op = fragOpcode
                                fragOpcode = -1
                                dispatchDataMessage(op, complete)
                            }
                        }
                    }
                }
            } catch (_: IllegalStateException) {
                // Oversized frame (payload above readFrame's cap): fail with a proper
                // RFC 6455 §7.4.1 1009 close instead of a bare TCP teardown.
                oversizedFrame.set(true)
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
                    txBytesSent.addAndGet(item.bytes.size.toLong())
                    if (!item.isText) txFramesSent.incrementAndGet()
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
                        txDropped.incrementAndGet()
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
                            txDropped.incrementAndGet()
                            removed++
                        }
                        // L-25: after a mid-queue drop, also flush leading non-keyframe chunks —
                        // mid-GOP P-frames whose predecessors were dropped must never reach MSE.
                        while (true) {
                            val headIdx = txQueue.indexOfFirst { !it.critical }
                            if (headIdx < 0 || txQueue[headIdx].isKeyframe) break
                            txQueue.removeAt(headIdx)
                            txDropped.incrementAndGet()
                        }
                        if (removed > 0 && !chunk.isKeyframe) {
                            needIdrAfterDrop.set(true)
                            txDropped.incrementAndGet()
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
                        setLong(
                            MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                            videoPlan?.repeatPreviousFrameAfterUs ?: 100_000L
                        )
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

                // Drain ALL ready codec output buffers so CSD/FORMAT_CHANGED never stalls queued frames
                var pollTimeoutUs = 20_000L
                while (!stopped.get() && isServerRunning() && !sock.isClosed) {
                    val outIndex = enc.dequeueOutputBuffer(bufferInfo, pollTimeoutUs)
                    pollTimeoutUs = 0L
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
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
                                        val timing = timeline.next(bufferInfo.presentationTimeUs, useWallPts = useRealScreen)
                                        val frag = Fmp4Muxer.buildMediaFragment(
                                            seqNumber = fragSeq,
                                            decodeTimeTicks = timing.decodeTimeTicks,
                                            sampleDurationTicks = timing.durationTicks,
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
                        else -> break
                    }
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatMs
                if (dt >= 2000L) {
                    val deltaBytes = txBytesSent.get() - lastBytesStat
                    val mbps = (deltaBytes * 8.0) / (dt * 1000.0)
                    SessionTimeline.tx(
                        "WS_MSE_STAT",
                        "frames=${txFramesSent.get()} dropped=${txDropped.get()} rateMbps=${"%.2f".format(Locale.US, mbps)} totalBytes=${txBytesSent.get()}",
                        connId
                    )
                    lastStatMs = now
                    lastBytesStat = txBytesSent.get()
                }
            }
        } catch (t: Throwable) {
            SessionTimeline.err("WS_MSE", "Browser MSE stream ended ($remote)", t, connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "BROWSER_MSE", "Stream ended: ${t.message}"))
        } finally {
            stopped.set(true)
            queueLock.withLock { queueCond.signalAll() }
            writeLock.withLock {
                runCatching {
                    if (closeStatusSent.get()) {
                        // R8-L12: the 1002 protocol-error Close already went out — do not
                        // send a second, codeless Close frame after it.
                    } else if (oversizedFrame.get()) {
                        WebSocketServerUtil.writeCloseFrame(bufferedOut, 1009, "Frame too large")
                    } else {
                        WebSocketServerUtil.writeCloseFrame(bufferedOut)
                    }
                }
            }
            runCatching { sock.close() }
            runCatching { rxThread.join(400L) }
            runCatching { txThread.join(400L) }
            if (attachedToHub) {
                runCatching { captureHub?.detachOutputSurface(inputSurface, connId) }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            SessionTimeline.state("WS_MSE_CLOSE", "remote=$remote frames=${txFramesSent.get()} dropped=${txDropped.get()} bytes=${txBytesSent.get()}", connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "BROWSER_MSE", "Browser MSE closed ($remote, frames=${txFramesSent.get()}, dropped=${txDropped.get()})"))
        }
    }

    private const val MAX_QUEUE_DEPTH = 4

    /** Low-10: cap for a reassembled fragmented RX message (mirrors readFrame's per-frame cap). */
    private const val MAX_RX_ASSEMBLY_BYTES = 1_048_576
}
