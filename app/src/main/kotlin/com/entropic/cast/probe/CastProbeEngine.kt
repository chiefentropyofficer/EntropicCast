package com.entropic.cast.probe

import com.entropic.cast.model.PortProbeResult
import com.entropic.cast.model.PortVerdict
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.ReceiverVector
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ConduitCube-inspired EliminationChamber for casting receivers.
 *
 * Knocks on known receiver doors one at a time, with a short pause between probes,
 * recording exact failure reasons instead of guessing:
 *  - TCP 7236 listener (WFD / RTSP inbound dial-in)
 *  - TCP 7000 / 7100 HTTP probe (AirPlay-style /info or /server-info)
 *  - TCP 60099 HTTP probe (DLNA / UPnP renderer description)
 */
class CastProbeEngine(
    private val onLog: (ProbeLogEntry) -> Unit,
    private val onVectorUpdate: (ReceiverVector) -> Unit
) {
    private val executor = Executors.newCachedThreadPool()
    private val probing = AtomicBoolean(false)
    private val listening7236 = AtomicBoolean(false)
    @Volatile private var listenerSocket: ServerSocket? = null
    @Volatile private var currentVector = ReceiverVector()

    fun isProbing(): Boolean = probing.get()
    fun isListening7236(): Boolean = listening7236.get()

    fun runFullProbe(targetHost: String) {
        val host = targetHost.trim()
        if (host.isEmpty()) {
            log(ProbeLevel.WARN, "PROBE", "No receiver IP set. Connect to a target or enter host IP.")
            return
        }
        if (!probing.compareAndSet(false, true)) {
            log(ProbeLevel.WARN, "PROBE", "Probe already in progress.")
            return
        }
        currentVector = currentVector.copy(targetHost = host, lastReason = "Probing $host")
        onVectorUpdate(currentVector)

        executor.execute {
            try {
                log(ProbeLevel.STEP, "PROBE", "Starting door-knock sequence for $host")
                startWfdListener7236()
                pauseBetweenProbes()

                val p7000 = probeHttpDoor(host, 7000, "AirPlay-7000", "/info")
                updatePort(7000, p7000)
                pauseBetweenProbes()

                val p7100 = probeHttpDoor(host, 7100, "AirPlay-7100", "/info")
                updatePort(7100, p7100)
                pauseBetweenProbes()

                val p60099 = probeHttpDoor(host, 60099, "DLNA-60099", "/description.xml")
                updatePort(60099, p60099)

                val summary = buildSummary(p7000, p7100, p60099)
                currentVector = currentVector.copy(lastReason = summary)
                onVectorUpdate(currentVector)
                log(ProbeLevel.OK, "DONE", summary)
            } finally {
                probing.set(false)
            }
        }
    }

    fun startWfdListener7236() {
        if (!listening7236.compareAndSet(false, true)) return
        executor.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(7236))
                listenerSocket = ss
                currentVector = currentVector.copy(wfdDialIn7236 = PortVerdict.LISTENING)
                onVectorUpdate(currentVector)
                log(ProbeLevel.OK, "7236", "Listening on TCP 7236 for inbound WFD/RTSP dial-in")

                while (listening7236.get()) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    val remote = client.inetAddress?.hostAddress ?: "unknown"
                    log(ProbeLevel.OK, "7236", "Inbound connection from $remote!")
                    currentVector = currentVector.copy(wfdDialIn7236 = PortVerdict.OPEN_SERVICE)
                    onVectorUpdate(currentVector)
                    handleInbound7236(client, remote)
                }
            } catch (t: Throwable) {
                if (listening7236.get()) {
                    log(ProbeLevel.FAIL, "7236", "Listener error: ${t.message}")
                    currentVector = currentVector.copy(wfdDialIn7236 = PortVerdict.CLOSED_OR_REFUSED)
                    onVectorUpdate(currentVector)
                }
            } finally {
                listening7236.set(false)
                runCatching { listenerSocket?.close() }
                listenerSocket = null
            }
        }
    }

    fun stopAll() {
        listening7236.set(false)
        probing.set(false)
        runCatching { listenerSocket?.close() }
        listenerSocket = null
        log(ProbeLevel.INFO, "PROBE", "Probe engine stopped.")
    }

    private fun handleInbound7236(client: Socket, remote: String) {
        client.use { sock ->
            runCatching {
                sock.soTimeout = 1500
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val firstLine = reader.readLine()
                if (!firstLine.isNullOrBlank()) {
                    log(ProbeLevel.INFO, "7236", "$remote sent: ${firstLine.take(96)}")
                } else {
                    log(ProbeLevel.WARN, "7236", "$remote connected but sent no banner")
                }
            }.onFailure { err ->
                log(ProbeLevel.WARN, "7236", "$remote read ended: ${err.message}")
            }
        }
    }

    private fun probeHttpDoor(host: String, port: Int, label: String, path: String): PortProbeResult {
        log(ProbeLevel.STEP, "$port", "Knocking on $host:$port ($label) GET $path ...")
        val t0 = System.nanoTime()
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = READ_TIMEOUT_MS
                val connectMs = (System.nanoTime() - t0) / 1_000_000L

                val out = OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII)
                out.write("GET $path HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\nUser-Agent: EntropicCast-Probe/0.1\r\n\r\n")
                out.flush()

                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val statusLine = reader.readLine()?.trim().orEmpty()
                val headerSnippet = buildString {
                    var count = 0
                    while (count < 4) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) break
                        if (line.startsWith("Server:", true) || line.startsWith("Content-Type:", true)) {
                            if (isNotEmpty()) append(" | ")
                            append(line.trim().take(60))
                        }
                        count++
                    }
                }
                val totalMs = (System.nanoTime() - t0) / 1_000_000L
                if (statusLine.isNotEmpty()) {
                    val info = "$statusLine${if (headerSnippet.isNotEmpty()) " ($headerSnippet)" else ""} [${totalMs}ms]"
                    log(ProbeLevel.OK, "$port", "$label answered: $info")
                    PortProbeResult(port, label, PortVerdict.OPEN_SERVICE, info, totalMs)
                } else {
                    val msg = "TCP connected (${connectMs}ms) but socket stayed silent — not a proven service"
                    log(ProbeLevel.WARN, "$port", "$label: $msg")
                    PortProbeResult(port, label, PortVerdict.TCP_ONLY_SILENT, msg, connectMs)
                }
            }
        } catch (_: SocketTimeoutException) {
            val msg = "Timed out after ${READ_TIMEOUT_MS}ms"
            log(ProbeLevel.FAIL, "$port", "$label: $msg")
            PortProbeResult(port, label, PortVerdict.TIMEOUT, msg)
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            log(ProbeLevel.FAIL, "$port", "$label unreachable: $msg")
            PortProbeResult(port, label, PortVerdict.CLOSED_OR_REFUSED, msg)
        }
    }

    private fun updatePort(port: Int, res: PortProbeResult) {
        currentVector = when (port) {
            7000 -> currentVector.copy(airPlay7000 = res.verdict)
            7100 -> currentVector.copy(airPlay7100 = res.verdict)
            60099 -> currentVector.copy(dlna60099 = res.verdict)
            else -> currentVector
        }
        onVectorUpdate(currentVector)
    }

    private fun buildSummary(p7000: PortProbeResult, p7100: PortProbeResult, p60099: PortProbeResult): String {
        val open = listOf(p7000, p7100, p60099).filter { it.verdict == PortVerdict.OPEN_SERVICE }
        val silent = listOf(p7000, p7100, p60099).filter { it.verdict == PortVerdict.TCP_ONLY_SILENT }
        return when {
            open.isNotEmpty() -> "Services found: ${open.joinToString { it.label }}"
            silent.isNotEmpty() -> "TCP only (silent): ${silent.joinToString { it.label }}"
            else -> "No open HTTP services answered; waiting on 7236"
        }
    }

    private fun pauseBetweenProbes() {
        runCatching { Thread.sleep(INTER_PROBE_PAUSE_MS) }
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 2_000
        private const val READ_TIMEOUT_MS = 2_200
        private const val INTER_PROBE_PAUSE_MS = 350L
    }
}
