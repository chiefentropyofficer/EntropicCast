package com.entropic.cast

import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.SSID_REDACTED
import com.entropic.cast.model.buildLinkInfoBlock
import com.entropic.cast.stream.ClassicMirrorClient
import java.io.ByteArrayInputStream

/**
 * Plain-JVM R9 regression gate for the R9 audit round's pure-logic fixes:
 *  - R9-3.1: the chunked-body drain never stops mid-chunk — an OVERSIZED chunk
 *    (> MAX_BODY_BYTES) is drained in full (only the captured body is capped), and
 *    the stream position after the drain is exactly at the next reply, so a following
 *    POST /stream status line parses cleanly instead of reading stray body bytes.
 *  - R9-3.2: a BLANK SSID logs presence-only "-" (the app-wide M-20 convention),
 *    never "<redacted>" — the placeholder implies a value exists; a present SSID
 *    still logs the placeholder.
 * (R9-3.3 glovebox-under-lock and R9-3.4 onDestroy off-main are threading/UI-path
 * fixes with no pure-logic surface — same JVM-gate convention as the R8 threading
 * fixes, they are not suite-covered.)
 */
private var r9Failures = 0

private fun assertR9(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { r9Failures++; println("FAIL  $name  $detail") }
}

private val LINK = ActiveWifiLink(
    connected = true,
    ssid = "HomeNet5G",
    phoneIp = "192.168.1.42",
    gatewayIp = "192.168.1.1",
    dhcpServerIp = "192.168.1.1",
    linkSpeedMbps = 866,
    rssiDbm = -52,
    frequencyMhz = 5180,
    hasInternet = true,
    internetClaimed = true
)

fun main() {
    // ---- R9-3.2: blank-SSID "-" convention in the link block ----
    val blankLogged = buildLinkInfoBlock(LINK.copy(ssid = ""), redactSsid = true)
    assertR9(
        "R9-3.2: blank SSID logs presence-only '-' (was '<redacted>')",
        "Wi-Fi: - ·" in blankLogged && SSID_REDACTED !in blankLogged,
        blankLogged
    )
    val presentLogged = buildLinkInfoBlock(LINK, redactSsid = true)
    assertR9(
        "R9-3.2 (R8-M1 pin): present SSID still logs the placeholder",
        "Wi-Fi: $SSID_REDACTED ·" in presentLogged && "HomeNet5G" !in presentLogged,
        presentLogged
    )
    val blankDisplay = buildLinkInfoBlock(LINK.copy(ssid = ""), redactSsid = false)
    assertR9(
        "R9-3.2: display twin keeps the historical raw rendering (blank stays blank)",
        SSID_REDACTED !in blankDisplay && "Not connected" !in blankDisplay,
        blankDisplay
    )

    // ---- R9-3.1: oversized-chunk drain completeness ----
    val client = ClassicMirrorClient(onLog = {})
    val MAX_BODY = 65_536
    val over = 70_000
    val overHex = over.toString(16)
    val head = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
    val oversizedPayload = ByteArray(over) { 'x'.code.toByte() }
    val smallPayload = ByteArray(100) { 'y'.code.toByte() }
    val nextReply = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
    val wire = head +
        "$overHex\r\n".toByteArray() + oversizedPayload + "\r\n".toByteArray() +
        "64\r\n".toByteArray() + smallPayload + "\r\n".toByteArray() +
        "0\r\n\r\n".toByteArray() +
        nextReply
    val stream = ByteArrayInputStream(wire)
    val r1 = client.readHttpResponse(stream)
    assertR9("R9-3.1: the oversized-chunked reply parses (head + status)", r1 != null && "200" in (r1?.statusLine ?: ""), "r1=$r1")
    assertR9(
        "R9-3.1: the CAPTURED body is capped at MAX_BODY_BYTES (65536)",
        r1?.body?.size == MAX_BODY,
        "body=${r1?.body?.size}"
    )
    assertR9(
        "R9-3.1: both chunks are DRAINED in full (70100 bytes consumed)",
        r1?.bodyBytesConsumed == over + 100,
        "consumed=${r1?.bodyBytesConsumed}"
    )
    val r2 = client.readHttpResponse(stream)
    assertR9(
        "R9-3.1: the NEXT reply parses cleanly after the full drain (zero stray bytes)",
        r2 != null && "200" in (r2?.statusLine ?: ""),
        "r2=$r2"
    )

    // Small-chunk regression pin (R8-L3 behavior preserved by the drain rework)
    val smallWire = head +
        "a\r\n".toByteArray() + ByteArray(10) { 'z'.code.toByte() } + "\r\n".toByteArray() +
        "0\r\n\r\n".toByteArray() +
        nextReply
    val smallStream = ByteArrayInputStream(smallWire)
    val rs = client.readHttpResponse(smallStream)
    assertR9(
        "R9-3.1 (R8-L3 pin): a small chunked body is captured exactly",
        rs?.body?.size == 10 && rs?.bodyBytesConsumed == 10,
        "body=${rs?.body?.size} consumed=${rs?.bodyBytesConsumed}"
    )
    assertR9(
        "R9-3.1 (R8-L3 pin): the next reply parses after a small chunked body too",
        client.readHttpResponse(smallStream)?.statusLine?.contains("200") == true
    )

    // Content-Length path untouched by the drain rework
    val clWire = "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n".toByteArray() +
        "abcd".toByteArray() + nextReply
    val clStream = ByteArrayInputStream(clWire)
    val rc = client.readHttpResponse(clStream)
    assertR9(
        "R9-3.1: the Content-Length path is unchanged (body captured, next reply parses)",
        rc?.body?.size == 4 && String(rc?.body ?: ByteArray(0)) == "abcd" &&
            client.readHttpResponse(clStream)?.statusLine?.contains("200") == true,
        "rc=$rc"
    )

    println(if (r9Failures == 0) "R9_AUDIT_REGRESSION G0: ALL PASS" else "R9_AUDIT_REGRESSION G0: $r9Failures FAILURE(S)")
    if (r9Failures > 0) kotlin.system.exitProcess(1)
}
