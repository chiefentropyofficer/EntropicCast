package com.entropic.cast.diag

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-fidelity DLNA/UPnP receiver monitor (EntropicCast Spec v5 Section 10.2):
 * - Logs full SOAP request/response bodies, HTTP status, UPnP errorCode/errorDescription.
 * - Calls ConnectionManager:1 GetProtocolInfo once per session.
 * - Subscribes to AVTransport LastChange events and logs every NOTIFY verbatim.
 * - Polls GetTransportInfo, GetPositionInfo, GetMediaInfo at 1 Hz; logs raw reply on each change.
 */
class DlnaMonitor(
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newCachedThreadPool()
    private val monitoring = AtomicBoolean(false)
    @Volatile private var notifyServer: ServerSocket? = null
    @Volatile private var subscriptionSid: String? = null
    @Volatile private var protocolInfoQueried = false

    fun postSoapLogged(
        urlStr: String,
        soapAction: String,
        xmlBody: String,
        label: String,
        connId: Int = 0
    ): SoapReply {
        SessionTimeline.tx("SOAP_REQ", "label=$label url=$urlStr action=$soapAction body=$xmlBody", connId)
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 3000
                doOutput = true
                requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            conn.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()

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
        }
    }

    fun startMonitoring(targetHost: String, targetPort: Int, localIp: String, connId: Int) {
        stopMonitoring()
        monitoring.set(true)

        // 1 Hz state poller + one-time GetProtocolInfo + event SUBSCRIBE
        executor.execute {
            if (!protocolInfoQueried) {
                protocolInfoQueried = true
                postSoapLogged(
                    "http://$targetHost:$targetPort/ConnectionManager/control",
                    "urn:schemas-upnp-org:service:ConnectionManager:1#GetProtocolInfo",
                    soapEnvelope("urn:schemas-upnp-org:service:ConnectionManager:1", "GetProtocolInfo", ""),
                    "GetProtocolInfo",
                    connId
                )
            }
            startEventSubscription(targetHost, targetPort, localIp, connId)

            val avUrl = "http://$targetHost:$targetPort/AVTransport/control"
            val avNs = "urn:schemas-upnp-org:service:AVTransport:1"
            val lastReplies = HashMap<String, String>()
            val actions = listOf("GetTransportInfo", "GetPositionInfo", "GetMediaInfo")

            while (monitoring.get()) {
                for (action in actions) {
                    if (!monitoring.get()) break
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
                runCatching { Thread.sleep(1000L) }
            }
        }
    }

    fun stopMonitoring() {
        monitoring.set(false)
        runCatching { notifyServer?.close() }
        notifyServer = null
        subscriptionSid = null
    }

    private fun startEventSubscription(targetHost: String, targetPort: Int, localIp: String, connId: Int) {
        if (localIp.isBlank()) return
        val ss = runCatching { ServerSocket(0) }.getOrNull() ?: return
        notifyServer = ss
        val callbackPort = ss.localPort

        executor.execute {
            runCatching {
                while (monitoring.get() && !ss.isClosed) {
                    val sock = runCatching { ss.accept() }.getOrNull() ?: break
                    handleNotify(sock, connId)
                }
            }
        }

        executor.execute {
            runCatching {
                val url = "http://$targetHost:$targetPort/AVTransport/event"
                val callback = "<http://$localIp:$callbackPort/notify>"
                SessionTimeline.tx("UPNP_SUB", "SUBSCRIBE $url CALLBACK=$callback", connId)
                val sock = Socket(targetHost, targetPort)
                sock.soTimeout = 3000
                val req = "SUBSCRIBE /AVTransport/event HTTP/1.1\r\n" +
                    "HOST: $targetHost:$targetPort\r\n" +
                    "CALLBACK: $callback\r\n" +
                    "NT: upnp:event\r\n" +
                    "TIMEOUT: Second-300\r\n\r\n"
                sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                sock.getOutputStream().flush()
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                val resp = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    resp.append(line).append(" | ")
                    if (line.startsWith("SID:", ignoreCase = true)) {
                        subscriptionSid = line.substringAfter(':').trim()
                    }
                }
                sock.close()
                SessionTimeline.rx("UPNP_SUB", "resp=[$resp] sid=$subscriptionSid", connId)
            }.onFailure { t ->
                SessionTimeline.err("UPNP_SUB", "SUBSCRIBE failed", t, connId)
            }
        }
    }

    private fun handleNotify(sock: Socket, connId: Int) {
        sock.use { s ->
            runCatching {
                s.soTimeout = 2000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val reqLine = reader.readLine() ?: return
                val headers = StringBuilder()
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    headers.append(line).append(" | ")
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val body = if (contentLength > 0 && contentLength < 65536) {
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = reader.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    String(buf, 0, read)
                } else ""
                SessionTimeline.rx("UPNP_NOTIFY", "req=$reqLine hdr=[$headers] body=$body", connId)
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                s.getOutputStream().flush()
            }.onFailure { t ->
                SessionTimeline.err("UPNP_NOTIFY", "NOTIFY read failed", t, connId)
            }
        }
    }

    private fun postSoapQuietly(urlStr: String, soapAction: String, xmlBody: String, label: String, connId: Int): SoapReply {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2000
                doOutput = true
                requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            conn.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            SoapReply(code in 200..299, code, body, extractTag(body, "errorCode"), extractTag(body, "errorDescription"))
        } catch (t: Throwable) {
            SessionTimeline.err("DLNA_POLL", "label=$label", t, connId)
            SoapReply(false, -1, "", null, t.message)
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
        fun soapEnvelope(serviceNs: String, action: String, innerXml: String): String =
            """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$serviceNs">$innerXml</u:$action></s:Body></s:Envelope>"""

        private fun extractTag(xml: String, tag: String): String? =
            Regex("<(?:\\w+:)?$tag[^>]*>([^<]*)</(?:\\w+:)?$tag>").find(xml)?.groupValues?.get(1)
    }
}
