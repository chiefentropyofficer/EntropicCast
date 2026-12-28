package com.entropic.cast.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Slim HTTP server facade for EntropicCast (Spec v5 D7 split):
 * - HLS live segmenting lives in [HlsStreamProducer].
 * - DLNA/UPnP AVTransport control lives in [DlnaControl].
 * - Finalized MPEG-TS streaming lives in [TsStreamRunner] + [MuxProfile].
 */
class TestStreamServer(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile var localPort: Int = 8088
        private set

    @Volatile private var frameSeq = 0L

    private val hls = HlsStreamProducer(
        executor = executor,
        isServerRunning = { running.get() },
        onLog = onLog
    )

    private val dlna = DlnaControl(
        executor = executor,
        isServerRunning = { running.get() },
        ensureServerRunning = {
            if (!running.get()) {
                startServer(localPort)
                Thread.sleep(200)
            }
        },
        getLocalPort = { localPort },
        getLocalIpForTarget = { target -> getLocalIpAddressForTarget(target) },
        hls = hls,
        onLog = onLog
    )

    fun isRunning(): Boolean = running.get()

    fun startServer(port: Int = 8088): String {
        if (running.getAndSet(true)) return getLocalIpAddress()
        localPort = port
        hls.reset()
        executor.execute {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = ss
                log(ProbeLevel.OK, "HTTP_SRV", "Stream server listening on port $localPort")
                while (running.get()) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    executor.execute { handleClient(client) }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    SessionTimeline.err("HTTP_SRV", "Server error", t)
                    log(ProbeLevel.FAIL, "HTTP_SRV", "Server error: ${t.message}")
                }
            } finally {
                running.set(false)
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }
        return getLocalIpAddress()
    }

    fun stopServer() {
        hls.stop()
        dlna.stopMonitoring()
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        log(ProbeLevel.INFO, "HTTP_SRV", "Stream server stopped")
    }

    fun sendDlnaStop(targetHost: String, targetPort: Int = 60099) =
        dlna.sendDlnaStop(targetHost, targetPort)

    fun pushDlnaTestCast(
        targetHost: String,
        targetPort: Int = 60099,
        mode: String = "hls",
        onDone: (Boolean, String) -> Unit
    ) = dlna.pushDlnaTestCast(targetHost, targetPort, mode, onDone)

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
                val isHead = reqLine.startsWith("HEAD", ignoreCase = true)
                log(ProbeLevel.OK, "HTTP_SRV", "Client $remote:$srcPort requested: $reqLine")
                val headers = StringBuilder()
                while (true) {
                    val x = reader.readLine() ?: break
                    if (x.isEmpty()) break
                    headers.append(x).append(" | ")
                    log(ProbeLevel.INFO, "HTTP_HDR", x)
                }
                SessionTimeline.rx("HTTP_REQ", "remote=$remote srcPort=$srcPort req=[$reqLine] headers=[$headers]", connId)
                val out = sock.getOutputStream()
                when {
                    reqLine.contains("/live.m3u8") -> hls.servePlaylist(out, connId)
                    reqLine.contains("/segment_") -> hls.serveSegment(reqLine, out, isHead, connId)
                    reqLine.contains(MuxProfile.MPEG_TS.streamPath) -> {
                        TsStreamRunner.serve(
                            sock, out, isHead, "$remote:$srcPort", connId, MuxProfile.MPEG_TS,
                            isServerRunning = { running.get() },
                            drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                            onLog = onLog
                        )
                    }
                    reqLine.contains("/photo.jpg") -> serveJpegPhoto(out, isHead)
                    else -> serveIndexPage(out)
                }
            }
        } catch (t: Throwable) {
            SessionTimeline.err("HTTP_CONN", "Error handling $remote:$srcPort", t, connId)
        } finally {
            SessionTimeline.state("HTTP_CONN", "CLOSE remote=$remote srcPort=$srcPort", connId)
        }
    }

    private fun serveJpegPhoto(out: OutputStream, isHeadOnly: Boolean) {
        val jpegBytes = generateTestFrameJpeg(++frameSeq)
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

    private fun serveIndexPage(out: OutputStream) {
        val html = "<html><body><h2>EntropicCast Stream Server</h2><p><a href='/live.m3u8'>HLS Playlist</a></p></body></html>"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun getLocalIpAddress(): String = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces().toList()
        for (intf in interfaces) {
            if (intf.isLoopback || !intf.isUp) continue
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                    val host = addr.hostAddress
                    if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) return@runCatching host
                }
            }
        }
        ""
    }.getOrDefault("")

    /** Prefer a local IPv4 sharing the target's subnet (falls back to /24 for P2P /32 or unknown). */
    internal fun getLocalIpAddressForTarget(targetHost: String): String = runCatching {
        val target = InetAddress.getByName(targetHost).address
        if (target.size != 4) return@runCatching getLocalIpAddress()
        var fallback: String? = null
        val interfaces = NetworkInterface.getNetworkInterfaces().toList()
        for (intf in interfaces) {
            if (intf.isLoopback || !intf.isUp) continue
            for (ia in intf.interfaceAddresses) {
                val a = ia.address ?: continue
                if (a !is java.net.Inet4Address || a.isLoopbackAddress) continue
                val host = a.hostAddress ?: continue
                if (!host.startsWith("192.168.") && !host.startsWith("10.") && !host.startsWith("172.")) continue
                if (fallback == null) fallback = host
                val rawPrefix = ia.networkPrefixLength.toInt()
                val prefix = if (rawPrefix in 1..30) rawPrefix else 24
                if (sameSubnet(a.address, target, prefix)) return@runCatching host
            }
        }
        fallback ?: ""
    }.getOrDefault("")

    /** True when two 4-byte addresses share the first [prefix] bits. */
    internal fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        if (a.size != 4 || b.size != 4 || prefix !in 1..32) return false
        val full = prefix / 8
        for (i in 0 until full) if (a[i] != b[i]) return false
        val rem = prefix % 8
        if (rem > 0) {
            val mask = (-1 shl (8 - rem)) and 0xFF
            if ((a[full].toInt() and mask) != (b[full].toInt() and mask)) return false
        }
        return true
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
