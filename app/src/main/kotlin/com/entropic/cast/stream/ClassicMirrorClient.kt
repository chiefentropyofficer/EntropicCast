package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Classic AirPlay screen-mirroring link (AppleTV3,2 lineage, "Airplay/220.68"
 * receivers such as the Andowl dongle).
 */
class ClassicMirrorClient(
    private val onLog: (ProbeLogEntry) -> Unit
) {

    /** A live mirroring link: the TCP connection, its output stream, and timeline connId. */
    data class MirrorLink(val socket: Socket, val out: OutputStream, val connId: Int = 0)

    /**
     * Opens the mirroring link: TCP connect, GET /stream.xml (tolerated if
     * silent), then POST /stream with the binary plist body.
     */
    fun start(
        host: String,
        port: Int = MIRROR_PORT,
        latencyMs: Int = LATENCY_MS,
        onClosed: ((reason: String) -> Unit)? = null
    ): MirrorLink? {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            sock.soTimeout = READ_TIMEOUT_MS

            sock.getOutputStream().write(buildGetStreamXmlRequest(host, port))
            sock.getOutputStream().flush()
            val xmlReply = readHttpResponse(sock.getInputStream())
            if (xmlReply != null) {
                val ok = isHttp2xx(xmlReply.statusLine)
                log(
                    if (ok) ProbeLevel.OK else ProbeLevel.WARN,
                    "AIRMIRROR",
                    "GET /stream.xml on $host:$port -> ${xmlReply.statusLine} (body=${xmlReply.bodyBytesConsumed}B)"
                )
            } else {
                log(ProbeLevel.WARN, "AIRMIRROR", "GET /stream.xml on $host:$port -> no reply (7100 handler may be inactive — RTSP 7000 required)")
            }

            val body = buildStreamPlist(deviceIdLong(), newSessionId(), latencyMs.coerceIn(30, 500))
            sock.getOutputStream().write(buildPostStreamRequest(host, port, deviceIdHex, body))
            sock.getOutputStream().flush()
            val postReply = readHttpResponse(sock.getInputStream())
            if (postReply != null) {
                val ok = isHttp2xx(postReply.statusLine)
                log(
                    if (ok) ProbeLevel.OK else ProbeLevel.WARN,
                    "AIRMIRROR",
                    if (ok) {
                        "POST /stream (${body.size}B plist) -> ${postReply.statusLine} (body=${postReply.bodyBytesConsumed}B) - mirroring link acknowledged"
                    } else {
                        "POST /stream (${body.size}B plist) -> NON-2XX ${postReply.statusLine} (body=${postReply.bodyBytesConsumed}B)"
                    }
                )
                // The reply body is a binary plist carrying the negotiated mirroring
                // version - log it when parseable, never fail on an unparsable body.
                runCatching {
                    val replyDict = BinaryPlist.parse(postReply.body) as? BinaryPlist.Value.Dict
                    if (replyDict != null) {
                        val major = replyDict.getInt("major")
                        val minor = replyDict.getInt("minor")
                        if (major != null || minor != null) {
                            val verMsg = "Mirror version negotiated: major=${major ?: "?"} minor=${minor ?: "?"}"
                            com.entropic.cast.log.SessionTimeline.rx("AIRMIRROR_STREAM", verMsg)
                            log(ProbeLevel.INFO, "AIRMIRROR", verMsg)
                        }
                    }
                }
            } else {
                log(
                    ProbeLevel.WARN, "AIRMIRROR",
                    "POST /stream (${body.size}B plist) -> no reply (tolerated; TCP $port open, unacknowledged)"
                )
            }

            sock.soTimeout = 0
            val connId = com.entropic.cast.log.SessionTimeline.nextConnId()
            startRxMonitor(sock, host, port, connId, onClosed)
            return MirrorLink(sock, sock.getOutputStream(), connId)
        } catch (t: Throwable) {
            runCatching { sock.close() }
            com.entropic.cast.log.SessionTimeline.err("AIRMIRROR", "Mirroring link to $host:$port failed", t)
            log(ProbeLevel.FAIL, "AIRMIRROR", "Mirroring link to $host:$port failed: ${t.message}")
            return null
        }
    }

    private fun startRxMonitor(
        sock: Socket,
        host: String,
        port: Int,
        connId: Int,
        onClosed: ((reason: String) -> Unit)?
    ) {
        Thread({
            val buf = ByteArray(1024)
            var closeReason: String? = null
            // Cap wire dumps at a 64-byte prefix and ~30 timeline lines/s; surplus
            // chunks collapse into a single count line per one-second window.
            var dumpWindowStartMs = 0L
            var dumpsThisWindow = 0
            var suppressedDumps = 0
            fun flushSuppressedDumps() {
                if (suppressedDumps > 0) {
                    com.entropic.cast.log.SessionTimeline.rx(
                        "AIRPLAY_7100_RX",
                        "...(+$suppressedDumps more chunks, hex dump suppressed)",
                        connId
                    )
                    suppressedDumps = 0
                }
            }
            fun dumpChunk(len: Int) {
                val nowMs = System.currentTimeMillis()
                if (dumpWindowStartMs == 0L || nowMs - dumpWindowStartMs >= 1000L) {
                    flushSuppressedDumps()
                    dumpWindowStartMs = nowMs
                    dumpsThisWindow = 0
                }
                if (dumpsThisWindow < MAX_WIRE_DUMPS_PER_SECOND) {
                    dumpsThisWindow++
                    com.entropic.cast.log.SessionTimeline.rx(
                        "AIRPLAY_7100_RX",
                        com.entropic.cast.log.SessionTimeline.formatHexAndText(buf, 0, len, 64),
                        connId
                    )
                } else {
                    suppressedDumps++
                }
            }
            try {
                val input = sock.getInputStream()
                while (!sock.isClosed) {
                    val n = input.read(buf)
                    if (n < 0) {
                        com.entropic.cast.log.SessionTimeline.rx("AIRPLAY_7100_RX", "EOF (FIN) from $host:$port", connId)
                        closeReason = "TCP 7100 EOF from $host:$port"
                        break
                    }
                    if (n > 0) {
                        dumpChunk(n)
                    }
                }
            } catch (t: Throwable) {
                if (!sock.isClosed) {
                    com.entropic.cast.log.SessionTimeline.err("AIRPLAY_7100_RX", "Socket read ended $host:$port", t, connId)
                    closeReason = "TCP 7100 read error: ${t.message ?: t.javaClass.simpleName}"
                }
            }
            flushSuppressedDumps()
            if (closeReason != null && !sock.isClosed) {
                runCatching { sock.close() }
                onClosed?.invoke(closeReason)
            }
        }, "airplay-7100-rx-c$connId").apply { isDaemon = true; start() }
    }

    /** Closes the link (idempotent, any thread). */
    fun stop(link: MirrorLink?) {
        runCatching { link?.socket?.close() }
    }

    // ------------------------------------------------------- request builders

    /** GET /stream.xml request bytes (spec example shows only Content-Length). */
    internal fun buildGetStreamXmlRequest(host: String, port: Int): ByteArray =
        ("GET /stream.xml HTTP/1.1\r\n" +
            "Host: ${com.entropic.cast.probe.hostHeader(host, port)}\r\n" +
            "Content-Length: 0\r\n" +
            "\r\n").toByteArray(Charsets.US_ASCII)

    /** POST /stream request: headers + binary plist body, exactly [plist] appended. */
    internal fun buildPostStreamRequest(host: String, port: Int, deviceId: String, plist: ByteArray): ByteArray {
        val head = ("POST /stream HTTP/1.1\r\n" +
            "Host: ${com.entropic.cast.probe.hostHeader(host, port)}\r\n" +
            "User-Agent: $USER_AGENT\r\n" +
            "X-Apple-Device-ID: 0x$deviceId\r\n" +
            "Content-Type: application/x-apple-binary-plist\r\n" +
            "Content-Length: ${plist.size}\r\n" +
            "\r\n").toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream(head.size + plist.size)
        out.write(head)
        out.write(plist)
        return out.toByteArray()
    }

    /**
     * POST /stream body: binary plist with the stream description fields from
     * the spec example (deviceID, sessionID, version, latencyMs, fpsInfo,
     * timestampInfo), minus the optional FairPlay param1/param2.
     */
    internal fun buildStreamPlist(deviceId: Long, sessionId: Long, latencyMs: Int): ByteArray {
        fun named(names: List<String>) =
            BinaryPlist.Value.Arr(names.map { BinaryPlist.Value.Dict(listOf("name" to BinaryPlist.Value.Str(it))) })
        return BinaryPlist.build(
            BinaryPlist.dict(
                "deviceID" to BinaryPlist.Value.Num(deviceId),
                "fpsInfo" to named(FPS_INFO_NAMES),
                "latencyMs" to BinaryPlist.Value.Num(latencyMs.toLong()),
                "sessionID" to BinaryPlist.Value.Num(sessionId),
                "timestampInfo" to named(TIMESTAMP_INFO_NAMES),
                "version" to BinaryPlist.Value.Str(USER_AGENT_VERSION)
            )
        )
    }

    internal data class HttpReply(
        val statusLine: String,
        val bodyBytesConsumed: Int,
        /** Declared response body, captured (bounded by Content-Length) instead of discarded. */
        val body: ByteArray = ByteArray(0)
    )

    /**
     * Reads the HTTP response head (up to \r\n\r\n) and captures any declared
     * Content-Length body (bounded by [MAX_BODY_BYTES]) within the socket's
     * soTimeout; returns null when the receiver stayed silent. R8-L3: a
     * `Transfer-Encoding: chunked` body is now drained (and captured, bounded) too —
     * a chunked GET /stream.xml reply with no Content-Length used to leave its body
     * bytes on the wire, which the next readHttpResponse then misparsed as the POST
     * /stream status line. R9-3.1: every chunk is drained IN FULL — only the
     * CAPTURE is bounded; the drain itself never stops mid-chunk. R10-H1: chunk
     * sizes parse as Long, and an unparseable size token discards the pending
     * remainder — a >2^31-1 size header used to overflow toIntOrNull(16) to
     * null and break the drain with the chunk payload still on the wire (stray
     * bytes, at the exact misparse cliff this drain exists to close). R11-O2:
     * a blank size line (a sloppy extra CRLF) is skipped tolerantly — the
     * discard path handled it correctly, but at the cost of one soTimeout on
     * a live socket.
     */
    internal fun readHttpResponse(input: InputStream): HttpReply? {
        return try {
            val head = ByteArrayOutputStream()
            var read = 0
            var endState = 0 // 0=none, 1=\r, 2=\r\n, 3=\r\n\r, 4=\r\n\r\n
            while (read < MAX_HEADER_BYTES) {
                val c = input.read()
                if (c < 0) break
                head.write(c)
                read++
                endState = when {
                    c == 0x0D && (endState == 0 || endState == 2) -> endState + 1
                    c == 0x0A && (endState == 1 || endState == 3) -> endState + 1
                    c == 0x0D -> 1
                    else -> 0
                }
                if (endState == 4) break
            }
            if (read == 0 || endState != 4) return null
            val text = head.toString("ISO-8859-1")
            val lines = text.split("\r\n")
            val status = lines.firstOrNull { it.isNotBlank() } ?: return null
            val declaredLen = lines.drop(1)
                .firstOrNull { it.regionMatches(0, "Content-Length:", 0, 15, ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
            val chunked = lines.drop(1).any { line ->
                line.regionMatches(0, "Transfer-Encoding:", 0, 18, ignoreCase = true) &&
                    line.substringAfter(':').trim().equals("chunked", ignoreCase = true)
            }
            var consumed = 0L
            var body = ByteArray(0)
            if (declaredLen > 0L) {
                val captureCap = declaredLen.coerceAtMost(MAX_BODY_BYTES.toLong()).toInt()
                // The POST /stream reply body is a binary plist with the negotiated
                // mirroring version - capture it (bounded as before) and drain any remainder.
                val sink = ByteArrayOutputStream(captureCap)
                val readBuf = ByteArray(minOf(declaredLen, 1024L).toInt())
                while (consumed < declaredLen) {
                    val toRead = minOf(readBuf.size.toLong(), declaredLen - consumed).toInt()
                    val n = input.read(readBuf, 0, toRead)
                    if (n < 0) break
                    if (sink.size() < captureCap) {
                        sink.write(readBuf, 0, minOf(n, captureCap - sink.size()))
                    }
                    consumed += n.toLong()
                }
                body = sink.toByteArray()
            } else if (chunked) {
                // R8-L3: drain the chunked body so its bytes can never be misparsed as the
                // next reply's status line. R9-3.1: the CAPTURE is bounded (MAX_BODY_BYTES)
                // but the DRAIN is not — the old coerceAtMost(MAX_BODY_BYTES) stopped
                // mid-chunk on oversized chunks and left the undrained tail to be misparsed
                // as chunk framing, exactly the stray-byte symptom this drain exists to fix.
                val sink = ByteArrayOutputStream(1024)
                chunkDrain@ while (true) {
                    val sizeLine = readLineBounded(input) ?: break@chunkDrain
                    // R11-O2: a blank size line (a sloppy extra CRLF between chunks)
                    // is skipped tolerantly — the R10-H1 discard path handled it
                    // correctly but at the cost of one soTimeout on a live socket.
                    // The skip is bounded: each pass consumes at least one byte, EOF
                    // still exits, and a genuinely desynced stream reaches the
                    // garbage/discard path on its first non-blank misparse anyway.
                    if (sizeLine.isBlank()) continue@chunkDrain
                    // R10-H1: parse as Long — a size header > 2^31-1 used to overflow
                    // toIntOrNull(16) to null and break the drain with the chunk payload
                    // still on the wire (those stray bytes were then misparsed as the
                    // next reply's status line). The whole previously-parseable range
                    // drains byte-identically; the 2^31-1..2^63-1 range now drains in
                    // full like any other chunk instead of breaking with strays.
                    val chunkSize = sizeLine.trim().split(';').firstOrNull()?.toLongOrNull(16)
                    if (chunkSize == null) {
                        // R10-H1: garbage size token (non-hex, or beyond Long range) —
                        // the framing is corrupt, so the payload boundary is unknowable.
                        // Discard what the receiver still has pending so those bytes can
                        // never be misparsed as the next reply's status line.
                        discardPending(input)
                        break@chunkDrain
                    }
                    if (chunkSize <= 0L) {
                        // Terminal 0-chunk: consume the trailer lines up to the blank line.
                        while (true) {
                            val trailer = readLineBounded(input) ?: break@chunkDrain
                            if (trailer.isBlank()) break
                        }
                        break
                    }
                    var still = chunkSize
                    val readBuf = ByteArray(minOf(still, 1024L).toInt())
                    while (still > 0L) {
                        val n = input.read(readBuf, 0, minOf(readBuf.size.toLong(), still).toInt())
                        if (n < 0) break@chunkDrain
                        if (sink.size() < MAX_BODY_BYTES) {
                            sink.write(readBuf, 0, minOf(n, MAX_BODY_BYTES - sink.size()))
                        }
                        still -= n
                        // R10-H1: saturate — a body whose chunks sum past 2^31 (possible
                        // only under garbage/oversize framing) must not wrap the counter.
                        consumed = (consumed + n).coerceAtMost(Int.MAX_VALUE.toLong())
                    }
                    // Consume the CRLF that follows each chunk body.
                    readLineBounded(input)
                }
                body = sink.toByteArray()
            }
            HttpReply(status, consumed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), body)
        } catch (_: Throwable) {
            null
        }
    }

    /** Reads one \r\n-terminated line (bounded); returns null on EOF. R8-L3 helper. */
    private fun readLineBounded(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 512) {
            val c = input.read()
            if (c < 0) return null
            if (c == 0x0A) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    /**
     * R10-H1: corrupt chunked framing — discard whatever the receiver still has
     * pending (until EOF, a read timeout, or [MAX_DISCARD_BYTES]) so those bytes
     * can never be misparsed as the next reply's status line. Never throws: a
     * stream that misbehaves here is simply left as-is; the next read then
     * reports EOF or times out, which every caller of [readHttpResponse] already
     * handles.
     */
    private fun discardPending(input: InputStream) {
        val buf = ByteArray(1024)
        var discarded = 0L
        try {
            while (discarded < MAX_DISCARD_BYTES) {
                val n = input.read(buf)
                if (n < 0) break
                discarded += n
            }
        } catch (_: Throwable) {
            // EOF-adjacent failure, read timeout, or a closed stream — nothing
            // more to discard.
        }
    }

    private fun isHttp2xx(statusLine: String): Boolean {
        val code = HTTP_STATUS_RX.find(statusLine.trim())?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return code in 200..299
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        /** Mirroring data port, hard-coded by design in the classic protocol. */
        const val MIRROR_PORT = 7100

        private const val CONNECT_TIMEOUT_MS = 4000
        private const val READ_TIMEOUT_MS = 1200
        private const val MAX_HEADER_BYTES = 4096
        private const val MAX_BODY_BYTES = 65536

        /** R10-H1: discard budget for a chunked body whose framing cannot be parsed. */
        private const val MAX_DISCARD_BYTES = 1_048_576L

        /** Timeline hex-dump budget for the 7100 RX monitor. */
        private const val MAX_WIRE_DUMPS_PER_SECOND = 30
        private const val LATENCY_MS = 90
        private const val USER_AGENT_VERSION = "220.68"
        private const val USER_AGENT = "AirPlay/$USER_AGENT_VERSION"
        private val HTTP_STATUS_RX = Regex("^HTTP/\\d+\\.\\d+\\s+(\\d{3})", RegexOption.IGNORE_CASE)

        /** fpsInfo names, verbatim from the spec's captured iPad request. */
        internal val FPS_INFO_NAMES = listOf("SubS", "B4En", "EnDp", "IdEn", "IdDp", "EQDp", "QueF", "Sent")

        /** timestampInfo names, verbatim from the spec's captured iPad request. */
        internal val TIMESTAMP_INFO_NAMES =
            listOf("SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc", "QueFr", "SndFr")

        internal val deviceIdHex: String by lazy {
            val rnd = SecureRandom()
            val mac = ByteArray(6)
            rnd.nextBytes(mac)
            mac[0] = 0x02 // locally administered, unicast
            mac.joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        internal fun deviceIdLong(): Long =
            deviceIdHex.chunked(2).fold(0L) { acc, h -> (acc shl 8) or h.toLong(16) }

        private val sessionCounter = AtomicLong(System.currentTimeMillis() / 1000L)

        /** Session id: negative, int32-sized, like the spec example (-808788724). */
        internal fun newSessionId(): Long = -(sessionCounter.incrementAndGet() and 0x7FFFFFFFL)
    }
}
