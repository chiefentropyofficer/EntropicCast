package com.entropic.cast.stream

import android.util.Base64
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
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin RFC 6455 client for Samsung Tizen TVs (`wss://<ip>:8002` / `ws://<ip>:8001`).
 *
 * Uses Samsung's official user-approved LAN remote control protocol:
 *  - First connection pops Samsung's native "Allow EntropicCast?" prompt on the TV screen.
 *  - When accepted, the TV returns `ms.channel.connect` with a reusable `data.token` persisted in
 *    [com.entropic.cast.conduit.SinkGlovebox] so subsequent casts launch silently in <300 ms.
 *  - Launches `org.tizen.browser` directly to `http://<phone-ip>:8088/cast` for ~200 ms MSE mirroring,
 *    bypassing Tizen's hardcoded 4.4s DLNA AVPlay buffer floor.
 */
object SamsungTizenLauncher {

    /** R7-LM2: cap for a reassembled WS text message (per-frame cap is 256 KiB). */
    private const val MAX_WS_MESSAGE_BYTES = 1_048_576

    data class LaunchResult(
        val ok: Boolean,
        val token: String = "",
        val detail: String = ""
    )

    private val rng = SecureRandom()

    fun launchBrowser(
        host: String,
        castUrl: String,
        useTls8002: Boolean = true,
        savedToken: String = "",
        isStillValid: () -> Boolean = { true },
        onTokenReceived: (String) -> Unit = {},
        onLog: (ProbeLogEntry) -> Unit = {}
    ): LaunchResult {
        val connId = SessionTimeline.nextConnId()
        val first = attemptLaunch(
            host = host,
            castUrl = castUrl,
            useTls8002 = useTls8002,
            token = savedToken,
            isStillValid = isStillValid,
            onTokenReceived = onTokenReceived,
            onLog = onLog,
            connId = connId
        )
        // If a stored token was rejected (e.g. TV reset paired devices), retry cleanly once without token
        if (!first.ok && savedToken.isNotBlank() && first.detail.contains("unauthorized", ignoreCase = true) && isStillValid()) {
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "TIZEN_WS", "Saved TV token rejected — requesting fresh Allow prompt on TV"))
            return attemptLaunch(
                host = host,
                castUrl = castUrl,
                useTls8002 = useTls8002,
                token = "",
                isStillValid = isStillValid,
                onTokenReceived = onTokenReceived,
                onLog = onLog,
                connId = connId
            )
        }
        return first
    }

    fun closeBrowser(
        host: String,
        useTls8002: Boolean = true,
        savedToken: String = "",
        onLog: (ProbeLogEntry) -> Unit = {}
    ) {
        // Avoid popping a fresh "Allow" prompt on the TV just to close the browser
        if (useTls8002 && savedToken.isBlank()) return
        val port = if (useTls8002) 8002 else 8001
        val connId = SessionTimeline.nextConnId()
        runCatching {
            openSocket(host, port, useTls8002, connectTimeoutMs = 2000).use { sock ->
                sock.soTimeout = 1500
                val input = BufferedInputStream(sock.getInputStream(), 4096)
                val out = sock.getOutputStream()
                if (!performWsHandshake(host, port, savedToken, input, out)) return
                val deadline = System.currentTimeMillis() + 1800L
                var connected = false
                var pendingText: java.io.ByteArrayOutputStream? = null
                // R7-LM2: cap the REASSEMBLED message — frames are individually bounded
                // but endless CONTINUATION fragments must not grow the buffer without limit.
                var pendingTextBytes = 0
                while (System.currentTimeMillis() < deadline) {
                    val frame = try {
                        WebSocketServerUtil.readFrame(input, maxPayloadBytes = 262_144, requireMasked = false) ?: break
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: EOFException) {
                        break
                    }
                    if (frame.opcode == WebSocketServerUtil.OPCODE_PING) {
                        writeMaskedFrame(out, WebSocketServerUtil.OPCODE_PONG, frame.payload)
                    } else if (frame.opcode == WebSocketServerUtil.OPCODE_TEXT || frame.opcode == WebSocketServerUtil.OPCODE_CONTINUATION) {
                        // R6: reassemble fragmented text messages (RFC 6455 §5.4) — the
                        // old reader matched on the first TEXT fragment only.
                        if (frame.opcode == WebSocketServerUtil.OPCODE_TEXT) {
                            if (pendingText != null) break // RFC 6455 §5.4: interleaved TEXT frame
                            pendingText = java.io.ByteArrayOutputStream(frame.payload.size).apply { write(frame.payload) }
                            pendingTextBytes = frame.payload.size
                        } else {
                            if (pendingText == null) continue
                            pendingTextBytes += frame.payload.size
                            if (pendingTextBytes > MAX_WS_MESSAGE_BYTES) break // protocol violation
                            pendingText.write(frame.payload)
                        }
                        if (frame.fin) {
                            val txt = pendingText!!.toString("UTF-8")
                            pendingText = null
                            if (txt.contains("ms.channel.connect")) {
                                connected = true
                                break
                            }
                            if (txt.contains("ms.channel.unauthorized")) break
                        }
                    } else if (frame.opcode == WebSocketServerUtil.OPCODE_CLOSE) {
                        break
                    }
                }
                if (connected) {
                    val exitCmd = """{"method":"ms.remote.control","params":{"Cmd":"Click","DataOfCmd":"KEY_EXIT","Option":"false","TypeOfRemote":"SendRemoteKey"}}"""
                    writeMaskedFrame(out, WebSocketServerUtil.OPCODE_TEXT, exitCmd.toByteArray(Charsets.UTF_8))
                    SessionTimeline.tx("TIZEN_WS", "Sent KEY_EXIT to $host:$port", connId)
                    onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "TIZEN_WS", "Sent clean browser exit (KEY_EXIT) to $host"))
                    runCatching { Thread.sleep(120L) }
                }
            }
        }
    }

    private fun attemptLaunch(
        host: String,
        castUrl: String,
        useTls8002: Boolean,
        token: String,
        isStillValid: () -> Boolean,
        onTokenReceived: (String) -> Unit,
        onLog: (ProbeLogEntry) -> Unit,
        connId: Int
    ): LaunchResult {
        val port = if (useTls8002) 8002 else 8001
        val scheme = if (useTls8002) "wss" else "ws"
        SessionTimeline.tx("TIZEN_WS", "Connecting $scheme://$host:$port (hasToken=${token.isNotBlank()}) url=$castUrl", connId)
        onLog(
            ProbeLogEntry(
                System.currentTimeMillis(),
                ProbeLevel.STEP,
                "TIZEN_WS",
                if (token.isBlank()) {
                    "Connecting Samsung remote ($scheme://$host:$port) — tap 'Allow' on your TV remote if prompted"
                } else {
                    "Connecting paired Samsung remote ($scheme://$host:$port)..."
                }
            )
        )

        return try {
            openSocket(host, port, useTls8002, connectTimeoutMs = 3500).use { sock ->
                sock.soTimeout = 500
                val input = BufferedInputStream(sock.getInputStream(), 4096)
                val out = sock.getOutputStream()

                if (!performWsHandshake(host, port, token, input, out)) {
                    SessionTimeline.err("TIZEN_WS", "HTTP 101 WebSocket upgrade failed on $host:$port", connId = connId)
                    return LaunchResult(false, detail = "Tizen WebSocket upgrade rejected on $host:$port")
                }

                // Wait up to 25s for ms.channel.connect so user has time to press "Allow" on first pair
                val connectDeadline = System.currentTimeMillis() + if (token.isBlank()) 25_000L else 8_000L
                var connected = false
                var receivedToken = token
                var unauthorized = false

                var pendingText: java.io.ByteArrayOutputStream? = null
                // R7-LM2: same reassembled-message cap as the KEY_EXIT loop above.
                var pendingTextBytes = 0
                while (System.currentTimeMillis() < connectDeadline && isStillValid()) {
                    val frame = try {
                        WebSocketServerUtil.readFrame(input, maxPayloadBytes = 262_144, requireMasked = false) ?: break
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: EOFException) {
                        break
                    }
                    when (frame.opcode) {
                        WebSocketServerUtil.OPCODE_PING -> {
                            writeMaskedFrame(out, WebSocketServerUtil.OPCODE_PONG, frame.payload)
                        }
                        WebSocketServerUtil.OPCODE_CLOSE -> {
                            SessionTimeline.rx("TIZEN_WS", "TV closed remote channel before connect", connId)
                            break
                        }
                        WebSocketServerUtil.OPCODE_TEXT, WebSocketServerUtil.OPCODE_CONTINUATION -> {
                            // R6: reassemble fragmented text messages (RFC 6455 §5.4) —
                            // the old reader parsed the first TEXT fragment only, so a
                            // TV that split its ms.channel.connect reply yielded partial
                            // JSON and the pairing timed out.
                            if (frame.opcode == WebSocketServerUtil.OPCODE_TEXT) {
                                if (pendingText != null) {
                                    SessionTimeline.rx("TIZEN_WS", "interleaved TEXT frame during fragmentation — closing channel", connId)
                                    break
                                }
                                pendingText = java.io.ByteArrayOutputStream(frame.payload.size).apply { write(frame.payload) }
                                pendingTextBytes = frame.payload.size
                            } else {
                                if (pendingText == null) continue
                                pendingTextBytes += frame.payload.size
                                if (pendingTextBytes > MAX_WS_MESSAGE_BYTES) {
                                    SessionTimeline.rx("TIZEN_WS", "reassembled message exceeded ${MAX_WS_MESSAGE_BYTES}B — closing channel", connId)
                                    break
                                }
                                pendingText.write(frame.payload)
                            }
                            if (!frame.fin) continue
                            val txt = pendingText!!.toString("UTF-8")
                            pendingText = null
                            SessionTimeline.rx("TIZEN_WS", txt.take(400), connId)
                            val json = runCatching { JSONObject(txt) }.getOrNull()
                            val event = json?.optString("event", "").orEmpty()
                            if (event == "ms.channel.connect") {
                                connected = true
                                val tok = json?.optJSONObject("data")?.optString("token", "").orEmpty()
                                if (tok.isNotBlank()) {
                                    receivedToken = tok
                                    onTokenReceived(tok)
                                }
                                break
                            } else if (event == "ms.channel.unauthorized") {
                                unauthorized = true
                                onLog(
                                    ProbeLogEntry(
                                        System.currentTimeMillis(),
                                        ProbeLevel.WARN,
                                        "TIZEN_WS",
                                        "TV reported unauthorized — accept 'Allow' on Samsung TV (or open $castUrl in TV Browser)"
                                    )
                                )
                                break
                            } else if (event == "ms.channel.timeOut") {
                                unauthorized = true
                                break
                            }
                        }
                    }
                }

                if (!isStillValid()) {
                    return LaunchResult(false, detail = "Browser Mirror launch cancelled")
                }
                if (!connected) {
                    val reason = if (unauthorized) {
                        "TV remote unauthorized — tap 'Allow' on Samsung TV (manual fallback URL: $castUrl)"
                    } else {
                        "TV did not confirm remote connection (accept 'Allow' on Samsung TV, or open $castUrl in TV Browser)"
                    }
                    SessionTimeline.state("TIZEN_WS", "FAIL: $reason", connId)
                    return LaunchResult(false, detail = reason)
                }

                // Launch Samsung's stock browser (org.tizen.browser) directly to our low-latency MSE receiver page
                val launchPayload = JSONObject().apply {
                    put("method", "ms.channel.emit")
                    put("params", JSONObject().apply {
                        put("event", "ed.apps.launch")
                        put("to", "host")
                        put("data", JSONObject().apply {
                            put("appId", "org.tizen.browser")
                            put("action_type", "NATIVE_LAUNCH")
                            put("metaTag", castUrl)
                        })
                    })
                }.toString()
                writeMaskedFrame(out, WebSocketServerUtil.OPCODE_TEXT, launchPayload.toByteArray(Charsets.UTF_8))
                SessionTimeline.tx("TIZEN_WS", "ed.apps.launch NATIVE_LAUNCH org.tizen.browser -> $castUrl", connId)
                onLog(
                    ProbeLogEntry(
                        System.currentTimeMillis(),
                        ProbeLevel.OK,
                        "TIZEN_WS",
                        "Launched Samsung Browser -> $castUrl (token=${if (receivedToken.isNotBlank()) "saved" else "none"})"
                    )
                )

                // Listen briefly for launch ack or error; fall back to DEEP_LINK if NATIVE_LAUNCH returns ms.error
                val ackDeadline = System.currentTimeMillis() + 1_500L
                var retryDeepLink = false
                var ackPending: java.io.ByteArrayOutputStream? = null
                while (System.currentTimeMillis() < ackDeadline && isStillValid()) {
                    val frame = try {
                        WebSocketServerUtil.readFrame(input, maxPayloadBytes = 262_144, requireMasked = false) ?: break
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Throwable) {
                        break
                    }
                    when (frame.opcode) {
                        WebSocketServerUtil.OPCODE_PING -> {
                            runCatching { writeMaskedFrame(out, WebSocketServerUtil.OPCODE_PONG, frame.payload) }
                        }
                        WebSocketServerUtil.OPCODE_CLOSE -> break
                        WebSocketServerUtil.OPCODE_TEXT -> {
                            if (ackPending != null) break
                            val txt = if (frame.fin) {
                                String(frame.payload, Charsets.UTF_8)
                            } else {
                                if (frame.payload.size > MAX_WS_MESSAGE_BYTES) break
                                ackPending = java.io.ByteArrayOutputStream(frame.payload.size).apply { write(frame.payload) }
                                continue
                            }
                            SessionTimeline.rx("TIZEN_WS", txt.take(400), connId)
                            if (txt.contains("ms.error", ignoreCase = true) || txt.contains("\"error\"", ignoreCase = true)) {
                                retryDeepLink = true
                                break
                            }
                        }
                        WebSocketServerUtil.OPCODE_CONTINUATION -> {
                            val buf = ackPending ?: break
                            if (buf.size() + frame.payload.size > MAX_WS_MESSAGE_BYTES) break
                            buf.write(frame.payload)
                            if (frame.fin) {
                                val txt = buf.toString("UTF-8")
                                ackPending = null
                                SessionTimeline.rx("TIZEN_WS", txt.take(400), connId)
                                if (txt.contains("ms.error", ignoreCase = true) || txt.contains("\"error\"", ignoreCase = true)) {
                                    retryDeepLink = true
                                    break
                                }
                            }
                        }
                    }
                }

                if (retryDeepLink && isStillValid()) {
                    val deepPayload = JSONObject().apply {
                        put("method", "ms.channel.emit")
                        put("params", JSONObject().apply {
                            put("event", "ed.apps.launch")
                            put("to", "host")
                            put("data", JSONObject().apply {
                                put("appId", "org.tizen.browser")
                                put("action_type", "DEEP_LINK")
                                put("metaTag", castUrl)
                            })
                        })
                    }.toString()
                    writeMaskedFrame(out, WebSocketServerUtil.OPCODE_TEXT, deepPayload.toByteArray(Charsets.UTF_8))
                    SessionTimeline.tx("TIZEN_WS", "Fallback ed.apps.launch DEEP_LINK org.tizen.browser -> $castUrl", connId)
                    runCatching { Thread.sleep(250L) }
                }

                LaunchResult(
                    ok = true,
                    token = receivedToken,
                    detail = "Samsung Browser Mirror active ($castUrl)"
                )
            }
        } catch (t: Throwable) {
            val msg = "Samsung Tizen remote error ($scheme://$host:$port): ${t.message ?: t.javaClass.simpleName}"
            SessionTimeline.err("TIZEN_WS", msg, t, connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "TIZEN_WS", "$msg (fallback URL: $castUrl)"))
            LaunchResult(false, detail = msg)
        }
    }

    private fun openSocket(host: String, port: Int, useTls: Boolean, connectTimeoutMs: Int): Socket {
        if (!useTls) {
            return Socket().apply {
                connect(InetSocketAddress(host, port), connectTimeoutMs)
                tcpNoDelay = true
            }
        }
        // Samsung LAN TVs on :8002 serve a self-signed certificate; trust LAN TV cert cleanly
        val trustAll = arrayOf<javax.net.ssl.TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val sslCtx = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        val raw = Socket().apply {
            connect(InetSocketAddress(host, port), connectTimeoutMs)
            tcpNoDelay = true
        }
        val ssl = sslCtx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        ssl.soTimeout = connectTimeoutMs
        return try {
            ssl.startHandshake()
            ssl
        } catch (t: Throwable) {
            // R6: a failed TLS handshake must close the wrapped raw socket too — the
            // Samsung :8002 TLS / :8001 plain fallback hits this on every launch
            // against plain-only TVs, leaking the already-connected fd.
            runCatching { ssl.close() }
            runCatching { raw.close() }
            throw t
        }
    }

    private fun performWsHandshake(
        host: String,
        port: Int,
        token: String,
        input: InputStream,
        out: OutputStream
    ): Boolean {
        val nameB64 = Base64.encodeToString("EntropicCast".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
        val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        // Low-11: percent-encode the pairing token — a raw '+', '&', '%', or space in the
        // token would corrupt the query string and trigger spurious unauthorized retries.
        val tokenParam = if (token.isNotBlank()) "&token=" + java.net.URLEncoder.encode(token, "UTF-8") else ""
        val path = "/api/v2/channels/samsung.remote.control?name=$nameB64$tokenParam"
        val req = "GET $path HTTP/1.1\r\n" +
            "Host: ${com.entropic.cast.probe.NetworkDiscovery.hostHeader(host, port)}\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $wsKey\r\n" +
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
        return acceptHeader != null && acceptHeader == WebSocketServerUtil.computeAcceptKey(wsKey)
    }

    /** Writes a masked RFC 6455 client -> server frame (mandatory per RFC 6455 §5.1). */
    private fun writeMaskedFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val len = payload.size
        val mask = ByteArray(4).also { rng.nextBytes(it) }
        val hdr = when {
            len <= 125 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                (0x80 or len).toByte()
            )
            len <= 65535 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                (0x80 or 126).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> {
                val l = len.toLong()
                byteArrayOf(
                    (0x80 or (opcode and 0x0F)).toByte(),
                    (0x80 or 127).toByte(),
                    ((l ushr 56) and 0xFF).toByte(),
                    ((l ushr 48) and 0xFF).toByte(),
                    ((l ushr 40) and 0xFF).toByte(),
                    ((l ushr 32) and 0xFF).toByte(),
                    ((l ushr 24) and 0xFF).toByte(),
                    ((l ushr 16) and 0xFF).toByte(),
                    ((l ushr 8) and 0xFF).toByte(),
                    (l and 0xFF).toByte()
                )
            }
        }
        val masked = ByteArray(len)
        for (i in 0 until len) {
            masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        out.write(hdr)
        out.write(mask)
        if (len > 0) out.write(masked)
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
}
