package com.entropic.cast.diag

import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.stream.TestStreamServer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** One-tap audit: server self-test, DLNA TS and HLS traces, AirPlay :7100 clear-video probe. */
class AuditRunner(
    private val server: TestStreamServer,
    private val onLog: (ProbeLogEntry) -> Unit,
    private val onDone: (String) -> Unit
) {
    private val trace = StringBuilder()
    @Volatile private var busy = false
    @Volatile private var stopRequested = false

    @Synchronized fun record(line: String) { if (busy) trace.appendLine(line) }

    fun run(host: String, linkInfo: String) {
        if (busy || host.isBlank()) return
        synchronized(this) { trace.setLength(0); stopRequested = false; busy = true }
        thread {
            step("ENV") { log("ENV", "${Build.MODEL} API ${Build.VERSION.SDK_INT} audit=1 target=$host\n$linkInfo") }
            step("SERVER") { selfTest() }
            step("DLNA_TS") { dlna(host, "ts") }
            step("DLNA_HLS") { dlna(host, "hls") }
            step("MIRROR") { mirror(host) }
            log("AUDIT", if (stopRequested) "END (stopped early on request)." else "END. Note what the TV showed during each step.")
            Thread.sleep(1500)
            // onLog posts to the main thread; posting the flush the same way keeps order.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val text = synchronized(this) { busy = false; trace.toString() }
                onDone(text)
            }
        }
    }

    /** True while an audit run is in flight; cast buttons check this for mode exclusivity. */
    fun isBusy(): Boolean = busy

    /** Cooperative stop for the cast handler: a running audit skips its remaining steps. */
    fun requestStop() {
        if (busy) {
            stopRequested = true
            log("AUDIT", "stop requested - remaining steps will be skipped")
        }
    }

    private fun step(name: String, block: () -> Unit) {
        if (stopRequested) { log(name, "---- SKIPPED (stop requested) ----"); return }
        log(name, "---- BEGIN ${SystemClock.elapsedRealtime()} ----")
        runCatching(block).onFailure { log(name, "EXCEPTION ${it.stackTraceToString().take(900)}", ProbeLevel.FAIL) }
        log(name, "---- END ----")
    }

    private fun log(tag: String, msg: String, level: ProbeLevel = ProbeLevel.INFO) =
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))

    private fun selfTest() {
        server.stopServer(); Thread.sleep(500)
        server.startServer(); Thread.sleep(700)
        val c = URL("http://127.0.0.1:8088/").openConnection() as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 2000
        log("SERVER", "loopback GET / -> ${c.responseCode}, running=${server.isRunning()}")
        c.disconnect()
    }

    private fun dlna(host: String, mode: String) {
        server.stopServer(); Thread.sleep(1500)
        server.pushDlnaTestCast(host, mode = mode) { ok, msg -> log("DLNA", "ok=$ok $msg") }
        Thread.sleep(if (mode == "hls") 9000 else 2000)
        repeat(15) { i ->
            if (stopRequested) { log("DLNA", "poll loop aborted - stop requested"); return }
            val t = soap(host, "GetTransportInfo")
            val p = soap(host, "GetPositionInfo")
            log("DLNA", "t=$i state=${tag(t, "CurrentTransportState")} status=${tag(t, "CurrentTransportStatus")} " +
                "pos=${tag(p, "RelTime")} dur=${tag(p, "TrackDuration")}")
            Thread.sleep(1000)
        }
        soap(host, "Stop"); server.stopServer()
    }

    private fun tag(xml: String, name: String) =
        Regex("<$name>(.*?)</$name>").find(xml)?.groupValues?.get(1) ?: "?"

    private fun soap(host: String, action: String): String = runCatching {
        val ns = "urn:schemas-upnp-org:service:AVTransport:1"
        val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"$ns\"><InstanceID>0</InstanceID></u:$action></s:Body></s:Envelope>"
        val c = URL("http://$host:60099/AVTransport/control").openConnection() as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 2000; c.doOutput = true; c.requestMethod = "POST"
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPAction", "\"$ns#$action\"")
        c.outputStream.use { it.write(body.toByteArray()) }
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
        if (code >= 400) log("DLNA", "$action HTTP $code ${text.take(400)}", ProbeLevel.WARN)
        text
    }.getOrElse { log("DLNA", "$action ${it.message}", ProbeLevel.WARN); "" }

    private fun ntp(): Long {
        val ms = System.currentTimeMillis()
        return ((ms / 1000 + 2208988800L) shl 32) or (((ms % 1000) shl 32) / 1000)
    }

    /** Answers the receiver's timing requests and logs that they arrived. */
    private fun timeServer(sock: DatagramSocket) = thread {
        val buf = ByteArray(128); var n = 0
        while (!sock.isClosed) runCatching {
            val p = DatagramPacket(buf, buf.size); sock.receive(p)
            if (++n <= 3) log("NTP", "request #$n ${p.length}B from ${p.address.hostAddress}:${p.port}")
            val r = ByteBuffer.allocate(48)
            r.put(0, 0x1C); r.put(1, 2)
            if (p.length >= 48) r.putLong(24, ByteBuffer.wrap(buf).getLong(40))
            val now = ntp(); r.putLong(32, now); r.putLong(40, now)
            sock.send(DatagramPacket(r.array(), 48, p.socketAddress))
        }
    }

    private fun mirror(host: String) {
        val timing = DatagramSocket(7010)
        var reader: Thread? = null
        try {
            timeServer(timing)
            Socket().use { s ->
                s.connect(InetSocketAddress(host, 7100), 2500)
                s.tcpNoDelay = true; s.soTimeout = 2000
                s.sendBufferSize = 64 * 1024
                log("MIRROR", "connected, sndbuf=${s.sendBufferSize}")
                val out = s.getOutputStream()
                out.write("GET /stream.xml HTTP/1.1\r\nContent-Length: 0\r\n\r\n".toByteArray())
                log("MIRROR", "stream.xml reply: ${readSome(s)}")
                val plist = bplist()
                out.write(("POST /stream HTTP/1.1\r\nX-Apple-Device-ID: 0x020000000001\r\n" +
                    "Content-Length: ${plist.size}\r\n\r\n").toByteArray())
                out.write(plist); out.flush()
                log("MIRROR", "POST /stream sent (${plist.size}B, no param1/param2)")
                reader = thread {
                    s.soTimeout = 1000
                    val b = ByteArray(512)
                    while (!s.isClosed) {
                        try {
                            val n = s.getInputStream().read(b)
                            if (n < 0) { log("MIRROR", "receiver CLOSED the socket", ProbeLevel.WARN); break }
                            log("MIRROR", "rx ${n}B: ${printable(b, n)}")
                        } catch (e: java.net.SocketTimeoutException) {
                        } catch (t: Throwable) { if (!s.isClosed) log("MIRROR", "rx error ${t.message}"); break }
                    }
                }
                sendVideo(out)
            }
        } finally {
            timing.close(); reader?.join(1500)
        }
    }

    private fun readSome(s: Socket): String = runCatching {
        val b = ByteArray(1024); val all = ByteArrayOutputStream()
        val end = SystemClock.elapsedRealtime() + 2000
        s.soTimeout = 400
        while (SystemClock.elapsedRealtime() < end) {
            val n = try { s.getInputStream().read(b) } catch (e: java.net.SocketTimeoutException) {
                if (all.size() > 0) break else continue
            }
            if (n < 0) break
            all.write(b, 0, n)
        }
        printable(all.toByteArray(), all.size())
    }.getOrElse { "read error ${it.message}" }

    private fun printable(b: ByteArray, n: Int) =
        String(b, 0, n, Charsets.ISO_8859_1).map { if (it.code in 32..126 || it == '\n') it else '.' }.joinToString("")

    private fun header(size: Int, type: Int): ByteArray =
        ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(size); putShort(type.toShort()); putShort((if (type == 2) 0x1e else 6).toShort()); putLong(ntp())
        }.array()

    private fun sendVideo(out: OutputStream) {
        val w = 1280; val h = 720
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            val info = MediaCodec.BufferInfo()
            val paint = Paint().apply { color = Color.WHITE; textSize = 90f }
            var sent = 0; var bytes = 0L; var maxIdr = 0; var maxWrite = 0L
            var encSum = 0L; var encMax = 0L
            var nextBeat = SystemClock.elapsedRealtime() + 1000
            for (frame in 0 until 300) {
                val start = SystemClock.elapsedRealtime()
                val c = surface.lockHardwareCanvas()
                c.drawColor(if ((frame / 30) % 2 == 0) Color.RED else Color.BLUE)
                c.drawText("AUDIT 7100  frame $frame  ms ${start % 100000}", 80f, 380f, paint)
                surface.unlockCanvasAndPost(c)
                while (true) {
                    val i = codec.dequeueOutputBuffer(info, 10_000)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        val cfg = avcC(bytesOf(f.getByteBuffer("csd-0")!!), bytesOf(f.getByteBuffer("csd-1")!!))
                        out.write(header(cfg.size, 1)); out.write(cfg)
                        log("MIRROR", "codec data sent: ${cfg.joinToString("") { "%02x".format(it) }}")
                        continue
                    }
                    if (i < 0) break
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val buf = codec.getOutputBuffer(i)!!
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val nal = lengthPrefixed(ByteArray(info.size).also { buf.get(it) })
                        val enc = System.nanoTime() / 1000 - info.presentationTimeUs
                        encSum += enc; encMax = maxOf(encMax, enc)
                        if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) maxIdr = maxOf(maxIdr, nal.size)
                        val t0 = SystemClock.elapsedRealtime()
                        out.write(header(nal.size, 0)); out.write(nal); out.flush()
                        maxWrite = maxOf(maxWrite, SystemClock.elapsedRealtime() - t0)
                        sent++; bytes += nal.size
                    }
                    codec.releaseOutputBuffer(i, false)
                }
                if (start >= nextBeat) { out.write(header(0, 2)); nextBeat += 1000 }
                if (frame % 30 == 29) log("MIRROR", "frames=$sent bytes=$bytes maxIDR=$maxIdr " +
                    "encAvgUs=${if (sent > 0) encSum / sent else -1} encMaxUs=$encMax maxWriteMs=$maxWrite")
                Thread.sleep((33 - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
            }
            surface.release()
            log("MIRROR", "all writes completed. This does NOT prove decoding: check the TV for red/blue.")
        } finally {
            runCatching { codec.stop() }; codec.release()
        }
    }

    private fun bytesOf(b: ByteBuffer) = ByteArray(b.remaining()).also { b.duplicate().get(it) }

    /** Splits Annex-B data on 00 00 01 / 00 00 00 01 start codes. */
    private fun nals(d: ByteArray): List<ByteArray> {
        val marks = ArrayList<IntArray>()
        var i = 0
        while (i + 2 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                val from = if (i > 0 && d[i - 1].toInt() == 0) i - 1 else i
                marks.add(intArrayOf(from, i + 3)); i += 3
            } else i++
        }
        return marks.mapIndexed { n, m -> d.copyOfRange(m[1], if (n + 1 < marks.size) marks[n + 1][0] else d.size) }
    }

    private fun lengthPrefixed(d: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(); val s = DataOutputStream(o)
        nals(d).forEach { s.writeInt(it.size); s.write(it) }
        return o.toByteArray()
    }

    private fun avcC(csd0: ByteArray, csd1: ByteArray): ByteArray {
        val sps = nals(csd0).first(); val pps = nals(csd1).first()
        val o = ByteArrayOutputStream(); val s = DataOutputStream(o)
        s.write(1); s.write(sps, 1, 3); s.write(0xFF); s.write(0xE1)
        s.writeShort(sps.size); s.write(sps); s.write(1); s.writeShort(pps.size); s.write(pps)
        return o.toByteArray()
    }

    /** Minimal binary plist: one dictionary of small strings and integers. */
    private fun bplist(): ByteArray {
        val pairs = listOf<Pair<String, Any>>("deviceID" to 0x020000000001L, "sessionID" to 12345L,
            "version" to "130.16", "latencyMs" to 90L)
        val objs: List<Any> = pairs.map { it.first } + pairs.map { it.second }
        val o = ByteArrayOutputStream(); val s = DataOutputStream(o)
        val offsets = ArrayList<Int>()
        s.writeBytes("bplist00")
        offsets.add(o.size()); s.write(0xD0 or pairs.size)
        for (k in 1..objs.size) s.write(k)
        for (v in objs) {
            offsets.add(o.size())
            if (v is Long) { s.write(0x13); s.writeLong(v) }
            else { val str = v as String; s.write(0x50 or str.length); s.writeBytes(str) }
        }
        val table = o.size()
        offsets.forEach { s.writeShort(it) }
        s.write(ByteArray(6)); s.write(2); s.write(1)
        s.writeLong(offsets.size.toLong()); s.writeLong(0); s.writeLong(table.toLong())
        return o.toByteArray()
    }
}
