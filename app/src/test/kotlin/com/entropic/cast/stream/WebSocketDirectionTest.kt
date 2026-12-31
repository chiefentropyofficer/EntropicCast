package com.entropic.cast.stream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * G0 gate for direction-aware RFC 6455 masking (the R-1 regression: an unconditional
 * unmasked-frame rejection broke the Tizen/webOS WS *clients*, whose peer — the TV — is the
 * server, and server->client frames are legitimately UNMASKED per RFC 6455 §5.1).
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var failures = 0

private fun assertWs(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

private fun maskedClientFrame(opcode: Int, payload: ByteArray, mask: ByteArray = byteArrayOf(0x11, 0x22, 0x33, 0x44)): ByteArray {
    val header = ByteArrayOutputStream()
    header.write(0x80 or opcode)
    header.write(0x80 or payload.size)
    header.write(mask.map { it.toInt() }.toIntArray()[0]); header.write(mask[1].toInt()); header.write(mask[2].toInt()); header.write(mask[3].toInt())
    val out = header.toByteArray() + ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i and 3].toInt()).toByte() }
    return out
}

private fun unmaskedServerFrame(opcode: Int, payload: ByteArray): ByteArray {
    val header = ByteArrayOutputStream()
    header.write(0x80 or opcode)
    header.write(payload.size)
    return header.toByteArray() + payload
}

