package com.entropic.cast.probe

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Real protocol handshake diagnostic suite (Step 2A).
 *
 * Probes exact receiver contracts on the target IP:
 *  1. DLNA/UPnP (60099): parses AVTransport/ConnectionManager/RenderingControl controlURLs,
 *     then invokes real SOAP GetProtocolInfo (exact accepted MIME types) & GetTransportInfo.
 *  2. AirPlay (7000): GET /server-info, GET /stream.xml, GET /playback-info, RTSP OPTIONS.
 *  3. AirPlay Mirroring (7100): GET /stream.xml, GET /server-info, TCP passive banner peek.
 *  4. Dongle HTTP (80): GET / headers & title snippet.
 *
 * Saves the complete timestamped log directly to /Downloads via MediaStore.Downloads
 * (rootless, zero storage permission needed on API 30-36).
 */
object HandshakeTester {

    /**
     * R6 (audit H-3 discipline): the Wi-Fi network pinned for this run's HTTP fetches and
     * raw probes — the handshake diagnostic runs while the user investigates a casting
     * problem (often with a VPN active); unpinned fetches tunnel and time out, writing a
     * misleading report. Single dialog-scoped run at a time.
     */
    @Volatile private var wifiNet: android.net.Network? = null

    fun run(
        context: Context,
        targetHost: String,
        dlnaPort: Int = 60099,
        isCancelled: () -> Boolean = { false },
        onLine: (String) -> Unit,
        onComplete: (savedName: String, fullReport: String) -> Unit
    ) {
        val host = targetHost.trim()
        wifiNet = runCatching {
            com.entropic.cast.net.WifiTargetManager(context.applicationContext).findActiveWifiNetwork()
        }.getOrNull()
        val buf = StringBuilder()
        val tsFile = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tsHuman = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        fun emit(line: String) {
            buf.appendLine(line)
            onLine(line)
        }

        emit("=== EntropicCast Handshake Diagnostic ===")
        emit("Timestamp: $tsHuman")
        emit("Target:    $host")
        emit("")

        if (host.isEmpty()) {
            emit("[FAIL] No target IP provided.")
            onComplete("FAILED: empty host", buf.toString())
            return
        }

        // --- 1. DLNA / UPnP ---
        if (isCancelled()) {
            onComplete("CANCELLED", buf.toString())
            return
        }
        val effDlnaPort = if (dlnaPort in 1..65535) dlnaPort else 60099
        emit("--- [1] DLNA / UPnP (http://${hostHeader(host, effDlnaPort)}/) ---")
        val dlnaServices = probeDlnaAndSoap(host, effDlnaPort, ::emit)
        if (dlnaServices.isEmpty()) {
            emit("[INFO] No UPnP services parsed from port $effDlnaPort.")
        }
        emit("")

        // --- 2. AirPlay Control (7000) ---
        if (isCancelled()) {
            onComplete("CANCELLED", buf.toString())
            return
        }
        val host7000 = hostHeader(host, 7000)
        emit("--- [2] AirPlay Control (port 7000) ---")
        rawRequest(host, 7000, "GET /server-info HTTP/1.1\r\nHost: $host7000\r\nUser-Agent: MediaControl/1.0\r\nConnection: close\r\n\r\n", "GET /server-info", ::emit)
        rawRequest(host, 7000, "GET /playback-info HTTP/1.1\r\nHost: $host7000\r\nUser-Agent: MediaControl/1.0\r\nConnection: close\r\n\r\n", "GET /playback-info", ::emit)
        rawRequest(host, 7000, "GET /stream.xml HTTP/1.1\r\nHost: $host7000\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n", "GET /stream.xml", ::emit)
        rawRequest(host, 7000, "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: AirPlay/220.68\r\n\r\n", "RTSP OPTIONS *", ::emit)
        emit("")

        // --- 3. AirPlay Mirroring (7100) ---
        if (isCancelled()) {
            onComplete("CANCELLED", buf.toString())
            return
        }
        val host7100 = hostHeader(host, 7100)
        emit("--- [3] AirPlay Mirroring (port 7100) ---")
        rawRequest(host, 7100, "GET /stream.xml HTTP/1.1\r\nHost: $host7100\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n", "GET /stream.xml", ::emit)
        rawRequest(host, 7100, "GET /server-info HTTP/1.1\r\nHost: $host7100\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n", "GET /server-info", ::emit)
        passivePeek(host, 7100, ::emit)
        emit("")

        // --- 4. Dongle HTTP Portal (80) ---
        if (isCancelled()) {
            onComplete("CANCELLED", buf.toString())
            return
        }
        emit("--- [4] Dongle Portal (port 80) ---")
        rawRequest(host, 80, "GET / HTTP/1.1\r\nHost: ${hostHeader(host, 80)}\r\nConnection: close\r\n\r\n", "GET /", ::emit, maxBytes = 600)
        emit("")
        emit("=== END HANDSHAKE DIAGNOSTIC ===")

        if (isCancelled()) {
            // Report text is complete; CANCELLED status conveys the user aborted before save.
            onComplete("CANCELLED", buf.toString())
            return
        }
        val fileName = "entropiccast_handshake_${tsFile}.txt"
        val saved = saveToDownloads(context, fileName, buf.toString())
        if (saved.startsWith("FAILED")) {
            emit("[SAVE_FAILED] $saved")
        } else {
            emit("[SAVED] Downloads/$saved")
        }
        onComplete(saved, buf.toString())
    }

