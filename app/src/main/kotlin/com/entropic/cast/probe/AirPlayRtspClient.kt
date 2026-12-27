package com.entropic.cast.probe

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real AirPlay RTSP Mirroring Control Link (Port 7000 / 7100).
 *
 * Grounded in verified evidence from Andowl EZAir1,1 / AppleTV3,2:
 *  - Port 7000 responded 200 OK to RTSP OPTIONS * and GET /stream.xml.
 *  - ANNOUNCE is unsupported by EZAir screen mirroring and causes read timeouts.
 *  - Maintaining a persistent RTSP control socket prevents the dongle from reverting
 *    to the home screen immediately after RECORD.
 *
 * Wire discipline (this revision):
 *  - PROVEN BUG FIXED: earlier versions never consumed reply bodies, so the
 *    GET /stream.xml XML body was parsed as the SETUP status line ("SETUP -> <?xml").
 *    Every response body is now consumed byte-exact via Content-Length.
 *  - Lines and bodies share one unbuffered byte stream - no char/byte double-buffering.
 *  - When the link dies, the reason is classified and logged (FIN vs RST vs read
 *    timeout vs EOF mid-body) with ms-after-handshake, ms-after-last-response, CSeq.
 *  - A failed keep-alive marks the session dead instead of leaving a zombie socket.
 *  - Handshake failure mid-way now closes the half-open socket (leak fix).
 *
 * Executes the complete RTSP setup sequence:
 *  1. OPTIONS * -> verify server capability
 *  2. GET /stream.xml -> query display metrics (body consumed byte-exact, preview logged)
 *  3. SETUP -> negotiate unicast UDP video transport port
 *  4. RECORD -> start playback state machine
 *  5. Periodic keep-alive (OPTIONS) with session-death classification
 */