fun main() {
    val text = "ms.channel.connect".toByteArray(StandardCharsets.UTF_8)

    // ---- Server direction (default): browser clients MUST mask ----
    val srv = WebSocketServerUtil.readFrame(ByteArrayInputStream(maskedClientFrame(WebSocketServerUtil.OPCODE_TEXT, text)))
    assertWs("WS-SRV: masked client text frame decodes (server default)",
        srv != null && String(srv.payload, StandardCharsets.UTF_8) == "ms.channel.connect" && srv.opcode == WebSocketServerUtil.OPCODE_TEXT)

    var unmaskedRejected = false
    try {
        WebSocketServerUtil.readFrame(ByteArrayInputStream(unmaskedServerFrame(WebSocketServerUtil.OPCODE_TEXT, text)))
    } catch (_: java.io.IOException) { unmaskedRejected = true }
    assertWs("WS-SRV: unmasked client frame fails the session (RFC 6455 5.1)", unmaskedRejected)

    // ---- Client direction (launchers reading the TV's WS server) ----
    val cli = WebSocketServerUtil.readFrame(
        ByteArrayInputStream(unmaskedServerFrame(WebSocketServerUtil.OPCODE_TEXT, text)),
        requireMasked = false
    )
    assertWs("WS-CLI: unmasked TV server frame decodes (requireMasked=false) — the R-1 regression",
        cli != null && String(cli.payload, StandardCharsets.UTF_8) == "ms.channel.connect")

    val cliMasked = WebSocketServerUtil.readFrame(
        ByteArrayInputStream(maskedClientFrame(WebSocketServerUtil.OPCODE_TEXT, text)),
        requireMasked = false
    )
    assertWs("WS-CLI: lenient toward a masking-quirky TV (masked peer frame also decodes)",
        cliMasked != null && String(cliMasked.payload, StandardCharsets.UTF_8) == "ms.channel.connect")

    // writeServerFrame output must be readable by the client side (round trip).
    val buf = ByteArrayOutputStream()
    WebSocketServerUtil.writeBinaryFrame(buf, byteArrayOf(1, 2, 3))
    val rt = WebSocketServerUtil.readFrame(ByteArrayInputStream(buf.toByteArray()), requireMasked = false)
    assertWs("WS-CLI: writeServerFrame -> readFrame(requireMasked=false) round trip",
        rt != null && rt.opcode == WebSocketServerUtil.OPCODE_BINARY && rt.payload.contentEquals(byteArrayOf(1, 2, 3)))

    // ---- Control-frame rules apply in BOTH directions (RFC 6455 5.5) ----
    var fragCtrlRejected = false
    try {
        // FIN=0 ping (fragmented control frame) — illegal.
        WebSocketServerUtil.readFrame(ByteArrayInputStream(byteArrayOf(0x09.toByte(), 0x80.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte())))
    } catch (_: java.io.IOException) { fragCtrlRejected = true }
    assertWs("WS: fragmented control frame rejected (FIN required)", fragCtrlRejected)

    var bigCtrlRejected = false
    try {
        // ping with 126-byte payload (extended length) — control frames cap at 125.
        val big = maskedClientFrame(WebSocketServerUtil.OPCODE_PING, ByteArray(126))
        WebSocketServerUtil.readFrame(ByteArrayInputStream(big))
    } catch (_: java.io.IOException) { bigCtrlRejected = true }
    assertWs("WS: control frame > 125 bytes rejected", bigCtrlRejected)

    // ---- Close frames: status round trip + UTF-8-boundary reason truncation ----
    val closeBuf = ByteArrayOutputStream()
    WebSocketServerUtil.writeCloseFrame(closeBuf, 1009, "Frame too large")
    val closeBytes = closeBuf.toByteArray()
    // 1009 = 0x03F1: high status byte 0x03, low byte 0xF1.
    assertWs("WS: close frame opcode=0x8 with 2-byte BE status 1009",
        closeBytes.size >= 4 && (closeBytes[0].toInt() and 0x0F) == 0x8 &&
            (closeBytes[2].toInt() and 0xFF) == 0x03 && (closeBytes[3].toInt() and 0xFF) == 0xF1)

    // 100 CJK chars = 300 UTF-8 bytes -> must truncate to <=123 ON A CHARACTER BOUNDARY.
    val longReason = "映".repeat(100)
    val truncBuf = ByteArrayOutputStream()
    WebSocketServerUtil.writeCloseFrame(truncBuf, 1009, longReason)
    val truncBytes = truncBuf.toByteArray()
    val reasonLen = truncBytes.size - 4 // 2 header + 2 status
    assertWs("WS: long close reason truncated to <= 123 bytes", reasonLen in 1..123, "len=$reasonLen")
    val decoded = runCatching { String(truncBytes, 4, reasonLen, StandardCharsets.UTF_8) }.getOrNull()
    assertWs("WS: truncated close reason is valid UTF-8 and a prefix of the original",
        decoded != null && longReason.startsWith(decoded!!), "decoded=$decoded")

    // ASCII reason passes through untouched.
    val asciiBuf = ByteArrayOutputStream()
    WebSocketServerUtil.writeCloseFrame(asciiBuf, 1000, "bye")
    val asciiBytes = asciiBuf.toByteArray()
    assertWs("WS: short ASCII close reason verbatim",
        asciiBytes.size == 4 + 3 && String(asciiBytes, 4, 3, StandardCharsets.UTF_8) == "bye")

    // ---- Oversized frame still hard-fails (1009 path upstream) ----
    var oversizedRejected = false
    try {
        WebSocketServerUtil.readFrame(ByteArrayInputStream(maskedClientFrame(WebSocketServerUtil.OPCODE_BINARY, ByteArray(10))))
        // Force the oversized path: 64-bit length form (b1=0xFF: masked + len127) claiming 2 MB.
        val forged = ByteArrayOutputStream()
        forged.write(0x82)
        forged.write(0xFF)
        val claimed = 2 * 1024 * 1024
        for (shift in 56 downTo 0 step 8) forged.write((claimed shr shift) and 0xFF)
        WebSocketServerUtil.readFrame(ByteArrayInputStream(forged.toByteArray()))
    } catch (_: IllegalStateException) { oversizedRejected = true }
    assertWs("WS: oversized frame still throws IllegalStateException (1009 path)", oversizedRejected)

    println("----")
    println(if (failures == 0) "ALL WEBSOCKET DIRECTION CHECKS PASSED" else "$failures WEBSOCKET DIRECTION FAILURES")
}
