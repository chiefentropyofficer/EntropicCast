package com.entropic.cast.probe

import android.net.Network
import android.net.wifi.WifiManager
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.SsdpDevice
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class MdnsServiceRecord(
    val hostIp: String,
    val serviceType: String,
    val instanceName: String = "",
    val port: Int = 0,
    val txt: Map<String, String> = emptyMap(),
    val rawLine: String = ""
)

/** `Host:` header value with correct IPv6 bracketing: `[fe80::1]:7000` vs `192.0.2.5:7000`. */
internal fun hostHeader(host: String, port: Int): String =
    if (host.contains(':') && !host.startsWith('[')) "[$host]:$port" else "$host:$port"

/**
 * Multi-protocol local discovery for casting receivers:
 *  - SSDP M-SEARCH (multicast 239.255.255.250:1900 + optional unicast targets:1900),
 *    sent for `ssdp:all` AND targeted root/AVTransport/MediaRenderer STs (audit Low-21)
 *  - mDNS PTR queries across AirPlay, RAOP, Google Cast, MS-MICE (_display),
 *    Android TV Remote v2, VizioCast, and EntropicSink with:
 *      (a) Wi-Fi Network socket binding + explicit IP_MULTICAST_IF (TX) and joinGroup (RX)
 *      (b) Parallel ephemeral-port RFC 6762 QU (unicast-response) queries to 224.0.0.251:5353
 *          AND direct unicast target:5353 queries to bypass router multicast drops & mdnsd contention.
 */
object NetworkDiscovery {

    private val MDNS_SERVICE_QUERIES = listOf(
        "_airplay._tcp.local",
        "_raop._tcp.local",
        "_googlecast._tcp.local",
        "_display._tcp.local",
        "_androidtvremote2._tcp.local",
        "_viziocast._tcp.local",
        "_entropicsink._tcp.local",
        "_services._dns-sd._udp.local"
    )

    /**
     * Targeted SSDP search targets sent ALONGSIDE `ssdp:all` (audit Low-21): some picky
     * stacks (certain TVs / embedded renderers) only answer an ST they actually implement
     * and ignore wildcard searches entirely.
     */
    private val SSDP_SEARCH_TARGETS = listOf(
        "ssdp:all",
        "upnp:rootdevice",
        "urn:schemas-upnp-org:service:AVTransport:1",
        "urn:schemas-upnp-org:device:MediaRenderer:1"
    )

    private fun buildMsearch(st: String, hostHeader: String): ByteArray = (
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $hostHeader\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 2\r\n" +
            "ST: $st\r\n\r\n"
        ).toByteArray(Charsets.US_ASCII)