    private data class UpnpService(val type: String, val controlUrl: String, val scpdUrl: String)

    private fun probeDlnaAndSoap(host: String, port: Int, emit: (String) -> Unit): List<UpnpService> {
        val baseUrl = "http://${hostHeader(host, port)}"
        val xml = httpGetText("$baseUrl/", emit, "GET $baseUrl/") ?: return emptyList()
        emit("[XML] length=${xml.length}B | friendlyName=${tag(xml, "friendlyName") ?: "?"} | model=${tag(xml, "modelName") ?: "?"}")

        val services = ArrayList<UpnpService>()
        for (m in SERVICE_BLOCK_RX.findAll(xml)) {
            val b = m.groupValues[1]
            val st = tag(b, "serviceType").orEmpty()
            val ctrl = tag(b, "controlURL").orEmpty()
            val scpd = tag(b, "SCPDURL").orEmpty()
            if (st.isNotEmpty() && ctrl.isNotEmpty()) {
                services += UpnpService(st, ctrl, scpd)
                emit("[SVC] $st | controlURL=$ctrl | SCPDURL=$scpd")
            }
        }

        services.firstOrNull { it.type.contains("ConnectionManager", ignoreCase = true) }?.let { cm ->
            val url = resolveUrl(baseUrl, cm.controlUrl)
            val safeType = xmlEscape(cm.type)
            val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body><u:GetProtocolInfo xmlns:u="$safeType"/></s:Body>
</s:Envelope>"""
            soapPost(url, "${cm.type}#GetProtocolInfo", body, "SOAP ConnectionManager#GetProtocolInfo", emit, maxChars = 2400)
        }

        services.firstOrNull { it.type.contains("AVTransport", ignoreCase = true) }?.let { avt ->
            val url = resolveUrl(baseUrl, avt.controlUrl)
            val safeType = xmlEscape(avt.type)
            val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body><u:GetTransportInfo xmlns:u="$safeType"><InstanceID>0</InstanceID></u:GetTransportInfo></s:Body>
</s:Envelope>"""
            soapPost(url, "${avt.type}#GetTransportInfo", body, "SOAP AVTransport#GetTransportInfo", emit, maxChars = 1200)
        }
        return services
    }

