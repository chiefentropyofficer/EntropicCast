package com.entropic.cast.probe

import android.net.wifi.WifiManager
import com.entropic.cast.model.PortProbeResult
import com.entropic.cast.model.PortVerdict
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.ReceiverVector
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Real receiver probe engine:
 *  1. Starts TCP 7236 listener (WFD/RTSP inbound dial-in)
 *  2. Runs real SSDP M-SEARCH and fetches every returned LOCATION XML
 *  3. Runs real mDNS AirPlay/RAOP query
 *  4. Sweeps known casting/dongle TCP ports on the gateway/target IP
 *  5. Sends real HTTP GET requests to every open port and prints raw status/headers/body snippet
 */
class CastProbeEngine(
    private val wifiManager: WifiManager,
    private val onLog: (ProbeLogEntry) -> Unit,
    private val onVectorUpdate: (ReceiverVector) -> Unit
) {
    private val executor = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "cast-probe").apply { isDaemon = true }
    }
    private val probing = AtomicBoolean(false)
    private val probeGen = AtomicLong(0)
    private val listening7236 = AtomicBoolean(false)
    private val vectorRef = AtomicReference(ReceiverVector())
    @Volatile private var probeFuture: Future<*>? = null
    @Volatile private var listenerSocket: ServerSocket? = null

    fun isProbing(): Boolean = probing.get()

    fun runFullProbe(targetHost: String) {
        val host = targetHost.trim()
        if (probing.getAndSet(true)) {
            log(ProbeLevel.WARN, "PROBE", "Probe already running.")
            return
        }
        val myGen = probeGen.incrementAndGet()
        val fut = runCatching {
            executor.submit {
                try {
                    log(ProbeLevel.STEP, "PROBE", "=== FULL PROBE START (target=${host.ifBlank { "multicast-only" }}) ===")
                    startWfdListener7236()
                    if (probeGen.get() != myGen) return@submit

                    val ssdp = NetworkDiscovery.discoverSsdp(wifiManager, onLog = onLog)
                    val locs = ssdp.map { it.location }.filter { it.startsWith("http") }.distinct()
                    for (loc in locs) {
                        if (probeGen.get() != myGen) return@submit
                        fetchXmlSummary(loc)
                    }
                    if (probeGen.get() != myGen) return@submit

                    val mdns = NetworkDiscovery.discoverMdnsAirPlay(wifiManager, onLog = onLog)
                    if (probeGen.get() != myGen) return@submit

                    val openPorts = ArrayList<Int>()
                    if (host.isNotBlank()) {
                        log(ProbeLevel.STEP, "SCAN", "Sweeping ${SWEEP_PORTS.size} casting/control ports on $host ...")
                        val futures: List<Pair<Int, Future<Boolean>>> = SWEEP_PORTS.map { p ->
                            p to executor.submit<Boolean> { isTcpOpen(host, p, SWEEP_TIMEOUT_MS) }
                        }
                        for ((p, f) in futures) {
                            if (probeGen.get() != myGen) {
                                futures.forEach { it.second.cancel(true) }
                                return@submit
                            }
                            val open = runCatching { f.get() }.getOrDefault(false)
                            if (open) {
                                openPorts += p
                                log(ProbeLevel.OK, "$p", "TCP OPEN on $host:$p")
                            }
                        }
                        if (openPorts.isEmpty()) {
                            log(ProbeLevel.WARN, "SCAN", "No TCP ports open from sweep list on $host")
                        } else {
                            log(ProbeLevel.INFO, "SCAN", "Open ports on $host: ${openPorts.joinToString(", ")}")
                            for (p in openPorts) {
                                if (probeGen.get() != myGen) return@submit
                                val path = if (p == 7000 || p == 7100) "/info" else "/"
                                probeHttpRaw(host, p, path)
                            }
                        }
                    } else {
                        log(ProbeLevel.WARN, "SCAN", "Skipping TCP sweep — no target/gateway IP available")
                    }

                    val summary = "Open=${openPorts.size} ports | SSDP=${locs.size} loc(s) | mDNS=${mdns.size}"
                    val updated = vectorRef.updateAndGet {
                        it.copy(
                            targetHost = host,
                            openPorts = openPorts,
                            ssdpLocations = locs,
                            mdnsReplies = mdns,
                            lastReason = summary
                        )
                    }
                    onVectorUpdate(updated)
                    log(ProbeLevel.OK, "DONE", "=== PROBE COMPLETE: $summary ===")
                } finally {
                    if (probeGen.get() == myGen) {
                        probing.set(false)
                        probeFuture = null
                    }
                }
            }
        }.getOrNull()
        if (fut == null) {
            if (probeGen.get() == myGen) probing.set(false)
        } else {
            probeFuture = fut
        }
    }

    fun startWfdListener7236() {
        if (!listening7236.compareAndSet(false, true)) return
        runCatching {
            executor.execute {
                var ss: ServerSocket? = null
                try {
                    val bound = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(7236))
                    }
                    ss = bound
                    listenerSocket = bound
                    onVectorUpdate(vectorRef.updateAndGet { it.copy(wfdDialIn7236 = PortVerdict.LISTENING) })
                    log(ProbeLevel.OK, "7236", "Listening on TCP 0.0.0.0:7236 for inbound WFD/RTSP dial-in")

                    while (listening7236.get()) {
                        val client = runCatching { bound.accept() }.getOrNull() ?: break
                        val remote = client.inetAddress?.hostAddress ?: "unknown"
                        log(ProbeLevel.OK, "7236", "INBOUND DIAL-IN from $remote!")
                        onVectorUpdate(vectorRef.updateAndGet { it.copy(wfdDialIn7236 = PortVerdict.OPEN_SERVICE) })
                        client.use { sock ->
                            runCatching {
                                sock.soTimeout = 2000
                                val buf = ByteArray(1024)
                                val n = sock.getInputStream().read(buf)
                                if (n > 0) {
                                    val text = String(buf, 0, n, Charsets.UTF_8).replace("\r", "\\r").replace("\n", "\\n")
                                    log(ProbeLevel.INFO, "7236", "RX ($n B): ${text.take(200)}")
                                } else {
                                    log(ProbeLevel.WARN, "7236", "$remote connected then closed / sent 0 bytes")
                                }
                            }.onFailure { err ->
                                log(ProbeLevel.WARN, "7236", "$remote read error: ${err.message}")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (listening7236.get()) {
                        log(ProbeLevel.FAIL, "7236", "Bind/listen error: ${t.message}")
                        onVectorUpdate(vectorRef.updateAndGet { it.copy(wfdDialIn7236 = PortVerdict.CLOSED_OR_REFUSED) })
                    }
                } finally {
                    listening7236.set(false)
                    runCatching { ss?.close() }
                    if (listenerSocket === ss) listenerSocket = null
                }
            }
        }.onFailure {
            listening7236.set(false)
        }
    }

    fun stopAll() {
        listening7236.set(false)
        probeGen.incrementAndGet()
        probing.set(false)
        probeFuture?.cancel(true)
        probeFuture = null
        runCatching { listenerSocket?.close() }
        listenerSocket = null
        log(ProbeLevel.INFO, "PROBE", "Stopped listener & probe.")
    }

    fun shutdown() {
        stopAll()
        executor.shutdownNow()
    }

    private fun isTcpOpen(host: String, port: Int, timeoutMs: Int): Boolean =
        runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        }.getOrDefault(false)

    private fun probeHttpRaw(host: String, port: Int, path: String): PortProbeResult {
        val t0 = System.nanoTime()
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 1500)
                sock.soTimeout = 1800
                val out = OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII)
                out.write("GET $path HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\nUser-Agent: EntropicCast/0.1.0-probe\r\n\r\n")
                out.flush()

                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val buf = CharArray(512)
                var total = 0
                while (total < buf.size) {
                    val n = try {
                        reader.read(buf, total, buf.size - total)
                    } catch (_: SocketTimeoutException) {
                        if (total > 0) break else throw SocketTimeoutException()
                    }
                    if (n <= 0) break
                    total += n
                }
                val ms = (System.nanoTime() - t0) / 1_000_000L
                if (total > 0) {
                    val snippet = String(buf, 0, total).replace("\r", " ").replace("\n", " | ").trim()
                    log(ProbeLevel.OK, "$port", "GET $path -> [${ms}ms] ${snippet.take(220)}")
                    PortProbeResult(port, "HTTP", PortVerdict.OPEN_SERVICE, snippet.take(120), ms)
                } else {
                    log(ProbeLevel.WARN, "$port", "TCP OPEN (${ms}ms) but 0 bytes returned on GET $path (silent)")
                    PortProbeResult(port, "HTTP", PortVerdict.TCP_ONLY_SILENT, "0 bytes", ms)
                }
            }
        } catch (_: SocketTimeoutException) {
            log(ProbeLevel.WARN, "$port", "TCP OPEN, GET $path timed out (no HTTP reply)")
            PortProbeResult(port, "HTTP", PortVerdict.TIMEOUT, "read timeout")
        } catch (t: Throwable) {
            log(ProbeLevel.FAIL, "$port", "GET $path error: ${t.message}")
            PortProbeResult(port, "HTTP", PortVerdict.CLOSED_OR_REFUSED, t.message.orEmpty())
        }
    }

    private fun fetchXmlSummary(urlStr: String) {
        log(ProbeLevel.STEP, "DLNA", "Fetching $urlStr ...")
        var conn: HttpURLConnection? = null
        try {
            val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2500
                requestMethod = "GET"
            }
            conn = c
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.let { readLimitedUtf8(it, 8000) }.orEmpty()
            val name = extractTag(body, "friendlyName")
            val model = extractTag(body, "modelName")
            val mfg = extractTag(body, "manufacturer")
            val services = SERVICE_TYPE_RX
                .findAll(body).map { it.groupValues[1].substringAfter(":service:") }.toList()
            log(
                if (code in 200..299) ProbeLevel.OK else ProbeLevel.WARN,
                "DLNA",
                "HTTP $code | name=${name ?: "?"} | mfg=${mfg ?: "?"} | model=${model ?: "?"} | services=${services.joinToString(",")}"
            )
        } catch (err: Throwable) {
            log(ProbeLevel.FAIL, "DLNA", "Failed fetching $urlStr: ${err.message}")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readLimitedUtf8(stream: java.io.InputStream, maxChars: Int): String =
        stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(1024)
            val sb = StringBuilder(minOf(maxChars, 1024))
            while (sb.length < maxChars) {
                val n = reader.read(buf, 0, minOf(buf.size, maxChars - sb.length))
                if (n <= 0) break
                sb.append(buf, 0, n)
            }
            sb.toString()
        }

    private fun extractTag(xml: String, tag: String): String? =
        Regex("<$tag>([^<]+)</$tag>", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1)?.trim()

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val SWEEP_TIMEOUT_MS = 700
        private val SERVICE_TYPE_RX = Regex("<serviceType>([^<]+)</serviceType>")
        private val SWEEP_PORTS = listOf(
            80, 443, 554, 1900, 3689, 5000, 7000, 7100, 7236,
            8000, 8008, 8009, 8080, 8090, 9000, 42030, 49152, 49153, 50000, 60099
        )
    }
}
