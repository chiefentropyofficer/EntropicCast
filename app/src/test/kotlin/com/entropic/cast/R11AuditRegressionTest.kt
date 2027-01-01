package com.entropic.cast

import com.entropic.cast.stream.ClassicMirrorClient
import java.io.ByteArrayInputStream

/**
 * Plain-JVM R11 regression gate for the R11 round's implemented items:
 *  - R11-O2: a BLANK chunk-size line (a sloppy extra CRLF between chunks) is
 *    skipped tolerantly instead of falling into the R10-H1 discard path. The
 *    discard path handled blanks correctly (no stray bytes) but at the cost of
 *    one soTimeout on a live socket; the skip re-syncs immediately. Pinned:
 *    blank lines before/between/after chunks keep the body, consumed count,
 *    and following reply exact — and a blank followed by garbage still
 *    discards (the R10-H1 semantics are untouched).
 * (R11-O1 — the corrupt-framing discard trade — is deliberately NOT changed:
 *  it is the documented behavior of the R10-H1 fix itself. R11-F1 — the
 *  phantom telemetry keys — is an entropicui-side fix, verified here only in
 *  that the cast contract it reads is the pruned P-5 one.)
 */
private var r11Failures = 0

private fun assertR11(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { r11Failures++; println("FAIL  $name  $detail") }
}

fun main() {
    val client = ClassicMirrorClient(onLog = {})
    val head = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
    val nextReply = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
    val blank = "\r\n".toByteArray(Charsets.ISO_8859_1)
    val chunk10 = "a\r\n".toByteArray(Charsets.ISO_8859_1) + ByteArray(10) { 'z'.code.toByte() } + "\r\n".toByteArray(Charsets.ISO_8859_1)
    val terminal = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

    // ---- R11-O2: blank size line BEFORE the first chunk ----
    val s1 = ByteArrayInputStream(head + blank + chunk10 + terminal + nextReply)
    val r1 = client.readHttpResponse(s1)
    assertR11(
        "R11-O2: a leading blank size line is skipped (reply parses)",
        r1 != null && "200" in (r1?.statusLine ?: ""),
        "r1=$r1"
    )
    assertR11(
        "R11-O2: the body after a leading blank is captured exactly",
        r1?.body?.size == 10 && r1?.bodyBytesConsumed == 10,
        "body=${r1?.body?.size} consumed=${r1?.bodyBytesConsumed}"
    )
    assertR11(
        "R11-O2: the next reply parses cleanly after a leading blank",
        client.readHttpResponse(s1)?.statusLine?.contains("200") == true
    )

    // ---- R11-O2: blank size line BETWEEN chunks, and after the last chunk ----
    val s2 = ByteArrayInputStream(head + chunk10 + blank + chunk10 + blank + terminal + nextReply)
    val r2 = client.readHttpResponse(s2)
    assertR11(
        "R11-O2: blank lines between/after chunks keep the body exact (2x10)",
        r2?.body?.size == 20 && r2?.bodyBytesConsumed == 20,
        "body=${r2?.body?.size} consumed=${r2?.bodyBytesConsumed}"
    )
    assertR11(
        "R11-O2: the next reply parses after interleaved blanks",
        client.readHttpResponse(s2)?.statusLine?.contains("200") == true
    )

    // ---- R11-O2: two consecutive blank lines are still bounded-and-tolerated ----
    val s3 = ByteArrayInputStream(head + blank + blank + chunk10 + terminal + nextReply)
    val r3 = client.readHttpResponse(s3)
    assertR11(
        "R11-O2: consecutive blanks collapse to the same clean result",
        r3?.body?.size == 10 && r3?.bodyBytesConsumed == 10 &&
            client.readHttpResponse(s3)?.statusLine?.contains("200") == true,
        "body=${r3?.body?.size} consumed=${r3?.bodyBytesConsumed}"
    )

    // ---- R11-O2 (R10-H1 pin): a blank followed by GARBAGE still discards ----
    val junkPayload = ByteArray(300) { 'j'.code.toByte() }
    val s4 = ByteArrayInputStream(head + blank + "zz9y\r\n".toByteArray(Charsets.ISO_8859_1) + junkPayload)
    val r4 = client.readHttpResponse(s4)
    assertR11(
        "R11-O2: blank-then-garbage keeps the reply head but discards the payload",
        r4 != null && "200" in (r4?.statusLine ?: "") && r4?.body?.isEmpty() == true,
        "r4=$r4"
    )
    assertR11(
        "R11-O2: the stream is clean after blank-then-garbage (EOF, zero strays)",
        s4.read() == -1
    )

    // ---- R11-O2 (R9-3.1/R10-H1 pin): a clean body with NO blanks is byte-identical ----
    val s5 = ByteArrayInputStream(head + chunk10 + terminal + nextReply)
    val r5 = client.readHttpResponse(s5)
    assertR11(
        "R11-O2 (R9-3.1 pin): the no-blank path is untouched (body + next reply exact)",
        r5?.body?.size == 10 && r5?.bodyBytesConsumed == 10 &&
            client.readHttpResponse(s5)?.statusLine?.contains("200") == true,
        "body=${r5?.body?.size} consumed=${r5?.bodyBytesConsumed}"
    )

    println(if (r11Failures == 0) "R11_AUDIT_REGRESSION G0: ALL PASS" else "R11_AUDIT_REGRESSION G0: $r11Failures FAILURE(S)")
    if (r11Failures > 0) kotlin.system.exitProcess(1)
}
