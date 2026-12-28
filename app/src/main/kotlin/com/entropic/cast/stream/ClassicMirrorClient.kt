package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * Classic AirPlay screen-mirroring link (AppleTV3,2 lineage, "Airplay/220.68"
 * receivers such as the Andowl dongle).
 *
 * Verified against the openairplay spec, screen mirroring chapter: mirroring
 * does NOT use the standard AirPlay RTSP service. The sender connects to the
 * receiver's hard-coded TCP port 7100, issues GET /stream.xml (display
 * plist) and POST /stream with a binary-property-list body describing the
 * stream; immediately after the POST /stream response the SAME connection is
 * no longer HTTP - it becomes the raw 128-byte-header video stream (type 1
 * codec data, type 0 frames, type 2 heartbeats; see AirPlayUdpStreamer).
 * As soon as the receiver has the /stream request, it starts polling the
 * sender's master clock with NTP on UDP 7010 (see AirPlayTimingResponder,
 * which must be listening there before [start] is called).
 *
 * FairPlay: param1/param2 (encrypted AES key + IV) are optional per the spec;
 * this sender omits them, matching receivers that accept unencrypted
 * mirroring (the dongle answered a plain Transport-header SETUP, and its
 * RAOP advertises encryption type 0 = none).
 */
class ClassicMirrorClient(
    private val onLog: (ProbeLogEntry) -> Unit
) {

    /** A live mirroring link: the TCP connection, its output stream, and timeline connId. */
    data class MirrorLink(val socket: Socket, val out: OutputStream, val connId: Int = 0)

    /**
     * Opens the mirroring link: TCP connect, GET /stream.xml (tolerated if
     * silent - the display size is already known from the RTSP handshake),
     * then POST /stream with the binary plist body. Returns null on failure;
     * every step is logged under AIRMIRROR so a field run shows exactly how
     * far the receiver let us get.
     */
    fun start(host: String, port: Int = MIRROR_PORT): MirrorLink? {
        val sock = Socket()
        try {
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            sock.soTimeout = READ_TIMEOUT_MS

            sock.getOutputStream().write(buildGetStreamXmlRequest(host, port))
            sock.getOutputStream().flush()
            val xmlReply = readHttpResponse(sock.getInputStream())
            log(
                ProbeLevel.OK, "AIRMIRROR",
                if (xmlReply != null) {
                    "GET /stream.xml on $host:$port -> ${xmlReply.statusLine} (body=${xmlReply.bodyBytesConsumed}B)"
                } else {
                    "GET /stream.xml on $host:$port -> no reply (tolerated)"
                }
            )

            val body = buildStreamPlist(deviceIdLong(), newSessionId(), LATENCY_MS)
            sock.getOutputStream().write(buildPostStreamRequest(host, port, deviceIdHex, body))
            sock.getOutputStream().flush()
            val postReply = readHttpResponse(sock.getInputStream())
            if (postReply != null) {
                log(
                    ProbeLevel.OK, "AIRMIRROR",
                    "POST /stream (${body.size}B plist) -> ${postReply.statusLine} (body=${postReply.bodyBytesConsumed}B) - mirroring link acknowledged"
                )
            } else {
                log(
                    ProbeLevel.WARN, "AIRMIRROR",
                    "POST /stream (${body.size}B plist) -> no reply (tolerated; TCP $port open, unacknowledged)"
                )
            }

            sock.soTimeout = 0
            val connId = com.entropic.cast.log.SessionTimeline.nextConnId()
            startRxMonitor(sock, host, port, connId)
            return MirrorLink(sock, sock.getOutputStream(), connId)
        } catch (t: Throwable) {
            runCatching { sock.close() }
            com.entropic.cast.log.SessionTimeline.err("AIRMIRROR", "Mirroring link to $host:$port failed", t)
            log(ProbeLevel.FAIL, "AIRMIRROR", "Mirroring link to $host:$port failed: ${t.message}")
            return null
        }
    }

    private fun startRxMonitor(sock: Socket, host: String, port: Int, connId: Int) {
        Thread({
            val buf = ByteArray(1024)
            try {
                val input = sock.getInputStream()
                while (!sock.isClosed) {
                    val n = input.read(buf)
                    if (n < 0) {
                        com.entropic.cast.log.SessionTimeline.rx("AIRPLAY_7100_RX", "EOF (FIN) from $host:$port", connId)
                        break
                    }
                    if (n > 0) {
                        com.entropic.cast.log.SessionTimeline.rx(
                            "AIRPLAY_7100_RX",
                            com.entropic.cast.log.SessionTimeline.formatHexAndText(buf, 0, n),
                            connId
                        )
                    }
                }
            } catch (t: Throwable) {
                if (!sock.isClosed) {
                    com.entropic.cast.log.SessionTimeline.err("AIRPLAY_7100_RX", "Socket read ended $host:$port", t, connId)
                }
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
            "Host: $host:$port\r\n" +
            "Content-Length: 0\r\n" +
            "\r\n").toByteArray(Charsets.US_ASCII)

    /** POST /stream request: headers + binary plist body, exactly [plist] appended. */
    internal fun buildPostStreamRequest(host: String, port: Int, deviceId: String, plist: ByteArray): ByteArray {
        val head = ("POST /stream HTTP/1.1\r\n" +
            "Host: $host:$port\r\n" +
            "User-Agent: $USER_AGENT\r\n" +
            "X-Apple-Device-ID: 0x$deviceId\r\n" +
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

    internal data class HttpReply(val statusLine: String, val bodyBytesConsumed: Int)

    /**
     * Reads the HTTP response head (up to \r\n\r\n) and consumes any declared
     * Content-Length body within the socket's soTimeout; returns null when the
     * receiver stayed silent (tolerated: the connection becomes the video stream next).
     */
    internal fun readHttpResponse(input: InputStream): HttpReply? {
        return try {
            val head = ByteArrayOutputStream()
            val b = ByteArray(1)
            var read = 0
            while (read < MAX_HEADER_BYTES) {
                val n = input.read(b)
                if (n < 0) break
                head.write(b, 0, n)
                read++
                val s = head.toString("ISO-8859-1")
                if (s.endsWith("\r\n\r\n")) break
            }
            if (read == 0) return null
            val text = head.toString("ISO-8859-1")
            val lines = text.split("\r\n")
            val status = lines.firstOrNull { it.isNotBlank() } ?: return null
            val contentLength = lines.drop(1)
                .firstOrNull { it.regionMatches(0, "Content-Length:", 0, 15, ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull()
                ?.coerceIn(0, MAX_BODY_BYTES)
                ?: 0
            var consumed = 0
            if (contentLength > 0) {
                val skipBuf = ByteArray(minOf(contentLength, 1024))
                while (consumed < contentLength) {
                    val toRead = minOf(skipBuf.size, contentLength - consumed)
                    val n = input.read(skipBuf, 0, toRead)
                    if (n < 0) break
                    consumed += n
                }
            }
            HttpReply(status, consumed)
        } catch (t: Throwable) {
            null // timeout or reset before any status line: tolerated, logged by caller
        }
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
        private const val LATENCY_MS = 90
        private const val USER_AGENT_VERSION = "220.68"
        private const val USER_AGENT = "AirPlay/$USER_AGENT_VERSION"

        /** fpsInfo names, verbatim from the spec's captured iPad request. */
        internal val FPS_INFO_NAMES = listOf("SubS", "B4En", "EnDp", "IdEn", "IdDp", "EQDp", "QueF", "Sent")

        /** timestampInfo names, verbatim from the spec's captured iPad request. */
        internal val TIMESTAMP_INFO_NAMES =
            listOf("SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc", "QueFr", "SndFr")

        /**
         * Sender device ID: a stable locally-administered unicast MAC (first
         * byte 0x02), generated once per app run - a sender identifier, not a
         * secret. Published as 12 lowercase hex chars / an unsigned 48-bit int.
         */
        internal val deviceIdHex: String by lazy {
            val rnd = SecureRandom()
            val mac = ByteArray(6)
            rnd.nextBytes(mac)
            mac[0] = 0x02 // locally administered, unicast
            mac.joinToString("") { "%02x".format(it) }
        }

        internal fun deviceIdLong(): Long =
            deviceIdHex.chunked(2).fold(0L) { acc, h -> (acc shl 8) or h.toLong(16) }

        private val sessionCounter = AtomicLong(System.currentTimeMillis() / 1000L)

        /** Session id: negative, int32-sized, like the spec example (-808788724). */
        internal fun newSessionId(): Long = -(sessionCounter.incrementAndGet() and 0x7FFFFFFFL)
    }
}
