package com.entropic.cast.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 2B Test Cast Pipeline:
 *  1. Embedded Local HTTP Media Server: Serves live MJPEG video stream (/stream.mjpeg)
 *     and single JPEG frames (/frame.jpg) over local Wi-Fi.
 *  2. DLNA AVTransport Controller: Sends SetAVTransportURI & Play SOAP actions to
 *     http://<target>:60099/AVTransport/control to instruct the Andowl/WifiDisplay receiver
 *     to render our live HTTP stream.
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
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun isRunning(): Boolean = running.get()

    fun startServer(port: Int = 8088): String {
        if (running.getAndSet(true)) return getLocalIpAddress()
        localPort = port
        executor.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(localPort))
                serverSocket = ss
                log(ProbeLevel.OK, "HTTP_SRV", "Live test media server listening on port $localPort")

                while (running.get()) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    executor.execute { handleClient(client) }
                }
            } catch (t: Throwable) {
                if (running.get()) {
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
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        log(ProbeLevel.INFO, "HTTP_SRV", "Test media server stopped")
    }

    fun pushDlnaTestCast(targetHost: String, targetPort: Int = 60099, onDone: (Boolean, String) -> Unit) {
        executor.execute {
            val phoneIp = getLocalIpAddress()
            if (phoneIp.isBlank()) {
                log(ProbeLevel.FAIL, "DLNA_CAST", "Could not determine local phone IP on Wi-Fi link")
                onDone(false, "No local IP")
                return@execute
            }

            if (!running.get()) {
                startServer(localPort)
                Thread.sleep(200)
            }

            val streamUrl = "http://$phoneIp:$localPort/stream.mjpeg"
            val ctrlUrl = "http://$targetHost:$targetPort/AVTransport/control"
            log(ProbeLevel.STEP, "DLNA_CAST", "Initiating DLNA test cast -> $ctrlUrl (Media: $streamUrl)")

            // Step A: SetAVTransportURI
            val setUriSoap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <CurrentURI>$streamUrl</CurrentURI>
      <CurrentURIMetaData></CurrentURIMetaData>
    </u:SetAVTransportURI>
  </s:Body>
</s:Envelope>"""

            val okSet = postSoap(ctrlUrl, "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI", setUriSoap, "SetAVTransportURI")
            if (!okSet) {
                onDone(false, "SetAVTransportURI failed")
                return@execute
            }

            Thread.sleep(250)

            // Step B: Play
            val playSoap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <Speed>1</Speed>
    </u:Play>
  </s:Body>
</s:Envelope>"""

            val okPlay = postSoap(ctrlUrl, "urn:schemas-upnp-org:service:AVTransport:1#Play", playSoap, "Play")
            onDone(okPlay, if (okPlay) "DLNA Test Cast signal active" else "Play command rejected")
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 4000
            val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
            val reqLine = reader.readLine() ?: return
            val remote = sock.inetAddress?.hostAddress ?: "unknown"
            log(ProbeLevel.OK, "HTTP_SRV", "Client $remote requested: $reqLine")

            val out = sock.getOutputStream()
            when {
                reqLine.contains("stream.mjpeg") -> serveMjpegStream(out)
                reqLine.contains("frame.jpg") -> serveSingleJpeg(out)
                else -> serveIndexPage(out)
            }
        }
    }

    private fun serveMjpegStream(out: OutputStream) {
        val boundary = "entropicboundary"
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
                "Cache-Control: no-cache, private\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()

        log(ProbeLevel.OK, "MJPEG", "Streaming live test pattern frames...")
        var active = true
        while (running.get() && active) {
            runCatching {
                val jpegBytes = generateTestFrameJpeg(++frameSeq)
                val partHeader = "--$boundary\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${jpegBytes.size}\r\n\r\n"
                out.write(partHeader.toByteArray(Charsets.US_ASCII))
                out.write(jpegBytes)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                Thread.sleep(100) // ~10 FPS for initial test validation
            }.onFailure {
                active = false
                log(ProbeLevel.INFO, "MJPEG", "Client disconnected from stream")
            }
        }
    }

    private fun serveSingleJpeg(out: OutputStream) {
        val jpegBytes = generateTestFrameJpeg(++frameSeq)
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpegBytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(jpegBytes)
        out.flush()
    }

    private fun serveIndexPage(out: OutputStream) {
        val html = "<html><body><h2>EntropicCast Test Streamer</h2><p><a href='/stream.mjpeg'>MJPEG Stream</a></p></body></html>"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun generateTestFrameJpeg(seq: Long): ByteArray {
        val w = 1280
        val h = 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        // Dark obsidian background
        canvas.drawColor(Color.parseColor("#090D12"))

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Color bars top section
        val barColors = intArrayOf(
            Color.parseColor("#18212E"),
            Color.parseColor("#00E5FF"),
            Color.parseColor("#10B981"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#EF4444"),
            Color.parseColor("#3B82F6"),
            Color.parseColor("#233042")
        )
        val barWidth = w.toFloat() / barColors.size
        for (i in barColors.indices) {
            paint.color = barColors[i]
            canvas.drawRect(i * barWidth, 0f, (i + 1) * barWidth, 120f, paint)
        }

        // Sweeping visual indicators
        val t = (seq % 100) / 100f
        val sweepX = t * w
        paint.color = Color.parseColor("#00E5FF")
        paint.strokeWidth = 6f
        canvas.drawLine(sweepX, 120f, sweepX, h.toFloat(), paint)

        // High contrast test text
        paint.typeface = Typeface.MONOSPACE
        paint.color = Color.parseColor("#F1F5F9")
        paint.textSize = 48f
        canvas.drawText("ENTROPIC-CAST TEST STREAM", 80f, 260f, paint)

        paint.color = Color.parseColor("#00E5FF")
        paint.textSize = 36f
        val timeStr = timeFmt.format(Date())
        canvas.drawText("FRAME #$seq | TIME: $timeStr", 80f, 340f, paint)

        paint.color = Color.parseColor("#10B981")
        paint.textSize = 28f
        canvas.drawText("RESOLUTION: 1280x720 (720p) | PROTOCOL: MJPEG/DLNA", 80f, 420f, paint)

        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun postSoap(urlStr: String, soapAction: String, xmlBody: String, label: String): Boolean {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 3000
                doOutput = true
                requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            conn.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val ok = code in 200..299
            log(if (ok) ProbeLevel.OK else ProbeLevel.WARN, "SOAP", "$label -> HTTP $code")
            conn.disconnect()
            ok
        }.getOrElse { err ->
            log(ProbeLevel.FAIL, "SOAP", "$label error: ${err.message}")
            false
        }
    }

    private fun getLocalIpAddress(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces().toList()
            for (intf in interfaces) {
                if (intf.isLoopback || !intf.isUp) continue
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val host = addr.hostAddress
                        if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) {
                            return@runCatching host
                        }
                    }
                }
            }
            ""
        }.getOrDefault("")
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
