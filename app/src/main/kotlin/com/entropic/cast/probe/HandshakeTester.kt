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

    fun run(
        context: Context,
        targetHost: String,
        onLine: (String) -> Unit,
        onComplete: (savedName: String, fullReport: String) -> Unit
    ) {
        val host = targetHost.trim()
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
            val saved = saveToDownloads(context, "entropiccast_handshake_${tsFile}.txt", buf.toString())
            onComplete(saved, buf.toString())
            return
        }

        // --- 1. DLNA / UPnP (60099) ---
        emit("--- [1] DLNA / UPnP (http://$host:60099/) ---")
        val dlnaServices = probeDlnaAndSoap(host, 60099, ::emit)
        if (dlnaServices.isEmpty()) {
            emit("[INFO] No UPnP services parsed from port 60099.")
        }
        emit("")

        // --- 2. AirPlay Control (7000) ---
        emit("--- [2] AirPlay Control (port 7000) ---")
        rawRequest(host, 7000, "GET /server-info HTTP/1.1\r\nHost: $host:7000\r\nUser-Agent: MediaControl/1.0\r\nConnection: close\r\n\r\n", "GET /server-info", ::emit)
        rawRequest(host, 7000, "GET /playback-info HTTP/1.1\r\nHost: $host:7000\r\nUser-Agent: MediaControl/1.0\r\nConnection: close\r\n\r\n", "GET /playback-info", ::emit)
        rawRequest(host, 7000, "GET /stream.xml HTTP/1.1\r\nHost: $host:7000\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n", "GET /stream.xml", ::emit)
        rawRequest(host, 7000, "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: AirPlay/220.68\r\n\r\n", "RTSP OPTIONS *", ::emit)
        emit("")

        // --- 3. AirPlay Mirroring (7100) ---
        emit("--- [3] AirPlay Mirroring (port 7100) ---")
        rawRequest(host, 7100, "GET /stream.xml HTTP/1.1\r\nHost: $host:7100\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n", "GET /stream.xml", ::emit)
        rawRequest(host, 7100, "GET /server-info HTTP/1.1\r\nHost: $host:7100\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n", "GET /server-info", ::emit)
        passivePeek(host, 7100, ::emit)
        emit("")

        // --- 4. Dongle HTTP Portal (80) ---
        emit("--- [4] Dongle Portal (port 80) ---")
        rawRequest(host, 80, "GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n", "GET /", ::emit, maxBytes = 600)
        emit("")
        emit("=== END HANDSHAKE DIAGNOSTIC ===")

        val fileName = "entropiccast_handshake_${tsFile}.txt"
        val saved = saveToDownloads(context, fileName, buf.toString())
        emit("[SAVED] Downloads/$saved")
        onComplete(saved, buf.toString())
    }

    private data class UpnpService(val type: String, val controlUrl: String, val scpdUrl: String)

    private fun probeDlnaAndSoap(host: String, port: Int, emit: (String) -> Unit): List<UpnpService> {
        val baseUrl = "http://$host:$port"
        val xml = httpGetText("$baseUrl/", emit, "GET $baseUrl/") ?: return emptyList()
        emit("[XML] length=${xml.length}B | friendlyName=${tag(xml, "friendlyName") ?: "?"} | model=${tag(xml, "modelName") ?: "?"}")

        val services = ArrayList<UpnpService>()
        val blockRx = Regex("<service>(.*?)</service>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        for (m in blockRx.findAll(xml)) {
            val b = m.groupValues[1]
            val st = tag(b, "serviceType").orEmpty()
            val ctrl = tag(b, "controlURL").orEmpty()
            val scpd = tag(b, "SCPDURL").orEmpty()
            if (st.isNotEmpty() && ctrl.isNotEmpty()) {
                services += UpnpService(st, ctrl, scpd)
                emit("[SVC] $st | controlURL=$ctrl | SCPDURL=$scpd")
            }
        }

        // Real SOAP: GetProtocolInfo tells us every codec/container the renderer claims to support.
        services.firstOrNull { it.type.contains("ConnectionManager", ignoreCase = true) }?.let { cm ->
            val url = resolveUrl(baseUrl, cm.controlUrl)
            val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body><u:GetProtocolInfo xmlns:u="${cm.type}"/></s:Body>
</s:Envelope>"""
            soapPost(url, "${cm.type}#GetProtocolInfo", body, "SOAP ConnectionManager#GetProtocolInfo", emit, maxBytes = 2400)
        }

        // Real SOAP: GetTransportInfo proves live AVTransport control access.
        services.firstOrNull { it.type.contains("AVTransport", ignoreCase = true) }?.let { avt ->
            val url = resolveUrl(baseUrl, avt.controlUrl)
            val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body><u:GetTransportInfo xmlns:u="${avt.type}"><InstanceID>0</InstanceID></u:GetTransportInfo></s:Body>
</s:Envelope>"""
            soapPost(url, "${avt.type}#GetTransportInfo", body, "SOAP AVTransport#GetTransportInfo", emit, maxBytes = 1200)
        }
        return services
    }

    private fun httpGetText(urlStr: String, emit: (String) -> Unit, label: String): String? =
        runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2500
                requestMethod = "GET"
            }
            val code = conn.responseCode
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(16_000) }
            emit("[OK] $label -> HTTP $code (${text.length}B)")
            conn.disconnect()
            text
        }.onFailure { err ->
            emit("[FAIL] $label -> ${err.message}")
        }.getOrNull()

    private fun soapPost(
        urlStr: String,
        soapAction: String,
        xmlBody: String,
        label: String,
        emit: (String) -> Unit,
        maxBytes: Int = 1800
    ) {
        runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 3000
                doOutput = true
                requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            conn.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(maxBytes) }.orEmpty()
            emit("[OK] $label -> HTTP $code")
            emit(resp.trim())
            conn.disconnect()
        }.onFailure { err ->
            emit("[FAIL] $label -> ${err.message}")
        }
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
                sock.connect(InetSocketAddress(host, port), 1500)
                sock.soTimeout = 2200
                OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII).apply {
                    write(payload)
                    flush()
                }
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val cbuf = CharArray(maxBytes)
                val n = reader.read(cbuf)
                val ms = (System.nanoTime() - t0) / 1_000_000L
                if (n > 0) {
                    emit("[OK] $label ($port) [${ms}ms] (${n} chars):")
                    emit(String(cbuf, 0, n).trim())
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
        return runCatching {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return@runCatching "FAILED (MediaStore returned null)"
            resolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            }
            fileName
        }.getOrElse { err ->
            "FAILED (${err.message})"
        }
    }

    private fun resolveUrl(baseUrl: String, path: String): String =
        when {
            path.startsWith("http://") || path.startsWith("https://") -> path
            path.startsWith("/") -> "$baseUrl$path"
            else -> "$baseUrl/$path"
        }

    private fun tag(xml: String, name: String): String? =
        Regex("<$name>([^<]+)</$name>", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1)?.trim()
}
