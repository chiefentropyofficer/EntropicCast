package com.entropic.cast.diag

import android.net.Network
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import com.entropic.cast.probe.ProbeNet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-fidelity DLNA/UPnP receiver monitor (EntropicCast Spec v5 Section 10.2):
 *  - GENA SUBSCRIBE/RENEW/UNSUBSCRIBE against the receiver's AVTransport event URL,
 *    with fresh-subscribe on 412 (expired SID) at 80% of the granted timeout.
 *  - Inbound NOTIFY bodies are captured as RAW event log lines (`UPNP_NOTIFY` in the
 *    SessionTimeline) — the LastChange AVT event XML is intentionally NOT decoded into
 *    transport/state variables; authoritative playback state comes from the explicit
 *    GetTransportInfo / GetPositionInfo / GetMediaInfo polling instead.
 */
class DlnaMonitor(
    private val onLog: (ProbeLogEntry) -> Unit,
    /**
     * R6 (audit H-3 discipline): the Wi-Fi network every GENA/SOAP socket and HTTP fetch
     * in this monitor must pin to. The monitor runs DURING live casting — an unpinned
     * fetch tunnels through an active VPN while the media server stays Wi-Fi-bound,
     * breaking transport polling under exactly the VPN scenario the app classifies.
     */
    private val wifiNetwork: () -> Network? = { null }
) {
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "dlna-monitor").apply { isDaemon = true }
    }
    private val lifecycleLock = Any()
    private val sessionGen = AtomicLong(0)
    private val monitoring = AtomicBoolean(false)
    @Volatile private var notifyServer: ServerSocket? = null
    @Volatile private var subscriptionSid: String? = null
    @Volatile private var subscriptionHost: String? = null
    @Volatile private var subscriptionPort: Int = 0
    @Volatile private var subscriptionPath: String = "/AVTransport/event"
    @Volatile private var subscriptionTimeoutSec: Int = 300
    @Volatile private var lastSubscribeMs: Long = 0L
    @Volatile private var lastRenewAttemptMs: Long = 0L
    @Volatile private var queriedHost: String? = null

    fun postSoapLogged(
        urlStr: String,
        soapAction: String,
        xmlBody: String,
        label: String,
        connId: Int = 0
    ): SoapReply {
        SessionTimeline.tx("SOAP_REQ", "label=$label url=$urlStr action=$soapAction body=$xmlBody", connId)
        var conn: HttpURLConnection? = null
        return try {
            val c = (ProbeNet.openConnection(wifiNetwork(), URL(urlStr)) as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 3000
                doOutput = true
                requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            conn = c
            c.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.let { readLimitedUtf8(it, MAX_SOAP_BODY_CHARS) }.orEmpty()

            val errCode = extractTag(body, "errorCode")
            val errDesc = extractTag(body, "errorDescription")
            val ok = code in 200..299
            val errSuffix = if (errCode != null || errDesc != null) " errorCode=$errCode errorDesc=$errDesc" else ""
            SessionTimeline.rx("SOAP_RESP", "label=$label status=$code$errSuffix body=$body", connId)
            log(if (ok) ProbeLevel.OK else ProbeLevel.WARN, "SOAP", "$label -> HTTP $code$errSuffix")
            SoapReply(ok, code, body, errCode, errDesc)
        } catch (t: Throwable) {
            SessionTimeline.err("SOAP_ERR", "label=$label url=$urlStr", t, connId)
            log(ProbeLevel.FAIL, "SOAP", "$label error: ${t.message ?: t.javaClass.simpleName}")
            SoapReply(false, -1, "", null, t.message)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun startMonitoring(
        targetHost: String,
        targetPort: Int,
        localIp: String,
        connId: Int,
        controlUrlOverride: String? = null,
        connectionManagerUrlOverride: String? = null,
        eventSubUrlOverride: String? = null,
        pollIntervalMs: Long = 1000L,
        enableGenaSubscribe: Boolean = false
    ) {
        stopMonitoring()
        val myGen: Long
        synchronized(lifecycleLock) {
            myGen = sessionGen.incrementAndGet()
            monitoring.set(true)
        }

        val avUrl = controlUrlOverride?.takeIf { it.isNotBlank() } ?: "http://${com.entropic.cast.probe.hostHeader(targetHost, targetPort)}/AVTransport/control"
        val ctrlPort = runCatching {
            val u = URL(avUrl)
            when {
                u.port > 0 -> u.port
                u.protocol.equals("https", ignoreCase = true) -> 443
                else -> 80
            }
        }.getOrDefault(targetPort)
        val cmUrl = connectionManagerUrlOverride?.takeIf { it.isNotBlank() }
            ?: if (controlUrlOverride.isNullOrBlank()) "http://${com.entropic.cast.probe.hostHeader(targetHost, ctrlPort)}/ConnectionManager/control" else ""

        runCatching {
            executor.execute {
                val targetKey = "$targetHost:$ctrlPort"
                if (queriedHost != targetKey && cmUrl.isNotBlank()) {
                    val protoOk = postSoapLogged(
                        cmUrl,
                        "urn:schemas-upnp-org:service:ConnectionManager:1#GetProtocolInfo",
                        soapEnvelope("urn:schemas-upnp-org:service:ConnectionManager:1", "GetProtocolInfo", ""),
                        "GetProtocolInfo",
                        connId
                    ).ok
                    if (protoOk) queriedHost = targetKey
                }
                if (sessionGen.get() != myGen || !monitoring.get()) return@execute
                if (enableGenaSubscribe) {
                    startEventSubscription(targetHost, ctrlPort, localIp, connId, myGen, eventSubUrlOverride)
                }

                val avNs = "urn:schemas-upnp-org:service:AVTransport:1"
                val lastReplies = HashMap<String, String>()
                val actions = listOf("GetTransportInfo", "GetPositionInfo", "GetMediaInfo")
                val sleepMs = pollIntervalMs.coerceIn(500L, 5000L)

                while (monitoring.get() && sessionGen.get() == myGen) {
                    if (enableGenaSubscribe) {
                        renewGenaSubscriptionIfNeeded(targetHost, ctrlPort, localIp, connId, myGen, eventSubUrlOverride)
                    }
                    for (action in actions) {
                        if (!monitoring.get() || sessionGen.get() != myGen) break
                        val reply = postSoapQuietly(
                            avUrl,
                            "$avNs#$action",
                            soapEnvelope(avNs, action, "<InstanceID>0</InstanceID>"),
                            action,
                            connId
                        )
                        val key = "${reply.status}:${reply.body}"
                        if (lastReplies[action] != key) {
                            lastReplies[action] = key
                            val errInfo = if (reply.errorCode != null) " err=${reply.errorCode}:${reply.errorDesc}" else ""
                            SessionTimeline.rx("DLNA_STATE", "action=$action status=${reply.status}$errInfo body=${reply.body}", connId)
                        }
                    }
                    if (!monitoring.get() || sessionGen.get() != myGen) break
                    runCatching { Thread.sleep(sleepMs) }
                }
            }
        }
    }

    fun stopMonitoring() {
        val ss: ServerSocket?
        val sid: String?
        val host: String?
        val port: Int
        val path: String
        synchronized(lifecycleLock) {
            sessionGen.incrementAndGet()
            monitoring.set(false)
            ss = notifyServer
            notifyServer = null
            sid = subscriptionSid
            host = subscriptionHost
            port = subscriptionPort
            path = subscriptionPath
            subscriptionSid = null
            subscriptionHost = null
            subscriptionPort = 0
            subscriptionPath = "/AVTransport/event"
            subscriptionTimeoutSec = 300
            lastSubscribeMs = 0L
        }
        runCatching { ss?.close() }
        if (!sid.isNullOrBlank() && !host.isNullOrBlank() && port > 0 && !executor.isShutdown) {
            runCatching {
                executor.execute { sendUnsubscribe(host, port, path, sid) }
            }
        }
    }

    fun shutdown() {
        stopMonitoring()
        executor.shutdown()
        runCatching {
            if (!executor.awaitTermination(300L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                executor.shutdownNow()
            }
        }.onFailure {
            executor.shutdownNow()
        }
    }

    private fun sendUnsubscribe(targetHost: String, targetPort: Int, eventPath: String, sid: String) {
        runCatching {
            Socket().use { sock ->
                ProbeNet.bindTo(wifiNetwork(), sock) // R6: keep GENA off the VPN tunnel
                sock.connect(InetSocketAddress(targetHost, targetPort), 1500)
                sock.soTimeout = 1500
                val cleanPath = if (eventPath.startsWith("/")) eventPath else "/$eventPath"
                val req = "UNSUBSCRIBE $cleanPath HTTP/1.1\r\n" +
                    "HOST: ${com.entropic.cast.probe.hostHeader(targetHost, targetPort)}\r\n" +
                    "SID: $sid\r\n\r\n"
                sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                sock.getOutputStream().flush()
            }
        }
    }

    private fun startEventSubscription(
        targetHost: String,
        targetPort: Int,
        localIp: String,
        connId: Int,
        myGen: Long,
        eventSubUrlOverride: String? = null
    ) {
        if (localIp.isBlank()) return
        val resolvedUrl = eventSubUrlOverride?.takeIf { it.isNotBlank() } ?: "http://${com.entropic.cast.probe.hostHeader(targetHost, targetPort)}/AVTransport/event"
        val parsed = runCatching { URL(resolvedUrl) }.getOrNull()
        val subHost = parsed?.host?.takeIf { it.isNotBlank() } ?: targetHost
        val subPort = parsed?.let { u ->
            when {
                u.port > 0 -> u.port
                u.protocol.equals("https", ignoreCase = true) -> 443
                else -> 80
            }
        } ?: targetPort
        val subPath = parsed?.file?.takeIf { it.isNotBlank() } ?: "/AVTransport/event"
        val ss = runCatching { ServerSocket(0) }.getOrNull() ?: return
        synchronized(lifecycleLock) {
            if (sessionGen.get() != myGen || !monitoring.get()) {
                runCatching { ss.close() }
                return
            }
            // Close any previous callback listener so a re-subscribe never leaks its port + accept loop
            notifyServer?.let { previous -> runCatching { previous.close() } }
            notifyServer = ss
        }
        val callbackPort = ss.localPort

        runCatching {
            executor.execute {
                runCatching {
                    while (monitoring.get() && sessionGen.get() == myGen && !ss.isClosed) {
                        val sock = runCatching { ss.accept() }.getOrNull() ?: break
                        val dispatched = runCatching {
                            executor.execute { handleNotify(sock, connId) }
                        }.isSuccess
                        if (!dispatched) runCatching { sock.close() }
                    }
                }
            }
        }

        runCatching {
            executor.execute {
                runCatching {
                    val callback = "<http://${com.entropic.cast.probe.hostHeader(localIp, callbackPort)}/notify>"
                    SessionTimeline.tx("UPNP_SUB", "SUBSCRIBE $resolvedUrl CALLBACK=$callback", connId)
                    Socket().use { sock ->
                        ProbeNet.bindTo(wifiNetwork(), sock) // R6: keep GENA off the VPN tunnel
                        sock.connect(InetSocketAddress(subHost, subPort), 2500)
                        sock.soTimeout = 3000
                        val req = "SUBSCRIBE $subPath HTTP/1.1\r\n" +
                            "HOST: ${com.entropic.cast.probe.hostHeader(subHost, subPort)}\r\n" +
                            "CALLBACK: $callback\r\n" +
                            "NT: upnp:event\r\n" +
                            "TIMEOUT: Second-300\r\n\r\n"
                        sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                        sock.getOutputStream().flush()
                        val input = BufferedInputStream(sock.getInputStream(), 2048)
                        val resp = StringBuilder()
                        var sid: String? = null
                        var grantedSec = 300
                        var is2xx = false
                        var firstLine = true
                        while (true) {
                            val line = readAsciiLine(input) ?: break
                            if (line.isEmpty()) break
                            if (firstLine) {
                                firstLine = false
                                is2xx = Regex("^HTTP/\\d\\.\\d\\s+2\\d\\d\\b").containsMatchIn(line)
                            }
                            resp.append(line).append(" | ")
                            if (line.startsWith("SID:", ignoreCase = true)) {
                                sid = line.substringAfter(':').trim()
                            }
                            if (line.startsWith("TIMEOUT:", ignoreCase = true)) {
                                parseTimeoutSec(line)?.let { grantedSec = it }
                            }
                        }
                        synchronized(lifecycleLock) {
                            if (is2xx && sid != null && sessionGen.get() == myGen) {
                                subscriptionSid = sid
                                subscriptionHost = subHost
                                subscriptionPort = subPort
                                subscriptionPath = subPath
                                subscriptionTimeoutSec = grantedSec
                                lastSubscribeMs = System.currentTimeMillis()
                            }
                        }
                        SessionTimeline.rx("UPNP_SUB", "resp=[$resp] sid=${sid ?: "none"}", connId)
                    }
                }.onFailure { t ->
                    SessionTimeline.err("UPNP_SUB", "SUBSCRIBE failed", t, connId)
                }
            }
        }
    }

    /**
     * GENA renewal: when 80% of the granted subscription timeout has elapsed, re-SUBSCRIBE with
     * the SID only (no NT/CALLBACK, per UPnP GENA renewal form) so event NOTIFYs never silently
     * stop at expiry while the poll loop keeps running. HTTP 412 (incompatible SID) drops the
     * stale SID and re-runs the fresh-subscribe path.
     */
    private fun renewGenaSubscriptionIfNeeded(
        targetHost: String,
        targetPort: Int,
        localIp: String,
        connId: Int,
        myGen: Long,
        eventSubUrlOverride: String?
    ) {
        val sid: String?
        val subHost: String?
        val subPort: Int
        val subPath: String
        val grantedSec: Int
        val lastMs: Long
        synchronized(lifecycleLock) {
            sid = subscriptionSid
            subHost = subscriptionHost
            subPort = subscriptionPort
            subPath = subscriptionPath
            grantedSec = subscriptionTimeoutSec
            lastMs = lastSubscribeMs
        }
        if (sid.isNullOrBlank() || subHost.isNullOrBlank() || subPort <= 0 || lastMs <= 0L) return
        val nowMs = System.currentTimeMillis()
        // Renew at 80% of the granted window (grantedSec * 800L == 0.8 * grantedSec * 1000),
        // with a 10s backoff after transient renewal failures so the 1s poll loop isn't stalled.
        if (nowMs < lastMs + grantedSec * 800L) return
        if (nowMs - lastRenewAttemptMs < 10_000L) return
        lastRenewAttemptMs = nowMs

        SessionTimeline.tx("UPNP_RENEW", "SUBSCRIBE $subPath SID=$sid TIMEOUT=Second-300 (renewal)", connId)
        var status = -1
        var granted = 0
        runCatching {
            Socket().use { sock ->
                ProbeNet.bindTo(wifiNetwork(), sock) // R6: keep GENA off the VPN tunnel
                sock.connect(InetSocketAddress(subHost, subPort), 2500)
                sock.soTimeout = 3000
                val req = "SUBSCRIBE $subPath HTTP/1.1\r\n" +
                    "HOST: ${com.entropic.cast.probe.hostHeader(subHost, subPort)}\r\n" +
                    "SID: $sid\r\n" +
                    "TIMEOUT: Second-300\r\n\r\n"
                sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                sock.getOutputStream().flush()
                val input = BufferedInputStream(sock.getInputStream(), 2048)
                var firstLine = true
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    if (firstLine) {
                        firstLine = false
                        status = Regex("^HTTP/\\d\\.\\d\\s+(\\d{3})").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: -1
                    }
                    if (line.startsWith("TIMEOUT:", ignoreCase = true)) {
                        parseTimeoutSec(line)?.let { granted = it }
                    }
                }
            }
        }.onFailure { t ->
            SessionTimeline.err("UPNP_RENEW", "renewal SUBSCRIBE failed", t, connId)
        }
        when {
            status in 200..299 -> {
                synchronized(lifecycleLock) {
                    if (subscriptionSid == sid) {
                        lastSubscribeMs = System.currentTimeMillis()
                        if (granted > 0) subscriptionTimeoutSec = granted
                    }
                }
                SessionTimeline.rx("UPNP_RENEW", "renewed sid=$sid status=$status granted=${if (granted > 0) "${granted}s" else "unchanged"}", connId)
            }
            status == 412 -> {
                log(ProbeLevel.WARN, "GENA", "Renewal got 412 (incompatible SID); dropping SID and re-subscribing fresh")
                synchronized(lifecycleLock) {
                    if (subscriptionSid == sid) {
                        subscriptionSid = null
                        lastSubscribeMs = 0L
                    }
                }
                if (monitoring.get() && sessionGen.get() == myGen) {
                    startEventSubscription(targetHost, targetPort, localIp, connId, myGen, eventSubUrlOverride)
                }
            }
            else -> {
                val detail = if (status < 0) "no HTTP response" else "HTTP $status"
                log(ProbeLevel.WARN, "GENA", "Subscription renewal failed ($detail); keeping SID, retrying next poll")
            }
        }
    }

    private fun handleNotify(sock: Socket, connId: Int) {
        sock.use { s ->
            runCatching {
                s.soTimeout = 2000
                val input = BufferedInputStream(s.getInputStream(), 4096)
                val reqLine = readAsciiLine(input) ?: return
                val headers = StringBuilder()
                var contentLength = 0
                var chunked = false
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    headers.append(line).append(" | ")
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    } else if (line.startsWith("Transfer-Encoding:", ignoreCase = true) &&
                        line.contains("chunked", ignoreCase = true)
                    ) {
                        chunked = true
                    }
                }
                val body = when {
                    chunked -> readChunkedBody(input, 65535)
                    contentLength in 1..65535 -> {
                        val buf = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(buf, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        String(buf, 0, read, Charsets.UTF_8)
                    }
                    else -> ""
                }
                SessionTimeline.rx("UPNP_NOTIFY", "req=$reqLine hdr=[$headers] body=$body", connId)
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                s.getOutputStream().flush()
            }.onFailure { t ->
                SessionTimeline.err("UPNP_NOTIFY", "NOTIFY read failed", t, connId)
            }
        }
    }

    private fun readChunkedBody(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
        while (out.size() < maxBytes) {
            val sizeLine = readAsciiLine(input)?.substringBefore(';')?.trim() ?: break
            val size = sizeLine.toIntOrNull(16) ?: break
            if (size <= 0) break
            var rem = size
            val buf = ByteArray(minOf(rem, 2048))
            while (rem > 0) {
                val n = input.read(buf, 0, minOf(buf.size, rem))
                if (n <= 0) return out.toString("UTF-8")
                val keep = minOf(n, maxBytes - out.size())
                if (keep > 0) out.write(buf, 0, keep)
                rem -= n
            }
            readAsciiLine(input) // trailing CRLF
        }
        return out.toString("UTF-8")
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        var rawBytes = 0
        while (rawBytes < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == 0x0A) break
            rawBytes++
            if (b != 0x0D) buf.write(b)
        }
        // Endless line with no LF (hostile/broken peer): return null so callers abort the parse
        // (soTimeout alone cannot catch this since data keeps arriving).
        return if (rawBytes >= MAX_HEADER_LINE_BYTES) null else buf.toString("ISO-8859-1")
    }

    private fun postSoapQuietly(urlStr: String, soapAction: String, xmlBody: String, label: String, connId: Int): SoapReply {
        var conn: HttpURLConnection? = null
        return try {
            val c = (ProbeNet.openConnection(wifiNetwork(), URL(urlStr)) as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2000
                doOutput = true
                requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            conn = c
            c.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.let { readLimitedUtf8(it, MAX_SOAP_BODY_CHARS) }.orEmpty()
            SoapReply(code in 200..299, code, body, extractTag(body, "errorCode"), extractTag(body, "errorDescription"))
        } catch (t: java.net.SocketTimeoutException) {
            SessionTimeline.state("DLNA_POLL", "label=$label timeout (${t.message})", connId)
            SoapReply(false, -1, "", null, t.message)
        } catch (t: Throwable) {
            SessionTimeline.err("DLNA_POLL", "label=$label", t, connId)
            SoapReply(false, -1, "", null, t.message)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }

    data class SoapReply(
        val ok: Boolean,
        val status: Int,
        val body: String,
        val errorCode: String?,
        val errorDesc: String?
    )

    companion object {
        private const val MAX_SOAP_BODY_CHARS = 32_000
        private const val MAX_HEADER_LINE_BYTES = 8192

        fun soapEnvelope(serviceNs: String, action: String, innerXml: String): String =
            """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$serviceNs">$innerXml</u:$action></s:Body></s:Envelope>"""

        private fun extractTag(xml: String, tag: String): String? =
            Regex("<(?:\\w+:)?$tag[^>]*>([^<]*)</(?:\\w+:)?$tag>").find(xml)?.groupValues?.get(1)

        /** Parses a GENA `TIMEOUT: Second-300` response header into seconds. */
        private fun parseTimeoutSec(headerLine: String): Int? {
            val value = headerLine.substringAfter(':').trim()
            if (!value.startsWith("Second-", ignoreCase = true)) return null
            return value.substringAfter('-').trim().toIntOrNull()?.takeIf { it > 0 }
        }
    }
}
