package com.entropic.cast.stream

/**
 * G0 gate for the WS *client* upgrade verification (Low-12): the Tizen/webOS launchers
 * must accept an upgrade only on an exact `HTTP/x.y 101` status line — token split +
 * integer parse, never a `"101"` substring — before checking Sec-WebSocket-Accept.
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var upgradeFailures = 0

private fun assertW(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { upgradeFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    fun ok(line: String): Boolean = WebSocketServerUtil.isHttp101StatusLine(line)

    // Exact HTTP/x.y 101 acceptance
    assertW("HTTP/1.1 101 Switching Protocols accepted", ok("HTTP/1.1 101 Switching Protocols"))
    assertW("HTTP/1.0 101 accepted", ok("HTTP/1.0 101 "))
    assertW("leading/trailing whitespace tolerated", ok("  HTTP/1.1  101  Switching Protocols  "))
    assertW("case-normal HTTP version token required", ok("HTTP/1.1 101"))

    // The old substring traps must now be rejected
    assertW("status 100 rejected (was accepted via ' 101 ' absence)", !ok("HTTP/1.1 100 Continue"))
    assertW("'101' inside the reason phrase no longer fools the parser", !ok("HTTP/1.1 200 x101"))
    assertW("code 1101 rejected (token split + int parse)", !ok("HTTP/1.1 1101"))
    assertW("missing status code rejected", !ok("HTTP/1.1"))
    assertW("empty line rejected", !ok(""))
    assertW("RTSP version line rejected", !ok("RTSP/1.0 101"))
    assertW("version without minor digit rejected", !ok("HTTP/2 101"))
    assertW("non-numeric version rejected", !ok("HTTP/x.y 101"))
    assertW("non-numeric status rejected", !ok("HTTP/1.1 abc"))

    println(if (upgradeFailures == 0) "WS_UPGRADE_VERIFY G0: ALL PASS" else "WS_UPGRADE_VERIFY G0: $upgradeFailures FAILURE(S)")
    if (upgradeFailures > 0) kotlin.system.exitProcess(1)
}
