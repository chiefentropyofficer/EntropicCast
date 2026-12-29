package com.entropic.cast.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.wifi.WifiManager
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.conduit.CastPipelineIR
import com.entropic.cast.conduit.RangePolicy
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.CastProbeEngine
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Local HTTP stream server serving live screen-capture & test-pattern streams
 * for HLS (/live.m3u8), Legacy Sized MPEG-TS (/stream.ts), and Endless Live MPEG-TS (/live.ts).
 */
class TestStreamServer(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = ThreadPoolExecutor(
        4, 24, 30L, TimeUnit.SECONDS, SynchronousQueue(),
        { r -> Thread(r, "cast-http-worker").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
    private val lifecycleLock = Any()
    private val tsHandoffLock = ReentrantLock()
    private val tsHandoffCond = tsHandoffLock.newCondition()
    private val serverGen = AtomicLong(0)
    private val running = AtomicBoolean(false)
    private val tsEncoderBusy = AtomicBoolean(false)
    private val clientFetchCount = AtomicLong(0L)
    private val activeClientSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    @Volatile private var activeTsSocket: Socket? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var bindLatch: CountDownLatch? = null
    @Volatile private var activePipelineIr: CastPipelineIR? = null
    @Volatile private var activeCaptureHub: ScreenCaptureHub? = null
    @Volatile var localPort: Int = 8088
        private set

    private val frameSeq = AtomicLong(0)

    private val hls = HlsStreamProducer(
        executor = executor,
        isServerRunning = { running.get() },
        onLog = onLog
    )

    private val dlna = DlnaControl(
        executor = executor,
        isServerRunning = { running.get() },
        ensureServerRunning = { desiredPort ->
            if (!running.get() || localPort != desiredPort) {
                if (running.get() && localPort != desiredPort) stopServer()
                startServer(desiredPort)
            }
            val latch = bindLatch
            if (latch != null) {
                runCatching { latch.await(2_000, TimeUnit.MILLISECONDS) }
            }
        },
        getLocalPort = { localPort },
        getLocalIpForTarget = { target -> getLocalIpAddressForTarget(target) },
        getClientFetchCount = { clientFetchCount.get() },
        hls = hls,
        onLog = onLog,
        refreshAvTransportUrl = { target ->
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) CastProbeEngine.refreshAvTransportControlUrl(wm, target, onLog) else null
        }
    )

    fun isRunning(): Boolean = running.get()

    fun startServer(port: Int = 8088): String {
        val myGen: Long
        val myLatch: CountDownLatch
        synchronized(lifecycleLock) {
            if (running.get() && localPort == port) return getLocalIpAddress()
            running.set(true)
            myGen = serverGen.incrementAndGet()
            myLatch = CountDownLatch(1)
            bindLatch = myLatch
            localPort = port
        }
        hls.reset()
        runCatching {
            executor.execute {
                var ss: ServerSocket? = null
                try {
                    val bound = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                    }
                    ss = bound
                    synchronized(lifecycleLock) {
                        if (serverGen.get() != myGen) {
                            runCatching { bound.close() }
                            return@execute
                        }
                        serverSocket = bound
                    }
                    myLatch.countDown()
                    log(ProbeLevel.OK, "HTTP_SRV", "Stream server listening on port $localPort")
                    while (running.get() && serverGen.get() == myGen) {
                        val client = runCatching { bound.accept() }.getOrNull() ?: break
                        val dispatched = runCatching {
                            executor.execute { handleClient(client) }
                        }.isSuccess
                        if (!dispatched) {
                            runCatching { client.close() }
                        }
                    }
                } catch (t: Throwable) {
                    if (running.get() && serverGen.get() == myGen) {
                        SessionTimeline.err("HTTP_SRV", "Server error", t)
                        log(ProbeLevel.FAIL, "HTTP_SRV", "Server error: ${t.message}")
                    }
                } finally {
                    myLatch.countDown()
                    runCatching { ss?.close() }
                    synchronized(lifecycleLock) {
                        if (serverGen.get() == myGen) {
                            running.set(false)
                            serverSocket = null
                        }
                    }
                }
            }
        }.onFailure { t ->
            myLatch.countDown()
            synchronized(lifecycleLock) {
                if (serverGen.get() == myGen) {
                    running.set(false)
                    serverSocket = null
                }
            }
            log(ProbeLevel.FAIL, "HTTP_SRV", "Failed to start server: ${t.message}")
        }
        return getLocalIpAddress()
    }

    fun stopServer() {
        hls.stop()
        dlna.stopMonitoring()
        activePipelineIr = null
        activeCaptureHub = null
        val ss: ServerSocket?
        val wasRunning: Boolean
        synchronized(lifecycleLock) {
            serverGen.incrementAndGet()
            wasRunning = running.getAndSet(false)
            ss = serverSocket
            serverSocket = null
            bindLatch?.countDown()
        }
        runCatching { ss?.close() }
        val clients = activeClientSockets.toList()
        activeClientSockets.clear()
        for (c in clients) runCatching { c.close() }
        tsHandoffLock.withLock {
            activeTsSocket = null
            tsHandoffCond.signalAll()
        }
        if (wasRunning) {
            log(ProbeLevel.INFO, "HTTP_SRV", "Stream server stopped")
        }
    }

    fun shutdown() {
        stopServer()
        dlna.shutdown()
        executor.shutdownNow()
    }

    fun sendDlnaStop(targetHost: String, targetPort: Int = 60099, controlUrlOverride: String? = null) =
        dlna.sendDlnaStop(targetHost, targetPort, controlUrlOverride)

    fun pushPipelineCast(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub?,
        onDone: (Boolean, String) -> Unit
    ) {
        activePipelineIr = ir
        activeCaptureHub = captureHub
        dlna.pushPipelineCast(ir, captureHub, onDone)
    }

    fun pushDlnaTestCast(
        targetHost: String,
        targetPort: Int = 60099,
        mode: String = "hls",
        controlUrlOverride: String? = null,
        onDone: (Boolean, String) -> Unit
    ) {
        activePipelineIr = null
        activeCaptureHub = null
        dlna.pushDlnaTestCast(targetHost, targetPort, mode, controlUrlOverride, onDone)
    }

    private fun handleClient(client: Socket) {
        val connId = SessionTimeline.nextConnId()
        val remote = client.inetAddress?.hostAddress ?: "unknown"
        val srcPort = client.port
        SessionTimeline.state("HTTP_CONN", "OPEN remote=$remote srcPort=$srcPort", connId)
        try {
            client.use { sock ->
                sock.soTimeout = 8000
                sock.tcpNoDelay = true
                val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
                val reqLine = reader.readLine() ?: return
                val parts = reqLine.trim().split(WHITESPACE_RX)
                val method = parts.getOrNull(0)?.uppercase(Locale.ROOT).orEmpty()
                val rawTarget = parts.getOrNull(1).orEmpty()
                val path = rawTarget.substringBefore('?')
                val isHead = method == "HEAD"
                clientFetchCount.incrementAndGet()
                log(ProbeLevel.OK, "HTTP_SRV", "Client $remote:$srcPort requested: $reqLine")
                var rangeStart = -1L
                val headers = StringBuilder()
                while (true) {
                    val x = reader.readLine() ?: break
                    if (x.isEmpty()) break
                    headers.append(x).append(" | ")
                    if (x.startsWith("Range:", ignoreCase = true)) {
                        val m = RANGE_START_RX.find(x)
                        if (m != null) rangeStart = m.groupValues[1].toLongOrNull() ?: -1L
                    }
                    log(ProbeLevel.INFO, "HTTP_HDR", x)
                }
                SessionTimeline.rx("HTTP_REQ", "remote=$remote srcPort=$srcPort req=[$reqLine] headers=[$headers]", connId)
                val out = sock.getOutputStream()
                if (method != "GET" && method != "HEAD") {
                    out.write("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                val ir = activePipelineIr
                val capHub = activeCaptureHub
                when {
                    path == "/live.m3u8" -> hls.servePlaylist(out, connId, isHead)
                    path.startsWith("/segment_") -> hls.serveSegment(path, out, isHead, connId)
                    path == MuxProfile.MPEG_TS.streamPath || path == MuxProfile.MPEG_TS_LIVE.streamPath -> {
                        val profile = when {
                            ir?.pack?.muxProfile != null && ir.pack.streamPath == path -> ir.pack.muxProfile
                            path == MuxProfile.MPEG_TS_LIVE.streamPath -> MuxProfile.MPEG_TS_LIVE
                            else -> MuxProfile.MPEG_TS
                        }
                        val rangePolicy = ir?.send?.rangePolicy ?: RangePolicy.REJECT_NONZERO_416
                        if (rangeStart > 0L && rangePolicy == RangePolicy.REJECT_NONZERO_416) {
                            log(ProbeLevel.INFO, "MPEG_TS", "Rejected tail/seek Range bytes=$rangeStart- from $remote:$srcPort with 416 (live non-seekable stream)")
                            val contentRange = profile.declaredContentLengthBytes
                                ?.let { "Content-Range: bytes */$it\r\n" }.orEmpty()
                            val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                                "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
                                "Accept-Ranges: none\r\n" +
                                contentRange +
                                "Content-Length: 0\r\n" +
                                "Connection: close\r\n\r\n"
                            SessionTimeline.tx("HTTP_RESP", "416 Range Not Satisfiable rangeStart=$rangeStart path=$path remote=$remote:$srcPort", connId)
                            out.write(resp.toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!isHead && !acquireTsEncoderSlot(sock, "$remote:$srcPort", path, connId)) {
                            log(ProbeLevel.WARN, "MPEG_TS", "Rejecting concurrent $path request from $remote:$srcPort (encoder busy after handoff timeout)")
                            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nRetry-After: 1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!isHead) {
                            activeTsSocket = sock
                            activeClientSockets.add(sock)
                        }
                        try {
                            TsStreamRunner.serve(
                                sock = sock,
                                out = out,
                                isHeadOnly = isHead,
                                remote = "$remote:$srcPort",
                                connId = connId,
                                profile = profile,
                                isServerRunning = { running.get() },
                                drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                                onLog = onLog,
                                videoPlan = ir?.video,
                                captureHub = capHub
                            )
                        } finally {
                            if (!isHead) {
                                activeClientSockets.remove(sock)
                                tsHandoffLock.withLock {
                                    if (activeTsSocket === sock) activeTsSocket = null
                                    tsEncoderBusy.set(false)
                                    tsHandoffCond.signalAll()
                                }
                            }
                        }
                    }
                    path == "/photo.jpg" -> serveJpegPhoto(out, isHead)
                    else -> serveIndexPage(out, isHead)
                }
            }
        } catch (t: Throwable) {
            SessionTimeline.err("HTTP_CONN", "Error handling $remote:$srcPort", t, connId)
        } finally {
            SessionTimeline.state("HTTP_CONN", "CLOSE remote=$remote srcPort=$srcPort", connId)
        }
    }

    /**
     * Acquires the single live MPEG-TS hardware encoder slot.
     * Many DLNA players (e.g. Android 4.1 Andowl, Samsung Tizen) close an initial probe GET
     * and immediately open the playback GET 10-40 ms later while the prior MediaCodec.release()
     * is still finishing. Supersedes any prior TS socket and waits up to 1.5s for clean handoff
     * instead of returning an immediate 503 storm.
     */
    private fun acquireTsEncoderSlot(newSock: Socket, remote: String, path: String, connId: Int): Boolean {
        if (tsEncoderBusy.compareAndSet(false, true)) return true
        SessionTimeline.state("MPEG_TS_HANDOFF", "Waiting for prior TS encoder handoff for $remote ($path)", connId)
        val deadlineMs = System.currentTimeMillis() + 1_500L
        tsHandoffLock.withLock {
            val prev = activeTsSocket
            if (prev != null && prev !== newSock) {
                runCatching { prev.close() }
            }
            while (running.get()) {
                if (tsEncoderBusy.compareAndSet(false, true)) {
                    SessionTimeline.state("MPEG_TS_HANDOFF", "Acquired TS encoder slot cleanly for $remote", connId)
                    return true
                }
                val rem = deadlineMs - System.currentTimeMillis()
                if (rem <= 0L) return false
                runCatching { tsHandoffCond.await(minOf(rem, 100L), TimeUnit.MILLISECONDS) }
            }
        }
        return false
    }

    private fun serveJpegPhoto(out: OutputStream, isHeadOnly: Boolean) {
        val jpegBytes = generateTestFrameJpeg(frameSeq.incrementAndGet())
        val header = "HTTP/1.1 200 OK\r\n" +
            "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
            "Content-Type: image/jpeg\r\n" +
            "Content-Length: ${jpegBytes.size}\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(jpegBytes)
        out.flush()
        log(ProbeLevel.OK, "DLNA_PHOTO", "Served photo.jpg (${jpegBytes.size}B)")
    }

    private fun generateTestFrameJpeg(seq: Long): ByteArray {
        val w = 1280; val h = 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        hls.drawLiveTestPattern(canvas, w, h, seq, paint)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun serveIndexPage(out: OutputStream, isHeadOnly: Boolean) {
        val html = "<html><body><h2>EntropicCast Stream Server</h2><p><a href='/live.m3u8'>HLS Playlist</a> · <a href='/live.ts'>Live TS</a></p></body></html>"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(bytes)
        out.flush()
    }

    private fun isRfc1918(addr: ByteArray): Boolean {
        if (addr.size != 4) return false
        val b0 = addr[0].toInt() and 0xFF
        val b1 = addr[1].toInt() and 0xFF
        return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
    }

    private fun getLocalIpAddress(): String = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        for (intf in interfaces) {
            if (intf.isLoopback || !intf.isUp) continue
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address && isRfc1918(addr.address)) {
                    return@runCatching addr.hostAddress ?: continue
                }
            }
        }
        ""
    }.getOrDefault("")

    internal fun getLocalIpAddressForTarget(targetHost: String): String = runCatching {
        val target = InetAddress.getByName(targetHost).address
        if (target.size != 4) return@runCatching getLocalIpAddress()
        var fallback: String? = null
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        for (intf in interfaces) {
            if (intf.isLoopback || !intf.isUp) continue
            for (ia in intf.interfaceAddresses) {
                val a = ia.address ?: continue
                if (a !is java.net.Inet4Address || a.isLoopbackAddress || !isRfc1918(a.address)) continue
                val host = a.hostAddress ?: continue
                if (fallback == null) fallback = host
                val rawPrefix = ia.networkPrefixLength.toInt()
                val prefix = if (rawPrefix in 1..30) rawPrefix else 24
                if (sameSubnet(a.address, target, prefix)) return@runCatching host
            }
        }
        fallback ?: ""
    }.getOrDefault("")

    internal fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        if (a.size != 4 || b.size != 4 || prefix !in 1..32) return false
        val full = prefix / 8
        for (i in 0 until full) if (a[i] != b[i]) return false
        val rem = prefix % 8
        if (rem == 0) return true
        val mask = (0xFF shl (8 - rem)) and 0xFF
        return (a[full].toInt() and mask) == (b[full].toInt() and mask)
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private val WHITESPACE_RX = Regex("\\s+")
        private val RANGE_START_RX = Regex("bytes\\s*=\\s*(\\d+)\\s*-", RegexOption.IGNORE_CASE)
    }
}
