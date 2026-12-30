package com.entropic.cast.stream

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Branch 2 ("EntropicDirect"): From-scratch zero-buffer frame-push mirroring engine.
 *
 * Replicates AirPlay's zero-queue push mechanics over stock TV browser components
 * (WebSocket -> native libjpeg-turbo -> <canvas> GPU blit), completely bypassing
 * Samsung Tizen 4.0's 1.74 s <video>/MSE/AVPlay pre-roll buffer:
 *  - Captures live screen via VirtualDisplay -> ImageReader cropped tightly to the phone's
 *    active portrait/landscape aspect ratio (zero wasted black pillarbox pixels).
 *  - Skips identical static frames and crops dirty rectangles for fast UI/text updates.
 *  - Enforces 1-2 frame receiver Paint-ACK backpressure so lag accumulation is impossible.
 *  - Adapts JPEG quality automatically to real-time measured TV paint RTT (~50-120 ms).
 */
object DirectFrameWsRunner {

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
        SessionTimeline.tx("WS_DIRECT", "101 Switching Protocols remote=$remote", connId)
        runCatching {
            sock.soTimeout = 0
            sock.tcpNoDelay = true
            sock.sendBufferSize = 256 * 1024
        }

        val targetFps = (videoPlan?.fps ?: 30).coerceIn(15, 60)
        val minFrameIntervalMs = (1000L / targetFps).coerceAtLeast(16L)
        val wantScreen = (videoPlan == null || videoPlan.captureSource == CaptureSource.LIVE_SCREEN) &&
            captureHub?.isActive() == true

        val stopped = AtomicBoolean(false)
        val revoked = AtomicBoolean(false)
        val writeLock = ReentrantLock()
        val wakeLock = ReentrantLock()
        val wakeCond = wakeLock.newCondition()
        var imageAvailable = false

        val pacing = DirectFrameProtocol.PacingController(initialQuality = 76)
        val bufferedOut = BufferedOutputStream(out, 32 * 1024)

        var txBytesTotal = 0L
        var txFullFrames = 0L
        var txTileFrames = 0L
        var skippedStaticFrames = 0L
        var acksReceived = 0L

        fun sendTextFrame(text: String) {
            writeLock.withLock {
                WebSocketServerUtil.writeServerFrame(
                    bufferedOut,
                    WebSocketServerUtil.OPCODE_TEXT,
                    text.toByteArray(Charsets.UTF_8)
                )
            }
        }

        fun sendBinaryFrame(bytes: ByteArray) {
            writeLock.withLock {
                WebSocketServerUtil.writeServerFrame(
                    bufferedOut,
                    WebSocketServerUtil.OPCODE_BINARY,
                    bytes
                )
            }
            txBytesTotal += bytes.size
        }

