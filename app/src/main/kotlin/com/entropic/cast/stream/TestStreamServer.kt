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

    fun currentServerGen(): Long = serverGen.get()

    fun stopDlnaMonitoringOnly() {
        dlna.stopMonitoring()
    }

    fun sendDlnaStopSync(targetHost: String, targetPort: Int = 60099, controlUrlOverride: String? = null) =
        dlna.sendDlnaStopSync(targetHost, targetPort, controlUrlOverride)

    fun stopServerIfGen(expectedGen: Long) {
        if (serverGen.get() == expectedGen) {
            stopServer()
        }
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

    /** Starts the local HTTP/WS server for Browser MSE mirroring and returns `(castUrl, serverGen)` or null on error. */
    fun prepareBrowserMseServer(ir: CastPipelineIR, captureHub: ScreenCaptureHub?): Pair<String, Long>? {
        val phoneIp = getLocalIpAddressForTarget(ir.link.targetHost)
        if (phoneIp.isBlank()) return null
        val desiredPort = ir.send.httpPort
        if (!running.get() || localPort != desiredPort) {
            if (running.get() && localPort != desiredPort) stopServer()
            startServer(desiredPort)
        }
        bindLatch?.let { runCatching { it.await(2_000, TimeUnit.MILLISECONDS) } }
        if (!running.get()) return null
        activePipelineIr = ir
        activeCaptureHub = captureHub
        val url = "http://$phoneIp:$localPort/cast"
        return url to serverGen.get()
    }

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

    private fun readAsciiLine(input: java.io.InputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            if (sb.length < 4096) sb.append(b.toChar())
        }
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
                val input = java.io.BufferedInputStream(sock.getInputStream(), 4096)
                val reqLine = readAsciiLine(input) ?: return
                val parts = reqLine.trim().split(WHITESPACE_RX)
                val method = parts.getOrNull(0)?.uppercase(Locale.ROOT).orEmpty()
                val rawTarget = parts.getOrNull(1).orEmpty()
                val path = rawTarget.substringBefore('?')
                val isHead = method == "HEAD"
                clientFetchCount.incrementAndGet()
                log(ProbeLevel.OK, "HTTP_SRV", "Client $remote:$srcPort requested: $reqLine")
                var rangeStart = -1L
                var wsKey = ""
                var isWsUpgrade = false
                val headers = StringBuilder()
                while (true) {
                    val x = readAsciiLine(input) ?: break
                    if (x.isEmpty()) break
                    headers.append(x).append(" | ")
                    if (x.startsWith("Range:", ignoreCase = true)) {
                        val m = RANGE_START_RX.find(x)
                        if (m != null) rangeStart = m.groupValues[1].toLongOrNull() ?: -1L
                    } else if (x.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                        wsKey = x.substringAfter(':').trim()
                    } else if (x.startsWith("Upgrade:", ignoreCase = true) && x.contains("websocket", ignoreCase = true)) {
                        isWsUpgrade = true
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
                    path == "/cast" -> serveBrowserMsePage(out, isHead)
                    path == "/ws/cast" -> {
                        if (!isWsUpgrade || wsKey.isBlank()) {
                            out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!acquireTsEncoderSlot(sock, "$remote:$srcPort", path, connId)) {
                            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nRetry-After: 1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        activeTsSocket = sock
                        activeClientSockets.add(sock)
                        try {
                            Fmp4WsStreamRunner.serve(
                                sock = sock,
                                input = input,
                                out = out,
                                secWebSocketKey = wsKey,
                                remote = "$remote:$srcPort",
                                connId = connId,
                                isServerRunning = { running.get() },
                                drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                                onLog = onLog,
                                videoPlan = ir?.video,
                                captureHub = capHub
                            )
                        } finally {
                            activeClientSockets.remove(sock)
                            tsHandoffLock.withLock {
                                if (activeTsSocket === sock) activeTsSocket = null
                                tsEncoderBusy.set(false)
                                tsHandoffCond.signalAll()
                            }
                        }
                    }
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
     * Acquires the single live hardware encoder slot (shared across MPEG-TS and Browser MSE WS).
     * Many DLNA players (e.g. Android 4.1 Andowl, Samsung Tizen) close an initial probe GET
     * and immediately open the playback GET 10-40 ms later while the prior MediaCodec.release()
     * is still finishing. Supersedes any prior socket and waits up to 1.5s for clean handoff
     * instead of returning an immediate 503 storm.
     */
    private fun acquireTsEncoderSlot(newSock: Socket, remote: String, path: String, connId: Int): Boolean {
        if (tsEncoderBusy.compareAndSet(false, true)) return true
        SessionTimeline.state("MPEG_TS_HANDOFF", "Waiting for prior encoder handoff for $remote ($path)", connId)
        val deadlineMs = System.currentTimeMillis() + 1_500L
        tsHandoffLock.withLock {
            val prev = activeTsSocket
            if (prev != null && prev !== newSock) {
                runCatching { prev.close() }
            }
            while (running.get()) {
                if (tsEncoderBusy.compareAndSet(false, true)) {
                    SessionTimeline.state("MPEG_TS_HANDOFF", "Acquired encoder slot cleanly for $remote", connId)
                    return true
                }
                val rem = deadlineMs - System.currentTimeMillis()
                if (rem <= 0L) return false
                runCatching { tsHandoffCond.await(minOf(rem, 100L), TimeUnit.MILLISECONDS) }
            }
        }
        return false
    }

    private fun serveBrowserMsePage(out: OutputStream, isHeadOnly: Boolean) {
        val bytes = BROWSER_MSE_HTML.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "BROWSER_MSE", "Served /cast MSE receiver page (${bytes.size}B)")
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
        val html = "<html><body><h2>EntropicCast Stream Server</h2><p><a href='/cast'>Low-Lat Browser Mirror</a> · <a href='/live.m3u8'>HLS Playlist</a> · <a href='/live.ts'>Live TS</a></p></body></html>"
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

        // Pure ES5 HTML5 MSE player compatible with Tizen 4.0 (Chromium M56+) and modern TV browsers.
        private val BROWSER_MSE_HTML = """
<!doctype html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>EntropicCast Mirror</title>
<style>
html,body{margin:0;padding:0;width:100vw;height:100vh;overflow:hidden;background:#000;color:#eceae4;font-family:monospace;}
video{position:fixed;left:0;top:0;width:100vw;height:100vh;object-fit:contain;background:#000;display:block;}
#st{position:fixed;left:18px;top:18px;padding:8px 12px;background:rgba(17,18,20,0.88);border:1px solid #e05a2b;font-size:16px;z-index:9;}
</style>
</head>
<body>
<video id="v" autoplay muted playsinline></video>
<div id="st">EntropicCast: connecting...</div>
<script>
(function(){
  var v=document.getElementById('v');
  var st=document.getElementById('st');
  var ws=null,ms=null,sb=null,q=[],initAppended=false,lastTrim=0,playingSent=false;
  function setSt(t,hide){st.textContent=t;st.style.display=hide?'none':'block';}
  function sendInfo(m){try{if(ws&&ws.readyState===1)ws.send(m);}catch(e){}}
  function pump(){
    if(!sb||sb.updating||!ms||ms.readyState!=='open')return;
    var now=Date.now();
    if(now-lastTrim>3000&&v.buffered&&v.buffered.length>0){
      try{
        var bs=v.buffered.start(0);
        var te=v.currentTime-2.0;
        if(te>bs+1.0){lastTrim=now;sb.remove(bs,te);return;}
      }catch(e){}
    }
    if(q.length===0)return;
    var chunk=q.shift();
    try{
      sb.appendBuffer(chunk);
      initAppended=true;
    }catch(e){
      sendInfo('append_err:'+e.message);
      if(e.name==='QuotaExceededError'&&v.buffered&&v.buffered.length>0){
        try{sb.remove(v.buffered.start(0),Math.max(v.buffered.start(0)+0.5,v.currentTime-0.5));}catch(e2){}
      }
    }
  }
  function chaseLive(){
    if(!v.buffered||v.buffered.length===0)return;
    var last=v.buffered.length-1;
    var sLast=v.buffered.start(last);
    var end=v.buffered.end(last);
    if(v.paused){try{var p=v.play();if(p&&p.catch)p.catch(function(){});}catch(e){}}
    if(v.currentTime<sLast-0.02){
      v.currentTime=Math.max(sLast,end-0.05);
      v.playbackRate=1.0;
      return;
    }
    var lag=end-v.currentTime;
    if(lag>0.45){
      v.currentTime=end-0.05;
      v.playbackRate=1.0;
    }else if(lag>0.16){
      v.playbackRate=1.08;
    }else if(lag<0.06){
      v.playbackRate=1.0;
    }
  }
  v.addEventListener('playing',function(){
    setSt('',true);
    if(!playingSent){playingSent=true;sendInfo('playing:'+v.videoWidth+'x'+v.videoHeight);}
  });
  v.addEventListener('error',function(){
    var c=v.error?v.error.code:'?';
    setSt('Video error: '+c,false);
    sendInfo('video_err:'+c);
  });
  function setupMse(codec){
    var MS=window.MediaSource||window.WebKitMediaSource;
    if(!MS){setSt('MSE unsupported in this browser',false);sendInfo('no_mse');return;}
    var mime='video/mp4; codecs="'+codec+'"';
    if(!MS.isTypeSupported(mime)){
      mime='video/mp4; codecs="avc1.640028"';
      if(!MS.isTypeSupported(mime))mime='video/mp4; codecs="avc1.42E01E"';
    }
    sendInfo('mse_mime:'+mime);
    ms=new MS();
    v.src=URL.createObjectURL(ms);
    ms.addEventListener('sourceopen',function(){
      try{
        sb=ms.addSourceBuffer(mime);
        try{sb.mode='segments';}catch(e){}
        sb.addEventListener('updateend',pump);
        pump();
      }catch(e){
        setSt('SourceBuffer error: '+e.message,false);
        sendInfo('sb_err:'+e.message);
      }
    });
  }
  function connect(){
    playingSent=false;initAppended=false;q=[];sb=null;ms=null;
    var proto=(location.protocol==='https:')?'wss://':'ws://';
    ws=new WebSocket(proto+location.host+'/ws/cast');
    ws.binaryType='arraybuffer';
    ws.onopen=function(){setSt('EntropicCast: stream ready...',false);sendInfo('ws_open:'+navigator.userAgent.slice(0,80));};
    ws.onmessage=function(ev){
      if(typeof ev.data==='string'){
        try{
          var m=JSON.parse(ev.data);
          if(m.type==='init'){setSt('EntropicCast '+m.w+'x'+m.h,false);setupMse(m.codec||'avc1.640028');}
        }catch(e){}
        return;
      }
      if(initAppended&&q.length>20){q.shift();}
      q.push(new Uint8Array(ev.data));
      pump();
    };
    ws.onclose=function(){setSt('EntropicCast: stream stopped',false);setTimeout(connect,2500);};
    ws.onerror=function(){setSt('EntropicCast: reconnecting...',false);};
  }
  setInterval(chaseLive,150);
  connect();
})();
</script>
</body>
</html>
""".trimIndent()
    }
}
