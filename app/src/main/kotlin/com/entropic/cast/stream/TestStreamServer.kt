package com.entropic.cast.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Universal Stream Server for EntropicCast:
 *
 * 1. Live Frame Broadcaster: Continuous JPEG push to DLNA (photo slideshow mode).
 * 2. Hardware H.264 Encoder + MPEG-TS Server:
 *    - Uses hardware encoder `c2.qti.avc.encoder` (720p @ 30 FPS, ~3.5 Mbps CBR/VBR).
 *    - Feeds live generated frames to an encoder input Surface.
 *    - Muxes Annex-B H.264 NALs into continuous standard 188-byte MPEG-TS packets via [MpegTsMuxer].
 *    - Streams over HTTP chunked transfer at `/stream.ts` (MIME: video/mp2t).
 */
class TestStreamServer(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)
    private val liveStreamActive = AtomicBoolean(false)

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
                log(ProbeLevel.OK, "HTTP_SRV", "Stream server listening on port $localPort")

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
        liveStreamActive.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        log(ProbeLevel.INFO, "HTTP_SRV", "Stream server stopped")
    }

    /**
     * Pushes DLNA test cast with full DIDL-Lite metadata and DLNA protocol flags.
     * @param mode "photo" (JPEG), "ts" (MPEG-TS H.264), or "live_photo" (auto-refreshing JPEG)
     */
    fun pushDlnaTestCast(
        targetHost: String,
        targetPort: Int = 60099,
        mode: String = "photo",
        onDone: (Boolean, String) -> Unit
    ) {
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

            val path = when (mode) {
                "ts" -> "/stream.ts"
                "live_photo" -> "/live_photo.jpg"
                else -> "/photo.jpg"
            }
            val mime = when (mode) {
                "ts" -> "video/mp2t"
                else -> "image/jpeg"
            }
            val itemClass = if (mode == "ts") "object.item.videoItem" else "object.item.imageItem.photo"
            val dlnaProfile = if (mode == "ts") "AVC_TS_HD_60_AC3_ISO" else "JPEG_LARGE"
            val streamUrl = "http://$phoneIp:$localPort$path"
            val ctrlUrl = "http://$targetHost:$targetPort/AVTransport/control"

            log(ProbeLevel.STEP, "DLNA_CAST", "Initiating DLNA test cast (mode=$mode) -> $ctrlUrl (Media: $streamUrl)")

            val didlMetadata = """&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="entropic_test_1" parentID="0" restricted="1"&gt;&lt;dc:title&gt;EntropicCast Stream&lt;/dc:title&gt;&lt;upnp:class&gt;$itemClass&lt;/upnp:class&gt;&lt;res protocolInfo="http-get:*:$mime:DLNA.ORG_PN=$dlnaProfile;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"&gt;$streamUrl&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"""

            // Step A: SetAVTransportURI
            val setUriSoap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <CurrentURI>$streamUrl</CurrentURI>
      <CurrentURIMetaData>$didlMetadata</CurrentURIMetaData>
    </u:SetAVTransportURI>
  </s:Body>
</s:Envelope>"""

            val okSet = postSoap(ctrlUrl, "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI", setUriSoap, "SetAVTransportURI")
            if (!okSet) {
                onDone(false, "SetAVTransportURI failed")
                return@execute
            }

            Thread.sleep(300)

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
            onDone(okPlay, if (okPlay) "DLNA Cast signal active ($mode)" else "Play command rejected")

            // If in live_photo mode, spawn background slideshow loop that pushes next image every 1.5s
            if (okPlay && mode == "live_photo") {
                startLivePhotoLoop(targetHost, targetPort, phoneIp)
            }
        }
    }

    private fun startLivePhotoLoop(targetHost: String, targetPort: Int, phoneIp: String) {
        liveStreamActive.set(true)
        executor.execute {
            var counter = 0
            val ctrlUrl = "http://$targetHost:$targetPort/AVTransport/control"
            while (running.get() && liveStreamActive.get() && counter < 60) {
                Thread.sleep(1500)
                counter++
                val streamUrl = "http://$phoneIp:$localPort/photo.jpg?seq=$counter"
                val didl = """&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="entropic_slide_$counter" parentID="0" restricted="1"&gt;&lt;dc:title&gt;Slide #$counter&lt;/dc:title&gt;&lt;upnp:class&gt;object.item.imageItem.photo&lt;/upnp:class&gt;&lt;res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LARGE;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"&gt;$streamUrl&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"""
                val soap = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <CurrentURI>$streamUrl</CurrentURI>
      <CurrentURIMetaData>$didl</CurrentURIMetaData>
    </u:SetAVTransportURI>
  </s:Body>
</s:Envelope>"""
                postSoap(ctrlUrl, "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI", soap, "SetAVTransportURI(Slide #$counter)")
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 8000
            val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
            val reqLine = reader.readLine() ?: return
            val remote = sock.inetAddress?.hostAddress ?: "unknown"
            val isHead = reqLine.startsWith("HEAD", ignoreCase = true)
            log(ProbeLevel.OK, "HTTP_SRV", "Client $remote requested: $reqLine")

            val out = sock.getOutputStream()
            when {
                reqLine.contains("/stream.ts") -> serveMpegTsStream(out, isHead)
                reqLine.contains("/photo.jpg") || reqLine.contains("/live_photo.jpg") -> serveJpegPhoto(out, isHead)
                else -> serveIndexPage(out)
            }
        }
    }

    private fun serveJpegPhoto(out: OutputStream, isHeadOnly: Boolean) {
        val jpegBytes = generateTestFrameJpeg(++frameSeq)
        val header = "HTTP/1.1 200 OK\r\n" +
                "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpegBytes.size}\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "TransferMode.dlna.org: Interactive\r\n" +
                "contentFeatures.dlna.org: DLNA.ORG_PN=JPEG_LARGE;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) {
            out.write(jpegBytes)
        }
        out.flush()
        log(ProbeLevel.OK, "DLNA_PHOTO", "Served photo.jpg frame #$frameSeq (${jpegBytes.size}B)")
    }

    /**
     * Streams real hardware-encoded H.264 inside MPEG-TS packets over HTTP chunked transfer.
     */
    private fun serveMpegTsStream(out: OutputStream, isHeadOnly: Boolean) {
        val header = "HTTP/1.1 200 OK\r\n" +
                "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "TransferMode.dlna.org: Streaming\r\n" +
                "contentFeatures.dlna.org: DLNA.ORG_PN=AVC_TS_HD_60_AC3_ISO;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()

        if (isHeadOnly) return

        log(ProbeLevel.OK, "MPEG_TS", "Starting hardware H.264 encode -> MPEG-TS pipeline...")

        val width = 1280
        val height = 720
        val fps = 30
        val bitrate = 3_000_000

        var codec: MediaCodec? = null
        var inputSurface: Surface? = null

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // IDR every 1s
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()

            val muxer = MpegTsMuxer(out)
            muxer.writePatAndPmt()

            val bufferInfo = MediaCodec.BufferInfo()
            var localSeq = 0L
            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

            log(ProbeLevel.OK, "MPEG_TS", "Hardware encoder active. Streaming live 720p30 TS packets...")

            var streaming = true
            while (running.get() && streaming) {
                val tStart = SystemClock.elapsedRealtime()
                localSeq++

                // Render frame directly onto encoder Surface
                val canvas = inputSurface.lockCanvas(null)
                drawLiveTestPattern(canvas, width, height, localSeq, renderPaint)
                inputSurface.unlockCanvasAndPost(canvas)

                // Drain output from codec
                var drained = false
                while (!drained) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    if (outIndex >= 0) {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val nalData = ByteArray(bufferInfo.size)
                            outBuf.get(nalData)

                            val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            if (isKey) {
                                muxer.writePatAndPmt()
                            }
                            runCatching {
                                muxer.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps)
                                out.flush()
                            }.onFailure {
                                streaming = false
                                drained = true
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        drained = true
                    }
                }

                val elapsed = SystemClock.elapsedRealtime() - tStart
                val sleepTime = (33L - elapsed).coerceAtLeast(1L)
                Thread.sleep(sleepTime)
            }
        } catch (t: Throwable) {
            log(ProbeLevel.WARN, "MPEG_TS", "Stream ended: ${t.message}")
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            log(ProbeLevel.INFO, "MPEG_TS", "Encoder and stream closed cleanly")
        }
    }

    private fun drawLiveTestPattern(canvas: Canvas, w: Int, h: Int, seq: Long, paint: Paint) {
        canvas.drawColor(Color.parseColor("#090D12"))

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

        // Sweeping cyan pulse bar
        val t = (seq % 60) / 60f
        val sweepX = t * w
        paint.color = Color.parseColor("#00E5FF")
        paint.strokeWidth = 8f
        canvas.drawLine(sweepX, 120f, sweepX, h.toFloat(), paint)

        // Live HUD
        paint.typeface = Typeface.MONOSPACE
        paint.color = Color.parseColor("#F1F5F9")
        paint.textSize = 46f
        canvas.drawText("ENTROPIC-CAST LIVE MPEG-TS", 70f, 240f, paint)

        paint.color = Color.parseColor("#00E5FF")
        paint.textSize = 34f
        val timeStr = timeFmt.format(Date())
        canvas.drawText("FRAME #$seq | CLOCK: $timeStr", 70f, 320f, paint)

        paint.color = Color.parseColor("#10B981")
        paint.textSize = 28f
        canvas.drawText("1280x720 @ 30 FPS | HW: c2.qti.avc.encoder | TS PID 0x100", 70f, 400f, paint)
    }

    private fun generateTestFrameJpeg(seq: Long): ByteArray {
        val w = 1280
        val h = 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        drawLiveTestPattern(canvas, w, h, seq, paint)

        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun serveIndexPage(out: OutputStream) {
        val html = "<html><body><h2>EntropicCast Stream Server</h2><p><a href='/photo.jpg'>Static Photo</a></p><p><a href='/stream.ts'>MPEG-TS Live Video</a></p></body></html>"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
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
