package com.entropic.cast.probe

import android.net.Network
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.stream.AirPlayPorts
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real AirPlay RTSP Mirroring Control Link (Port 7000 / 7100).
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

    private val ioLock = Any()
    private val stateLock = Any()
    private val ioInFlight = AtomicBoolean(false)

    @Volatile private var activeSocket: Socket? = null
    @Volatile private var activeWire: RtspWire? = null
    @Volatile private var currentHost: String = ""
    @Volatile private var currentSessionId: String = ""
    // L-12: starts at 0 - nextCseq() pre-increments, so the first OPTIONS goes out as
    // CSeq: 1, agreeing with AirPlayDynamicClient's sequence.
    @Volatile private var cseq: Int = 0
    @Volatile private var handshakeAtMs: Long = 0L
    @Volatile private var lastResponseAtMs: Long = 0L
    @Volatile private var lastWireError: String? = null
    private val connected = AtomicBoolean(false)

    fun isConnected(): Boolean = connected.get() && activeSocket?.isClosed == false

    fun executeRtspHandshake(
        targetHost: String,
        port: Int = 7000,
        wifiNetwork: Network? = null
    ): RtspSessionInfo = synchronized(ioLock) {
        val host = targetHost.trim()
        if (host.isEmpty()) {
            log(ProbeLevel.FAIL, "RTSP", "Target IP is empty")
            return@synchronized RtspSessionInfo(false, summary = "Empty target IP")
        }

        disconnect()
        // R7-M1: CAS-claim and REMEMBER it. The old plain set(true) raced the TEARDOWN
        // writer possibly spawned by the disconnect() above: the writer's finally
        // set(false) cleared OUR claim mid-handshake, after which a concurrent
        // disconnect()'s CAS succeeded against our in-flight exchange and spliced a
        // second TEARDOWN writer onto the handshake socket. With a bounded CAS-wait
        // the handshake either holds the claim (release below is conditional) or —
        // after the budget — proceeds without ever touching the flag; the writer's
        // eventual release then cannot strangle us, and a disconnect() during the
        // wait window fails its CAS and closes the socket instead of splicing.
        var claimed = ioInFlight.compareAndSet(false, true)
        var claimTries = 0
        while (!claimed && claimTries++ < 150) {
            runCatching { Thread.sleep(10L) }
            claimed = ioInFlight.compareAndSet(false, true)
        }
        log(ProbeLevel.STEP, "RTSP", "Initiating AirPlay RTSP Handshake to $host:$port ...")

        var sock: Socket? = null
        try {
            val s = Socket()
            sock = s
            ProbeNet.bindTo(wifiNetwork, s)
            synchronized(stateLock) {
                activeSocket = s
            }
            s.connect(InetSocketAddress(host, port), 2500)
            s.soTimeout = SO_TIMEOUT_MS
            s.tcpNoDelay = true
            val wire = RtspWire(s)

            synchronized(stateLock) {
                cseq = 0 // pre-increment counter: the first emitted CSeq of this session is 1
                currentHost = host
                currentSessionId = ""
                lastWireError = null
                handshakeAtMs = System.currentTimeMillis()
                lastResponseAtMs = handshakeAtMs
            }

            // --- STAGE 1: OPTIONS ---
            wire.send("OPTIONS * RTSP/1.0\r\n" +
                "CSeq: ${nextCseq()}\r\n" +
                "User-Agent: AirPlay/220.68\r\n\r\n")
            val respOptions = readResponse(wire, "OPTIONS") ?: return@synchronized failSession(sock, "OPTIONS: no response")
            if (!respOptions.isOk) return@synchronized failSession(sock, "OPTIONS rejected: ${respOptions.statusLine}")
            log(ProbeLevel.OK, "RTSP_OPT", "OPTIONS -> ${respOptions.statusLine}")

            // --- STAGE 2: GET /stream.xml (tolerates non-2xx quirk on some dongles, logs warning) ---
            wire.send("GET /stream.xml RTSP/1.0\r\n" +
                "CSeq: ${nextCseq()}\r\n" +
                "User-Agent: AirPlay/220.68\r\n\r\n")
            val respXml = readResponse(wire, "GET /stream.xml") ?: return@synchronized failSession(sock, "GET /stream.xml: no response")
            log(if (respXml.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_XML", "GET /stream.xml -> ${respXml.statusLine}")

            val uriHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            // --- STAGE 3: SETUP ---
            wire.send("SETUP rtsp://$uriHost/stream/video RTSP/1.0\r\n" +
                "CSeq: ${nextCseq()}\r\n" +
                "Transport: RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=${AirPlayPorts.CONTROL};timing_port=${AirPlayPorts.TIMING}\r\n" +
                "User-Agent: AirPlay/220.68\r\n\r\n")
            val respSetup = readResponse(wire, "SETUP") ?: return@synchronized failSession(sock, "SETUP: no response")
            log(if (respSetup.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_SET", "SETUP -> ${respSetup.statusLine}")
            log(ProbeLevel.INFO, "RTSP_SET", "Headers: ${respSetup.rawHeaders}")
            if (!respSetup.isOk) return@synchronized failSession(sock, "SETUP rejected: ${respSetup.statusLine}")

            val negotiatedPort = parseServerPort(respSetup.rawHeaders) ?: AirPlayPorts.CONTROL
            val sessionId = respSetup.headers["session"]?.substringBefore(';')?.trim().orEmpty()
            synchronized(stateLock) { currentSessionId = sessionId }

            // --- STAGE 4: RECORD ---
            wire.send("RECORD rtsp://$uriHost/stream RTSP/1.0\r\n" +
                "CSeq: ${nextCseq()}\r\n" +
                "Range: ntp=0.000000-\r\n" +
                (if (sessionId.isNotEmpty()) "Session: $sessionId\r\n" else "") +
                "User-Agent: AirPlay/220.68\r\n\r\n")
            val respRecord = readResponse(wire, "RECORD") ?: return@synchronized failSession(sock, "RECORD: no response")
            log(if (respRecord.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_REC", "RECORD -> ${respRecord.statusLine}")
            if (!respRecord.isOk) return@synchronized failSession(sock, "RECORD rejected: ${respRecord.statusLine}")

            val summary = "AirPlay Mirroring Active on Port $port | Assigned UDP Port=$negotiatedPort | Session=${sessionId.ifBlank { "N/A" }}"
            synchronized(stateLock) {
                activeSocket = sock
                activeWire = wire
                connected.set(true)
            }
            log(ProbeLevel.INFO, "RTSP_WIRE",
                "SETUP advertises control_port=${AirPlayPorts.CONTROL} and timing_port=${AirPlayPorts.TIMING}. " +
                    "AirPlayTimingResponder (started before this handshake) answers NTP-style polls.")
            log(ProbeLevel.OK, "RTSP_DONE", summary)
            RtspSessionInfo(true, serverUdpPort = negotiatedPort, sessionId = sessionId, summary = summary)
        } catch (t: Throwable) {
            val reason = classifyWireError(t)
            synchronized(stateLock) {
                if (activeSocket === sock) {
                    connected.set(false)
                    activeSocket = null
                    activeWire = null
                }
            }
            runCatching { sock?.close() }
            log(ProbeLevel.FAIL, "RTSP", "RTSP Handshake error ($reason): ${t.message}")
            RtspSessionInfo(false, summary = "Error ($reason): ${t.message}")
        } finally {
            // R7-M1: release only a claim WE hold.
            if (claimed) ioInFlight.set(false)
        }
    }

    fun sendKeepAlive(): Boolean = synchronized(ioLock) {
        val snapshot: Pair<RtspWire, String> = synchronized(stateLock) {
            if (!connected.get()) null
            else activeWire?.takeIf {
                // R6 (L-3): CAS-claim the wire — a plain set() let a concurrent
                // disconnect() observe ioInFlight==false (it reads OUTSIDE this lock) and
                // splice a TEARDOWN writer into the same socket mid-exchange.
                ioInFlight.compareAndSet(false, true)
            }?.let { it to currentSessionId }
        } ?: return@synchronized false
        val (wire, sessionId) = snapshot
        try {
            wire.send("OPTIONS * RTSP/1.0\r\n" +
                "CSeq: ${nextCseq()}\r\n" +
                (if (sessionId.isNotEmpty()) "Session: $sessionId\r\n" else "") +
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
        } finally {
            ioInFlight.set(false)
        }
    }

    /**
     * Non-blocking disconnect safe from any thread (including main thread).
     * If I/O is idle, sends TEARDOWN on a short-lived daemon thread before closing;
     * if I/O is blocked in read(), closes the socket immediately to unblock it.
     */
    fun disconnect() {
        val sock: Socket?
        val wire: RtspWire?
        val host: String
        val session: String
        val wireErr: String?
        val teardownCseq: Int
        val wasConnected: Boolean
        synchronized(stateLock) {
            wasConnected = connected.getAndSet(false)
            sock = activeSocket
            wire = activeWire
            host = currentHost
            session = currentSessionId
            wireErr = lastWireError
            teardownCseq = ++cseq
            activeSocket = null
            activeWire = null
        }
        if (!wasConnected && sock == null) return

        // R6 (L-3): CAS-claim the wire before spawning the TEARDOWN writer — the old
        // unlocked read could observe ioInFlight==false a instant before a keepalive's
        // set(), giving two unsynchronized writers on one socket (garbled request lines).
        if (wire != null && sock != null && !sock.isClosed && ioInFlight.compareAndSet(false, true)) {
            Thread({
                var replyLine: String? = null
                try {
                    runCatching {
                        sock.soTimeout = 400
                        val uriHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
                        wire.send("TEARDOWN rtsp://$uriHost/stream RTSP/1.0\r\n" +
                            "CSeq: $teardownCseq\r\n" +
                            (if (session.isNotEmpty()) "Session: $session\r\n" else "") +
                            "User-Agent: AirPlay/220.68\r\n\r\n")
                        replyLine = wire.readLine()?.let { String(it, Charsets.ISO_8859_1).trim() }
                    }
                } finally {
                    runCatching { sock.close() }
                    ioInFlight.set(false)
                }
                log(
                    ProbeLevel.INFO, "RTSP_ABORT",
                    if (!replyLine.isNullOrBlank()) "TEARDOWN sent -> $replyLine"
                    else "TEARDOWN sent (no reply within 400ms; socket closed)"
                )
            }, "rtsp-teardown").apply { isDaemon = true; start() }
        } else {
            runCatching { sock?.close() }
        }
        if (wasConnected) {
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

    private fun readResponse(wire: RtspWire, phase: String): RtspResponse? {
        var statusLine = ""
        var blankGuard = 0
        while (true) {
            val raw = wire.readLine() ?: return closed(phase, "EOF before status line (receiver closed the link - FIN)")
            if (raw.isNotEmpty()) { statusLine = String(raw, Charsets.ISO_8859_1).trim(); break }
            if (++blankGuard > 8) return closed(phase, "no status line after 8 blank lines")
        }

        val statusMatch = RTSP_STATUS_RX.find(statusLine)
        if (statusMatch == null) {
            log(ProbeLevel.WARN, "RTSP_WIRE", "$phase: non-RTSP status line -> \"${statusLine.take(64)}\" (stream desync or receiver quirk)")
        }
        val statusCode = statusMatch?.groupValues?.get(1)?.toIntOrNull()

        val headers = HashMap<String, String>()
        val sb = StringBuilder(statusLine)
        while (true) {
            val raw = wire.readLine() ?: return closed(phase, "EOF inside headers (receiver closed the link - FIN)")
            val line = String(raw, Charsets.ISO_8859_1)
            if (line.isBlank()) break
            sb.append('\n').append(line)
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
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
        val isOk = statusCode != null && statusCode in 200..299
        return RtspResponse(statusLine, isOk, headers, sb.toString(), body)
    }

    /**
     * Byte-exact RTSP wire backed by a single BufferedInputStream shared by line
     * and body reads, so framing never desyncs and reads avoid 1-byte syscalls.
     */
    private class RtspWire(socket: Socket) {
        private val input = BufferedInputStream(socket.getInputStream(), 4096)
        private val output = socket.getOutputStream()

        fun send(request: String) {
            output.write(request.toByteArray(Charsets.US_ASCII))
            output.flush()
        }

        fun readLine(): ByteArray? {
            val buf = ByteArrayOutputStream(128)
            var rawBytes = 0
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toByteArray()
                if (b == 0x0A) break
                rawBytes++
                if (rawBytes > MAX_HEADER_LINE_BYTES) {
                    throw java.io.IOException("RTSP line exceeds $MAX_HEADER_LINE_BYTES bytes")
                }
                if (b != 0x0D) {
                    buf.write(b)
                }
            }
            return buf.toByteArray()
        }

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

    private fun nextCseq(): Int = synchronized(stateLock) { ++cseq }

    private fun closed(phase: String, why: String): RtspResponse? {
        val now = System.currentTimeMillis()
        log(ProbeLevel.WARN, "RTSP_CLOSE",
            "$phase: $why | ${now - handshakeAtMs}ms after handshake, ${now - lastResponseAtMs}ms after last response, CSeq=$cseq")
        return null
    }

    private fun markDead(reason: String) {
        val sock: Socket?
        val shouldLog: Boolean
        synchronized(stateLock) {
            shouldLog = connected.getAndSet(false)
            if (shouldLog) lastWireError = reason
            sock = activeSocket
            activeSocket = null
            activeWire = null
        }
        if (shouldLog) {
            val now = System.currentTimeMillis()
            log(ProbeLevel.WARN, "RTSP_CLOSE",
                "Control link marked dead: $reason | ${now - handshakeAtMs}ms after handshake, ${now - lastResponseAtMs}ms after last response, CSeq=$cseq")
        }
        runCatching { sock?.close() }
    }

    private fun failSession(sock: Socket?, why: String): RtspSessionInfo {
        synchronized(stateLock) {
            if (activeSocket === sock) {
                activeSocket = null
                activeWire = null
                connected.set(false)
            }
        }
        runCatching { sock?.close() }
        log(ProbeLevel.WARN, "RTSP", "Handshake failed: $why")
        return RtspSessionInfo(false, summary = why)
    }

    private fun classifyWireError(t: Throwable): String = when (t) {
        is SocketTimeoutException -> "receiver silent > ${SO_TIMEOUT_MS}ms (read timeout)"
        is SocketException -> {
            val m = t.message.orEmpty().lowercase(Locale.ROOT)
            when {
                m.contains("reset") -> "receiver RST the link (connection reset)"
                m.contains("broken pipe") -> "write failed - receiver already gone (broken pipe)"
                else -> "socket failure (${t.message})"
            }
        }
        else -> "${t.javaClass.simpleName} (${t.message})"
    }

    private fun parseServerPort(headers: String): Int? {
        val match = SERVER_PORT_RX.find(headers)
        return match?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun printable(bytes: ByteArray): String =
        String(bytes, Charsets.ISO_8859_1).map { if (it.code in 32..126 || it == '\n') it else '.' }.joinToString("")

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val SO_TIMEOUT_MS = 3000
        private const val MAX_HEADER_LINE_BYTES = 8192
        private const val MAX_SANE_BODY_BYTES = 1_000_000
        private val RTSP_STATUS_RX = Regex("^RTSP/\\d+\\.\\d+\\s+(\\d{3})", RegexOption.IGNORE_CASE)
        private val SERVER_PORT_RX = Regex("server_port=(\\d+)", RegexOption.IGNORE_CASE)
    }
}
