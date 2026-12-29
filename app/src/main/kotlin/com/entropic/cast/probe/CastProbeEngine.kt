package com.entropic.cast.probe

import android.net.wifi.WifiManager
import com.entropic.cast.conduit.SinkProbeSnapshot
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
 *  3. Runs real mDNS AirPlay/RAOP/GoogleCast/EntropicSink query
 *  4. Sweeps known casting/dongle TCP ports on the gateway/target IP
 *  5. Sends real HTTP GET requests to every open port and prints raw status/headers/body snippet
 *  6. Performs stateless read-only AirPlay 7000 capability check (never SETUP/RECORD)
 */
class CastProbeEngine(
    private val wifiManager: WifiManager,
    private val onLog: (ProbeLogEntry) -> Unit,
    private val onVectorUpdate: (ReceiverVector) -> Unit,
    private val onSinkSnapshot: ((SinkProbeSnapshot) -> Unit)? = null
) {
    private val executor = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "cast-probe").apply { isDaemon = true }
    }
    private val probing = AtomicBoolean(false)
    private val probeGen = AtomicLong(0)
    private val listening7236 = AtomicBoolean(false)
    private val listenerGen = AtomicLong(0)
    private val vectorRef = AtomicReference(ReceiverVector())
    @Volatile private var probeFuture: Future<*>? = null
    @Volatile private var listenerSocket: ServerSocket? = null

    fun isProbing(): Boolean = probing.get()

    fun runFullProbe(targetHost: String, extraPorts: Set<Int> = emptySet(), forceRestart: Boolean = false) {
        val host = targetHost.trim()
        if (probing.getAndSet(true) && !forceRestart) {
            log(ProbeLevel.WARN, "PROBE", "Probe already running.")
            return
        }
        val myGen = probeGen.incrementAndGet()
        if (forceRestart) {
            probeFuture?.cancel(true)
            probeFuture = null
        }
        val fut = runCatching {
            executor.submit {
                try {
                    log(ProbeLevel.STEP, "PROBE", "=== FULL PROBE START (target=${host.ifBlank { "multicast-only" }}) ===")
                    startWfdListener7236()
                    if (probeGen.get() != myGen) return@submit

                    val ssdp = NetworkDiscovery.discoverSsdp(wifiManager, onLog = onLog)
                    val targetSsdp = if (host.isNotBlank()) {
                        ssdp.filter { dev ->
                            dev.sourceIp.equals(host, ignoreCase = true) ||
                                runCatching { URL(dev.location).host }.getOrNull().equals(host, ignoreCase = true)
                        }
                    } else {
                        ssdp
                    }
                    val allLocs = ssdp.map { it.location }.filter { it.startsWith("http") }.distinct()
                    val targetLocs = targetSsdp.map { it.location }.filter { it.startsWith("http") }.distinct()
                    if (host.isNotBlank() && allLocs.size != targetLocs.size) {
                        log(ProbeLevel.INFO, "SSDP", "Filtered SSDP locations to target $host: ${targetLocs.size}/${allLocs.size}")
                    }
                    var upnpMeta = UpnpMeta()
                    val mergedServices = LinkedHashSet<String>()
                    for (loc in targetLocs) {
                        if (probeGen.get() != myGen) return@submit
                        val m = fetchXmlSummary(loc)
                        mergedServices.addAll(m.services)
                        val mHasAvt = m.avTransportControlUrl.isNotBlank()
                        val curHasAvt = upnpMeta.avTransportControlUrl.isNotBlank()
                        if (mHasAvt && !curHasAvt) {
                            upnpMeta = m.copy(services = mergedServices.toList())
                        } else if (!curHasAvt && upnpMeta.udn.isBlank() && m.udn.isNotBlank()) {
                            upnpMeta = m.copy(services = mergedServices.toList())
                        } else if (mergedServices.size > upnpMeta.services.size) {
                            upnpMeta = upnpMeta.copy(services = mergedServices.toList())
                        }
                    }
                    if (probeGen.get() != myGen) return@submit

                    val mdns = NetworkDiscovery.discoverMdnsAirPlay(wifiManager, onLog = onLog)
                    if (probeGen.get() != myGen) return@submit
                    val targetMdns = if (host.isNotBlank()) {
                        mdns.filter { it.startsWith("$host ") || it.startsWith("$host(") }
                    } else {
                        mdns
                    }

                    val sweepList = (SWEEP_PORTS + extraPorts.filter { it in 1..65535 }).distinct().sorted()
                    val openPorts = ArrayList<Int>()
                    val portResults = LinkedHashMap<Int, PortProbeResult>()
                    var airPlayFacts = AirPlayProbeFacts()
                    var port7100DirectXmlOk = false
                    var proxyIntercepted = false
                    if (host.isNotBlank()) {
                        log(ProbeLevel.STEP, "SCAN", "Sweeping ${sweepList.size} casting/control ports on $host ...")
                        val futures: List<Pair<Int, Future<Boolean>>> = sweepList.map { p ->
                            p to executor.submit<Boolean> { isTcpOpen(host, p, SWEEP_TIMEOUT_MS) }
                        }
                        for ((p, f) in futures) {
                            if (probeGen.get() != myGen) {
                                futures.forEach { it.second.cancel(true) }
                                return@submit
                            }
                            val open = runCatching { f.get() }.getOrDefault(false)
                            if (probeGen.get() != myGen) {
                                futures.forEach { it.second.cancel(true) }
                                return@submit
                            }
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
                                if (p == 8009 || p == 443) {
                                    portResults[p] = PortProbeResult(p, "TLS", PortVerdict.OPEN_SERVICE, "TLS/binary port open", 0L)
                                    log(ProbeLevel.OK, "$p", "TLS port OPEN on $host:$p (skipping plaintext GET)")
                                    continue
                                }
                                val path = if (p == 7000 || p == 7100) "/info" else "/"
                                portResults[p] = probeHttpRaw(host, p, path)
                                if (probeGen.get() != myGen) return@submit
                            }
                            val probedHttp = portResults.values.filter { it.label == "HTTP" }
                            val resetCount = probedHttp.count { it.verdict == PortVerdict.CLOSED_OR_REFUSED }
                            val deadCount = probedHttp.count {
                                it.verdict == PortVerdict.CLOSED_OR_REFUSED || it.verdict == PortVerdict.TIMEOUT
                            }
                            proxyIntercepted = probedHttp.size >= 15 && deadCount == probedHttp.size && resetCount > 0
                            if (proxyIntercepted) {
                                log(
                                    ProbeLevel.WARN,
                                    "SCAN",
                                    "All ${probedHttp.size} HTTP-probed open ports failed on GET (reset=$resetCount, timeout=${deadCount - resetCount}) — local VPN/firewall proxy is likely intercepting LAN probes"
                                )
                            } else {
                                if (7000 in openPorts && portResults[7000]?.verdict != PortVerdict.CLOSED_OR_REFUSED && probeGen.get() == myGen) {
                                    airPlayFacts = probeAirPlayReadOnly(host)
                                    if (probeGen.get() != myGen) return@submit
                                }
                                if (7100 in openPorts && portResults[7100]?.verdict != PortVerdict.CLOSED_OR_REFUSED && probeGen.get() == myGen) {
                                    val xml7100 = probeHttpRaw(host, 7100, "/stream.xml")
                                    if (probeGen.get() != myGen) return@submit
                                    port7100DirectXmlOk = xml7100.summary.contains("200 OK", ignoreCase = true)
                                }
                            }
                        }
                    } else {
                        log(ProbeLevel.WARN, "SCAN", "Skipping TCP sweep — no target/gateway IP available")
                    }

                    if (probeGen.get() != myGen) return@submit
                    val verifiedOpenPorts = if (proxyIntercepted) {
                        emptyList()
                    } else {
                        openPorts.filter { portResults[it]?.verdict != PortVerdict.CLOSED_OR_REFUSED }
                    }
                    val summary = "Open=${verifiedOpenPorts.size} ports | SSDP=${targetLocs.size}/${allLocs.size} loc(s) | mDNS=${targetMdns.size}/${mdns.size}"
                    val updated = vectorRef.updateAndGet {
                        it.copy(
                            targetHost = host,
                            openPorts = verifiedOpenPorts,
                            ssdpLocations = targetLocs,
                            mdnsReplies = targetMdns,
                            lastReason = summary
                        )
                    }
                    if (probeGen.get() != myGen) return@submit
                    onVectorUpdate(updated)
                    onSinkSnapshot?.invoke(
                        SinkProbeSnapshot(
                            targetHost = host,
                            openPorts = verifiedOpenPorts,
                            portResults = portResults,
                            ssdpLocations = targetLocs,
                            mdnsReplies = targetMdns,
                            upnpUdn = upnpMeta.udn,
                            upnpFriendlyName = upnpMeta.friendlyName,
                            upnpModelName = upnpMeta.modelName,
                            upnpServices = upnpMeta.services,
                            avTransportControlUrl = upnpMeta.avTransportControlUrl,
                            airPlayServerHeader = airPlayFacts.serverHeader,
                            airPlayStreamWidth = airPlayFacts.width,
                            airPlayStreamHeight = airPlayFacts.height,
                            airPlayRefreshRate = airPlayFacts.refreshRate,
                            airPlayFeaturesHex = airPlayFacts.featuresHex,
                            airPlayRequiresFairPlay = airPlayFacts.requiresFairPlay,
                            port7100DirectXmlOk = port7100DirectXmlOk,
                            castTls8009Open = 8009 in verifiedOpenPorts
                        )
                    )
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
        val myGen: Long
        if (!listening7236.compareAndSet(false, true)) return
        myGen = listenerGen.incrementAndGet()
        runCatching {
            executor.execute {
                var ss: ServerSocket? = null
                try {
                    if (listenerGen.get() != myGen || !listening7236.get()) return@execute
                    val bound = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(7236))
                    }
                    ss = bound
                    synchronized(this) {
                        if (listenerGen.get() != myGen || !listening7236.get()) {
                            runCatching { bound.close() }
                            return@execute
                        }
                        listenerSocket = bound
                    }
                    onVectorUpdate(vectorRef.updateAndGet { it.copy(wfdDialIn7236 = PortVerdict.LISTENING) })
                    log(ProbeLevel.OK, "7236", "Listening on TCP 0.0.0.0:7236 for inbound WFD/RTSP dial-in")

                    while (listening7236.get() && listenerGen.get() == myGen) {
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
                    if (listening7236.get() && listenerGen.get() == myGen) {
                        log(ProbeLevel.FAIL, "7236", "Bind/listen error: ${t.message}")
                        onVectorUpdate(vectorRef.updateAndGet { it.copy(wfdDialIn7236 = PortVerdict.CLOSED_OR_REFUSED) })
                    }
                } finally {
                    runCatching { ss?.close() }
                    synchronized(this) {
                        if (listenerGen.get() == myGen) {
                            listening7236.set(false)
                            if (listenerSocket === ss) listenerSocket = null
                        }
                    }
                }
            }
        }.onFailure {
            synchronized(this) {
                if (listenerGen.get() == myGen) listening7236.set(false)
            }
        }
    }

    fun stopAll() {
        val ss: ServerSocket?
        synchronized(this) {
            listenerGen.incrementAndGet()
            listening7236.set(false)
            ss = listenerSocket
            listenerSocket = null
        }
        probeGen.incrementAndGet()
        probing.set(false)
        probeFuture?.cancel(true)
        probeFuture = null
        runCatching { ss?.close() }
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

    private data class UpnpMeta(
        val udn: String = "",
        val friendlyName: String = "",
        val modelName: String = "",
        val services: List<String> = emptyList(),
        val avTransportControlUrl: String = ""
    )

    private data class AirPlayProbeFacts(
        val serverHeader: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val refreshRate: Double = 0.0,
        val featuresHex: String = "",
        val requiresFairPlay: Boolean = false
    )

    private fun probeAirPlayReadOnly(host: String): AirPlayProbeFacts {
        var serverHeader = ""
        var featuresHex = ""
        var width = 0
        var height = 0
        var refreshRate = 0.0
        var requiresFairPlay = false

        val serverInfo = fetchRawSingleShot(
            host, 7000,
            "GET /server-info HTTP/1.1\r\nHost: $host:7000\r\nUser-Agent: MediaControl/1.0\r\nConnection: close\r\n\r\n"
        )
        if (serverInfo.isNotBlank()) {
            HEADER_SERVER_RX.find(serverInfo)?.groupValues?.get(1)?.trim()?.let { serverHeader = it }
            PLIST_FEATURES_RX.find(serverInfo)?.groupValues?.get(1)?.trim()?.let { featuresHex = it }
            if (serverInfo.contains("403 Forbidden", true) ||
                Regex("<key>fairPlay</key>\\s*<true\\s*/>", RegexOption.IGNORE_CASE).containsMatchIn(serverInfo)
            ) {
                requiresFairPlay = true
            }
        }

        val options = fetchRawSingleShot(
            host, 7000,
            "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n"
        )
        if (options.isNotBlank()) {
            if (serverHeader.isBlank()) {
                HEADER_SERVER_RX.find(options)?.groupValues?.get(1)?.trim()?.let { serverHeader = it }
            }
            if (options.contains("403 Forbidden", true)) {
                requiresFairPlay = true
            }
        }

        val streamXml = fetchRawSingleShot(
            host, 7000,
            "GET /stream.xml HTTP/1.1\r\nHost: $host:7000\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n"
        )
        if (streamXml.isNotBlank()) {
            PLIST_WIDTH_RX.find(streamXml)?.groupValues?.get(1)?.toIntOrNull()?.let { width = it }
            PLIST_HEIGHT_RX.find(streamXml)?.groupValues?.get(1)?.toIntOrNull()?.let { height = it }
            PLIST_REFRESH_RX.find(streamXml)?.groupValues?.get(1)?.toDoubleOrNull()?.let { refreshRate = it }
        }

        log(
            ProbeLevel.INFO, "AIRPLAY_PROBE",
            "srv=${serverHeader.ifBlank { "?" }} geom=${width}x$height feat=${featuresHex.ifBlank { "?" }} fairplay=$requiresFairPlay"
        )
        return AirPlayProbeFacts(serverHeader, width, height, refreshRate, featuresHex, requiresFairPlay)
    }

    private fun fetchRawSingleShot(host: String, port: Int, request: String): String = runCatching {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(host, port), 1200)
            sock.soTimeout = 1000
            val out = OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII)
            out.write(request)
            out.flush()
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val buf = CharArray(2048)
            var total = 0
            while (total < buf.size) {
                val n = try {
                    reader.read(buf, total, buf.size - total)
                } catch (_: SocketTimeoutException) {
                    break
                }
                if (n <= 0) break
                total += n
            }
            if (total > 0) String(buf, 0, total) else ""
        }
    }.getOrDefault("")

    private fun fetchXmlSummary(urlStr: String): UpnpMeta {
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
            val body = stream?.let { readLimitedUtf8(it, 32_000) }.orEmpty()
            val udn = extractTag(body, "UDN").orEmpty()
            val name = extractTag(body, "friendlyName")
            val model = extractTag(body, "modelName")
            val mfg = extractTag(body, "manufacturer")
            val services = SERVICE_TYPE_RX
                .findAll(body).map { it.groupValues[1].substringAfter(":service:") }.toList()
            val avtControl = resolveAvTransportControlUrl(urlStr, body)
            log(
                if (code in 200..299) ProbeLevel.OK else ProbeLevel.WARN,
                "DLNA",
                "HTTP $code | name=${name ?: "?"} | mfg=${mfg ?: "?"} | model=${model ?: "?"} | services=${services.joinToString(",")}"
            )
            return UpnpMeta(udn, name.orEmpty(), model.orEmpty(), services, avtControl)
        } catch (err: Throwable) {
            log(ProbeLevel.FAIL, "DLNA", "Failed fetching $urlStr: ${err.message}")
            return UpnpMeta()
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun resolveAvTransportControlUrl(locationUrl: String, xml: String): String {
        val raw = SERVICE_BLOCK_RX.findAll(xml)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains(":service:AVTransport:", ignoreCase = true) }
            ?.let { extractTag(it, "controlURL") }
            ?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return ""
        return runCatching { URL(URL(locationUrl), raw).toString() }.getOrDefault("")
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
        Regex("<(?:[A-Za-z0-9_.-]+:)?$tag(?:\\s[^>]*)?>([^<]+)</(?:[A-Za-z0-9_.-]+:)?$tag>", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1)?.trim()
            ?.replace("&amp;", "&")
            ?.replace("&lt;", "<")
            ?.replace("&gt;", ">")
            ?.replace("&quot;", "\"")
            ?.replace("&apos;", "'")

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val SWEEP_TIMEOUT_MS = 700
        private val SERVICE_TYPE_RX = Regex("<(?:[A-Za-z0-9_.-]+:)?serviceType[^>]*>([^<]+)</(?:[A-Za-z0-9_.-]+:)?serviceType>", RegexOption.IGNORE_CASE)
        private val SERVICE_BLOCK_RX = Regex("<(?:[A-Za-z0-9_.-]+:)?service\\b[^>]*>([\\s\\S]*?)</(?:[A-Za-z0-9_.-]+:)?service>", RegexOption.IGNORE_CASE)
        private val HEADER_SERVER_RX = Regex("^Server:\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        private val PLIST_FEATURES_RX = Regex("<key>features</key>\\s*<integer>([^<]+)</integer>", RegexOption.IGNORE_CASE)
        private val PLIST_WIDTH_RX = Regex("<key>width</key>\\s*<integer>(\\d+)</integer>", RegexOption.IGNORE_CASE)
        private val PLIST_HEIGHT_RX = Regex("<key>height</key>\\s*<integer>(\\d+)</integer>", RegexOption.IGNORE_CASE)
        private val PLIST_REFRESH_RX = Regex("<key>refreshRate</key>\\s*<real>([0-9.]+)</real>", RegexOption.IGNORE_CASE)
        private val SWEEP_PORTS = listOf(
            80, 443, 554, 1900, 3689, 5000, 7000, 7100, 7236,
            8000, 8008, 8009, 8080, 8090, 9000, 42030, 49152, 49153, 50000, 60099
        )
    }
}