        // RX thread: handles browser Paint-ACKs (instant wakeup!), Ping/Pong, Close, and WebRTC capability telemetry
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
                            SessionTimeline.rx("WS_DIRECT", "Browser sent WebSocket Close", connId)
                            stopped.set(true)
                            break
                        }
                        WebSocketServerUtil.OPCODE_TEXT -> {
                            val msg = String(frame.payload, Charsets.UTF_8).take(260)
                            SessionTimeline.rx("WS_DIRECT_CLIENT", msg, connId)
                            if (msg.contains("\"webrtc\"") || msg.startsWith("first_paint:")) {
                                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "ENTROPIC_DIRECT", msg))
                            }
                        }
                        WebSocketServerUtil.OPCODE_BINARY -> {
                            val ack = DirectFrameProtocol.parsePaintAck(frame.payload)
                            if (ack != null) {
                                acksReceived++
                                pacing.onPaintAck(ack, SystemClock.elapsedRealtime())
                                wakeLock.withLock { wakeCond.signalAll() }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Socket closed cleanly or peer reset
            } finally {
                stopped.set(true)
                wakeLock.withLock { wakeCond.signalAll() }
            }
        }, "ws-direct-rx-c$connId").apply { isDaemon = true; start() }

        var readerThread: HandlerThread? = null
        var readerHandler: Handler? = null
        var imageReader: ImageReader? = null
        var attachedToHub = false
        var capW = 960
        var capH = 544
        var workBitmap: Bitmap? = null
        var paddedBitmap: Bitmap? = null
        var paddedW = 0
        var prevPixels: IntArray? = null
        var currPixels: IntArray? = null

        fun detachAndCloseReader() {
            val r = imageReader
            imageReader = null
            if (attachedToHub && r != null) {
                runCatching { captureHub?.detachOutputSurface(r.surface, connId) }
                attachedToHub = false
            }
            runCatching { r?.close() }
        }

        fun allocatePixelBuffers(w: Int, h: Int) {
            workBitmap?.recycle()
            paddedBitmap?.recycle()
            paddedBitmap = null
            paddedW = 0
            workBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            prevPixels = IntArray(w * h)
            currPixels = IntArray(w * h)
        }

        fun openLiveReader(w: Int, h: Int): Boolean {
            val hub = captureHub ?: return false
            detachAndCloseReader()
            val hThread = readerThread ?: HandlerThread("direct-img-c$connId").apply {
                isDaemon = true
                start()
            }.also {
                readerThread = it
                readerHandler = Handler(it.looper)
            }
            val handler = readerHandler ?: Handler(hThread.looper)
            val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            r.setOnImageAvailableListener({
                wakeLock.withLock {
                    imageAvailable = true
                    wakeCond.signalAll()
                }
            }, handler)
            val ok = hub.attachOutputSurface(
                targetSurface = r.surface,
                width = w,
                height = h,
                fps = targetFps,
                steadyPacing = false,
                connId = connId,
                preferDirectSurface = true
            ) {
                revoked.set(true)
                wakeLock.withLock { wakeCond.signalAll() }
            }
            if (!ok) {
                runCatching { r.close() }
                return false
            }
            imageReader = r
            attachedToHub = true
            capW = w
            capH = h
            allocatePixelBuffers(w, h)
            return true
        }

        fun copyImageToWorkBitmap(img: Image, targetW: Int, targetH: Int): Bitmap? {
            val plane = img.planes.firstOrNull() ?: return null
            val buf = plane.buffer ?: return null
            val pixelStride = plane.pixelStride.coerceAtLeast(4)
            val rowStride = plane.rowStride
            val rowPadding = (rowStride - pixelStride * targetW).coerceAtLeast(0)
            buf.rewind()
            val dst = workBitmap ?: return null
            if (rowPadding == 0) {
                dst.copyPixelsFromBuffer(buf)
                return dst
            }
            val fullW = targetW + rowPadding / pixelStride
            if (paddedBitmap == null || paddedW != fullW || paddedBitmap?.height != targetH) {
                paddedBitmap?.recycle()
                paddedBitmap = Bitmap.createBitmap(fullW, targetH, Bitmap.Config.ARGB_8888)
                paddedW = fullW
            }
            val pb = paddedBitmap ?: return null
            pb.copyPixelsFromBuffer(buf)
            val c = Canvas(dst)
            c.drawBitmap(pb, 0f, 0f, null)
            return dst
        }

        try {
            val useRealScreen = if (wantScreen && captureHub != null) {
                val (cw, ch) = captureHub.capturedContentSize()
                val (w, h) = DirectFrameProtocol.computeCaptureSize(cw, ch)
                openLiveReader(w, h)
            } else {
                capW = 1112
                capH = 624
                allocatePixelBuffers(capW, capH)
                false
            }

            sendTextFrame("""{"type":"meta","w":$capW,"h":$capH,"mode":"direct"}""")
            SessionTimeline.state(
                "WS_DIRECT_START",
                "src=${if (useRealScreen) "screen" else "pattern"} dim=${capW}x${capH} targetFps=$targetFps remote=$remote",
                connId
            )
            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.OK,
                    "ENTROPIC_DIRECT",
                    "EntropicDirect zero-buffer mirror connected ($remote) — ${capW}x${capH} (${if (useRealScreen) "live screen" else "test pattern"})"
                )
            )

            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val jpegBaos = ByteArrayOutputStream(64 * 1024)
            var patternSeq = 0L
            var hasSentFirstFull = false
            var lastSendMs = 0L
            var lastFullFrameMs = 0L
            var lastKeepaliveMs = SystemClock.elapsedRealtime()
            var lastStatMs = lastKeepaliveMs
            var lastBytesStat = 0L
            var lastSentFramesStat = 0L
            var lastObservedContentW = captureHub?.capturedContentSize()?.first ?: capW
            var lastObservedContentH = captureHub?.capturedContentSize()?.second ?: capH
            var pendingResizeAtMs = 0L

            while (!stopped.get() && isServerRunning() && !sock.isClosed && !revoked.get()) {
                val nowMs = SystemClock.elapsedRealtime()

                // Seamless portrait <-> landscape adaptation when the phone rotates
                if (useRealScreen && captureHub != null) {
                    val (cw, ch) = captureHub.capturedContentSize()
                    if (cw != lastObservedContentW || ch != lastObservedContentH) {
                        if (pendingResizeAtMs == 0L) {
                            pendingResizeAtMs = nowMs
                        } else if (nowMs - pendingResizeAtMs >= 250L) {
                            lastObservedContentW = cw
                            lastObservedContentH = ch
                            pendingResizeAtMs = 0L
                            val (nw, nh) = DirectFrameProtocol.computeCaptureSize(cw, ch)
                            if (nw != capW || nh != capH) {
                                if (openLiveReader(nw, nh)) {
                                    hasSentFirstFull = false
                                    pacing.reset()
                                    sendTextFrame("""{"type":"meta","w":$capW,"h":$capH,"mode":"direct"}""")
                                    SessionTimeline.state("WS_DIRECT_RESIZE", "Adapted capture to ${capW}x${capH} (content=${cw}x${ch})", connId)
                                }
                            }
                        }
                    } else {
                        pendingResizeAtMs = 0L
                    }
                }

                // Wait cleanly until we have Paint-ACK budget and a fresh frame (or initial frame)
                val waitBudgetMs = if (useRealScreen) 25L else minFrameIntervalMs
                if (!pacing.canSendNow(nowMs) || (nowMs - lastSendMs < minFrameIntervalMs) || (useRealScreen && !imageAvailable && hasSentFirstFull)) {
                    wakeLock.withLock {
                        if (!stopped.get() && !revoked.get()) {
                            runCatching { wakeCond.await(waitBudgetMs, TimeUnit.MILLISECONDS) }
                        }
                    }
                    // Send a lightweight WS ping every 2.5 s on completely static screens to keep link warm
                    val pingNow = SystemClock.elapsedRealtime()
                    if (pingNow - lastKeepaliveMs >= 2_500L) {
                        lastKeepaliveMs = pingNow
                        writeLock.withLock {
                            runCatching { WebSocketServerUtil.writeServerFrame(bufferedOut, WebSocketServerUtil.OPCODE_PING, ByteArray(0)) }
                        }
                    }
                    continue
                }

                val bmp: Bitmap? = if (useRealScreen) {
                    wakeLock.withLock { imageAvailable = false }
                    val img = runCatching { imageReader?.acquireLatestImage() }.getOrNull()
                    if (img == null) {
                        continue
                    }
                    try {
                        copyImageToWorkBitmap(img, capW, capH)
                    } finally {
                        runCatching { img.close() }
                    }
                } else {
                    patternSeq++
                    val dst = workBitmap
                    if (dst != null) {
                        val canvas = Canvas(dst)
                        drawPattern(canvas, capW, capH, patternSeq, renderPaint)
                    }
                    dst
                }

                if (bmp == null) continue

                val curr = currPixels ?: continue
                val prev = prevPixels ?: continue
                bmp.getPixels(curr, 0, capW, 0, 0, capW, capH)

                val dirty = if (!hasSentFirstFull) {
                    DirectFrameProtocol.DirtyRect(0, 0, capW, capH, isFullFrame = true)
                } else {
                    DirectFrameProtocol.findDirtyRect(prev, curr, capW, capH)
                }

                if (dirty == null) {
                    skippedStaticFrames++
                    continue
                }

                val sendNow = SystemClock.elapsedRealtime()
                val promoteFull = dirty.isFullFrame || !hasSentFirstFull || (sendNow - lastFullFrameMs >= 4_000L)
                val rect = if (promoteFull) {
                    DirectFrameProtocol.DirtyRect(0, 0, capW, capH, isFullFrame = true)
                } else {
                    dirty
                }

                jpegBaos.reset()
                val quality = pacing.quality
                if (rect.isFullFrame) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegBaos)
                } else {
                    val tileBmp = Bitmap.createBitmap(bmp, rect.x, rect.y, rect.w, rect.h)
                    try {
                        tileBmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegBaos)
                    } finally {
                        tileBmp.recycle()
                    }
                }
                val jpegBytes = jpegBaos.toByteArray()
                val frameId = pacing.allocateAndMarkSent(sendNow)
                val frameType = if (rect.isFullFrame) DirectFrameProtocol.TYPE_FULL_JPEG else DirectFrameProtocol.TYPE_TILE_JPEG
                val pkt = DirectFrameProtocol.buildFramePacket(
                    type = frameType,
                    frameId = frameId,
                    x = rect.x,
                    y = rect.y,
                    w = rect.w,
                    h = rect.h,
                    jpegBytes = jpegBytes
                )
                sendBinaryFrame(pkt)

                // Swap pixel history buffers (zero GC allocation)
                prevPixels = curr
                currPixels = prev
                lastSendMs = sendNow
                lastKeepaliveMs = sendNow
                if (rect.isFullFrame) {
                    hasSentFirstFull = true
                    lastFullFrameMs = sendNow
                    txFullFrames++
                } else {
                    txTileFrames++
                }

                val statDt = sendNow - lastStatMs
                if (statDt >= 2_000L) {
                    val totalSent = txFullFrames + txTileFrames
                    val fps = ((totalSent - lastSentFramesStat) * 1000.0) / statDt
                    val mbps = ((txBytesTotal - lastBytesStat) * 8.0) / (statDt * 1000.0)
                    SessionTimeline.tx(
                        "WS_DIRECT_STAT",
                        "fps=${"%.1f".format(Locale.US, fps)} full=$txFullFrames tiles=$txTileFrames skip=$skippedStaticFrames " +
                            "acks=$acksReceived rttMs=${"%.0f".format(Locale.US, pacing.smoothedRttMs)} tvDecMs=${pacing.lastTvDecodeMs} " +
                            "q=${pacing.quality} inFlight=${pacing.currentInFlight()}/${pacing.maxInFlight} " +
                            "mbps=${"%.2f".format(Locale.US, mbps)} dim=${capW}x${capH}",
                        connId
                    )
                    lastStatMs = sendNow
                    lastBytesStat = txBytesTotal
                    lastSentFramesStat = totalSent
                }
            }
        } catch (t: Throwable) {
            if (!stopped.get() && isServerRunning()) {
                SessionTimeline.err("WS_DIRECT", "EntropicDirect stream ended ($remote)", t, connId)
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "ENTROPIC_DIRECT", "Stream ended: ${t.message}"))
            }
        } finally {
            stopped.set(true)
            wakeLock.withLock { wakeCond.signalAll() }
            writeLock.withLock { runCatching { WebSocketServerUtil.writeCloseFrame(bufferedOut) } }
            runCatching { sock.close() }
            runCatching { rxThread.join(400L) }
            detachAndCloseReader()
            runCatching { readerThread?.quitSafely() }
            workBitmap?.recycle()
            paddedBitmap?.recycle()
            val totalSent = txFullFrames + txTileFrames
            SessionTimeline.state(
                "WS_DIRECT_CLOSE",
                "remote=$remote frames=$totalSent (full=$txFullFrames tiles=$txTileFrames) acks=$acksReceived rttMs=${"%.0f".format(Locale.US, pacing.smoothedRttMs)} bytes=$txBytesTotal",
                connId
            )
            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.INFO,
                    "ENTROPIC_DIRECT",
                    "EntropicDirect closed ($remote, frames=$totalSent, rtt=${"%.0f".format(Locale.US, pacing.smoothedRttMs)}ms)"
                )
            )
        }
    }
}
