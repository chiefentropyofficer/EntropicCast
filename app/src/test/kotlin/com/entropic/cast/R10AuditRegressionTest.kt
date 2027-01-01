package com.entropic.cast

import com.entropic.cast.stream.ClassicMirrorClient
import java.io.ByteArrayInputStream

/**
 * Plain-JVM R10 regression gate for the R10 round's hardening item:
 *  - R10-H1: the chunked-drain size parser reads chunk sizes as Long. A size
 *    header > 2^31-1 used to overflow toIntOrNull(16) to null and break the
 *    drain with the chunk payload still on the wire — stray bytes then
 *    misparsed as the next reply's status line, the exact misparse cliff the
 *    R8-L3/R9-3.1 drain exists to close. The 2^31-1..2^63-1 range now drains
 *    in full like any other chunk, and an unparseable size token discards the
 *    pending remainder so the stream is left clean.
 * (The R10 verdict was "clean, nothing actionable" — this pins the one recorded
 *  observation. The other two observations — the rotation-window join overlap
 *  and the atomicWriteText swallow — were judged pre-existing-hazard-class and
 *  by-design respectively, and are deliberately unchanged.)
 */
private var r10Failures = 0

private fun assertR10(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { r10Failures++; println("FAIL  $name  $detail") }
}

fun main() {
    val client = ClassicMirrorClient(onLog = {})
    val head = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
    val nextReply = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

    // ---- R10-H1: the 2^31 overflow cliff ("80000000" hex = 2147483648) ----
    // Old parser: toIntOrNull(16) -> null -> drain broke with the payload still
    // on the wire. New: parses as Long, drains the delivered bytes in full, and
    // the stream is left at EOF — no stray bytes for the next read to misparse.
    val cliffPayload = ByteArray(300) { 'g'.code.toByte() }
    val cliffWire = head + "80000000\r\n".toByteArray(Charsets.ISO_8859_1) + cliffPayload
    val cliffStream = ByteArrayInputStream(cliffWire)
    val cliff = client.readHttpResponse(cliffStream)
    assertR10(
        "R10-H1: a >2^31-1 chunk-size header still parses the reply head",
        cliff != null && "200" in (cliff?.statusLine ?: ""),
        "cliff=$cliff"
    )
    assertR10(
        "R10-H1: the oversize-claimed chunk drains in full (300B consumed and captured)",
        cliff?.bodyBytesConsumed == 300 && cliff?.body?.size == 300,
        "consumed=${cliff?.bodyBytesConsumed} body=${cliff?.body?.size}"
    )
    val cliffNext = cliffStream.read()
    assertR10(
        "R10-H1: zero stray bytes after the oversize-claim drain (stream at EOF)",
        cliffNext == -1,
        "next=$cliffNext"
    )

    // ---- R10-H1: a garbage (non-hex) size token discards the pending remainder ----
    val junkPayload = ByteArray(300) { 'j'.code.toByte() }
    val junkWire = head + "zz9y\r\n".toByteArray(Charsets.ISO_8859_1) + junkPayload
    val junkStream = ByteArrayInputStream(junkWire)
    val junk = client.readHttpResponse(junkStream)
    assertR10(
        "R10-H1: garbage chunk framing still parses the reply head",
        junk != null && "200" in (junk?.statusLine ?: ""),
        "junk=$junk"
    )
    val junkNext = junkStream.read()
    assertR10(
        "R10-H1: garbage framing discards the pending payload (no capture, stream at EOF)",
        junk?.body?.isEmpty() == true && junkNext == -1,
        "body=${junk?.body?.size} next=$junkNext"
    )

    // ---- R10-H1: the top of the previously-parseable range drains byte-identically ----
    val topPayload = ByteArray(50) { 't'.code.toByte() }
    val topWire = head + "7FFFFFFF\r\n".toByteArray(Charsets.ISO_8859_1) + topPayload
    val topStream = ByteArrayInputStream(topWire)
    val top = client.readHttpResponse(topStream)
    val topNext = topStream.read()
    assertR10(
        "R10-H1: the old range top (7FFFFFFF = 2^31-1) still drains in full",
        top?.bodyBytesConsumed == 50 && top?.body?.size == 50 && topNext == -1,
        "consumed=${top?.bodyBytesConsumed} body=${top?.body?.size} next=$topNext"
    )

    // ---- R10-H1 (R9-3.1 pin): a normal chunked body is untouched by the rework ----
    val normWire = head +
        "a\r\n".toByteArray(Charsets.ISO_8859_1) + ByteArray(10) { 'z'.code.toByte() } + "\r\n".toByteArray(Charsets.ISO_8859_1) +
        "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1) +
        nextReply
    val normStream = ByteArrayInputStream(normWire)
    val norm = client.readHttpResponse(normStream)
    assertR10(
        "R10-H1 (R9-3.1 pin): a normal chunked body is captured exactly",
        norm?.body?.size == 10 && norm?.bodyBytesConsumed == 10,
        "body=${norm?.body?.size} consumed=${norm?.bodyBytesConsumed}"
    )
    assertR10(
        "R10-H1 (R9-3.1 pin): the next reply still parses cleanly after a normal body",
        client.readHttpResponse(normStream)?.statusLine?.contains("200") == true
    )

    // ---- R10-H1: a negative size token keeps the historical terminal semantics ----
    val negWire = head + "-1\r\n".toByteArray(Charsets.ISO_8859_1) + "\r\n".toByteArray(Charsets.ISO_8859_1) + nextReply
    val negStream = ByteArrayInputStream(negWire)
    val neg = client.readHttpResponse(negStream)
    assertR10(
        "R10-H1: a negative size token still takes the terminal-chunk path (next reply parses)",
        neg != null && neg?.body?.isEmpty() == true &&
            client.readHttpResponse(negStream)?.statusLine?.contains("200") == true,
        "neg=$neg"
    )

    println(if (r10Failures == 0) "R10_AUDIT_REGRESSION G0: ALL PASS" else "R10_AUDIT_REGRESSION G0: $r10Failures FAILURE(S)")
    if (r10Failures > 0) kotlin.system.exitProcess(1)
}
