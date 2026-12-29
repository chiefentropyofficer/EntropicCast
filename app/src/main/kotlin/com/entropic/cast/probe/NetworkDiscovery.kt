package com.entropic.cast.probe

import android.net.wifi.WifiManager
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.SsdpDevice
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * Real multicast discovery for casting receivers:
 *  - SSDP M-SEARCH (239.255.255.250:1900) for DLNA/UPnP renderers & real LOCATION URLs
 *  - mDNS PTR query (224.0.0.251:5353) for _airplay._tcp.local and _raop._tcp.local
 */
object NetworkDiscovery {

    fun discoverSsdp(
        wifiManager: WifiManager,
        timeoutMs: Int = 2800,
        onLog: (ProbeLogEntry) -> Unit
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
            val msg = (
                "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\n" +
                    "ST: ssdp:all\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)

            DatagramSocket().use { sock ->
                sock.soTimeout = 600
                // Send twice to improve reliability over 2.4 GHz hotspots
                sock.send(DatagramPacket(msg, msg.size, group, 1900))
                sock.send(DatagramPacket(msg, msg.size, group, 1900))
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "SSDP", "Sent M-SEARCH (ssdp:all) to 239.255.255.250:1900"))

                val buf = ByteArray(4096)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                        val raw = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                        val headers = parseHeaders(raw)
                        val loc = headers["location"].orEmpty()
                        val st = headers["st"].orEmpty()
                        val srv = headers["server"].orEmpty()
                        val usn = headers["usn"].orEmpty()
                        val src = pkt.address?.hostAddress.orEmpty()
                        val key = "${loc}|${st}|${src}"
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

    @Suppress("DEPRECATION")
    fun discoverMdnsAirPlay(
        wifiManager: WifiManager,
        timeoutMs: Int = 2200,
        onLog: (ProbeLogEntry) -> Unit
    ): List<String> {
        val lock = runCatching {
            wifiManager.createMulticastLock("entropic-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val replies = LinkedHashSet<String>()
        var mcastSock: MulticastSocket? = null
        var joined = false
        val mdnsGroup = InetAddress.getByName("224.0.0.251")
        try {
            val queries = listOf(
                buildDnsPtrQuery("_airplay._tcp.local", unicastResponse = false),
                buildDnsPtrQuery("_raop._tcp.local", unicastResponse = false),
                buildDnsPtrQuery("_googlecast._tcp.local", unicastResponse = false),
                buildDnsPtrQuery("_entropicsink._tcp.local", unicastResponse = false)
            )

            var sock: DatagramSocket? = null
            runCatching {
                val ms = MulticastSocket(null)
                try {
                    ms.reuseAddress = true
                    ms.bind(InetSocketAddress(5353))
                    ms.joinGroup(mdnsGroup)
                    mcastSock = ms
                    sock = ms
                    joined = true
                } catch (t: Throwable) {
                    runCatching { ms.close() }
                    throw t
                }
            }
            val activeSock: DatagramSocket = sock ?: DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
            val activeQueries = if (joined) {
                queries
            } else {
                listOf(
                    buildDnsPtrQuery("_airplay._tcp.local", unicastResponse = true),
                    buildDnsPtrQuery("_raop._tcp.local", unicastResponse = true),
                    buildDnsPtrQuery("_googlecast._tcp.local", unicastResponse = true),
                    buildDnsPtrQuery("_entropicsink._tcp.local", unicastResponse = true)
                )
            }

            activeSock.use { s ->
                try {
                    s.soTimeout = 500
                    for (q in activeQueries) s.send(DatagramPacket(q, q.size, mdnsGroup, 5353))
                    onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.STEP, "mDNS", "Queried _airplay, _raop, _googlecast, _entropicsink (${if (joined) "multicast:5353" else "unicast:ephemeral"})"))

                    val buf = ByteArray(2048)
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try {
                            s.receive(pkt)
                            if (pkt.length < 12) continue
                            val qr = (pkt.data[pkt.offset + 2].toInt() and 0x80) != 0
                            if (!qr) continue
                            val src = pkt.address?.hostAddress.orEmpty()
                            val ascii = extractPrintableAscii(pkt.data, pkt.offset, pkt.length)
                            val lower = ascii.lowercase(Locale.ROOT)
                            val matchesCast = "_airplay" in lower || "_raop" in lower ||
                                "_googlecast" in lower || "_entropicsink" in lower
                            if (!matchesCast) continue
                            val line = "$src (${pkt.length}B): ${ascii.take(360)}"
                            if (replies.add(line)) {
                                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "mDNS", line))
                            }
                        } catch (_: SocketTimeoutException) {
                            // continue until deadline
                        }
                    }
                } finally {
                    if (joined) runCatching { mcastSock?.leaveGroup(mdnsGroup) }
                }
            }
            if (replies.isEmpty()) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "mDNS", "No mDNS replies within ${timeoutMs}ms"))
            }
        } catch (t: Throwable) {
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "mDNS", "mDNS error: ${t.message}"))
        } finally {
            runCatching { lock?.release() }
        }
        return replies.toList()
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
        // Header: ID=0, Flags=0, QDCOUNT=1, AN/NS/AR=0
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in name.split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size)
            out.write(b)
        }
        out.write(0) // root terminator
        out.write(byteArrayOf(0, 12)) // QTYPE = PTR
        val qclassHigh = if (unicastResponse) 0x80.toByte() else 0x00.toByte()
        out.write(byteArrayOf(qclassHigh, 1)) // QCLASS = IN (+ QU only on ephemeral socket)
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
