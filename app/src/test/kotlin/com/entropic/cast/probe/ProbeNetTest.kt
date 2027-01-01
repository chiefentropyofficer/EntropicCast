package com.entropic.cast.probe

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/**
 * Plain-JVM G0 gate for the H-3 probe socket-pinning helper (ProbeNet):
 *  - `bindTo(null, socket)` is a transparent no-op (socket stays unbound, not closed)
 *  - `openConnection(null, url)` falls back to the default route and completes a REAL
 *    localhost HTTP exchange against a ServerSocket opened right here in the test
 * The NON-null bind paths (`Network.bindSocket` / `Network.openConnection`, real API-21+
 * android.jar symbols) cannot execute on a JVM (stub runtime) — they are compile-verified
 * here against the real Android 36 SDK surface and device-verified on hardware.
 */
private var probeNetFailures = 0

private fun assertProbeNet(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { probeNetFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // 1. bindTo(null, socket) must be a transparent no-op: no bind, no close, no throw.
    val untouched = Socket()
    try {
        ProbeNet.bindTo(null, untouched)
        assertProbeNet("bindTo(null, socket) does not bind the socket", !untouched.isBound, "isBound=${untouched.isBound}")
        assertProbeNet("bindTo(null, socket) does not connect or close the socket", !untouched.isConnected && !untouched.isClosed)
    } finally {
        runCatching { untouched.close() }
    }

    // 2. openConnection(null, url) must fall back to url.openConnection() and complete a
    //    real localhost HTTP exchange against a ServerSocket opened in this test.
    val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    try {
        val body = "entropic-probe-net-exchange"
        val serverThread = Thread({
            runCatching {
                server.accept().use { client ->
                    client.soTimeout = 4000
                    // Consume the request head so the client can finish writing before we answer.
                    BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII)).readLine()
                    val response = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    client.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                    client.getOutputStream().flush()
                }
            }
        }, "probenet-test-server").apply { isDaemon = true }
        serverThread.start()

        val url = URL("http://127.0.0.1:${server.localPort}/probe")
        val conn = ProbeNet.openConnection(null, url)
        assertProbeNet("openConnection(null, url) falls back to a real HttpURLConnection", conn is java.net.HttpURLConnection, conn.javaClass.name)
        conn.connectTimeout = 4000
        conn.readTimeout = 4000
        val text = conn.getInputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertProbeNet("Real localhost HTTP exchange completes through openConnection(null, url)", text == body, "got=$text")
        val http = conn as java.net.HttpURLConnection
        assertProbeNet("HTTP status through the fallback route is 200", http.responseCode == 200, "code=${http.responseCode}")
        http.disconnect()
        serverThread.join(4000)
    } finally {
        runCatching { server.close() }
    }

    println(if (probeNetFailures == 0) "PROBE_NET G0: ALL PASS" else "PROBE_NET G0: $probeNetFailures FAILURE(S)")
    if (probeNetFailures > 0) kotlin.system.exitProcess(1)
}
