package com.entropic.cast.probe

import android.net.Network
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
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Stack Probe v2 (W0/W1 read-only wireless capability extractor):
 *  1. Runs SSDP M-SEARCH (multicast + unicast fallback) and parses full UPnP service URLs + DIAL Application-URL
 *  2. Runs multi-service mDNS (multicast + QU unicast directly to target:5353) with SRV/TXT parsing
 *  3. Sweeps expanded Smart TV & dongle TCP daemon ports
 *  4. Executes read-only stack enrichers (dynamic-port AirPlay /info + OPTIONS + /stream.xml,
 *     UPnP ConnectionManager GetProtocolInfo, Samsung :8001/api/v2/, Roku :8060, Android TV :6467 TLS CN)
 *  5. Detects local VPN/proxy LAN interception cleanly before Conduit solving.
 */
class CastProbeEngine(
    private val wifiManager: WifiManager,
    private val onLog: (ProbeLogEntry) -> Unit,
    private val onVectorUpdate: (ReceiverVector) -> Unit,
    private val onSinkSnapshot: ((SinkProbeSnapshot) -> Unit)? = null,
    private val wifiNetworkProvider: () -> Network? = { null }
) {
    private val executor = Executors.newFixedThreadPool(32) { r ->
        Thread(r, "cast-probe").apply { isDaemon = true }
    }
    private val probing = AtomicBoolean(false)
    private val probeGen = AtomicLong(0)
    private val listening7236 = AtomicBoolean(false)
    private val listenerGen = AtomicLong(0)
    private val vectorRef = AtomicReference(ReceiverVector())
    @Volatile private var probeFuture: Future<*>? = null
    @Volatile private var listenerSocket: ServerSocket? = null
    // :7236 dial-in log rate limiting: remote IP -> last log timestampMs (bursts stay count-free and quiet)
    private val dialInLastLogMs = ConcurrentHashMap<String, Long>()

    fun isProbing(): Boolean = probing.get()

    fun runFullProbe(
        targetHost: String,
        extraPorts: Set<Int> = emptySet(),
        forceRestart: Boolean = false,
        knownAirPlayPort: Int = 0,
        knownMdnsTxt: Map<String, String> = emptyMap()
    ) {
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
                    val wifiNet = wifiNetworkProvider()
                    log(ProbeLevel.STEP, "PROBE", "=== STACK PROBE v2 START (target=${host.ifBlank { "multicast-only" }}) ===")
                    startWfdListener7236()
                    if (probeGen.get() != myGen) return@submit

                    val ssdp = NetworkDiscovery.discoverSsdp(
                        wifiManager = wifiManager,
                        timeoutMs = 2800,
                        onLog = onLog,
                        unicastTargetHost = host,
                        wifiNetwork = wifiNet
                    )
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
                    val ssdpServerHeader = targetSsdp.firstOrNull { it.server.isNotBlank() }?.server.orEmpty()
                    if (host.isNotBlank() && allLocs.size != targetLocs.size) {
                        log(ProbeLevel.INFO, "SSDP", "Filtered SSDP locations to target $host: ${targetLocs.size}/${allLocs.size}")
                    }

                    var upnpMeta = UpnpMeta()
                    val mergedServices = LinkedHashSet<String>()
                    var dialAppUrl = ""
                    val ssdpPorts = LinkedHashSet<Int>()
                    for (loc in targetLocs) {
                        if (probeGen.get() != myGen) return@submit
                        runCatching {
                            val u = URL(loc)
                            val p = if (u.port > 0) u.port else if (u.protocol.equals("https", true)) 443 else 80
                            ssdpPorts += p
                        }
                        val m = fetchXmlSummary(loc, wifiNet)
                        mergedServices.addAll(m.services)
                        if (dialAppUrl.isBlank() && m.dialApplicationUrl.isNotBlank()) dialAppUrl = m.dialApplicationUrl
                        upnpMeta = mergeUpnpMeta(upnpMeta, m, mergedServices.toList())
                    }
                    if (probeGen.get() != myGen) return@submit

                    val mdnsRecords = NetworkDiscovery.discoverMdnsServices(
                        wifiManager = wifiManager,
                        timeoutMs = 2000,
                        onLog = onLog,
                        wifiNetwork = wifiNet,
                        unicastTargets = listOfNotNull(host.takeIf { it.isNotBlank() })
                    )
                    if (probeGen.get() != myGen) return@submit
                    val targetMdnsRecs = if (host.isNotBlank()) {
                        mdnsRecords.filter { it.hostIp.equals(host, ignoreCase = true) }
                    } else {
                        mdnsRecords
                    }
                    val targetMdnsLines = targetMdnsRecs.map { it.rawLine }
                    val mergedMdnsTxt = LinkedHashMap<String, String>(knownMdnsTxt)
                    val mdnsPorts = LinkedHashSet<Int>()
                    var discoveredAirPlayPort = knownAirPlayPort.takeIf { it in 1..65535 } ?: 0
                    var discoveredRaopPort = 0
                    for (r in targetMdnsRecs) {
                        if (r.port > 0) {
                            mdnsPorts += r.port
                            if (r.serviceType == "_airplay._tcp") {
                                discoveredAirPlayPort = r.port
                            } else if (r.serviceType == "_raop._tcp" && discoveredRaopPort == 0) {
                                discoveredRaopPort = r.port
                            }
                        }
                        mergedMdnsTxt.putAll(r.txt)
                    }
                    if (discoveredAirPlayPort == 0 && discoveredRaopPort > 0) {
                        discoveredAirPlayPort = discoveredRaopPort
                    }

                    val knownApSet = if (discoveredAirPlayPort in 1..65535) setOf(discoveredAirPlayPort) else emptySet()
                    val sweepList = (SWEEP_PORTS + extraPorts + ssdpPorts + mdnsPorts + knownApSet)
                        .filter { it in 1..65535 }.distinct().sorted()
                    val openPorts = ArrayList<Int>()
                    val portResults = LinkedHashMap<Int, PortProbeResult>()
                    var airPlayFacts = AirPlayProbeFacts()
                    var port7100DirectXmlOk = false
                    var proxyIntercepted = false
                    // R5-13: whether a VPN_BLOCKED verdict was decided by CGNAT link
                    // corroboration (below-breadth all-dead sample) rather than probed
                    // breadth — captured once at the classify site so both the WARN log
                    // and the stack archetype can state the deciding basis honestly.
                    var vpnVerdictCgnatCorroborated = false
                    var hostUnreachable = false
                    var dlnaProtoInfo = UpnpProtocolInfoResult()
                    var tizenInfo = TizenInfo()
                    var castFriendlyName = ""
                    var castAvailableApps = emptyMap<String, Boolean>()
                    var vidaaMqttState = VidaaMqttState.UNKNOWN
                    var rokuModel = ""
                    var rokuMediaChannels = emptyList<String>()
                    var androidTvCertCn = ""

                    if (host.isNotBlank()) {
                        log(ProbeLevel.STEP, "SCAN", "Sweeping ${sweepList.size} daemon ports on $host ...")
                        val futures: List<Pair<Int, Future<ConnectOutcome>>> = sweepList.map { p ->
                            p to executor.submit<ConnectOutcome> { probeTcpConnect(host, p, SWEEP_TIMEOUT_MS, wifiNet) }
                        }
                        var refusedCount = 0
                        var timeoutCount = 0
                        for ((p, f) in futures) {
                            if (probeGen.get() != myGen) {
                                futures.forEach { it.second.cancel(true) }
                                return@submit
                            }
                            val outcome: ConnectOutcome = runCatching { f.get() }.getOrNull() ?: ConnectOutcome.TIMEOUT
                            if (probeGen.get() != myGen) {
                                futures.forEach { it.second.cancel(true) }
                                return@submit
                            }
                            when (outcome) {
                                ConnectOutcome.OPEN -> {
                                    openPorts += p
                                    log(ProbeLevel.OK, "$p", "TCP OPEN on $host:$p")
                                }
                                ConnectOutcome.REFUSED -> refusedCount++
                                ConnectOutcome.TIMEOUT -> timeoutCount++
                            }
                        }
                        if (openPorts.isEmpty()) {
                            if (refusedCount == 0 && timeoutCount >= sweepList.size && targetLocs.isEmpty() && targetMdnsLines.isEmpty()) {
                                hostUnreachable = true
                                log(
                                    ProbeLevel.WARN,
                                    "SCAN",
                                    "Host $host UNREACHABLE on WLAN ($timeoutCount/${sweepList.size} TCP timeouts — TV may be off or in Wi-Fi Direct / Miracast mode)"
                                )
                            } else {
                                log(ProbeLevel.WARN, "SCAN", "No TCP ports open from sweep list on $host (refused=$refusedCount, timeout=$timeoutCount)")
                            }
                        } else {
                            log(ProbeLevel.INFO, "SCAN", "Open ports on $host: ${openPorts.joinToString(", ")}")
                            // Audit M-13: parallel bounded HTTP probing with ONE overall deadline —
                            // the old serial loop stalled 30-70 s on hosts with many
                            // TCP-open-but-silent daemons. TLS/binary ports short-circuit inside
                            // the prober; per-socket timeouts stay inside probeHttpRaw.
                            val probedByPort = PortSweep.probePortsParallel(
                                ports = openPorts,
                                deadlineMs = HTTP_PROBE_DEADLINE_MS,
                                maxConcurrent = HTTP_PROBE_CONCURRENCY,
                                prober = { p ->
                                    if (p in TLS_OR_BINARY_PORTS) {
                                        PortProbeResult(p, "TLS", PortVerdict.OPEN_SERVICE, "TLS/binary daemon open", 0L)
                                    } else {
                                        val path = if (p == 7000 || p == 7100 || p == discoveredAirPlayPort) "/info" else "/"
                                        probeHttpRaw(host, p, path, wifiNet)
                                    }
                                }
                            )
                            if (probeGen.get() != myGen) return@submit
                            for ((p, res) in probedByPort) {
                                portResults[p] = res
                                if (res.label == "TLS") {
                                    log(ProbeLevel.OK, "$p", "TLS/binary daemon OPEN on $host:$p")
                                }
                            }
                            val probedHttp = portResults.values.filter { it.label == "HTTP" }
                            val resetCount = probedHttp.count { it.verdict == PortVerdict.CLOSED_OR_REFUSED }
                            // R8-M3: route the dead-probe count through VpnHeuristics so the
                            // accept-then-FIN shape (TCP_ONLY_SILENT — TCP open, GET answered
                            // 0 bytes) counts as "no usable HTTP reply" exactly like reset and
                            // read timeout; the old inline count missed it, letting a mostly-FIN
                            // interceptor with >=1 reset escape VPN classification entirely.
                            val deadCount = VpnHeuristics.deadHttpProbeCount(probedHttp)
                            // Audit M-14: pure dead-HTTP-pattern classifier replaces the old
                            // >=15-probed-ports gate that selective VPN interceptors slipped under.
                            // R3-M13b, revised in R4-1: the phone's OWN link address —
                            // a 100.64.0.0/10 (CGNAT/overlay) renumbering CORROBORATES
                            // an all-dead+reset probe pattern at the minimum sample; it
                            // is never a sufficient VPN signal on its own (consumer CPE
                            // assigns CGNAT space with no VPN anywhere). Never a TV IP.
                            val phoneLinkIp = currentPhoneIpForVpnCheck()
                            proxyIntercepted = VpnHeuristics.classify(
                                openPortCount = openPorts.size,
                                httpProbedCount = probedHttp.size,
                                httpDeadCount = deadCount,
                                httpResetCount = resetCount,
                                phoneIp = phoneLinkIp
                            ) == VpnVerdict.VPN_BLOCKED
                            // R5-13: capture the deciding basis once (both the log below
                            // and the stack archetype read this).
                            vpnVerdictCgnatCorroborated = proxyIntercepted &&
                                VpnHeuristics.decidedByCgnatCorroboration(probedHttp.size, phoneLinkIp)
                            if (proxyIntercepted) {
                                // R5-13: state the DECIDING BASIS. When the CGNAT link
                                // corroborated an all-dead pattern below the probed-breadth
                                // bar, that is the classifier's least-certain path (consumer
                                // CPE assigns 100.64.0.0/10 with no VPN) — the log must not
                                // assert interception with full confidence there.
                                val silentCount = probedHttp.count { it.verdict == PortVerdict.TCP_ONLY_SILENT }
                                val timeoutCount = (deadCount - resetCount - silentCount).coerceAtLeast(0)
                                val cgnatCorroborated = vpnVerdictCgnatCorroborated
                                if (cgnatCorroborated) {
                                    log(
                                        ProbeLevel.WARN,
                                        "SCAN",
                                        "All ${probedHttp.size} HTTP-probed open ports failed on GET (reset=$resetCount, silent=$silentCount, timeout=$timeoutCount) — classified as VPN/proxy interception from the all-dead+reset pattern CORROBORATED by a CGNAT-range link address; some ISP routers assign 100.64.0.0/10 with no VPN at all — if this display is known healthy, re-check its network before trusting the verdict"
                                    )
                                } else {
                                    log(
                                        ProbeLevel.WARN,
                                        "SCAN",
                                        "All ${probedHttp.size} HTTP-probed open ports failed on GET (reset=$resetCount, silent=$silentCount, timeout=$timeoutCount) — local VPN/firewall proxy is intercepting LAN probes"
                                    )
                                }
                            } else {
                                val bannerAirPlayPort = portResults.entries.firstOrNull { (port, res) ->
                                    port != 7100 &&
                                        res.verdict != PortVerdict.CLOSED_OR_REFUSED &&
                                        (res.summary.contains("AirTunes", ignoreCase = true) ||
                                            res.summary.contains("AirPlay", ignoreCase = true))
                                }?.key ?: 0
                                if (discoveredAirPlayPort == 0 && bannerAirPlayPort > 0) {
                                    discoveredAirPlayPort = bannerAirPlayPort
                                    log(ProbeLevel.OK, "AIRPLAY", "Detected dynamic AirPlay/AirTunes daemon on $host:$bannerAirPlayPort from HTTP banner")
                                }
                                val apPortToProbe = when {
                                    7000 in openPorts && portResults[7000]?.verdict != PortVerdict.CLOSED_OR_REFUSED -> 7000
                                    discoveredAirPlayPort in openPorts && portResults[discoveredAirPlayPort]?.verdict != PortVerdict.CLOSED_OR_REFUSED -> discoveredAirPlayPort
                                    bannerAirPlayPort in openPorts -> bannerAirPlayPort
                                    else -> 0
                                }
                                if (apPortToProbe > 0 && probeGen.get() == myGen) {
                                    airPlayFacts = StackProbeEnrichers.probeAirPlayDynamic(host, apPortToProbe, mergedMdnsTxt, onLog, wifiNet)
                                    if (probeGen.get() != myGen) return@submit
                                }
                                if (7100 in openPorts && portResults[7100]?.verdict != PortVerdict.CLOSED_OR_REFUSED && probeGen.get() == myGen) {
                                    val xml7100 = probeHttpRaw(host, 7100, "/stream.xml", wifiNet)
                                    if (probeGen.get() != myGen) return@submit
                                    port7100DirectXmlOk = xml7100.summary.contains("200 OK", ignoreCase = true)
                                }
                                if (upnpMeta.connectionManagerControlUrl.isNotBlank() && probeGen.get() == myGen) {
                                    dlnaProtoInfo = StackProbeEnrichers.probeUpnpGetProtocolInfoFull(upnpMeta.connectionManagerControlUrl, onLog, wifiNet)
                                }
                                if (8001 in openPorts && portResults[8001]?.verdict != PortVerdict.CLOSED_OR_REFUSED && probeGen.get() == myGen) {
                                    tizenInfo = StackProbeEnrichers.probeSamsungTizen(host, onLog, wifiNet)
                                }
                                if (8008 in openPorts && portResults[8008]?.verdict != PortVerdict.CLOSED_OR_REFUSED && probeGen.get() == myGen) {
                                    castFriendlyName = StackProbeEnrichers.probeCastEurekaName(host, onLog, wifiNet)
                                }
                                if (8009 in openPorts && probeGen.get() == myGen) {
                                    castAvailableApps = WireMicroKernels.probeCastAppAvailability(host, onLog = onLog, wifiNetwork = wifiNet)
                                }
                                if (36669 in openPorts && probeGen.get() == myGen) {
                                    vidaaMqttState = WireMicroKernels.probeVidaaMqttConnack(host, onLog = onLog, wifiNetwork = wifiNet)
                                }
                                if (8060 in openPorts && portResults[8060]?.verdict != PortVerdict.CLOSED_OR_REFUSED && probeGen.get() == myGen) {
                                    rokuModel = StackProbeEnrichers.probeRokuEcp(host, onLog, wifiNet)
                                    rokuMediaChannels = com.entropic.cast.stream.RokuEcpLauncher.queryMediaChannels(host, wifiNetwork = wifiNet)
                                    if (rokuMediaChannels.isNotEmpty()) {
                                        log(ProbeLevel.OK, "ROKU_ECP", "Installed Roku cast channels: ${rokuMediaChannels.joinToString(",")}")
                                    }
                                }
                                if (6467 in openPorts && probeGen.get() == myGen) {
                                    androidTvCertCn = StackProbeEnrichers.probeAndroidTvCertCn(host, onLog, wifiNet)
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

                    val classicClearAirPlay = 7000 in verifiedOpenPorts &&
                        7100 in verifiedOpenPorts &&
                        port7100DirectXmlOk &&
                        airPlayFacts.rtspResponded &&
                        !airPlayFacts.sawAuthWall
                    val effectiveAirPlayFairPlay = if (classicClearAirPlay) false else airPlayFacts.requiresFairPlay
                    val webOsDetected = (3000 in verifiedOpenPorts || 3001 in verifiedOpenPorts) ||
                        targetSsdp.any { it.st.contains("webos", true) || it.server.contains("webOS", true) } ||
                        upnpMeta.manufacturer.contains("LG", ignoreCase = true) && (3000 in verifiedOpenPorts || 3001 in verifiedOpenPorts)
                    val vidaaDetected = (36669 in verifiedOpenPorts) ||
                        ssdpServerHeader.contains("VIDAA", ignoreCase = true) ||
                        upnpMeta.manufacturer.contains("Hisense", ignoreCase = true) && 36669 in verifiedOpenPorts

                    val preSnap = SinkProbeSnapshot(
                        targetHost = host,
                        openPorts = verifiedOpenPorts,
                        portResults = portResults,
                        ssdpLocations = targetLocs,
                        ssdpServerHeader = ssdpServerHeader,
                        mdnsReplies = targetMdnsLines,
                        mdnsTxt = mergedMdnsTxt,
                        upnpUdn = upnpMeta.udn,
                        upnpFriendlyName = upnpMeta.friendlyName
                            .ifBlank { castFriendlyName }
                            .ifBlank { mergedMdnsTxt["fn"].orEmpty() }
                            .ifBlank { tizenInfo.modelName },
                        upnpModelName = upnpMeta.modelName.ifBlank { tizenInfo.model.ifBlank { rokuModel } },
                        upnpManufacturer = upnpMeta.manufacturer,
                        upnpServices = upnpMeta.services,
                        avTransportControlUrl = upnpMeta.avTransportControlUrl,
                        avTransportEventSubUrl = upnpMeta.avTransportEventSubUrl,
                        connectionManagerControlUrl = upnpMeta.connectionManagerControlUrl,
                        dlnaSinkSchemes = dlnaProtoInfo.schemes,
                        dlnaSinkMimes = dlnaProtoInfo.mimes,
                        dialApplicationUrl = dialAppUrl,
                        airPlayPort = airPlayFacts.port.takeIf { it > 0 } ?: discoveredAirPlayPort,
                        airPlayServerHeader = airPlayFacts.serverHeader,
                        airPlayStreamWidth = airPlayFacts.width,
                        airPlayStreamHeight = airPlayFacts.height,
                        airPlayFeaturesHex = airPlayFacts.featuresHex,
                        airPlayRequiresFairPlay = effectiveAirPlayFairPlay,
                        airPlayHapPairable = airPlayFacts.hapPairable,
                        airPlayRtspResponded = airPlayFacts.rtspResponded,
                        port7100DirectXmlOk = port7100DirectXmlOk,
                        castTls8009Open = 8009 in verifiedOpenPorts,
                        castAvailableApps = castAvailableApps,
                        tizenOs = tizenInfo.os,
                        tizenModel = tizenInfo.modelName.ifBlank { tizenInfo.model },
                        tizenTokenAuth = tizenInfo.tokenAuthSupport,
                        webOsDetected = webOsDetected,
                        vidaaDetected = vidaaDetected,
                        vidaaMqttState = vidaaMqttState.wireName,
                        rokuModel = rokuModel,
                        rokuMediaChannels = rokuMediaChannels,
                        androidTvCertCn = androidTvCertCn,
                        msMice7250Open = 7250 in verifiedOpenPorts,
                        wfdMiracastPeerFound = WifiP2pMiracastScanner.hasRecentWfdSink(),
                        proxyIntercepted = proxyIntercepted,
                        hostUnreachable = hostUnreachable
                    )
                    val archetype = if (proxyIntercepted) {
                        // R5-13: carry the corroboration basis into the archetype the
                        // chooser/report renders — the blanket assertion overstated
                        // certainty exactly where the classifier is least sure.
                        if (vpnVerdictCgnatCorroborated) {
                            "Blocked by local VPN / firewall proxy (all probes dead, CGNAT link corroborating)"
                        } else {
                            "Blocked by local VPN / firewall proxy"
                        }
                    } else {
                        StackProbeEnrichers.classifyArchetype(preSnap)
                    }
                    val finalSnap = preSnap.copy(stackArchetype = archetype)

                    val summary = "$archetype | Open=${verifiedOpenPorts.size} | SSDP=${targetLocs.size}/${allLocs.size} | mDNS=${targetMdnsLines.size}/${mdnsRecords.size}"
                    val updated = vectorRef.updateAndGet {
                        it.copy(
                            targetHost = host,
                            openPorts = verifiedOpenPorts,
                            ssdpLocations = targetLocs,
                            mdnsReplies = targetMdnsLines,
                            lastReason = summary
                        )
                    }
                    if (probeGen.get() != myGen) return@submit
                    onVectorUpdate(updated)
                    onSinkSnapshot?.invoke(finalSnap)
                    log(ProbeLevel.OK, "DONE", "=== PROBE COMPLETE: $summary ===")
                } catch (t: Throwable) {
                    // A mid-probe crash must not vanish: log it and still fire onSinkSnapshot with a
                    // minimal empty-state snapshot so listeners reset (the UI's probingNow flag is
                    // cleared only via onSinkSnapshot).
                    if (probeGen.get() == myGen) {
                        log(ProbeLevel.FAIL, "PROBE", "Probe task crashed: ${t.javaClass.simpleName}: ${t.message}")
                        onSinkSnapshot?.invoke(SinkProbeSnapshot(targetHost = host))
                    }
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
            if (probeGen.get() != myGen) fut.cancel(true)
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
                        // Wildcard bind on purpose: android.net.Network has no
                        // bindSocket(ServerSocket) overload (only Socket / DatagramSocket /
                        // FileDescriptor), and a Network routing mark would not affect inbound
                        // connections anyway — the kernel delivers dial-ins to the bound port
                        // regardless of the default route, and replies follow the established
                        // connection. Wi-Fi pinning stays on the outbound probe sockets.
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
                        // Rate-limit the dial-in log (max one line per remote per 30s) so a chatty or
                        // flooding LAN host cannot spam the probe log connection after connection.
                        val now = System.currentTimeMillis()
                        val lastLoggedAt = dialInLastLogMs[remote] ?: 0L
                        if (now - lastLoggedAt >= 30_000L) {
                            dialInLastLogMs[remote] = now
                            trimDialInLogLru()
                            log(ProbeLevel.OK, "7236", "INBOUND DIAL-IN from $remote!")
                        }
                        onVectorUpdate(vectorRef.updateAndGet { it.copy(wfdDialIn7236 = PortVerdict.OPEN_SERVICE) })
                        client.use { sock ->
                            runCatching {
                                sock.soTimeout = 2000
                                val buf = ByteArray(1024)
                                val n = sock.getInputStream().read(buf)
                                if (n > 0) {
                                    val text = String(buf, 0, n, Charsets.UTF_8).replace("\r", "\\r").replace("\n", "\\n")
                                    log(ProbeLevel.INFO, "7236", "RX ($n B): ${text.take(200)}")
                                }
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

    private enum class ConnectOutcome { OPEN, REFUSED, TIMEOUT }

    /**
     * R3-M13b (revised in R4-1): the PHONE's own Wi-Fi link address for the CGNAT
     * CORROBORATION check — the address only lowers the all-dead pattern's breadth bar;
     * it never produces a VPN verdict on its own, so a consumer CPE that legitimately
     * assigns 100.64.0.0/10 to the LAN cannot blank out healthy probes. The platform
     * connectionInfo/ipAddress pair is deprecated-but-required for this read on API 30-36
     * (same class of intentional use as the consent startActivityForResult); it yields 0
     * without a Wi-Fi link, which formats to "0.0.0.0" and fails isCgnat harmlessly.
     */
    @Suppress("DEPRECATION")
    private fun currentPhoneIpForVpnCheck(): String = runCatching {
        val raw = wifiManager.connectionInfo.ipAddress
        String.format(
            Locale.US, "%d.%d.%d.%d",
            raw and 0xFF, (raw shr 8) and 0xFF, (raw shr 16) and 0xFF, (raw shr 24) and 0xFF
        )
    }.getOrDefault("")

    private fun probeTcpConnect(host: String, port: Int, timeoutMs: Int, wifiNet: Network? = null): ConnectOutcome =
        try {
            Socket().use { s ->
                // Null wifiNet is a normal pre-callback skip; a failed bind of a non-null network means
                // we silently fell back to the (possibly VPN) default route — log it, do not fail the probe.
                if (wifiNet != null) {
                    try {
                        wifiNet.bindSocket(s)
                    } catch (t: Throwable) {
                        log(ProbeLevel.WARN, "PROBE", "Wi-Fi network bindSocket failed for $host:$port (${t.message}); probing on default route")
                    }
                }
                s.connect(InetSocketAddress(host, port), timeoutMs)
                ConnectOutcome.OPEN
            }
        } catch (_: SocketTimeoutException) {
            ConnectOutcome.TIMEOUT
        } catch (_: java.net.ConnectException) {
            ConnectOutcome.REFUSED
        } catch (uhe: java.net.UnknownHostException) {
            // DNS failure: honest to keep the TIMEOUT mapping (a host that cannot be resolved behaves
            // like "did not answer" in the sweep verdict below), but make the root cause visible.
            log(ProbeLevel.WARN, "PROBE", "DNS could not resolve $host (port $port): ${uhe.message}")
            ConnectOutcome.TIMEOUT
        } catch (_: Throwable) {
            ConnectOutcome.TIMEOUT
        }

    private fun probeHttpRaw(host: String, port: Int, path: String, wifiNet: Network? = null): PortProbeResult {
        val t0 = System.nanoTime()
        return try {
            Socket().use { sock ->
                // Null wifiNet is a normal pre-callback skip; a failed bind of a non-null network means
                // we silently fell back to the (possibly VPN) default route — log it, do not fail the probe.
                if (wifiNet != null) {
                    try {
                        wifiNet.bindSocket(sock)
                    } catch (t: Throwable) {
                        log(ProbeLevel.WARN, "PROBE", "Wi-Fi network bindSocket failed for $host:$port (${t.message}); probing on default route")
                    }
                }
                sock.connect(InetSocketAddress(host, port), 1300)
                sock.soTimeout = 1500
                val out = OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII)
                out.write("GET $path HTTP/1.1\r\nHost: ${hostHeader(host, port)}\r\nConnection: close\r\nUser-Agent: EntropicCast/0.1.0-probe\r\n\r\n")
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
        val manufacturer: String = "",
        val services: List<String> = emptyList(),
        val avTransportControlUrl: String = "",
        val avTransportEventSubUrl: String = "",
        val connectionManagerControlUrl: String = "",
        val dialApplicationUrl: String = ""
    )

    private fun mergeUpnpMeta(cur: UpnpMeta, m: UpnpMeta, mergedServices: List<String>): UpnpMeta {
        val preferNewAvt = m.avTransportControlUrl.isNotBlank() && cur.avTransportControlUrl.isBlank()
        return UpnpMeta(
            udn = if (preferNewAvt || cur.udn.isBlank()) m.udn.ifBlank { cur.udn } else cur.udn,
            friendlyName = if (preferNewAvt || cur.friendlyName.isBlank()) m.friendlyName.ifBlank { cur.friendlyName } else cur.friendlyName,
            modelName = if (preferNewAvt || cur.modelName.isBlank()) m.modelName.ifBlank { cur.modelName } else cur.modelName,
            manufacturer = if (preferNewAvt || cur.manufacturer.isBlank()) m.manufacturer.ifBlank { cur.manufacturer } else cur.manufacturer,
            services = mergedServices,
            avTransportControlUrl = cur.avTransportControlUrl.ifBlank { m.avTransportControlUrl },
            avTransportEventSubUrl = cur.avTransportEventSubUrl.ifBlank { m.avTransportEventSubUrl },
            connectionManagerControlUrl = cur.connectionManagerControlUrl.ifBlank { m.connectionManagerControlUrl },
            dialApplicationUrl = cur.dialApplicationUrl.ifBlank { m.dialApplicationUrl }
        )
    }

    private fun fetchXmlSummary(urlStr: String, wifiNet: Network?): UpnpMeta =
        fetchUpnpMetaFromUrl(urlStr, onLog, wifiNet)

    /**
     * Keeps [dialInLastLogMs] bounded (audit Low-24): a flooding LAN host rotating source
     * IPs could otherwise grow the rate-limit map without limit. Oldest entries are
     * evicted past [DIAL_IN_LOG_LRU_CAP]; removal is value-guarded so concurrent trims
     * cannot evict a fresher timestamp racing in between read and remove.
     */
    private fun trimDialInLogLru() {
        if (dialInLastLogMs.size <= DIAL_IN_LOG_LRU_CAP) return
        val excess = dialInLastLogMs.size - DIAL_IN_LOG_LRU_CAP
        val oldest = dialInLastLogMs.entries.sortedBy { it.value }.take(excess)
        for (e in oldest) dialInLastLogMs.remove(e.key, e.value)
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val SWEEP_TIMEOUT_MS = 650
        /** Overall wall-clock budget for the parallel per-port HTTP probe phase (audit M-13). */
        private const val HTTP_PROBE_DEADLINE_MS = 10_000L
        /** Bounded concurrency for the parallel per-port HTTP probe phase (audit M-13). */
        private const val HTTP_PROBE_CONCURRENCY = 6
        /** LRU cap for the :7236 dial-in rate-limit map (audit Low-24). */
        private const val DIAL_IN_LOG_LRU_CAP = 256

        /**
         * R8-M2: worst-case wall-clock budget of ONE full probe against a rich TV, for
         * callers that block on the completion callback (the bridge's `probe_and_solve`
         * lane). The engine fires `onSinkSnapshot` exactly once — at completion or on a
         * crash — so this budget is only a safety cap against a wedged probe, never a
         * truncated-result deadline. Sum of the fixed phase budgets: SSDP 2.8 s +
         * per-location UPnP XML fetches (2.0 s connect + 2.5 s read each; target-filtered,
         * typically 1–3) + mDNS 2.0 s + the 650 ms TCP sweep + the 10 s parallel
         * HTTP-probe deadline + the sequential per-stack enrichers (AirPlay dynamic,
         * /stream.xml, UPnP GetProtocolInfo, Tizen :8001, Eureka :8008, Cast availability
         * :8009, VIDAA MQTT, Roku ECP, ATV :6467 TLS — each bounded ~1.5–4 s).
         * The bridge's old flat 14 s await fired PROBE_TIMEOUT against healthy receivers
         * whose real probe takes 18–28 s.
         */
        const val PROBE_WALL_BUDGET_MS = 60_000L
        private val SERVICE_TYPE_RX = Regex("<(?:[A-Za-z0-9_.-]+:)?serviceType[^>]*>([^<]+)</(?:[A-Za-z0-9_.-]+:)?serviceType>", RegexOption.IGNORE_CASE)
        private val SERVICE_BLOCK_RX = Regex("<(?:[A-Za-z0-9_.-]+:)?service\\b[^>]*>([\\s\\S]*?)</(?:[A-Za-z0-9_.-]+:)?service>", RegexOption.IGNORE_CASE)
        private val TLS_OR_BINARY_PORTS = setOf(
            443, 1926, 2067, 3001, 5555, 6466, 6467, 7250, 7345,
            7382, 7385, 7386, 7387, 7388, 7389, 7390, 7395, 7400,
            8002, 8009, 8121, 25123, 29736, 36669, 36670, 38400,
            39458, 49200, 49300, 52020, 52030, 55000, 56789
        )
        private val SWEEP_PORTS = listOf(
            80, 443, 554, 1900, 1925, 1926, 2067, 3000, 3001, 3689, 5000, 5555,
            6466, 6467, 7000, 7100, 7236, 7250, 7345,
            7382, 7385, 7386, 7387, 7388, 7389, 7390, 7395, 7400, 7678,
            8000, 8001, 8002, 8008, 8009, 8060, 8080, 8090, 8121,
            9000, 9080, 9197, 25123, 29736, 36669, 36670, 38400, 39458,
            42030, 49152, 49153, 49200, 49300, 50000, 52020, 52030, 55000, 56789, 60099
        )

        /**
         * Fast ~2.8s SSDP + UPnP XML refresh for receivers whose UPnP HTTP port changes across
         * sessions or app transitions (e.g. Android Cling / CyberLink ephemeral ports).
         * The XML fetch is opened through [wifiNetwork] when supplied (audit H-3); a null
         * network (the legacy 3-arg call) falls back to the process-bound default route.
         */
        fun refreshAvTransportControlUrl(
            wifiManager: WifiManager,
            targetHost: String,
            onLog: (ProbeLogEntry) -> Unit,
            wifiNetwork: Network? = null
        ): String? {
            val host = targetHost.trim()
            if (host.isBlank()) return null
            val ssdp = NetworkDiscovery.discoverSsdp(
                wifiManager = wifiManager,
                timeoutMs = 2800, // MX: 2 allows replies up to 2s after send; +800ms transit slack
                onLog = onLog,
                unicastTargetHost = host,
                wifiNetwork = wifiNetwork
            )
            val locs = ssdp.filter { dev ->
                dev.sourceIp.equals(host, ignoreCase = true) ||
                    runCatching { URL(dev.location).host }.getOrNull().equals(host, ignoreCase = true)
            }.map { it.location }.filter { it.startsWith("http") }.distinct()
            for (loc in locs) {
                val meta = fetchUpnpMetaFromUrl(loc, onLog, wifiNetwork)
                if (meta.avTransportControlUrl.isNotBlank()) {
                    return meta.avTransportControlUrl
                }
            }
            return null
        }

        private fun fetchUpnpMetaFromUrl(urlStr: String, onLog: (ProbeLogEntry) -> Unit, wifiNetwork: Network? = null): UpnpMeta {
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "DLNA", "Fetching $urlStr ..."))
            var conn: HttpURLConnection? = null
            try {
                val c = (ProbeNet.openConnection(wifiNetwork, URL(urlStr)) as HttpURLConnection).apply {
                    connectTimeout = 2000
                    readTimeout = 2500
                    requestMethod = "GET"
                }
                conn = c
                val code = c.responseCode
                val dialAppUrl = c.getHeaderField("Application-URL")?.trim().orEmpty()
                val body = if (code in 200..299) {
                    c.inputStream?.let { readLimitedUtf8(it, 32_000) }.orEmpty()
                } else {
                    ""
                }
                val udn = extractTag(body, "UDN").orEmpty()
                val name = extractTag(body, "friendlyName")
                val model = extractTag(body, "modelName")
                val mfg = extractTag(body, "manufacturer")
                val services = SERVICE_TYPE_RX
                    .findAll(body).map { it.groupValues[1].substringAfter(":service:") }.toList()
                val avtControl = resolveServiceUrl(urlStr, body, ":service:AVTransport:", "controlURL")
                val avtEvent = resolveServiceUrl(urlStr, body, ":service:AVTransport:", "eventSubURL")
                val cmControl = resolveServiceUrl(urlStr, body, ":service:ConnectionManager:", "controlURL")
                val dialSuffix = if (dialAppUrl.isNotBlank()) " | DIAL=$dialAppUrl" else ""
                onLog(
                    ProbeLogEntry(
                        System.currentTimeMillis(),
                        if (code in 200..299) ProbeLevel.OK else ProbeLevel.WARN,
                        "DLNA",
                        "HTTP $code | name=${name ?: "?"} | mfg=${mfg ?: "?"} | model=${model ?: "?"} | services=${services.joinToString(",")}$dialSuffix"
                    )
                )
                return UpnpMeta(udn, name.orEmpty(), model.orEmpty(), mfg.orEmpty(), services, avtControl, avtEvent, cmControl, dialAppUrl)
            } catch (err: Throwable) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "DLNA", "Failed fetching $urlStr: ${err.message}"))
                return UpnpMeta()
            } finally {
                runCatching { conn?.disconnect() }
            }
        }

        private fun resolveServiceUrl(locationUrl: String, xml: String, serviceNeedle: String, tag: String): String {
            val raw = SERVICE_BLOCK_RX.findAll(xml)
                .map { it.groupValues[1] }
                .firstOrNull { it.contains(serviceNeedle, ignoreCase = true) }
                ?.let { extractTag(it, tag) }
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
    }
}
