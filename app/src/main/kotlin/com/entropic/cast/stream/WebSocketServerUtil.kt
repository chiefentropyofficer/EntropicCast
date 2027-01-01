package com.entropic.cast.stream

import android.util.Base64
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Minimal pure-Kotlin RFC 6455 WebSocket server-side framing helper.
 * Handles handshake upgrade (`101 Switching Protocols`), unmasked server->client
 * text/binary/pong/close frames, and masked client->server frame decoding.
 */
object WebSocketServerUtil {

    private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private val STATUS_LINE_WS_RX = Regex("\\s+")

    const val OPCODE_CONTINUATION = 0x0
    const val OPCODE_TEXT = 0x1
    const val OPCODE_BINARY = 0x2
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA

    data class Frame(val opcode: Int, val payload: ByteArray, val fin: Boolean)

    fun computeAcceptKey(secWebSocketKey: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest((secWebSocketKey.trim() + WS_MAGIC_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(sha1, Base64.NO_WRAP)
    }

    /**
     * Parses an HTTP status line and returns true only for an exact `HTTP/x.y 101`
     * switching-protocols status: token split + integer parse of both the version digits
     * and the status code — never a `"101"` substring match (Low-12).
     */
    fun isHttp101StatusLine(statusLine: String): Boolean {
        val parts = statusLine.trim().split(STATUS_LINE_WS_RX)
        if (parts.size < 2) return false
        val version = parts[0]
        if (!version.startsWith("HTTP/")) return false
        val verDigits = version.substringAfter("HTTP/").split('.')
        if (verDigits.size != 2) return false
        val major = verDigits[0].toIntOrNull() ?: return false
        val minor = verDigits[1].toIntOrNull() ?: return false
        if (major < 1 || minor < 0) return false
        return parts[1].toIntOrNull() == 101
    }

    fun writeHandshakeResponse(out: OutputStream, secWebSocketKey: String) {
        val accept = computeAcceptKey(secWebSocketKey)
        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    fun writeTextFrame(out: OutputStream, text: String) {
        writeServerFrame(out, OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    fun writeBinaryFrame(out: OutputStream, payload: ByteArray) {
        writeServerFrame(out, OPCODE_BINARY, payload)
    }

    fun writePongFrame(out: OutputStream, payload: ByteArray = ByteArray(0)) {
        writeServerFrame(out, OPCODE_PONG, payload.copyOf(minOf(payload.size, 125)))
    }

    fun writeCloseFrame(out: OutputStream) {
        writeServerFrame(out, OPCODE_CLOSE, ByteArray(0))
    }

    /** Writes a close frame carrying a status code (RFC 6455 §7.4.1) plus optional UTF-8 reason. */
    fun writeCloseFrame(out: OutputStream, status: Int, reason: String) {
        var reasonBytes = reason.toByteArray(Charsets.UTF_8)
        // Control frames cap at 125 payload bytes: 2-byte status + at most 123 reason bytes.
        if (reasonBytes.size > 123) {
            // Truncate on a UTF-8 character boundary (RFC 6455 §5.6: the reason must be
            // valid UTF-8): strip any trailing continuation bytes (10xxxxxx) and then the
            // orphaned leading byte of the split sequence.
            reasonBytes = reasonBytes.copyOf(123)
            while (reasonBytes.isNotEmpty() && (reasonBytes[reasonBytes.size - 1].toInt() and 0xC0) == 0x80) {
                reasonBytes = reasonBytes.copyOf(reasonBytes.size - 1)
            }
            if (reasonBytes.isNotEmpty() && (reasonBytes[reasonBytes.size - 1].toInt() and 0xC0) == 0xC0) {
                reasonBytes = reasonBytes.copyOf(reasonBytes.size - 1)
            }
        }
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((status shr 8) and 0xFF).toByte()
        payload[1] = (status and 0xFF).toByte()
        if (reasonBytes.isNotEmpty()) System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        writeServerFrame(out, OPCODE_CLOSE, payload)
    }

    /** Writes a single unmasked server -> client RFC 6455 frame. */
    fun writeServerFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val len = payload.size
        val header = when {
            len <= 125 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                len.toByte()
            )
            len <= 65535 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                126.toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> {
                val l = len.toLong()
                byteArrayOf(
                    (0x80 or (opcode and 0x0F)).toByte(),
                    127.toByte(),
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
        out.write(header)
        if (len > 0) out.write(payload)
        out.flush()
    }

    /**
     * Reads one RFC 6455 frame from [input]. Returns null on clean EOF.
     * Caps incoming payload at [maxPayloadBytes] (1 MB default) to prevent OOM.
     *
     * [requireMasked] selects the direction: this helper is used BOTH as a server (our own
     * WS servers reading browser clients, which MUST mask per RFC 6455 §5.1) and as a client
     * (the Tizen/webOS launchers reading the TV's WS server, whose frames MUST be UNMASKED
     * per the same rule). The masking check is therefore direction-aware: `true` (default,
     * server) fails the session on an unmasked frame; `false` (client) accepts the peer's
     * frames leniently — matching the pre-batch behavior toward TVs — because rejecting a
     * quirky receiver buys nothing (it is the device the user chose to cast to). Control-frame
     * rules (§5.5) apply in both directions.
     */
    fun readFrame(input: InputStream, maxPayloadBytes: Int = 1_048_576, requireMasked: Boolean = true): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        // RFC 6455 §5.1: client -> server frames MUST be masked. Server-side readers
        // (requireMasked, the default) fail the session on an unmasked frame; client-side
        // readers (launchers talking to the TV's WS server) stay lenient toward the receiver.
        if (requireMasked && !masked) throw IOException("Unmasked client frame (RFC 6455 §5.1)")
        // RFC 6455 §5.5: control frames must set FIN and carry at most 125 payload bytes.
        if (opcode >= 0x8 && (!fin || (b1 and 0x7F) > 125)) {
            throw IOException("Invalid control frame (RFC 6455 §5.5): opcode=$opcode fin=$fin len=${b1 and 0x7F}")
        }
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val hi = readExactByte(input)
            val lo = readExactByte(input)
            len = ((hi shl 8) or lo).toLong()
        } else if (len == 127L) {
            var v = 0L
            for (i in 0 until 8) {
                v = (v shl 8) or readExactByte(input).toLong()
            }
            len = v
        }
        if (len < 0L || len > maxPayloadBytes.toLong()) {
            throw IllegalStateException("WebSocket frame length out of bounds: $len")
        }
        val mask = if (masked) ByteArray(4).also { readExactBytes(input, it) } else null
        val payload = ByteArray(len.toInt())
        if (payload.isNotEmpty()) {
            readExactBytes(input, payload)
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            }
        }
        return Frame(opcode, payload, fin)
    }

    private fun readExactByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF in WebSocket frame")
        return b
    }

    private fun readExactBytes(input: InputStream, dst: ByteArray) {
        var off = 0
        while (off < dst.size) {
            val n = input.read(dst, off, dst.size - off)
            if (n < 0) throw EOFException("Unexpected EOF reading WebSocket payload")
            off += n
        }
    }
}
