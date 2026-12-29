package com.entropic.cast.diag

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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-fidelity DLNA/UPnP receiver monitor (EntropicCast Spec v5 Section 10.2):
 */
class DlnaMonitor(
    private val onLog: (ProbeLogEntry) -> Unit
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
            val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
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

        val avUrl = controlUrlOverride?.takeIf { it.isNotBlank() } ?: "http://$targetHost:$targetPort/AVTransport/control"
        val ctrlPort = runCatching {
            val u = URL(avUrl)
            when {
                u.port > 0 -> u.port
                u.protocol.equals("https", ignoreCase = true) -> 443
                else -> 80
            }
        }.getOrDefault(targetPort)
        val cmUrl = connectionManagerUrlOverride?.takeIf { it.isNotBlank() }
            ?: if (controlUrlOverride.isNullOrBlank()) "http://$targetHost:$ctrlPort/ConnectionManager/control" else ""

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
        executor.shutdownNow()
    }

    private fun sendUnsubscribe(targetHost: String, targetPort: Int, eventPath: String, sid: String) {
        runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(targetHost, targetPort), 1500)
                sock.soTimeout = 1500
                val cleanPath = if (eventPath.startsWith("/")) eventPath else "/$eventPath"
                val req = "UNSUBSCRIBE $cleanPath HTTP/1.1\r\n" +
                    "HOST: $targetHost:$targetPort\r\n" +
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
        val resolvedUrl = eventSubUrlOverride?.takeIf { it.isNotBlank() } ?: "http://$targetHost:$targetPort/AVTransport/event"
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
            notifyServer = ss
        }
        val callbackPort = ss.localPort

        runCatching {
            executor.execute {
                runCatching {
                    while (monitoring.get() && sessionGen.get() == myGen && !ss.isClosed) {
                        val sock = runCatching { ss.accept() }.getOrNull() ?: break
                        handleNotify(sock, connId)
                    }
                }
            }
        }

        runCatching {
            executor.execute {
                runCatching {
                    val callback = "<http://$localIp:$callbackPort/notify>"
                    SessionTimeline.tx("UPNP_SUB", "SUBSCRIBE $resolvedUrl CALLBACK=$callback", connId)
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(subHost, subPort), 2500)
                        sock.soTimeout = 3000
                        val req = "SUBSCRIBE $subPath HTTP/1.1\r\n" +
                            "HOST: $subHost:$subPort\r\n" +
                            "CALLBACK: $callback\r\n" +
                            "NT: upnp:event\r\n" +
                            "TIMEOUT: Second-300\r\n\r\n"
                        sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                        sock.getOutputStream().flush()
                        val input = BufferedInputStream(sock.getInputStream(), 2048)
                        val resp = StringBuilder()
                        var sid: String? = null
                        var is2xx = false
                        var firstLine = true
                        while (true) {
                            val line = readAsciiLine(input) ?: break
                            if (line.isEmpty()) break
                            if (firstLine) {
                                firstLine = false
                                is2xx = line.contains(" 200") || Regex("^HTTP/\\d\\.\\d\\s+2\\d\\d\\b").containsMatchIn(line)
                            }
                            resp.append(line).append(" | ")
                            if (line.startsWith("SID:", ignoreCase = true)) {
                                sid = line.substringAfter(':').trim()
                            }
                        }
                        synchronized(lifecycleLock) {
                            if (is2xx && sid != null && sessionGen.get() == myGen) {
                                subscriptionSid = sid
                                subscriptionHost = subHost
                                subscriptionPort = subPort
                                subscriptionPath = subPath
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
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == 0x0A) break
            if (b != 0x0D) buf.write(b)
        }
        return buf.toString("ISO-8859-1")
    }

    private fun postSoapQuietly(urlStr: String, soapAction: String, xmlBody: String, label: String, connId: Int): SoapReply {
        var conn: HttpURLConnection? = null
        return try {
            val c = (URL(urlStr).openConnection() as HttpURLConnection).apply {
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

    private fun readLimitedUtf8(stream: InputStream, maxChars: Int): String =
        stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(minOf(maxChars, 1024).coerceAtLeast(1))
            val sb = StringBuilder(buf.size)
            while (sb.length < maxChars) {
                val n = reader.read(buf, 0, minOf(buf.size, maxChars - sb.length))
                if (n <= 0) break
                sb.append(buf, 0, n)
            }
            sb.toString()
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

        fun soapEnvelope(serviceNs: String, action: String, innerXml: String): String =
            """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$serviceNs">$innerXml</u:$action></s:Body></s:Envelope>"""

        private fun extractTag(xml: String, tag: String): String? =
            Regex("<(?:\\w+:)?$tag[^>]*>([^<]*)</(?:\\w+:)?$tag>").find(xml)?.groupValues?.get(1)
    }
}
