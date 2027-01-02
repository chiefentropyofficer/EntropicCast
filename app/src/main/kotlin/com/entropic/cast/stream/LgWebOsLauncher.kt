package com.entropic.cast.stream

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin LG webOS SSAP client (`wss://<host>:3001` with automatic `ws://<host>:3000` fallback)
 * covering ALL LG Smart TVs from 2015–2026.
 *
 * Uses LG's official LAN Second Screen Gateway pairing:
 *  - Sends `register` handshake with `LAUNCH` / `LAUNCH_WEBAPP` / `CLOSE` permissions.
 *  - First connection pops LG's native "Accept" prompt; returned `client-key` is persisted in
 *    [com.entropic.cast.conduit.SinkGlovebox] for silent subsequent launches.
 *  - Opens LG's native Web Browser directly to EntropicDirect (`ssap://system.launcher/open`)
 *    for ~60–120 ms zero-buffer Canvas mirroring.
 */
object LgWebOsLauncher {
    const val PORT_WSS: Int = 3001
    const val PORT_WS: Int = 3000

    /** R7-LM2: cap for a reassembled WS text message (per-frame cap is 256 KiB). */
    private const val MAX_WS_MESSAGE_BYTES = 1_048_576

    data class WebOsResult(
        val ok: Boolean,
        val clientKey: String = "",
        val detail: String = "",
        val usedTls: Boolean = true
    )

    private val rng = SecureRandom()

    /** Builds the standard LG webOS SSAP `register` JSON message (optionally supplying cached [clientKey]). */
    fun buildRegisterJson(clientKey: String = ""): String {
        val keyField = if (clientKey.isNotBlank()) {
            """"client-key":"${escapeJson(clientKey)}","""
        } else ""
        return """{"type":"register","id":"reg_0","payload":{${keyField}"forcePairing":false,"pairingType":"PROMPT","manifest":{"manifestVersion":1,"appVersion":"1.0","signed":{"created":"20260101","appId":"com.entropic.cast","vendorId":"com.entropic","localizedAppNames":{"":"EntropicCast"},"localizedVendorNames":{"":"Entropic"},"permissions":["LAUNCH","LAUNCH_WEBAPP","CLOSE","CONTROL_POWER","READ_RUNNING_APPS"]},"permissions":["LAUNCH","LAUNCH_WEBAPP","CLOSE","CONTROL_POWER","READ_RUNNING_APPS"]}}}"""
    }

    /** Builds the SSAP request opening LG webOS's native Web Browser directly at [targetUrl]. */
    fun buildOpenBrowserJson(targetUrl: String, reqId: String = "open_1"): String =
        """{"id":"$reqId","type":"request","uri":"ssap://system.launcher/open","payload":{"target":"${escapeJson(targetUrl)}"}}"""

    /** Builds the SSAP request closing the foreground web browser cleanly. */
    fun buildCloseBrowserJson(reqId: String = "close_1"): String =
        """{"id":"$reqId","type":"request","uri":"ssap://system.launcher/close","payload":{"id":"com.webos.app.browser"}}"""

    fun launchBrowser(
        host: String,
        castUrl: String,
        savedClientKey: String = "",
        preferTls: Boolean = true,
        isStillValid: () -> Boolean = { true },
        onClientKeyReceived: (String) -> Unit = {},
        onLog: (ProbeLogEntry) -> Unit = {}
    ): WebOsResult {
        val connId = SessionTimeline.nextConnId()
        val portsToTry = if (preferTls) listOf(PORT_WSS to true, PORT_WS to false) else listOf(PORT_WS to false, PORT_WSS to true)
        var lastErr = "LG webOS SSAP unreachable"
        for ((port, tls) in portsToTry) {
            if (!isStillValid()) return WebOsResult(false, savedClientKey, "Cancelled", tls)
            val res = attemptOpen(host, port, tls, castUrl, savedClientKey, isStillValid, onClientKeyReceived, onLog, connId)
            if (res.ok) return res
            lastErr = res.detail
            // If user explicitly denied pairing, don't immediately re-prompt on the second port
            if (res.detail.contains("denied", ignoreCase = true) || res.detail.contains("rejected", ignoreCase = true)) {
                return res
            }
        }
        return WebOsResult(false, savedClientKey, lastErr)
    }