class AirPlayRtspClient(
    private val onLog: (ProbeLogEntry) -> Unit
) {

    data class RtspSessionInfo(
        val success: Boolean,
        val serverUdpPort: Int = 42030,
        val sessionId: String = "",
        val summary: String = ""
    )

    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeWire: RtspWire? = null
    @Volatile private var currentHost: String = ""
    @Volatile private var currentSessionId: String = ""
    @Volatile private var cseq: Int = 1
    @Volatile private var handshakeAtMs: Long = 0L
    @Volatile private var lastResponseAtMs: Long = 0L
    @Volatile private var lastWireError: String? = null
    private val connected = AtomicBoolean(false)

    fun isConnected(): Boolean = connected.get() && activeSocket?.isClosed == false

    @Synchronized
    fun executeRtspHandshake(targetHost: String, port: Int = 7000): RtspSessionInfo {
        val host = targetHost.trim()
        if (host.isEmpty()) {
            log(ProbeLevel.FAIL, "RTSP", "Target IP is empty")
            return RtspSessionInfo(false, summary = "Empty target IP")
        }

        disconnect() // Clean any previous session

        log(ProbeLevel.STEP, "RTSP", "Initiating AirPlay RTSP Handshake to $host:$port ...")

        var sock: Socket? = null
        try {
            sock = Socket().apply {
                connect(InetSocketAddress(host, port), 2500)
                soTimeout = SO_TIMEOUT_MS
                tcpNoDelay = true
            }
            val wire = RtspWire(sock)

            cseq = 1
            currentHost = host
            lastWireError = null
            handshakeAtMs = System.currentTimeMillis()
            lastResponseAtMs = handshakeAtMs

            // --- STAGE 1: OPTIONS ---
            wire.send("OPTIONS * RTSP/1.0\r\n" +
                    "CSeq: ${cseq++}\r\n" +
                    "User-Agent: AirPlay/220.68\r\n\r\n")
            val respOptions = readResponse(wire, "OPTIONS") ?: return failSession(sock, "OPTIONS: no response")
            log(ProbeLevel.OK, "RTSP_OPT", "OPTIONS -> ${respOptions.statusLine}")

            // --- STAGE 2: GET /stream.xml ---
            wire.send("GET /stream.xml RTSP/1.0\r\n" +
                    "CSeq: ${cseq++}\r\n" +
                    "User-Agent: AirPlay/220.68\r\n\r\n")
            val respXml = readResponse(wire, "GET /stream.xml") ?: return failSession(sock, "GET /stream.xml: no response")
            log(if (respXml.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_XML", "GET /stream.xml -> ${respXml.statusLine}")

            // --- STAGE 3: SETUP ---
            wire.send("SETUP rtsp://$host/stream/video RTSP/1.0\r\n" +
                    "CSeq: ${cseq++}\r\n" +
                    "Transport: RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=$CONTROL_PORT;timing_port=$TIMING_PORT\r\n" +
                    "User-Agent: AirPlay/220.68\r\n\r\n")
            val respSetup = readResponse(wire, "SETUP") ?: return failSession(sock, "SETUP: no response")
            log(if (respSetup.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_SET", "SETUP -> ${respSetup.statusLine}")
            log(ProbeLevel.INFO, "RTSP_SET", "Headers: ${respSetup.rawHeaders}")

            val negotiatedPort = parseServerPort(respSetup.rawHeaders) ?: 42030
            val sessionId = respSetup.headers["session"].orEmpty()
            currentSessionId = sessionId

            // --- STAGE 4: RECORD ---
            wire.send("RECORD rtsp://$host/stream RTSP/1.0\r\n" +
                    "CSeq: ${cseq++}\r\n" +
                    "Range: ntp=0.000000-\r\n" +
                    (if (sessionId.isNotEmpty()) "Session: $sessionId\r\n" else "") +
                    "User-Agent: AirPlay/220.68\r\n\r\n")
            val respRecord = readResponse(wire, "RECORD") ?: return failSession(sock, "RECORD: no response")
            log(if (respRecord.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_REC", "RECORD -> ${respRecord.statusLine}")

            activeSocket = sock
            activeWire = wire
            connected.set(true)

            log(ProbeLevel.WARN, "RTSP_WIRE",
                "NOTE: SETUP advertises control_port=$CONTROL_PORT and timing_port=$TIMING_PORT but this app binds neither yet. " +
                "If the link still dies ~6s in, unanswered receiver PINGs to those ports are the next suspect " +
                "(binding deliberately deferred one round for clean attribution).")

            val summary = "AirPlay Mirroring Active on Port $port | Assigned UDP Port=$negotiatedPort | Session=${sessionId.ifBlank { "N/A" }}"
            log(ProbeLevel.OK, "RTSP_DONE", summary)
            return RtspSessionInfo(true, serverUdpPort = negotiatedPort, sessionId = sessionId, summary = summary)
        } catch (t: Throwable) {
            val reason = classifyWireError(t)
            log(ProbeLevel.FAIL, "RTSP", "RTSP Handshake error ($reason): ${t.message}")
            runCatching { sock?.close() }
            return RtspSessionInfo(false, summary = "Error ($reason): ${t.message}")
        }
    }

    @Synchronized
    fun sendKeepAlive(): Boolean {
        if (!connected.get()) return false
        val wire = activeWire ?: return false

        return try {
            wire.send("OPTIONS * RTSP/1.0\r\n" +
                    "CSeq: ${cseq++}\r\n" +
                    (if (currentSessionId.isNotEmpty()) "Session: $currentSessionId\r\n" else "") +
                    "User-Agent: AirPlay/220.68\r\n\r\n")
            val resp = readResponse(wire, "KeepAlive OPTIONS")
            when {
                resp == null -> { markDead("no response (reason classified in RTSP_CLOSE above)"); false }
                resp.isOk -> true
                else -> { markDead("non-OK reply: ${resp.statusLine}"); false }
            }
        } catch (t: Throwable) {
            markDead(classifyWireError(t))
            false
        }
    }

    @Synchronized
    fun disconnect() {
        if (connected.getAndSet(false)) {
            val sock = activeSocket
            val wire = activeWire
            val host = currentHost
            val session = currentSessionId
            val wireErr = lastWireError
            if (wire != null && sock != null && !sock.isClosed) {
                runCatching {
                    wire.send("TEARDOWN rtsp://$host/stream RTSP/1.0\r\n" +
                            "CSeq: ${cseq++}\r\n" +
                            (if (session.isNotEmpty()) "Session: $session\r\n" else "") +
                            "User-Agent: AirPlay/220.68\r\n\r\n")
                }
            }
            runCatching { activeSocket?.close() }
            activeSocket = null
            activeWire = null
            log(
                ProbeLevel.INFO, "RTSP",
                if (wireErr != null) "RTSP Session disconnected (wire error already logged: $wireErr)"
                else "RTSP Session disconnected cleanly"
            )
        }
    }

    // ------------------------------------------------------------------ wire

    private data class RtspResponse(
        val statusLine: String,
        val isOk: Boolean,
        val headers: Map<String, String>,
        val rawHeaders: String,
        val body: ByteArray? = null
    )

    /**
     * Reads one full RTSP response: status line, headers, then exactly
     * Content-Length bytes of body. Never leaves body bytes in the stream.
     */
    private fun readResponse(wire: RtspWire, phase: String): RtspResponse? {
        var statusLine = ""
        var blankGuard = 0
        while (true) {
            val raw = wire.readLine() ?: return closed(phase, "EOF before status line (receiver closed the link - FIN)")
            if (raw.isNotEmpty()) { statusLine = String(raw, Charsets.ISO_8859_1).trim(); break }
            if (++blankGuard > 8) return closed(phase, "no status line after 8 blank lines")
        }

        if (!statusLine.startsWith("RTSP/", ignoreCase = true)) {
            log(ProbeLevel.WARN, "RTSP_WIRE", "$phase: non-RTSP status line -> \"${statusLine.take(64)}\" (stream desync or receiver quirk)")
        }

        val headers = HashMap<String, String>()
        val sb = StringBuilder(statusLine)
        while (true) {
            val raw = wire.readLine() ?: return closed(phase, "EOF inside headers (receiver closed the link - FIN)")
            val line = String(raw, Charsets.ISO_8859_1)
            if (line.isBlank()) break
            sb.append('\n').append(line)
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }

        var body: ByteArray? = null
        val contentLength = headers["content-length"]?.trim()?.toIntOrNull() ?: 0
        if (contentLength > 0) {
            if (contentLength > MAX_SANE_BODY_BYTES) {
                return closed(phase, "absurd Content-Length=$contentLength (receiver bug or desync) - refusing to read")
            }
            body = wire.readExact(contentLength)
                ?: return closed(phase, "EOF inside ${contentLength}B body (receiver closed the link mid-body)")
            log(ProbeLevel.INFO, "RTSP_WIRE", "$phase: consumed ${contentLength}B body: ${printable(body).take(240)}")
        }

        lastResponseAtMs = System.currentTimeMillis()
        val isOk = statusLine.contains("200") || statusLine.contains("OK")
        return RtspResponse(statusLine, isOk, headers, sb.toString(), body)
    }

    /**
     * Byte-exact RTSP wire. One unbuffered InputStream shared by line and body
     * reads, so framing can never desync between char and byte views.
     */
    private class RtspWire(socket: Socket) {
        private val input = socket.getInputStream()
        private val output = socket.getOutputStream()

        fun send(request: String) {
            output.write(request.toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        /** Reads one CRLF/LF terminated line as raw bytes; null = EOF. */
        fun readLine(): ByteArray? {
            val buf = ByteArrayOutputStream(128)
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toByteArray()
                if (b == 0x0A) break
                if (b != 0x0D) buf.write(b)
            }
            return buf.toByteArray()
        }

        /** Reads exactly [count] bytes; null = EOF before the body completed. */
        fun readExact(count: Int): ByteArray? {
            if (count <= 0) return ByteArray(0)
            val body = ByteArray(count)
            var off = 0
            while (off < count) {
                val n = input.read(body, off, count - off)
                if (n == -1) return null
                off += n
            }
            return body
        }
    }

    // -------------------------------------------------------------- helpers

    /** Logs the close reason with timing context and returns null (no response). */
    private fun closed(phase: String, why: String): RtspResponse? {
        val now = System.currentTimeMillis()
        log(ProbeLevel.WARN, "RTSP_CLOSE",
            "$phase: $why | ${now - handshakeAtMs}ms after handshake, ${now - lastResponseAtMs}ms after last response, CSeq=$cseq")
        return null
    }

    private fun markDead(reason: String) {
        if (connected.getAndSet(false)) {
            lastWireError = reason
            val now = System.currentTimeMillis()
            log(ProbeLevel.WARN, "RTSP_CLOSE",
                "Control link marked dead: $reason | ${now - handshakeAtMs}ms after handshake, ${now - lastResponseAtMs}ms after last response, CSeq=$cseq")
            runCatching { activeSocket?.close() }
            activeSocket = null
            activeWire = null
        }
    }

    private fun failSession(sock: Socket?, why: String): RtspSessionInfo {
        runCatching { sock?.close() }
        return RtspSessionInfo(false, summary = why)
    }

    private fun classifyWireError(t: Throwable): String = when (t) {
        is SocketTimeoutException -> "receiver silent > ${SO_TIMEOUT_MS}ms (read timeout)"
        is SocketException -> {
            val m = t.message.orEmpty().lowercase()
            when {
                m.contains("reset") -> "receiver RST the link (connection reset)"
                m.contains("broken pipe") -> "write failed - receiver already gone (broken pipe)"
                else -> "socket failure (${t.message})"
            }
        }
        else -> "${t.javaClass.simpleName} (${t.message})"
    }

    private fun parseServerPort(headers: String): Int? {
        val match = Regex("server_port=(\\d+)", RegexOption.IGNORE_CASE).find(headers)
        return match?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun printable(bytes: ByteArray): String =
        String(bytes, Charsets.ISO_8859_1).map { if (it.code in 32..126 || it == '\n') it else '.' }.joinToString("")

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val SO_TIMEOUT_MS = 3000
        private const val CONTROL_PORT = 42030
        private const val TIMING_PORT = 42031
        private const val MAX_SANE_BODY_BYTES = 1_000_000
    }
}