    private fun httpGetText(urlStr: String, emit: (String) -> Unit, label: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val c = (ProbeNet.openConnection(wifiNet, URL(urlStr)) as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2500
                requestMethod = "GET"
            }
            conn = c
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.let { readLimitedUtf8(it, 16_000) }.orEmpty()
            emit("[${if (code in 200..299) "OK" else "WARN"}] $label -> HTTP $code (${text.length}B)")
            if (code in 200..299) text else null
        } catch (err: Throwable) {
            emit("[FAIL] $label -> ${err.message}")
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun soapPost(
        urlStr: String,
        soapAction: String,
        xmlBody: String,
        label: String,
        emit: (String) -> Unit,
        maxChars: Int = 1800
    ) {
        var conn: HttpURLConnection? = null
        try {
            val c = (ProbeNet.openConnection(wifiNet, URL(urlStr)) as HttpURLConnection).apply {
                connectTimeout = 2000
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
            val resp = stream?.let { readLimitedUtf8(it, maxChars) }.orEmpty()
            emit("[${if (code in 200..299) "OK" else "WARN"}] $label -> HTTP $code")
            emit(resp.trim())
        } catch (err: Throwable) {
            emit("[FAIL] $label -> ${err.message}")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readLimitedUtf8(stream: java.io.InputStream, maxChars: Int): String =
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

    private fun rawRequest(
        host: String,
        port: Int,
        payload: String,
        label: String,
        emit: (String) -> Unit,
        maxBytes: Int = 1400
    ) {
        val t0 = System.nanoTime()
        try {
            Socket().use { sock ->
                ProbeNet.bindTo(wifiNet, sock) // R6: keep the probe off the VPN tunnel
                sock.connect(InetSocketAddress(host, port), 1500)
                sock.soTimeout = 2200
                OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII).apply {
                    write(payload)
                    flush()
                }
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val cbuf = CharArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val n = try {
                        reader.read(cbuf, total, maxBytes - total)
                    } catch (_: SocketTimeoutException) {
                        if (total > 0) break else throw SocketTimeoutException()
                    }
                    if (n <= 0) break
                    total += n
                }
                val ms = (System.nanoTime() - t0) / 1_000_000L
                if (total > 0) {
                    emit("[OK] $label ($port) [${ms}ms] (${total} chars):")
                    emit(String(cbuf, 0, total).trim())
                } else {
                    emit("[WARN] $label ($port) [${ms}ms]: connected, 0 bytes returned (closed/silent)")
                }
            }
        } catch (_: SocketTimeoutException) {
            val ms = (System.nanoTime() - t0) / 1_000_000L
            emit("[WARN] $label ($port) [${ms}ms]: timeout waiting for reply")
        } catch (t: Throwable) {
            emit("[FAIL] $label ($port): ${t.message}")
        }
    }

    private fun passivePeek(host: String, port: Int, emit: (String) -> Unit) {
        try {
            Socket().use { sock ->
                ProbeNet.bindTo(wifiNet, sock) // R6: keep the probe off the VPN tunnel
                sock.connect(InetSocketAddress(host, port), 1500)
                sock.soTimeout = 1000
                val b = ByteArray(256)
                val n = sock.getInputStream().read(b)
                if (n > 0) {
                    emit("[OK] passive peek ($port): server sent $n B: ${String(b, 0, n, Charsets.UTF_8).trim()}")
                } else {
                    emit("[INFO] passive peek ($port): closed with 0 bytes")
                }
            }
        } catch (_: SocketTimeoutException) {
            emit("[INFO] passive peek ($port): server waits for client first")
        } catch (t: Throwable) {
            emit("[FAIL] passive peek ($port): ${t.message}")
        }
    }

    private fun saveToDownloads(context: Context, fileName: String, content: String): String {
        val resolver = context.contentResolver
        var insertedUri: android.net.Uri? = null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "FAILED (MediaStore returned null)"
            insertedUri = uri
            val out = resolver.openOutputStream(uri, "w")
            if (out == null) {
                runCatching { resolver.delete(uri, null, null) }
                return "FAILED (openOutputStream returned null)"
            }
            out.use { it.write(content.toByteArray(Charsets.UTF_8)); it.flush() }
            fileName
        } catch (err: Throwable) {
            insertedUri?.let { u -> runCatching { resolver.delete(u, null, null) } }
            "FAILED (${err.message ?: err.javaClass.simpleName})"
        }
    }

    private fun resolveUrl(baseUrl: String, path: String): String =
        when {
            path.startsWith("http://") || path.startsWith("https://") -> path
            path.startsWith("/") -> "$baseUrl$path"
            else -> "$baseUrl/$path"
        }

    private fun xmlEscape(s: String): String =
        s.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:[A-Za-z0-9_-]+:)?$name(?:\\s[^>]*)?>([^<]+)</(?:[A-Za-z0-9_-]+:)?$name>", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1)?.trim()

    private val SERVICE_BLOCK_RX =
        Regex("<(?:[A-Za-z0-9_-]+:)?service(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_-]+:)?service>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
}