    fun discoverSsdp(
        wifiManager: WifiManager,
        timeoutMs: Int = 2800,
        onLog: (ProbeLogEntry) -> Unit,
        unicastTargetHost: String = "",
        wifiNetwork: Network? = null,
        unicastTargets: Collection<String> = emptyList()
    ): List<SsdpDevice> {
        val lock = runCatching {
            wifiManager.createMulticastLock("entropic-ssdp").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val found = LinkedHashMap<String, SsdpDevice>()
        try {
            val group = InetAddress.getByName("239.255.255.250")

            val allUnicast = LinkedHashSet<String>().apply {
                val primary = unicastTargetHost.trim()
                if (primary.isNotEmpty()) add(primary)
                for (t in unicastTargets) {
                    val clean = t.trim()
                    if (clean.isNotEmpty()) add(clean)
                }
            }

            DatagramSocket().use { sock ->
                // A null wifiNetwork is a normal pre-callback skip; a failed bind of a non-null
                // network means we silently fell back to the (possibly VPN) default route — say so.
                if (wifiNetwork != null) {
                    try {
                        wifiNetwork.bindSocket(sock)
                    } catch (t: Throwable) {
                        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "SSDP", "Wi-Fi network bindSocket failed (${t.message}); SSDP proceeds on default route"))
                    }
                }
                sock.soTimeout = 500
                // Audit Low-21: targeted STs (rootdevice / AVTransport / MediaRenderer) are sent
                // alongside ssdp:all — picky devices answer only an ST they implement. Each ST is
                // still sent twice, preserving the legacy loss-robustness double-send.
                for (st in SSDP_SEARCH_TARGETS) {
                    val msg = buildMsearch(st, "239.255.255.250:1900")
                    runCatching { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
                    runCatching { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
                }
                for (target in allUnicast) {
                    runCatching {
                        val uniAddr = InetAddress.getByName(target)
                        for (st in SSDP_SEARCH_TARGETS) {
                            val uniMsg = buildMsearch(st, hostHeader(target, 1900))
                            sock.send(DatagramPacket(uniMsg, uniMsg.size, uniAddr, 1900))
                        }
                    }
                }
                val uniTag = if (allUnicast.isNotEmpty()) " + unicast ${allUnicast.joinToString(",")}:1900" else ""
                onLog(
                    ProbeLogEntry(
                        System.currentTimeMillis(),
                        ProbeLevel.STEP,
                        "SSDP",
                        "Sent M-SEARCH x${SSDP_SEARCH_TARGETS.size} STs (${SSDP_SEARCH_TARGETS.joinToString(", ")}) to 239.255.255.250:1900$uniTag"
                    )
                )

                val buf = ByteArray(4096)
                val deadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
                while (System.nanoTime() - deadlineNs < 0L) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val raw = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                        // Start-line gate before header parsing: only HTTP/1.x 200 replies to our
                        // M-SEARCH are discovery replies. Unsolicited NOTIFY alive announcements
                        // can never reach this socket (audit Low-21): it neither joins the
                        // 239.255.255.250 multicast group nor binds :1900 — it only sends to the
                        // group and reads unicast replies to its own ephemeral port — so a NOTIFY
                        // branch here was unreachable dead code. M-SEARCH echoes and other
                        // datagrams are not discovery replies either.
                        val firstLine = raw.lineSequence().firstOrNull().orEmpty()
                        val isMsearchReply = firstLine.startsWith("HTTP/1.", ignoreCase = true) && firstLine.contains(" 200 ")
                        if (!isMsearchReply) continue
                        val headers = parseHeaders(raw)
                        val loc = headers["location"].orEmpty()
                        val st = headers["st"].orEmpty()
                        val srv = headers["server"].orEmpty()
                        val usn = headers["usn"].orEmpty()
                        if (loc.isBlank() && st.isBlank() && srv.isBlank() && usn.isBlank() &&
                            headers["nt"].isNullOrBlank()
                        ) {
                            continue // carries no ST/NT/USN/LOCATION/server signal — not a usable reply
                        }
                        val src = pkt.address?.hostAddress.orEmpty()
                        val key = "$loc|$st|$src"
                        if (found.putIfAbsent(key, SsdpDevice(loc, srv, st, usn, src)) == null) {
                            onLog(
                                ProbeLogEntry(
                                    System.currentTimeMillis(),
                                    ProbeLevel.OK,
                                    "SSDP",
                                    "Reply from $src | ST=$st | LOC=$loc | SERVER=$srv"
                                )
                            )
                        }
                    } catch (_: SocketTimeoutException) {
                        // keep listening until deadline
                    }
                }
            }
            if (found.isEmpty()) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "SSDP", "No SSDP replies within ${timeoutMs}ms"))
            }
        } catch (t: Throwable) {
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "SSDP", "SSDP error: ${t.message}"))
        } finally {
            runCatching { lock?.release() }
        }
        return found.values.toList()
    }

    /** Dedup key for one mDNS service identity: host IP | service type | instance name.
     *  Audit Low-23: the key used to include the PORT, so the `existing.port == 0` ->
     *  `rec.port > 0` upgrade merge below could never fire — PTR-only (port 0) and later
     *  SRV (port N) records for the same service landed under different keys and produced
     *  duplicate rows per service. The port now merges into the existing record instead. */
    fun mdnsDedupKey(rec: MdnsServiceRecord): String =
        "${rec.hostIp}|${rec.serviceType}|${rec.instanceName}"

    /**
     * Pure merge decision for the mDNS dedup map: returns the record to store under
     * [mdnsDedupKey] — [rec] itself when it is new, a merged upgrade when it carries a
     * bigger TXT set, upgrades a port-0 record, or REFRESHES a changed SRV port (R6: a
     * dynamic-port receiver that restarted on a new port with an unchanged TXT key count
     * must not keep pointing at the dead port), or null when it adds nothing (caller keeps
     * the existing record and does not log a duplicate row). A merged record takes the
     * newer SRV port when [rec] has one. Public + pure for JVM tests.
     */
    fun mergeMdnsRecord(existing: MdnsServiceRecord?, rec: MdnsServiceRecord): MdnsServiceRecord? {
        if (existing == null) return rec
        val addsTxt = rec.txt.any { (k, v) -> existing.txt[k] != v }
        val addsPort = existing.port == 0 && rec.port > 0
        val changesPort = rec.port > 0 && existing.port > 0 && rec.port != existing.port
        if (!addsTxt && !addsPort && !changesPort) return null
        val mergedPort = if (rec.port > 0) rec.port else existing.port
        val mergedTxt = LinkedHashMap(existing.txt).apply { putAll(rec.txt) }
        return existing.copy(
            port = mergedPort,
            txt = mergedTxt,
            rawLine = formatRecordLine(rec.hostIp, rec.serviceType, rec.instanceName, mergedPort, mergedTxt)
        )
    }

    fun discoverMdnsServices(
        wifiManager: WifiManager,
        timeoutMs: Int = 2400,
        onLog: (ProbeLogEntry) -> Unit,
        wifiNetwork: Network? = null,
        unicastTargets: Collection<String> = emptyList()
    ): List<MdnsServiceRecord> {
        val lock = runCatching {
            wifiManager.createMulticastLock("entropic-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val records = ConcurrentHashMap<String, MdnsServiceRecord>()
        val mergeLock = Any()
        var mcastSock: MulticastSocket? = null
        var quSock: DatagramSocket? = null
        var quReader: Thread? = null
        var joinedGroupAddr: InetSocketAddress? = null
        var joinedIf: NetworkInterface? = null
        var joinedLegacy = false
        val mdnsGroup = InetAddress.getByName("224.0.0.251")
        val cleanUnicast = unicastTargets.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        fun ingestPacket(data: ByteArray, offset: Int, length: Int, src: String) {
            if (length < 12) return
            val qr = (data[offset + 2].toInt() and 0x80) != 0
            if (!qr) return
            val parsed = parseDnsResponse(data, offset, length, src)
            synchronized(mergeLock) {
                if (parsed.isEmpty()) {
                    val ascii = extractPrintableAscii(data, offset, length)
                    val lower = ascii.lowercase(Locale.ROOT)
                    val matchedType = detectServiceTypeInText(lower) ?: return
                    val line = "$src (${length}B): ${ascii.take(360)}"
                    val key = "$src|$matchedType|raw|${line.hashCode()}"
                    if (records.putIfAbsent(key, MdnsServiceRecord(src, matchedType, rawLine = line)) == null) {
                        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "mDNS", line))
                    }
                } else {
                    for (rec in parsed) {
                        val key = mdnsDedupKey(rec)
                        val existing = records[key]
                        val merged = mergeMdnsRecord(existing, rec)
                        if (merged == null) continue
                        records[key] = merged
                        if (existing == null) {
                            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "mDNS", merged.rawLine))
                        }
                    }
                }
            }
        }

        try {
            val wifiIf = findActiveWifiInterface()
            runCatching {
                val ms = MulticastSocket(null)
                try {
                    ms.reuseAddress = true
                    // A null wifiNetwork is a normal pre-callback skip; a failed bind of a non-null
                    // network means we silently fell back to the (possibly VPN) default route — say so.
                    if (wifiNetwork != null) {
                        try {
                            wifiNetwork.bindSocket(ms)
                        } catch (t: Throwable) {
                            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "mDNS", "Wi-Fi network bindSocket failed for multicast :5353 (${t.message}); using default route"))
                        }
                    }
                    ms.bind(InetSocketAddress(5353))
                    val grpSockAddr = InetSocketAddress(mdnsGroup, 5353)
                    if (wifiIf != null) {
                        // Set BOTH outgoing multicast TX interface (IP_MULTICAST_IF) and RX group membership
                        runCatching { ms.networkInterface = wifiIf }
                        ms.joinGroup(grpSockAddr, wifiIf)
                        joinedGroupAddr = grpSockAddr
                        joinedIf = wifiIf
                    } else {
                        @Suppress("DEPRECATION")
                        ms.joinGroup(mdnsGroup)
                        joinedLegacy = true
                    }
                    mcastSock = ms
                } catch (t: Throwable) {
                    runCatching { ms.close() }
                    throw t
                }
            }

            // Second ephemeral-port socket for RFC 6762 QU (unicast-response) + direct unicast target:5353
            // queries; avoids router Wi-Fi multicast-reply drops and Android mdnsd :5353 contention.
            val uni = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    // Null wifiNetwork is a normal pre-callback skip; a failed bind of a non-null
                    // network means we silently fell back to the (possibly VPN) default route — say so.
                    if (wifiNetwork != null) {
                        try {
                            wifiNetwork.bindSocket(this)
                        } catch (t: Throwable) {
                            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "mDNS", "Wi-Fi network bindSocket failed for QU socket (${t.message}); using default route"))
                        }
                    }
                    bind(InetSocketAddress(0))
                    soTimeout = 350
                }
            }.getOrNull()
            quSock = uni

            val qmQueries = MDNS_SERVICE_QUERIES.map { buildDnsPtrQuery(it, unicastResponse = false) }
            val quQueries = MDNS_SERVICE_QUERIES.map { buildDnsPtrQuery(it, unicastResponse = true) }

            val deadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
            val msRef = mcastSock
            if (msRef != null) {
                msRef.soTimeout = 350
                for (q in qmQueries) runCatching { msRef.send(DatagramPacket(q, q.size, mdnsGroup, 5353)) }
            }
            if (uni != null) {
                for (q in quQueries) {
                    runCatching { uni.send(DatagramPacket(q, q.size, mdnsGroup, 5353)) }
                    for (target in cleanUnicast) {
                        runCatching {
                            val addr = InetAddress.getByName(target)
                            uni.send(DatagramPacket(q, q.size, addr, 5353))
                        }
                    }
                }
            }

            val modeDesc = buildString {
                when {
                    joinedIf != null -> append("multicast:5353@${joinedIf!!.name}")
                    joinedLegacy -> append("multicast:5353")
                    else -> append("unicast:ephemeral")
                }
                if (uni != null && msRef != null) append("+QU")
                if (cleanUnicast.isNotEmpty()) append("+direct[${cleanUnicast.joinToString(",")}]")
            }
            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.STEP,
                    "mDNS",
                    "Queried ${MDNS_SERVICE_QUERIES.size} cast/control services ($modeDesc)"
                )
            )

            // If both multicast:5353 and ephemeral QU sockets are open, read QU concurrently
            if (msRef != null && uni != null) {
                val t = Thread({
                    val qBuf = ByteArray(4096)
                    while (System.nanoTime() - deadlineNs < 0L && !uni.isClosed) {
                        val pkt = DatagramPacket(qBuf, qBuf.size)
                        try {
                            uni.receive(pkt)
                            ingestPacket(pkt.data, pkt.offset, pkt.length, pkt.address?.hostAddress.orEmpty())
                        } catch (_: SocketTimeoutException) {
                            // keep reading until deadline
                        } catch (_: Throwable) {
                            break
                        }
                    }
                }, "mdns-qu-rx").apply { isDaemon = true }
                quReader = t
                t.start()
            }

            val primarySock: DatagramSocket? = msRef ?: uni
            if (primarySock != null) {
                val buf = ByteArray(4096)
                while (System.nanoTime() - deadlineNs < 0L && !primarySock.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        primarySock.receive(pkt)
                        ingestPacket(pkt.data, pkt.offset, pkt.length, pkt.address?.hostAddress.orEmpty())
                    } catch (_: SocketTimeoutException) {
                        // continue until deadline
                    }
                }
            }

            if (records.isEmpty()) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "mDNS", "No mDNS replies within ${timeoutMs}ms"))
            }
        } catch (t: Throwable) {
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "mDNS", "mDNS error: ${t.message}"))
        } finally {
            runCatching { quSock?.close() }
            runCatching { quReader?.join(500L) }
            if (joinedGroupAddr != null && joinedIf != null) {
                runCatching { mcastSock?.leaveGroup(joinedGroupAddr, joinedIf) }
            } else if (joinedLegacy) {
                @Suppress("DEPRECATION")
                runCatching { mcastSock?.leaveGroup(mdnsGroup) }
            }
            runCatching { mcastSock?.close() }
            runCatching { lock?.release() }
        }
        return records.values.toList()
    }

    private fun findActiveWifiInterface(): NetworkInterface? = runCatching {
        val list = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        list.firstOrNull { intf ->
            intf.isUp && !intf.isLoopback && intf.supportsMulticast() &&
                intf.name.startsWith("wlan", ignoreCase = true) &&
                intf.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
        } ?: list.firstOrNull { intf ->
            intf.isUp && !intf.isLoopback && intf.supportsMulticast() &&
                !intf.name.startsWith("tun", ignoreCase = true) &&
                intf.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
        }
    }.getOrNull()

    internal fun parseDnsResponse(data: ByteArray, offset: Int, len: Int, srcIp: String): List<MdnsServiceRecord> {
        val end = offset + len
        if (len < 12) return emptyList()
        val qdCount = u16(data, offset + 4)
        val anCount = u16(data, offset + 6)
        val nsCount = u16(data, offset + 8)
        val arCount = u16(data, offset + 10)
        var pos = offset + 12

        repeat(qdCount) {
            val (_, next) = readDnsName(data, offset, end, pos) ?: return emptyList()
            pos = next + 4
            if (pos > end) return emptyList()
        }

        val totalRrs = anCount + nsCount + arCount
        var resolvedIpv4 = srcIp
        val aRecordIps = LinkedHashMap<String, String>() // A owner name (lowercased) -> IPv4
        val srvPorts = LinkedHashMap<String, Int>() // lowercased fullName -> port
        val srvTargets = LinkedHashMap<String, String>() // lowercased fullName -> SRV target host name
        val txtMaps = LinkedHashMap<String, MutableMap<String, String>>() // lowercased fullName -> TXT
        val instanceTypes = LinkedHashMap<String, String>() // lowercased fullName -> svcType
        val displayNames = LinkedHashMap<String, String>() // lowercased fullName -> original-case fullName

        // A parse failure must terminate the record loop (break), not just the current iteration.
        var parsedRrs = 0
        while (parsedRrs < totalRrs) {
            if (pos >= end) break
            val namePair = readDnsName(data, offset, end, pos) ?: break
            val rrName = namePair.first
            val rrKey = rrName.lowercase(Locale.ROOT)
            pos = namePair.second
            if (pos + 10 > end) break
            val rrType = u16(data, pos)
            val rdLen = u16(data, pos + 8)
            val rdataStart = pos + 10
            val rdataEnd = rdataStart + rdLen
            if (rdataEnd > end) break

            when (rrType) {
                1 -> { // A record: remember which owner name this address belongs to
                    if (rdLen == 4) {
                        val ip = "${data[rdataStart].toInt() and 0xFF}.${data[rdataStart + 1].toInt() and 0xFF}.${data[rdataStart + 2].toInt() and 0xFF}.${data[rdataStart + 3].toInt() and 0xFF}"
                        if (!ip.startsWith("127.")) {
                            resolvedIpv4 = ip
                            if (rrKey.isNotBlank()) aRecordIps[rrKey] = ip
                        }
                    }
                }
                12 -> { // PTR
                    val target = readDnsName(data, offset, end, rdataStart)?.first.orEmpty()
                    // Skip DNS-SD service-type enumeration meta-queries (_services._dns-sd._udp.local),
                    // whose PTR targets are service types (e.g. _airplay._tcp.local), not instances.
                    if (!rrKey.startsWith("_services._dns-sd.")) {
                        val svcType = detectServiceTypeInText(rrKey)
                            ?: detectServiceTypeInText(target.lowercase(Locale.ROOT))
                        if (svcType != null && target.isNotBlank() && target.indexOf(".$svcType", ignoreCase = true) > 0) {
                            val tKey = target.lowercase(Locale.ROOT)
                            instanceTypes[tKey] = svcType
                            displayNames.putIfAbsent(tKey, target)
                        }
                    }
                }
                33 -> { // SRV: capture the target host so each service can find its own A record
                    if (rdLen >= 6) {
                        val port = u16(data, rdataStart + 4)
                        val target = readDnsName(data, offset, end, rdataStart + 6)?.first.orEmpty()
                        val svcType = detectServiceTypeInText(rrKey)
                        if (svcType != null) {
                            instanceTypes.putIfAbsent(rrKey, svcType)
                            displayNames.putIfAbsent(rrKey, rrName)
                            srvPorts[rrKey] = port
                            if (target.isNotBlank()) srvTargets[rrKey] = target
                        }
                    }
                }
                16 -> { // TXT
                    val svcType = detectServiceTypeInText(rrKey)
                    if (svcType != null) {
                        instanceTypes.putIfAbsent(rrKey, svcType)
                        displayNames.putIfAbsent(rrKey, rrName)
                        val map = txtMaps.getOrPut(rrKey) { LinkedHashMap() }
                        var p = rdataStart
                        while (p < rdataEnd) {
                            val slen = data[p].toInt() and 0xFF
                            p++
                            if (slen == 0) {
                                // R6: RFC 6763 §6.1 — a zero-length string is a LEGAL
                                // "empty" entry (a known padding convention among
                                // AirPlay/RAOP emitters); §6.4 says malformed entries are
                                // ignored INDIVIDUALLY. The old `break` aborted the whole
                                // TXT parse and silently dropped every key after it,
                                // blinding the FairPlay `et` warning path for exactly
                                // those devices.
                                continue
                            }
                            if (p + slen > rdataEnd) break
                            val entry = String(data, p, slen, Charsets.UTF_8)
                            p += slen
                            val eq = entry.indexOf('=')
                            if (eq > 0) {
                                map[entry.substring(0, eq).trim()] = entry.substring(eq + 1).trim()
                            } else if (entry.isNotBlank()) {
                                map[entry.trim()] = "true"
                            }
                        }
                    }
                }
            }
            pos = rdataEnd
            parsedRrs++
        }

        if (instanceTypes.isEmpty()) return emptyList()
        val out = ArrayList<MdnsServiceRecord>(instanceTypes.size)
        for ((key, svcType) in instanceTypes) {
            val fullName = displayNames[key] ?: key
            val suffixIdx = fullName.indexOf(".$svcType", ignoreCase = true)
            val inst = (if (suffixIdx >= 0) fullName.substring(0, suffixIdx) else fullName).ifBlank { fullName }
            val port = srvPorts[key] ?: 0
            val txt = txtMaps[key]?.toMap().orEmpty()
            // Correlate each service with the A record owned by its SRV target so a multi-A-record
            // packet no longer attributes every service to the last address seen; fall back to the
            // packet-level A record (or the packet source IP) when no owner-matched A record exists.
            val ownerIp = srvTargets[key]?.let { aRecordIps[it.lowercase(Locale.ROOT)] }.orEmpty()
            val hostIp = ownerIp.ifBlank { resolvedIpv4 }
            val line = formatRecordLine(hostIp, svcType, inst, port, txt)
            out += MdnsServiceRecord(
                hostIp = hostIp,
                serviceType = svcType,
                instanceName = inst,
                port = port,
                txt = txt,
                rawLine = line
            )
        }
        return out
    }

    private fun readDnsName(data: ByteArray, pktOffset: Int, pktEnd: Int, startPos: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var pos = startPos
        var jumped = false
        var endPos = startPos
        var hops = 0
        while (pos < pktEnd && hops++ < 64) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) {
                if (!jumped) endPos = pos + 1
                return sb.toString() to endPos
            }
            if ((len and 0xC0) == 0xC0) {
                if (pos + 1 >= pktEnd) return null
                val ptr = ((len and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                if (!jumped) endPos = pos + 2
                pos = pktOffset + ptr
                jumped = true
            } else if ((len and 0xC0) != 0) {
                return null // reserved DNS label type (RFC 1035)
            } else {
                pos++
                if (pos + len > pktEnd) return null
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(String(data, pos, len, Charsets.UTF_8))
                pos += len
                if (!jumped) endPos = pos
            }
        }
        return null
    }

    private fun u16(data: ByteArray, pos: Int): Int =
        ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)

    private fun detectServiceTypeInText(lower: String): String? = when {
        "_airplay._tcp" in lower -> "_airplay._tcp"
        "_raop._tcp" in lower -> "_raop._tcp"
        "_googlecast._tcp" in lower -> "_googlecast._tcp"
        "_display._tcp" in lower -> "_display._tcp"
        "_androidtvremote2._tcp" in lower -> "_androidtvremote2._tcp"
        "_viziocast._tcp" in lower -> "_viziocast._tcp"
        "_entropicsink._tcp" in lower -> "_entropicsink._tcp"
        else -> null
    }

    private fun formatRecordLine(
        hostIp: String,
        serviceType: String,
        instance: String,
        port: Int,
        txt: Map<String, String>
    ): String = buildString {
        append(hostIp)
        if (port > 0) append(":$port")
        append(" [$serviceType] ")
        if (instance.isNotBlank()) append(instance)
        if (txt.isNotEmpty()) {
            append(" | ")
            append(txt.entries.joinToString(" ") { "${it.key}=${it.value}" }.take(280))
        }
    }

    private fun parseHeaders(raw: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (line in raw.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                val k = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                val v = line.substring(idx + 1).trim()
                map[k] = v
            }
        }
        return map
    }

    private fun buildDnsPtrQuery(name: String, unicastResponse: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in name.split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
        out.write(byteArrayOf(0, 12)) // PTR
        val qclassHigh = if (unicastResponse) 0x80.toByte() else 0x00.toByte()
        out.write(byteArrayOf(qclassHigh, 1))
        return out.toByteArray()
    }

    private fun extractPrintableAscii(data: ByteArray, offset: Int, len: Int): String {
        val sb = StringBuilder()
        var lastSpace = false
        for (i in offset until offset + len) {
            val c = data[i].toInt() and 0xFF
            if (c in 32..126) {
                sb.append(c.toChar())
                lastSpace = false
            } else if (!lastSpace && sb.isNotEmpty()) {
                sb.append(' ')
                lastSpace = true
            }
        }
        return sb.toString().trim()
    }
}
