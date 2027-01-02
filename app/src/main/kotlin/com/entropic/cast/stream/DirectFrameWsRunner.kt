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

    /**
     * Keep EntropicDirect on fast hardware-assisted JPEG by default:
     *  1. Tizen 4.0 SamsungBrowser/2 (Chromium M56) exhibits green 16x16 VP8 macroblock artifacts
     *     when decoding lossy WebP dirty-rect tiles.
     *  2. Android's software WEBP_LOSSY encoder stalls ~180-250 ms/frame at 1536x712, driving RTT >155 ms
     *     and pinning quality to the floor, whereas JPEG encodes in ~8-15 ms and decodes cleanly via libjpeg-turbo.
     */
    const val PREFER_WEBP_ENCODING: Boolean = false

    /** Low-10: cap for a reassembled fragmented RX message (mirrors readFrame's per-frame cap). */
    private const val MAX_RX_ASSEMBLY_BYTES = 1_048_576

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
        val oversizedFrame = AtomicBoolean(false)
        // R8-L12: a Close with a status code has already gone out on a fragmentation
        // protocol error — the serve() finally must NOT write a second, empty Close frame
        // after it (RFC 6455 §5.5.1: one close handshake per connection).
        val closeStatusSent = AtomicBoolean(false)
        val writeLock = ReentrantLock()
        val wakeLock = ReentrantLock()
        val wakeCond = wakeLock.newCondition()
        // R6 (L-9): atomic — written under wakeLock but read unsynchronized at the settle
        // gate / wait condition; a plain captured var had no visibility guarantee (JMM).
        val imageAvailable = java.util.concurrent.atomic.AtomicBoolean(false)

        val pacing = DirectFrameProtocol.PacingController(initialQuality = 88)
        val clientSupportsWebp = AtomicBoolean(false)
        val clientViewportW = java.util.concurrent.atomic.AtomicInteger(0)
        val clientViewportH = java.util.concurrent.atomic.AtomicInteger(0)
        val bufferedOut = BufferedOutputStream(out, 32 * 1024)

        var txBytesTotal = 0L
        var txFullFrames = 0L
        var txTileFrames = 0L
        var txSettleFrames = 0L
        var skippedStaticFrames = 0L
        val acksReceived = java.util.concurrent.atomic.AtomicLong(0L)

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

        // RX thread: handles browser Paint-ACKs (instant wakeup!), Ping/Pong, Close, and WebP/viewport capability telemetry
        val rxThread = Thread({
            // Low-10: reassemble fragmented data messages (RFC 6455 §5.4) — accumulate
            // OPCODE_CONTINUATION payloads until FIN and dispatch the assembled message
            // with the FIRST fragment's opcode.
            var fragOpcode = -1
            var fragBuf: ByteArrayOutputStream? = null

            fun dispatchDataMessage(opcode: Int, payload: ByteArray) {
                when (opcode) {
                    WebSocketServerUtil.OPCODE_TEXT -> {
                        val msg = String(payload, Charsets.UTF_8).take(280)
                        SessionTimeline.rx("WS_DIRECT_CLIENT", msg, connId)
                        if (msg.contains("\"webp\":true")) {
                            clientSupportsWebp.set(true)
                        }
                        if (msg.contains("\"vw\":")) {
                            val vw = Regex("\"vw\":(\\d+)").find(msg)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            val vh = Regex("\"vh\":(\\d+)").find(msg)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            val dpr = Regex("\"dpr\":([0-9.]+)").find(msg)?.groupValues?.get(1)?.toDoubleOrNull()?.coerceIn(1.0, 2.5) ?: 1.0
                            if (vw >= 320 && vh >= 240) {
                                clientViewportW.set((vw * dpr).toInt().coerceAtMost(DirectFrameProtocol.HIGH_RES_MAX_DIM))
                                clientViewportH.set((vh * dpr).toInt().coerceAtMost(DirectFrameProtocol.HIGH_RES_MAX_DIM))
                                wakeLock.withLock { wakeCond.signalAll() }
                            }
                        }
                        if (msg.contains("\"webrtc\"") || msg.startsWith("first_paint:")) {
                            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "ENTROPIC_DIRECT", msg))
                        }
                    }
                    WebSocketServerUtil.OPCODE_BINARY -> {
                        val ack = DirectFrameProtocol.parsePaintAck(payload)
                        if (ack != null) {
                            acksReceived.incrementAndGet()
                            pacing.onPaintAck(ack, SystemClock.elapsedRealtime())
                            wakeLock.withLock { wakeCond.signalAll() }
                        }
                    }
                }
            }

            fun protocolError() {
                SessionTimeline.state("WS_DIRECT", "RX protocol error (RFC 6455 §5.4 fragmentation): closing 1002", connId)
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
                            SessionTimeline.rx("WS_DIRECT", "Browser sent WebSocket Close", connId)
                            stopped.set(true)
                            break
                        }
                        WebSocketServerUtil.OPCODE_TEXT, WebSocketServerUtil.OPCODE_BINARY -> {
                            if (fragBuf != null) {
                                // A new data message while another is still fragmented is
                                // illegal per RFC 6455 §5.4 (no interleaving).
                                protocolError()
                                break
                            } else if (frame.fin) {
                                dispatchDataMessage(frame.opcode, frame.payload)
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
        var capW = 1488
        var capH = 840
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
                    imageAvailable.set(true)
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

        fun compressBitmap(bmp: Bitmap, quality: Int, useWebp: Boolean, baos: ByteArrayOutputStream) {
            baos.reset()
            val fmt = if (useWebp) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.JPEG
            bmp.compress(fmt, quality, baos)
        }

        try {
            var useRealScreen = if (wantScreen && captureHub != null) {
                val (cw, ch) = captureHub.capturedContentSize()
                val (w, h) = DirectFrameProtocol.computeViewportFitCaptureSize(cw, ch, clientViewportW.get(), clientViewportH.get())
                if (openLiveReader(w, h)) {
                    true
                } else {
                    // M-8: attach failed — degrade to pattern mode instead of busy-spinning with the
                    // stale 1488x840 field defaults, unallocated buffers, and a bogus meta size.
                    capW = 1280
                    capH = 720
                    allocatePixelBuffers(capW, capH)
                    onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "ENTROPIC_DIRECT", "Live reader attach failed at startup - serving test pattern"))
                    false
                }
            } else {
                capW = 1280
                capH = 720
                allocatePixelBuffers(capW, capH)
                false
            }

            sendTextFrame("""{"type":"meta","w":$capW,"h":$capH,"mode":"direct_v2"}""")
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
                    "EntropicDirect v2 mirror connected ($remote) — ${capW}x${capH} HD (${if (useRealScreen) "live screen" else "test pattern"})"
                )
            )

            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val encBaos = ByteArrayOutputStream(96 * 1024)
            var patternSeq = 0L
            var hasSentFirstFull = false
            var settleNeeded = false
            var consecutiveNullDirty = 0
            var lastMotionMs = 0L
            var lastSendMs = 0L
            var lastFullFrameMs = 0L
            var lastKeepaliveMs = SystemClock.elapsedRealtime()
            var lastStatMs = lastKeepaliveMs
            var lastBytesStat = 0L
            var lastSentFramesStat = 0L
            var lastObservedContentW = captureHub?.capturedContentSize()?.first ?: capW
            var lastObservedContentH = captureHub?.capturedContentSize()?.second ?: capH
            var lastAppliedViewportW = clientViewportW.get()
            var lastAppliedViewportH = clientViewportH.get()
            var pendingResizeAtMs = 0L

            // M-8: a failed re-attach must never silently freeze the stream — retry once at the
            // previous reader dimensions, then degrade to pattern mode.
            fun tryReaderResize(nw: Int, nh: Int, resizeLog: () -> String) {
                val prevW = capW
                val prevH = capH
                if (openLiveReader(nw, nh)) {
                    hasSentFirstFull = false
                    settleNeeded = false
                    pacing.reset()
                    sendTextFrame("""{"type":"meta","w":$capW,"h":$capH,"mode":"direct_v2"}""")
                    SessionTimeline.state("WS_DIRECT_RESIZE", resizeLog(), connId)
                    return
                }
                if (openLiveReader(prevW, prevH)) {
                    hasSentFirstFull = false
                    settleNeeded = false
                    pacing.reset()
                    SessionTimeline.state("WS_DIRECT_RESIZE", "Reopened reader at previous ${prevW}x${prevH} after failed resize to ${nw}x${nh}", connId)
                    return
                }
                useRealScreen = false
                hasSentFirstFull = false
                settleNeeded = false
                pacing.reset()
                // The dead reader can leave `imageAvailable` stuck true; with useRealScreen
                // now false the frame path never clears it again, yet crisp-settle requires
                // !imageAvailable — clear it under the same lock as the reader callback.
                wakeLock.withLock { imageAvailable.set(false) }
                capW = 1280
                capH = 720
                allocatePixelBuffers(capW, capH)
                sendTextFrame("""{"type":"meta","w":$capW,"h":$capH,"mode":"direct_v2"}""")
                SessionTimeline.state("WS_DIRECT_RESIZE", "Reader reopen failed - degraded to test pattern ${capW}x${capH}", connId)
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "ENTROPIC_DIRECT", "Live reader lost after resize - serving test pattern"))
            }

            while (!stopped.get() && isServerRunning() && !sock.isClosed && !revoked.get()) {
                val nowMs = SystemClock.elapsedRealtime()

                // Seamless portrait <-> landscape & TV browser viewport adaptation
                if (useRealScreen && captureHub != null) {
                    val (cw, ch) = captureHub.capturedContentSize()
                    val vpW = clientViewportW.get()
                    val vpH = clientViewportH.get()
                    val viewportChanged = vpW > 0 && vpH > 0 && (vpW != lastAppliedViewportW || vpH != lastAppliedViewportH)
                    val contentChanged = cw != lastObservedContentW || ch != lastObservedContentH
                    if (viewportChanged || contentChanged) {
                        if (viewportChanged) {
                            lastAppliedViewportW = vpW
                            lastAppliedViewportH = vpH
                            lastObservedContentW = cw
                            lastObservedContentH = ch
                            pendingResizeAtMs = 0L
                            val (nw, nh) = DirectFrameProtocol.computeViewportFitCaptureSize(cw, ch, vpW, vpH)
                            if (nw != capW || nh != capH) {
                                tryReaderResize(nw, nh) {
                                    "Fitted HD capture to TV viewport ${vpW}x${vpH} -> ${capW}x${capH} (content=${cw}x${ch})"
                                }
                            }
                        } else if (pendingResizeAtMs == 0L) {
                            pendingResizeAtMs = nowMs
                        } else if (nowMs - pendingResizeAtMs >= 250L) {
                            lastObservedContentW = cw
                            lastObservedContentH = ch
                            pendingResizeAtMs = 0L
                            val (nw, nh) = DirectFrameProtocol.computeViewportFitCaptureSize(cw, ch, vpW, vpH)
                            if (nw != capW || nh != capH) {
                                tryReaderResize(nw, nh) {
                                    "Adapted HD capture to ${capW}x${capH} (content=${cw}x${ch}, vp=${vpW}x${vpH})"
                                }
                            }
                        }
                    } else {
                        pendingResizeAtMs = 0L
                    }
                }

                // Dual-phase crisp settle: 140 ms after motion pauses, push a sharp q=96 full frame
                val dueForCrispSettle = hasSentFirstFull &&
                    settleNeeded &&
                    !imageAvailable.get() &&
                    (nowMs - lastMotionMs >= DirectFrameProtocol.PacingController.SETTLE_IDLE_MS) &&
                    pacing.canSendNow(nowMs)

                if (dueForCrispSettle) {
                    val bmp = workBitmap
                    if (bmp != null) {
                        val useWebp = (PREFER_WEBP_ENCODING && clientSupportsWebp.get())
                        compressBitmap(bmp, DirectFrameProtocol.PacingController.SETTLE_QUALITY, useWebp, encBaos)
                        val payloadBytes = encBaos.toByteArray()
                        val sendNow = SystemClock.elapsedRealtime()
                        val frameId = pacing.allocateAndMarkSent(sendNow)
                        val frameType = if (useWebp) DirectFrameProtocol.TYPE_FULL_WEBP else DirectFrameProtocol.TYPE_FULL_JPEG
                        val pkt = DirectFrameProtocol.buildFramePacket(
                            type = frameType,
                            frameId = frameId,
                            x = 0,
                            y = 0,
                            w = capW,
                            h = capH,
                            jpegBytes = payloadBytes
                        )
                        sendBinaryFrame(pkt)
                        settleNeeded = false
                        lastSendMs = sendNow
                        lastFullFrameMs = sendNow
                        lastKeepaliveMs = sendNow
                        txSettleFrames++
                        txFullFrames++
                        continue
                    }
                }

                // Wait cleanly until we have Paint-ACK budget and a fresh frame (or settle timer due).
                // R8-M5: throttle whenever NO frame is pending — including BEFORE the first full
                // frame and after every reader resize (both reset hasSentFirstFull) — instead of
                // only after it. Before this guard's fix the loop tight-spun on
                // acquireLatestImage() through the whole reader-attach-to-first-frame window,
                // exactly the defect class serveMjpeg's L-26 fix removed for the MJPEG lane.
                val waitBudgetMs = if (useRealScreen) 25L else minFrameIntervalMs
                if (!pacing.canSendNow(nowMs) || (nowMs - lastSendMs < minFrameIntervalMs) || (useRealScreen && !imageAvailable.get())) {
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
                    wakeLock.withLock { imageAvailable.set(false) }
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

                var dirty = if (!hasSentFirstFull) {
                    DirectFrameProtocol.DirtyRect(0, 0, capW, capH, isFullFrame = true)
                } else {
                    DirectFrameProtocol.findDirtyRect(prev, curr, capW, capH)
                }

                if (dirty == null) {
                    skippedStaticFrames++
                    // M-7: findDirtyRect samples every 4th row/col, so a 1-px caret/underline
                    // blink can fall entirely on unsampled lines and go undetected forever.
                    // After 8 consecutive misses force the same full-frame path used for the
                    // first frame / 4-second promotion so the change is eventually mirrored.
                    if (++consecutiveNullDirty < 8) {
                        continue
                    }
                    consecutiveNullDirty = 0
                    dirty = DirectFrameProtocol.DirtyRect(0, 0, capW, capH, isFullFrame = true)
                } else {
                    consecutiveNullDirty = 0
                }

                val sendNow = SystemClock.elapsedRealtime()
                val promoteFull = dirty.isFullFrame || !hasSentFirstFull || (sendNow - lastFullFrameMs >= 4_000L)
                val rect = if (promoteFull) {
                    DirectFrameProtocol.DirtyRect(0, 0, capW, capH, isFullFrame = true)
                } else {
                    dirty
                }

                val useWebp = (PREFER_WEBP_ENCODING && clientSupportsWebp.get())
                val quality = pacing.quality
                if (rect.isFullFrame) {
                    compressBitmap(bmp, quality, useWebp, encBaos)
                } else {
                    val tileBmp = Bitmap.createBitmap(bmp, rect.x, rect.y, rect.w, rect.h)
                    try {
                        compressBitmap(tileBmp, quality, useWebp, encBaos)
                    } finally {
                        tileBmp.recycle()
                    }
                }
                val encodedBytes = encBaos.toByteArray()
                val frameId = pacing.allocateAndMarkSent(sendNow)
                val frameType = when {
                    rect.isFullFrame && useWebp -> DirectFrameProtocol.TYPE_FULL_WEBP
                    rect.isFullFrame -> DirectFrameProtocol.TYPE_FULL_JPEG
                    useWebp -> DirectFrameProtocol.TYPE_TILE_WEBP
                    else -> DirectFrameProtocol.TYPE_TILE_JPEG
                }
                val pkt = DirectFrameProtocol.buildFramePacket(
                    type = frameType,
                    frameId = frameId,
                    x = rect.x,
                    y = rect.y,
                    w = rect.w,
                    h = rect.h,
                    jpegBytes = encodedBytes
                )
                sendBinaryFrame(pkt)

                // Swap pixel history buffers (zero GC allocation)
                prevPixels = curr
                currPixels = prev
                lastSendMs = sendNow
                lastMotionMs = sendNow
                lastKeepaliveMs = sendNow
                settleNeeded = quality < DirectFrameProtocol.PacingController.SETTLE_QUALITY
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
                        "fps=${"%.1f".format(Locale.US, fps)} full=$txFullFrames tiles=$txTileFrames settle=$txSettleFrames skip=$skippedStaticFrames " +
                            "codec=${if (PREFER_WEBP_ENCODING && clientSupportsWebp.get()) "webp" else "jpeg"} acks=${acksReceived.get()} rttMs=${"%.0f".format(Locale.US, pacing.smoothedRttMs)} " +
                            "tvDecMs=${pacing.lastTvDecodeMs} q=${pacing.quality} inFlight=${pacing.currentInFlight()}/${pacing.maxInFlight} " +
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
            detachAndCloseReader()
            runCatching { readerThread?.quitSafely() }
            workBitmap?.recycle()
            paddedBitmap?.recycle()
            val totalSent = txFullFrames + txTileFrames
            SessionTimeline.state(
                "WS_DIRECT_CLOSE",
                "remote=$remote frames=$totalSent (full=$txFullFrames tiles=$txTileFrames settle=$txSettleFrames) codec=${if (PREFER_WEBP_ENCODING && clientSupportsWebp.get()) "webp" else "jpeg"} acks=${acksReceived.get()} rttMs=${"%.0f".format(Locale.US, pacing.smoothedRttMs)} bytes=$txBytesTotal",
                connId
            )
            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.INFO,
                    "ENTROPIC_DIRECT",
                    "EntropicDirect v2 closed ($remote, frames=$totalSent, settle=$txSettleFrames, rtt=${"%.0f".format(Locale.US, pacing.smoothedRttMs)}ms)"
                )
            )
        }
    }

    /**
     * Zero-codec HTTP multipart/x-mixed-replace MJPEG stream (/live.mjpeg) for legacy TV browsers,
     * Kodi, VLC, or fallback players that cannot open WebSockets or H.264 MSE.
     */
    fun serveMjpeg(
        sock: Socket,
        out: OutputStream,
        isHeadOnly: Boolean,
        remote: String,
        connId: Int,
        isServerRunning: () -> Boolean,
        drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
        onLog: (ProbeLogEntry) -> Unit,
        captureHub: ScreenCaptureHub? = null
    ) {
        val boundary = "entropicframe"
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()
        if (isHeadOnly) return

        runCatching {
            sock.soTimeout = 0
            sock.tcpNoDelay = true
        }

        val wantScreen = captureHub?.isActive() == true
        var readerThread: HandlerThread? = null
        var imageReader: ImageReader? = null
        var attachedToHub = false
        val wakeLock = ReentrantLock()
        val wakeCond = wakeLock.newCondition()
        // R6 (L-9): atomic — written under wakeLock but read unsynchronized at the settle
        // gate / wait condition; a plain captured var had no visibility guarantee (JMM).
        val imageAvailable = java.util.concurrent.atomic.AtomicBoolean(false)
        val revoked = AtomicBoolean(false)
        var capW = 960
        var capH = 544
        var workBitmap: Bitmap? = null
        var paddedBitmap: Bitmap? = null
        var paddedW = 0

        try {
            val useRealScreen = if (wantScreen && captureHub != null) {
                val (cw, ch) = captureHub.capturedContentSize()
                val (w, h) = DirectFrameProtocol.computeCaptureSize(cw, ch)
                capW = w; capH = h
                workBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val ht = HandlerThread("mjpeg-img-c$connId").apply { isDaemon = true; start() }
                readerThread = ht
                val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                r.setOnImageAvailableListener({
                    wakeLock.withLock { imageAvailable.set(true); wakeCond.signalAll() }
                }, Handler(ht.looper))
                val ok = captureHub.attachOutputSurface(r.surface, w, h, 20, steadyPacing = false, connId = connId, preferDirectSurface = true) {
                    revoked.set(true)
                    wakeLock.withLock { wakeCond.signalAll() }
                }
                if (ok) {
                    imageReader = r
                    attachedToHub = true
                    true
                } else {
                    runCatching { r.close() }
                    false
                }
            } else {
                workBitmap = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888)
                false
            }

            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "MJPEG", "Serving /live.mjpeg (${capW}x${capH}) to $remote"))
            val bufferedOut = BufferedOutputStream(out, 32 * 1024)
            val baos = ByteArrayOutputStream(64 * 1024)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            var seq = 0L

            while (isServerRunning() && !sock.isClosed && !revoked.get()) {
                val bmp = if (useRealScreen) {
                    if (!imageAvailable.get()) {
                        // L-26: throttle whenever no frame is pending (including before the first
                        // frame) — otherwise the loop tight-spins on acquireLatestImage.
                        wakeLock.withLock { runCatching { wakeCond.await(50L, TimeUnit.MILLISECONDS) } }
                        if (!imageAvailable.get()) continue
                    }
                    wakeLock.withLock { imageAvailable.set(false) }
                    val img = runCatching { imageReader?.acquireLatestImage() }.getOrNull() ?: continue
                    try {
                        val plane = img.planes.firstOrNull()
                        val buf = plane?.buffer
                        val dst = workBitmap
                        if (plane != null && buf != null && dst != null) {
                            val ps = plane.pixelStride.coerceAtLeast(4)
                            val pad = (plane.rowStride - ps * capW).coerceAtLeast(0)
                            buf.rewind()
                            if (pad == 0) {
                                dst.copyPixelsFromBuffer(buf)
                            } else {
                                val fw = capW + pad / ps
                                if (paddedBitmap == null || paddedW != fw) {
                                    paddedBitmap?.recycle()
                                    paddedBitmap = Bitmap.createBitmap(fw, capH, Bitmap.Config.ARGB_8888)
                                    paddedW = fw
                                }
                                paddedBitmap?.let { pb ->
                                    pb.copyPixelsFromBuffer(buf)
                                    Canvas(dst).drawBitmap(pb, 0f, 0f, null)
                                }
                            }
                            dst
                        } else null
                    } finally {
                        runCatching { img.close() }
                    }
                } else {
                    runCatching { Thread.sleep(50L) }
                    seq++
                    workBitmap?.also { drawPattern(Canvas(it), capW, capH, seq, paint) }
                } ?: continue

                baos.reset()
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                val bytes = baos.toByteArray()
                val partHdr = "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\n\r\n"
                bufferedOut.write(partHdr.toByteArray(Charsets.US_ASCII))
                bufferedOut.write(bytes)
                bufferedOut.write("\r\n".toByteArray(Charsets.US_ASCII))
                bufferedOut.flush()
            }
        } catch (_: Throwable) {
            // Client closed MJPEG stream
        } finally {
            if (attachedToHub) {
                runCatching { imageReader?.surface?.let { captureHub?.detachOutputSurface(it, connId) } }
            }
            runCatching { imageReader?.close() }
            runCatching { readerThread?.quitSafely() }
            workBitmap?.recycle()
            paddedBitmap?.recycle()
        }
    }
}
