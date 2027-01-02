package com.entropic.cast.diag

import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.AirPlayRtspClient
import com.entropic.cast.stream.AirPlayPacketFramer
import com.entropic.cast.stream.AirPlayPorts
import com.entropic.cast.stream.AirPlayTimingResponder
import com.entropic.cast.stream.ClassicMirrorClient
import com.entropic.cast.stream.TestStreamServer
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

/** One-tap audit: server self-test, DLNA TS and HLS traces, AirPlay :7100 clear-video probe. */
class AuditRunner(
    private val server: TestStreamServer,
    private val onLog: (ProbeLogEntry) -> Unit,
    private val onDone: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trace = StringBuilder()
    @Volatile private var busy = false
    @Volatile private var stopRequested = false

    /**
     * Probe-resolved AVTransport control URL for the DLNA steps. When blank the audit
     * falls back to the legacy Andowl default `http://<host>:60099/AVTransport/control`
     * and says so once — receivers with non-default ports/paths (Samsung :9197, Cling
     * ephemeral ports, custom control paths) then poll their real control URL instead
     * of a dead one.
     */
    @Volatile private var avtControlUrl: String? = null
    @Volatile private var warnedDefaultControlUrl = false

    @Synchronized
    fun record(line: String) {
        if (!busy || trace.length >= MAX_TRACE_CHARS) return
        trace.appendLine(line)
    }

    fun run(host: String, linkInfo: String, avTransportControlUrl: String? = null) {
        if (host.isBlank()) return
        synchronized(this) {
            if (busy) return
            trace.setLength(0)
            stopRequested = false
            avtControlUrl = avTransportControlUrl?.takeIf { it.isNotBlank() }
            warnedDefaultControlUrl = false
            busy = true
        }
        thread(name = "audit-runner", isDaemon = true) {
            step("ENV") { log("ENV", "${Build.MODEL} API ${Build.VERSION.SDK_INT} audit=1 target=$host\n$linkInfo") }
            step("SERVER") { selfTest() }
            step("DLNA_TS") { dlna(host, "ts") }
            step("DLNA_HLS") { dlna(host, "hls") }
            step("MIRROR") { mirror(host) }
            log("AUDIT", if (stopRequested) "END (stopped early on request)." else "END. Note what the TV showed during each step.")
            sleepCheckingStop(1500)
            mainHandler.post {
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

    private fun sleepCheckingStop(ms: Long) {
        var rem = ms
        while (rem > 0L && !stopRequested) {
            val slice = minOf(rem, 100L)
            runCatching { Thread.sleep(slice) }
            rem -= slice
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
        server.stopServer(); sleepCheckingStop(500)
        if (stopRequested) return
        server.startServer(); sleepCheckingStop(700)
        if (stopRequested) return
        var c: HttpURLConnection? = null
        try {
            val conn = (URL("http://127.0.0.1:${server.localPort}/").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000; readTimeout = 2000
            }
            c = conn
            log("SERVER", "loopback GET / -> ${conn.responseCode}, running=${server.isRunning()}")
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    private fun dlna(host: String, mode: String) {
        server.stopServer(); sleepCheckingStop(1500)
        if (stopRequested) return
        val started = java.util.concurrent.CountDownLatch(1)
        var okStart = false
        try {
            server.pushDlnaTestCast(host, mode = mode) { ok, msg ->
                okStart = ok
                log("DLNA", "ok=$ok $msg")
                started.countDown()
            }
            val deadline = SystemClock.elapsedRealtime() + if (mode == "hls") 35_000L else 22_000L
            while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
                if (started.await(200, java.util.concurrent.TimeUnit.MILLISECONDS)) break
            }
            if (!okStart || stopRequested) {
                if (stopRequested) log("DLNA", "aborted before playback start")
                return
            }
            repeat(15) { i ->
                if (stopRequested) { log("DLNA", "poll loop aborted - stop requested"); return }
                val t = soap(host, "GetTransportInfo")
                val p = soap(host, "GetPositionInfo")
                log("DLNA", "t=$i state=${tag(t, "CurrentTransportState")} status=${tag(t, "CurrentTransportStatus")} " +
                    "pos=${tag(p, "RelTime")} dur=${tag(p, "TrackDuration")}")
                sleepCheckingStop(1000)
            }
        } finally {
            soap(host, "Stop")
            server.stopServer()
        }
    }

    private fun tag(xml: String, name: String) =
        Regex("<$name>(.*?)</$name>").find(xml)?.groupValues?.get(1) ?: "?"

    private fun soap(host: String, action: String): String {
        var c: HttpURLConnection? = null
        return try {
            val ns = "urn:schemas-upnp-org:service:AVTransport:1"
            val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
                "<u:$action xmlns:u=\"$ns\"><InstanceID>0</InstanceID></u:$action></s:Body></s:Envelope>"
            val controlUrl = avtControlUrl?.takeIf { it.isNotBlank() }
                ?: "http://$host:60099/AVTransport/control".also {
                    if (!warnedDefaultControlUrl) {
                        warnedDefaultControlUrl = true
                        log("DLNA", "no probe-resolved AVTransport control URL — falling back to $it " +
                            "(receivers with non-default ports/paths will show connect failures)", ProbeLevel.WARN)
                    }
                }
            // R6 (H-3 discipline): pin the audit's SOAP polls to the Wi-Fi network — the
            // loopback self-test above is correctly exempt, but the receiver polls must
            // not tunnel through an active VPN.
            val conn = (com.entropic.cast.probe.ProbeNet.openConnection(server.activeWifiNetwork(), URL(controlUrl)) as HttpURLConnection).apply {
                connectTimeout = 2000; readTimeout = 2000; doOutput = true; requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$ns#$action\"")
            }
            c = conn
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code < 400) conn.inputStream else conn.errorStream
            val text = stream?.let { readLimitedUtf8(it, 16_000) }.orEmpty()
            if (code >= 400) log("DLNA", "$action HTTP $code ${text.take(400)}", ProbeLevel.WARN)
            text
        } catch (t: Throwable) {
            log("DLNA", "$action ${t.message}", ProbeLevel.WARN)
            ""
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    private fun readLimitedUtf8(stream: InputStream, maxChars: Int): String =
        stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(1024)
            val sb = StringBuilder(minOf(maxChars, 1024))
            while (sb.length < maxChars) {
                val n = reader.read(buf, 0, minOf(buf.size, maxChars - sb.length))
                if (n <= 0) break
                sb.append(buf, 0, n)
            }
            sb.toString()
        }

    private fun mirror(host: String) {
        val bootClock = { SystemClock.elapsedRealtimeNanos() }
        val rtspResponder = AirPlayTimingResponder(
            clock = bootClock,
            onLog = { e -> log(e.tag, e.message, e.level) }
        )
        val responder = AirPlayTimingResponder(
            timingPort = AirPlayPorts.MIRROR_TIMING,
            controlPort = null,
            clock = bootClock,
            onLog = { e -> log(e.tag, e.message, e.level) }
        )
        val rtsp = AirPlayRtspClient { e -> log(e.tag, e.message, e.level) }
        val mirrorHelper = ClassicMirrorClient { e -> log(e.tag, e.message, e.level) }
        var reader: Thread? = null
        try {
            if (!rtspResponder.start()) {
                log("MIRROR", "RTSP timing/control responder (42031/42030) did not start", ProbeLevel.WARN)
            }
            if (!responder.start()) {
                log("MIRROR", "timing responder (7010) did not start - classic NTP polls will go unanswered", ProbeLevel.WARN)
            }
            val rtspRes = rtsp.executeRtspHandshake(host, 7000)
            log("MIRROR", "RTSP 7000 handshake: ok=${rtspRes.success} udpPort=${rtspRes.serverUdpPort} ${rtspRes.summary}",
                if (rtspRes.success) ProbeLevel.OK else ProbeLevel.FAIL)
            if (!rtspRes.success || stopRequested) {
                if (stopRequested) log("MIRROR", "aborted after RTSP 7000 - stop requested")
                return
            }
            Socket().use { s ->
                com.entropic.cast.probe.ProbeNet.bindTo(server.activeWifiNetwork(), s) // R6: keep the mirror probe off the VPN tunnel
                s.connect(InetSocketAddress(host, ClassicMirrorClient.MIRROR_PORT), 2500)
                s.tcpNoDelay = true; s.soTimeout = 2000
                s.sendBufferSize = 64 * 1024
                log("MIRROR", "connected, sndbuf=${s.sendBufferSize}")
                val out = s.getOutputStream()
                out.write(mirrorHelper.buildGetStreamXmlRequest(host, ClassicMirrorClient.MIRROR_PORT))
                out.flush()
                log("MIRROR", "stream.xml reply: ${readSome(s)}")
                val plist = mirrorHelper.buildStreamPlist(
                    ClassicMirrorClient.deviceIdLong(),
                    ClassicMirrorClient.newSessionId(),
                    90
                )
                out.write(
                    mirrorHelper.buildPostStreamRequest(
                        host,
                        ClassicMirrorClient.MIRROR_PORT,
                        ClassicMirrorClient.deviceIdHex,
                        plist
                    )
                )
                out.flush()
                log("MIRROR", "POST /stream sent (${plist.size}B via BinaryPlist, no param1/param2)")
                reader = thread(name = "audit-7100-rx", isDaemon = true) {
                    s.soTimeout = 1000
                    val b = ByteArray(512)
                    while (!s.isClosed && !stopRequested) {
                        try {
                            val n = s.getInputStream().read(b)
                            if (n < 0) { log("MIRROR", "receiver CLOSED the socket", ProbeLevel.WARN); break }
                            log("MIRROR", "rx ${n}B: ${printable(b, n)}")
                        } catch (_: java.net.SocketTimeoutException) {
                        } catch (t: Throwable) {
                            if (!s.isClosed) log("MIRROR", "rx error ${t.message}")
                            break
                        }
                    }
                }
                sendVideo(out)
            }
        } finally {
            reader?.join(1500)
            rtsp.disconnect()
            responder.stop()
            rtspResponder.stop()
        }
    }

    private fun readSome(s: Socket): String = runCatching {
        val b = ByteArray(1024); val all = ByteArrayOutputStream()
        val end = SystemClock.elapsedRealtime() + 2000
        s.soTimeout = 400
        while (SystemClock.elapsedRealtime() < end && !stopRequested) {
            val n = try { s.getInputStream().read(b) } catch (_: java.net.SocketTimeoutException) {
                if (all.size() > 0) break else continue
            }
            if (n < 0) break
            all.write(b, 0, n)
        }
        printable(all.toByteArray(), all.size())
    }.getOrElse { "read error ${it.message}" }

    private fun printable(b: ByteArray, n: Int) =
        String(b, 0, n, Charsets.ISO_8859_1).map { if (it.code in 32..126 || it == '\n') it else '.' }.joinToString("")

    private fun sendVideo(out: OutputStream) {
        val w = 1280; val h = 720
        var codec: MediaCodec? = null
        var surface: Surface? = null
        try {
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            val supportsBaseline31 = runCatching {
                val caps = enc.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline &&
                        it.level >= MediaCodecInfo.CodecProfileLevel.AVCLevel31
                }
            }.getOrDefault(false)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                if (supportsBaseline31) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
                }
                setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = enc.createInputSurface()
            surface = inputSurface
            enc.start()
            val info = MediaCodec.BufferInfo()
            val paint = Paint().apply { color = Color.WHITE; textSize = 90f }
            var sent = 0; var bytes = 0L; var maxIdr = 0; var maxWrite = 0L
            var encSum = 0L; var encMax = 0L
            var nextBeat = SystemClock.elapsedRealtime() + 1000
            var codecDataSent = false
            for (frame in 0 until 300) {
                if (stopRequested) {
                    log("MIRROR", "video probe stopped early at frame $frame")
                    break
                }
                val start = SystemClock.elapsedRealtime()
                val c = inputSurface.lockHardwareCanvas()
                c.drawColor(if ((frame / 30) % 2 == 0) Color.RED else Color.BLUE)
                c.drawText("AUDIT 7100  frame $frame  ms ${start % 100000}", 80f, 380f, paint)
                inputSurface.unlockCanvasAndPost(c)
                while (!stopRequested) {
                    val i = enc.dequeueOutputBuffer(info, 10_000)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = enc.outputFormat
                        val sps = AirPlayPacketFramer.extractNalFromCsd(f, "csd-0")
                        val pps = AirPlayPacketFramer.extractNalFromCsd(f, "csd-1")
                        if (sps != null && pps != null) {
                            val cfg = AirPlayPacketFramer.buildAvcC(sps, pps)
                            if (cfg.isNotEmpty()) {
                                out.write(AirPlayPacketFramer.buildPacket(cfg, AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA, start * 1000))
                                out.flush()
                                codecDataSent = true
                                log("MIRROR", "codec data sent: ${cfg.joinToString("") { "%02x".format(Locale.ROOT, it) }}")
                            }
                        } else {
                            log("MIRROR", "INFO_OUTPUT_FORMAT_CHANGED missing csd-0/csd-1 (will try config/IDR fallback)", ProbeLevel.WARN)
                        }
                        continue
                    }
                    if (i < 0) break
                    if (info.size > 0) {
                        val buf = enc.getOutputBuffer(i)
                        if (buf != null) {
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val rawAu = ByteArray(info.size).also { buf.get(it) }
                            val nals = AirPlayPacketFramer.splitAnnexBNals(rawAu)
                            if (!codecDataSent) {
                                val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
                                val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
                                if (sps != null && pps != null) {
                                    val cfg = AirPlayPacketFramer.buildAvcC(sps, pps)
                                    if (cfg.isNotEmpty()) {
                                        out.write(AirPlayPacketFramer.buildPacket(cfg, AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA, start * 1000))
                                        out.flush()
                                        codecDataSent = true
                                        log("MIRROR", "codec data sent (fallback): ${cfg.joinToString("") { "%02x".format(Locale.ROOT, it) }}")
                                    }
                                }
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val nal = AirPlayPacketFramer.lengthPrefixNals(nals)
                                if (nal.isNotEmpty()) {
                                    val encUs = (System.nanoTime() / 1000L) - info.presentationTimeUs
                                    if (encUs in 0L..10_000_000L) {
                                        encSum += encUs; encMax = maxOf(encMax, encUs)
                                    }
                                    if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) maxIdr = maxOf(maxIdr, nal.size)
                                    val t0 = SystemClock.elapsedRealtime()
                                    out.write(AirPlayPacketFramer.buildPacket(nal, AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO, t0 * 1000))
                                    out.flush()
                                    maxWrite = maxOf(maxWrite, SystemClock.elapsedRealtime() - t0)
                                    sent++; bytes += nal.size
                                }
                            }
                        }
                    }
                    enc.releaseOutputBuffer(i, false)
                }
                if (start >= nextBeat) {
                    out.write(AirPlayPacketFramer.buildPacket(ByteArray(0), AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT, start * 1000))
                    out.flush()
                    nextBeat += 1000
                }
                if (frame % 30 == 29) log("MIRROR", "frames=$sent bytes=$bytes maxIDR=$maxIdr " +
                    "encAvgUs=${if (sent > 0) encSum / sent else -1} encMaxUs=$encMax maxWriteMs=$maxWrite")
                sleepCheckingStop((33 - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
            }
            if (!stopRequested) {
                log("MIRROR", "all writes completed. This does NOT prove decoding: check the TV for red/blue.")
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { surface?.release() }
        }
    }

    companion object {
        private const val MAX_TRACE_CHARS = 512_000
    }
}