    fun closeBrowser(
        host: String,
        savedClientKey: String,
        preferTls: Boolean = true,
        onLog: (ProbeLogEntry) -> Unit = {}
    ) {
        if (savedClientKey.isBlank()) return
        val port = if (preferTls) PORT_WSS else PORT_WS
        val connId = SessionTimeline.nextConnId()
        runCatching {
            openSocket(host, port, preferTls, 2_500).use { sock ->
                sock.soTimeout = 2_000
                val input = BufferedInputStream(sock.getInputStream(), 4096)
                val out = sock.getOutputStream()
                if (!performWsHandshake(host, port, input, out)) return
                writeMaskedText(out, buildRegisterJson(savedClientKey))
                val deadline = System.currentTimeMillis() + 2_500L
                while (System.currentTimeMillis() < deadline) {
                    val txt = try {
                        readNextTextFrame(input, out)
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    } ?: break
                    val type = runCatching { org.json.JSONObject(txt).optString("type") }.getOrDefault("")
                    if (type == "registered") {
                        writeMaskedText(out, buildCloseBrowserJson())
                        SessionTimeline.tx("WEBOS_SSAP", "Sent browser close to $host:$port", connId)
                        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "WEBOS", "Sent clean browser close to LG webOS TV"))
                        runCatching { Thread.sleep(120L) }
                        break
                    }
                }
            }
        }
    }

    private fun attemptOpen(
        host: String,
        port: Int,
        useTls: Boolean,
        castUrl: String,
        savedKey: String,
        isStillValid: () -> Boolean,
        onClientKeyReceived: (String) -> Unit,
        onLog: (ProbeLogEntry) -> Unit,
        connId: Int
    ): WebOsResult {
        val scheme = if (useTls) "wss" else "ws"
        SessionTimeline.tx("WEBOS_SSAP", "Connecting $scheme://$host:$port (hasKey=${savedKey.isNotBlank()}) url=$castUrl", connId)
        return try {
            openSocket(host, port, useTls, 3_500).use { sock ->
                sock.soTimeout = 1_500
                val input = BufferedInputStream(sock.getInputStream(), 8192)
                val out = sock.getOutputStream()
                if (!performWsHandshake(host, port, input, out)) {
                    val msg = "LG webOS WS handshake failed on :$port"
                    SessionTimeline.err("WEBOS_SSAP", msg, connId = connId)
                    return WebOsResult(false, savedKey, msg, useTls)
                }
                writeMaskedText(out, buildRegisterJson(savedKey))
                if (savedKey.isBlank()) {
                    onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "WEBOS", "Accept the 'EntropicCast' pairing prompt on your LG TV..."))
                }
                var registered = false
                var learnedKey = savedKey
                val deadline = System.currentTimeMillis() + if (savedKey.isBlank()) 25_000L else 6_000L
                while (System.currentTimeMillis() < deadline && isStillValid()) {
                    val txt = try {
                        readNextTextFrame(input, out) ?: break
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    SessionTimeline.rx("WEBOS_SSAP", txt.take(300), connId)
                    val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                    val type = obj.optString("type", "")
                    if (type == "registered") {
                        val k = obj.optJSONObject("payload")?.optString("client-key", "").orEmpty()
                        if (k.isNotBlank()) {
                            learnedKey = k
                            onClientKeyReceived(k)
                        }
                        registered = true
                        break
                    } else if (type == "error") {
                        val err = obj.optString("error", "pairing rejected")
                        val msg = "LG webOS rejected pairing: $err"
                        SessionTimeline.err("WEBOS_SSAP", msg, connId = connId)
                        return WebOsResult(false, learnedKey, msg, useTls)
                    }
                }
                if (!registered) {
                    val msg = "Timed out waiting for LG webOS Allow prompt on :$port"
                    SessionTimeline.err("WEBOS_SSAP", msg, connId = connId)
                    return WebOsResult(false, learnedKey, msg, useTls)
                }
                writeMaskedText(out, buildOpenBrowserJson(castUrl))
                SessionTimeline.tx("WEBOS_SSAP", "Sent ssap://system.launcher/open -> $castUrl", connId)
                // Read response briefly so TV commits the launch before socket closes
                val respDeadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < respDeadline && isStillValid()) {
                    val txt = try {
                        readNextTextFrame(input, out) ?: break
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    SessionTimeline.rx("WEBOS_SSAP", txt.take(300), connId)
                    if (txt.contains("\"open_1\"")) break
                }
                val msg = "LG webOS Browser launched -> $castUrl ($scheme:$port)"
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "WEBOS", msg))
                WebOsResult(true, learnedKey, msg, useTls)
            }
        } catch (t: Throwable) {
            val msg = "LG webOS $scheme://$host:$port error: ${t.javaClass.simpleName}: ${t.message}"
            SessionTimeline.err("WEBOS_SSAP", msg, t, connId)
            WebOsResult(false, savedKey, msg, useTls)
        }
    }

    private fun openSocket(host: String, port: Int, useTls: Boolean, timeoutMs: Int): Socket {
        val raw = Socket()
        raw.connect(InetSocketAddress(host, port), timeoutMs)
        raw.soTimeout = timeoutMs
        raw.tcpNoDelay = true
        if (!useTls) return raw
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(TrustAllLgCert), SecureRandom())
        val ssl = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        ssl.soTimeout = timeoutMs
        return try {
            ssl.startHandshake()
            ssl
        } catch (t: Throwable) {
            // R6: a failed TLS handshake must close the wrapped raw socket too —
            // throwing here without closing leaked the already-connected fd (the
            // LG :3001 TLS-first / :3000 plain fallback hits this on every launch
            // against plain-only TVs).
            runCatching { ssl.close() }
            runCatching { raw.close() }
            throw t
        }
    }

    private fun performWsHandshake(host: String, port: Int, input: InputStream, out: OutputStream): Boolean {
        val nonce = ByteArray(16).also { rng.nextBytes(it) }
        val key = Base64.getEncoder().encodeToString(nonce)
        val req = "GET / HTTP/1.1\r\n" +
            "Host: ${com.entropic.cast.probe.NetworkDiscovery.hostHeader(host, port)}\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()
        val statusLine = readAsciiLine(input) ?: return false
        var acceptHeader: String? = null
        var sawBlank = false
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) {
                sawBlank = true
                break
            }
            if (line.startsWith("Sec-WebSocket-Accept:", ignoreCase = true)) {
                acceptHeader = line.substringAfter(':').trim()
            }
        }
        if (!sawBlank) return false
        // Low-12: exact `HTTP/x.y 101` status parse (token split + int parse — not a
        // "101" substring) and RFC 6455 §4.2.2 Sec-WebSocket-Accept verification
        // (base64(SHA1(clientKey + magic GUID))); abort on mismatch.
        if (!WebSocketServerUtil.isHttp101StatusLine(statusLine)) return false
        return acceptHeader != null && acceptHeader == WebSocketServerUtil.computeAcceptKey(key)
    }

    private fun readNextTextFrame(input: InputStream, out: OutputStream): String? {
        // R6: reassemble fragmented text messages (RFC 6455 §5.4) — the old reader
        // returned the first TEXT frame's payload regardless of FIN, so a TV that
        // split its SSAP `registered` reply across frames yielded partial JSON and
        // the pairing timed out. Control frames stay answered between fragments.
        // R7-LM2: the REASSEMBLED message is capped — each frame is bounded
        // (maxPayloadBytes) but endless CONTINUATION fragments would otherwise grow
        // the buffer without limit (these TVs sit on untrusted hotel/venue LANs by
        // design; the repo's own hardening standard bounds every read).
        var pending: java.io.ByteArrayOutputStream? = null
        var pendingBytes = 0
        while (true) {
            val frame = try {
                WebSocketServerUtil.readFrame(input, maxPayloadBytes = 262_144, requireMasked = false) ?: return null
            } catch (_: EOFException) {
                return null
            }
            when (frame.opcode) {
                WebSocketServerUtil.OPCODE_PING -> writeMaskedFrame(out, WebSocketServerUtil.OPCODE_PONG, frame.payload)
                WebSocketServerUtil.OPCODE_CLOSE -> return null
                WebSocketServerUtil.OPCODE_TEXT -> {
                    if (pending != null) return null // new data frame before continuation finished: protocol violation
                    if (frame.fin) return String(frame.payload, Charsets.UTF_8)
                    pending = java.io.ByteArrayOutputStream(frame.payload.size).apply { write(frame.payload) }
                    pendingBytes = frame.payload.size
                }
                WebSocketServerUtil.OPCODE_CONTINUATION -> {
                    val buf = pending ?: return null // stray continuation: protocol violation
                    pendingBytes += frame.payload.size
                    if (pendingBytes > MAX_WS_MESSAGE_BYTES) return null // unbounded reassembly: protocol violation
                    buf.write(frame.payload)
                    if (frame.fin) return buf.toString("UTF-8")
                }
            }
        }
    }

    private fun writeMaskedText(out: OutputStream, text: String) {
        writeMaskedFrame(out, WebSocketServerUtil.OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    private fun writeMaskedFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4).also { rng.nextBytes(it) }
        val len = payload.size
        val hdrSize = when {
            len <= 125 -> 2 + 4
            len <= 65535 -> 4 + 4
            else -> 10 + 4
        }
        val frame = ByteArray(hdrSize + len)
        frame[0] = (0x80 or (opcode and 0x0F)).toByte()
        var pos = 2
        when {
            len <= 125 -> frame[1] = (0x80 or len).toByte()
            len <= 65535 -> {
                frame[1] = (0x80 or 126).toByte()
                frame[2] = ((len ushr 8) and 0xFF).toByte()
                frame[3] = (len and 0xFF).toByte()
                pos = 4
            }
            else -> {
                frame[1] = (0x80 or 127).toByte()
                val l = len.toLong()
                for (i in 0 until 8) frame[2 + i] = ((l ushr (56 - i * 8)) and 0xFF).toByte()
                pos = 10
            }
        }
        System.arraycopy(mask, 0, frame, pos, 4)
        pos += 4
        for (i in 0 until len) {
            frame[pos + i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        out.write(frame)
        out.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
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

    private fun escapeJson(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }

    private object TrustAllLgCert : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
