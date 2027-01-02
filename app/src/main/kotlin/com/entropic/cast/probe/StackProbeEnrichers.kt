package com.entropic.cast.probe

import com.entropic.cast.conduit.SinkProbeSnapshot
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import android.net.Network
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class AirPlayProbeFacts(
    val port: Int = 0,
    val serverHeader: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val featuresHex: String = "",
    val requiresFairPlay: Boolean = false,
    val sawAuthWall: Boolean = false,
    val hapPairable: Boolean = false,
    val rtspResponded: Boolean = false,
    val streamXmlOk: Boolean = false
)

data class TizenInfo(
    val os: String = "",
    val model: String = "",
    val modelName: String = "",
    val tokenAuthSupport: Boolean = false
)

/**
 * Read-only W1 daemon/stack fingerprint enrichers.
 * Strictly stateless inspection (never SETUP/RECORD, never bypasses DRM/auth).
 */
object StackProbeEnrichers {

    private val HEADER_SERVER_RX = Regex("^Server:\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    private val PLIST_FEATURES_RX = Regex("<key>features</key>\\s*<integer>([^<]+)</integer>", RegexOption.IGNORE_CASE)
    private val PLIST_WIDTH_RX = Regex("<key>width</key>\\s*<integer>(\\d+)</integer>", RegexOption.IGNORE_CASE)
    private val PLIST_HEIGHT_RX = Regex("<key>height</key>\\s*<integer>(\\d+)</integer>", RegexOption.IGNORE_CASE)
    private val ROKU_MODEL_RX = Regex("<model-name>([^<]+)</model-name>", RegexOption.IGNORE_CASE)
    private val ROKU_VER_RX = Regex("<software-version>([^<]+)</software-version>", RegexOption.IGNORE_CASE)

    /**
     * Stateless read-only AirPlay capability probe on any port (classic 7000 OR dynamic e.g. 40955).
     * Tests HTTP /server-info, RTSP OPTIONS *, RTSP GET /info, and HTTP GET /stream.xml.
     * Every raw socket is pinned to [wifiNetwork] (audit H-3) so an active VPN cannot
     * silently tunnel the enricher away from the Wi-Fi link the sweep validated.
     */
    fun probeAirPlayDynamic(
        host: String,
        port: Int,
        mdnsTxt: Map<String, String>,
        onLog: (ProbeLogEntry) -> Unit,
        wifiNetwork: Network? = null
    ): AirPlayProbeFacts {
        if (port !in 1..65535) return AirPlayProbeFacts()
        var serverHeader = ""
        var featuresHex = mdnsTxt["features"] ?: mdnsTxt["ft"] ?: ""
        var width = 0
        var height = 0
        var requiresFairPlay = false
        var sawAuthWall = false
        var hapPairable = false
        var rtspResponded = false
        var streamXmlOk = false

        val pkVal = mdnsTxt["pk"].orEmpty()
        val etParts = mdnsTxt["et"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val vvVal = mdnsTxt["vv"].orEmpty()
        if (pkVal.isNotBlank() || vvVal == "2") hapPairable = true
        val advertisesClearEt = "0" in etParts
        if (("1" in etParts || "3" in etParts || "4" in etParts || "5" in etParts) && !advertisesClearEt) {
            // Advertises RSA/FairPlay/MFi encryption types without et=0 clear fallback; confirm on wire below
            requiresFairPlay = true
        }

        val serverInfo = fetchRawSingleShot(
            host, port,
            "GET /server-info HTTP/1.1\r\nHost: ${hostHeader(host, port)}\r\nUser-Agent: MediaControl/1.0\r\nConnection: close\r\n\r\n",
            wifiNetwork
        )
        if (serverInfo.isNotBlank()) {
            HEADER_SERVER_RX.find(serverInfo)?.groupValues?.get(1)?.trim()?.let { serverHeader = it }
            PLIST_FEATURES_RX.find(serverInfo)?.groupValues?.get(1)?.trim()?.let { featuresHex = it }
            if (serverInfo.contains("403 Forbidden", true) ||
                Regex("<key>fairPlay</key>\\s*<true\\s*/>", RegexOption.IGNORE_CASE).containsMatchIn(serverInfo)
            ) {
                sawAuthWall = true
                requiresFairPlay = true
            }
        }

        val rtspOptions = fetchRawSingleShot(
            host, port,
            "OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n",
            wifiNetwork
        )
        if (rtspOptions.isNotBlank()) {
            val firstLine = rtspOptions.lineSequence().firstOrNull().orEmpty()
            rtspResponded = firstLine.startsWith("RTSP/", ignoreCase = true)
            if (serverHeader.isBlank()) {
                HEADER_SERVER_RX.find(rtspOptions)?.groupValues?.get(1)?.trim()?.let { serverHeader = it }
            }
            if (firstLine.contains("403") || firstLine.contains("470") || rtspOptions.contains("403 Forbidden", true)) {
                sawAuthWall = true
                requiresFairPlay = true
            }
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "AIRPLAY:$port", "RTSP OPTIONS -> ${firstLine.take(96)}"))
        }

        val rtspInfoBytes = fetchRawBinarySingleShot(
            host,
            port,
            buildRtspGetInfoRequest(),
            wifiNetwork
        )
        if (rtspInfoBytes != null && rtspInfoBytes.isNotEmpty()) {
            val splitIdx = findHttpHeaderBodySplit(rtspInfoBytes)
            val headText = String(rtspInfoBytes, 0, if (splitIdx > 0) splitIdx else minOf(rtspInfoBytes.size, 1024), Charsets.ISO_8859_1)
            val firstLine = headText.lineSequence().firstOrNull().orEmpty()
            if (firstLine.startsWith("RTSP/", ignoreCase = true) || firstLine.startsWith("HTTP/", ignoreCase = true)) {
                rtspResponded = true
            }
            if (serverHeader.isBlank()) {
                HEADER_SERVER_RX.find(headText)?.groupValues?.get(1)?.trim()?.let { serverHeader = it }
            }
            if (firstLine.contains("403") || firstLine.contains("470")) {
                sawAuthWall = true
                requiresFairPlay = true
            }
            var parsedDetail = ""
            if (splitIdx in 1 until rtspInfoBytes.size) {
                val body = rtspInfoBytes.copyOfRange(splitIdx, rtspInfoBytes.size)
                val dict = com.entropic.cast.stream.BinaryPlist.parse(body) as? com.entropic.cast.stream.BinaryPlist.Value.Dict
                if (dict != null) {
                    val m = dict.getString("model").orEmpty()
                    val sv = dict.getString("sourceVersion").orEmpty()
                    val vv = dict.getInt("vv") ?: 0
                    val feat = dict.getLong("features")
                    if (feat != null && featuresHex.isBlank()) featuresHex = "0x${java.lang.Long.toHexString(feat)}"
                    if (vv >= 2 || dict.getBytes("pk") != null) hapPairable = true
                    parsedDetail = " model=${m.ifBlank { "?" }} srcVer=${sv.ifBlank { "?" }} vv=$vv"
                }
            }
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "AIRPLAY:$port", "RTSP GET /info -> ${firstLine.take(72)} (${rtspInfoBytes.size}B$parsedDetail)"))
        }

        val streamXml = fetchRawSingleShot(
            host, port,
            "GET /stream.xml HTTP/1.1\r\nHost: ${hostHeader(host, port)}\r\nUser-Agent: AirPlay/220.68\r\nConnection: close\r\n\r\n",
            wifiNetwork
        )
        if (streamXml.isNotBlank()) {
            val firstLine = streamXml.lineSequence().firstOrNull().orEmpty()
            streamXmlOk = firstLine.contains("200")
            if (firstLine.contains("403") || firstLine.contains("470")) {
                sawAuthWall = true
                requiresFairPlay = true
            }
            PLIST_WIDTH_RX.find(streamXml)?.groupValues?.get(1)?.toIntOrNull()?.let { width = it }
            PLIST_HEIGHT_RX.find(streamXml)?.groupValues?.get(1)?.toIntOrNull()?.let { height = it }
            // Wire truth beats spoofed mDNS TXT (many classic dongles advertise pk= + et=0,3,5 while serving clear /stream.xml)
            if (streamXmlOk && !sawAuthWall) {
                requiresFairPlay = false
            }
        }

        onLog(
            ProbeLogEntry(
                System.currentTimeMillis(),
                ProbeLevel.INFO,
                "AIRPLAY_PROBE",
                "port=$port srv=${serverHeader.ifBlank { "?" }} rtsp=$rtspResponded xml200=$streamXmlOk geom=${width}x$height feat=${featuresHex.ifBlank { "?" }} hap=$hapPairable fairplay=$requiresFairPlay authWall=$sawAuthWall"
            )
        )
        return AirPlayProbeFacts(
            port = port,
            serverHeader = serverHeader,
            width = width,
            height = height,
            featuresHex = featuresHex,
            requiresFairPlay = requiresFairPlay,
            sawAuthWall = sawAuthWall,
            hapPairable = hapPairable,
            rtspResponded = rtspResponded,
            streamXmlOk = streamXmlOk
        )
    }

    /** Calls UPnP ConnectionManager#GetProtocolInfo to extract BOTH supported transport schemes and Sink MIME types.
     *  The SOAP POST is opened through [wifiNetwork] (audit H-3) so a VPN cannot tunnel the fetch. */
    fun probeUpnpGetProtocolInfoFull(
        controlUrl: String,
        onLog: (ProbeLogEntry) -> Unit,
        wifiNetwork: Network? = null
    ): UpnpProtocolInfoResult {
        if (controlUrl.isBlank()) return UpnpProtocolInfoResult()
        var conn: HttpURLConnection? = null
        return try {
            val soap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:GetProtocolInfo xmlns:u="urn:schemas-upnp-org:service:ConnectionManager:1"/></s:Body></s:Envelope>"""
            val c = (ProbeNet.openConnection(wifiNetwork, URL(controlUrl)) as HttpURLConnection).apply {
                connectTimeout = 1800
                readTimeout = 2000
                doOutput = true
                requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"urn:schemas-upnp-org:service:ConnectionManager:1#GetProtocolInfo\"")
            }
            conn = c
            c.outputStream.use { it.write(soap.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.let { readBoundedUtf8(it, 24_000) }.orEmpty()
            if (code !in 200..299) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "UPNP_PROTO", "GetProtocolInfo $controlUrl -> HTTP $code"))
                return UpnpProtocolInfoResult()
            }
            val parsed = WireMicroKernels.parseUpnpProtocolInfoXml(body)
            onLog(
                ProbeLogEntry(
                    System.currentTimeMillis(),
                    ProbeLevel.OK,
                    "UPNP_PROTO",
                    "Sink schemes=${parsed.schemes.joinToString(",").ifBlank { "none" }} | ${parsed.mimes.size} MIME(s): ${parsed.mimes.take(8).joinToString(",")}"
                )
            )
            parsed
        } catch (t: Throwable) {
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "UPNP_PROTO", "GetProtocolInfo failed: ${t.message}"))
            UpnpProtocolInfoResult()
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Backwards-compatible helper returning only MIME strings. */
    fun probeUpnpGetProtocolInfo(
        controlUrl: String,
        onLog: (ProbeLogEntry) -> Unit,
        wifiNetwork: Network? = null
    ): List<String> =
        probeUpnpGetProtocolInfoFull(controlUrl, onLog, wifiNetwork).mimes

    /** Unauthenticated Samsung Tizen device metadata API (GET http://<ip>:8001/api/v2/),
     *  opened through [wifiNetwork] (audit H-3). */
    fun probeSamsungTizen(host: String, onLog: (ProbeLogEntry) -> Unit, wifiNetwork: Network? = null): TizenInfo {
        var conn: HttpURLConnection? = null
        return try {
            val c = (ProbeNet.openConnection(wifiNetwork, URL("http://${NetworkDiscovery.hostHeader(host, 8001)}/api/v2/")) as HttpURLConnection).apply {
                connectTimeout = 1200
                readTimeout = 1500
                requestMethod = "GET"
            }
            conn = c
            if (c.responseCode !in 200..299) return TizenInfo()
            val body = readBoundedUtf8(c.inputStream, 8192)
            val root = JSONObject(body)
            val dev = root.optJSONObject("device") ?: root
            val info = TizenInfo(
                os = dev.optString("OS", ""),
                model = dev.optString("model", ""),
                modelName = dev.optString("modelName", ""),
                tokenAuthSupport = dev.optString("TokenAuthSupport", "false").equals("true", ignoreCase = true)
            )
            if (info.os.isNotBlank() || info.modelName.isNotBlank()) {
                onLog(
                    ProbeLogEntry(
                        System.currentTimeMillis(),
                        ProbeLevel.OK,
                        "TIZEN_API",
                        "OS=${info.os} model=${info.modelName} (${info.model}) tokenAuth=${info.tokenAuthSupport}"
                    )
                )
            }
            info
        } catch (_: Throwable) {
            TizenInfo()
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Unauthenticated Roku ECP device-info query (GET http://<ip>:8060/query/device-info),
     *  opened through [wifiNetwork] (audit H-3). */
    fun probeRokuEcp(host: String, onLog: (ProbeLogEntry) -> Unit, wifiNetwork: Network? = null): String {
        var conn: HttpURLConnection? = null
        return try {
            val c = (ProbeNet.openConnection(wifiNetwork, URL("http://${NetworkDiscovery.hostHeader(host, 8060)}/query/device-info")) as HttpURLConnection).apply {
                connectTimeout = 1200
                readTimeout = 1500
                requestMethod = "GET"
            }
            conn = c
            if (c.responseCode !in 200..299) return ""
            val body = readBoundedUtf8(c.inputStream, 8192)
            val model = ROKU_MODEL_RX.find(body)?.groupValues?.get(1)?.trim().orEmpty()
            val ver = ROKU_VER_RX.find(body)?.groupValues?.get(1)?.trim().orEmpty()
            val label = listOf(model, ver).filter { it.isNotBlank() }.joinToString(" ")
            if (label.isNotBlank()) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "ROKU_ECP", "Roku device: $label"))
            }
            label
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Read-only TLS certificate CN inspection on Android TV Remote v2 pairing port 6467.
     * Extracts CN=atvremote/<board>/<device>/<model>/<MAC> without sending any pairing bytes.
     * The raw socket is pinned to [wifiNetwork] (audit H-3) BEFORE connect.
     */
    fun probeAndroidTvCertCn(host: String, onLog: (ProbeLogEntry) -> Unit, wifiNetwork: Network? = null): String {
        return runCatching {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val ctx = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
            Socket().use { raw ->
                ProbeNet.bindTo(wifiNetwork, raw)
                raw.connect(InetSocketAddress(host, 6467), 1200)
                raw.soTimeout = 1500
                val ssl = ctx.socketFactory.createSocket(raw, host, 6467, true) as SSLSocket
                ssl.use { s ->
                    s.startHandshake()
                    val cert = s.session.peerCertificates.firstOrNull() as? X509Certificate
                    val dn = cert?.subjectX500Principal?.name.orEmpty()
                    if (dn.isNotBlank()) {
                        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "ATV_CERT", "6467 TLS subject=$dn"))
                    }
                    dn
                }
            }
        }.getOrDefault("")
    }

    /** Unauthenticated Google Cast device metadata query (GET http://<ip>:8008/setup/eureka_info),
     *  opened through [wifiNetwork] (audit H-3). */
    fun probeCastEurekaName(host: String, onLog: (ProbeLogEntry) -> Unit, wifiNetwork: Network? = null): String {
        var conn: HttpURLConnection? = null
        return try {
            val c = (ProbeNet.openConnection(wifiNetwork, URL("http://${NetworkDiscovery.hostHeader(host, 8008)}/setup/eureka_info")) as HttpURLConnection).apply {
                connectTimeout = 1200
                readTimeout = 1500
                requestMethod = "GET"
            }
            conn = c
            if (c.responseCode !in 200..299) return ""
            val body = readBoundedUtf8(c.inputStream, 8192)
            val root = JSONObject(body)
            val name = root.optString("name", "").trim()
            val buildVer = root.optString("cast_build_revision", "").trim()
            if (name.isNotBlank()) {
                onLog(
                    ProbeLogEntry(
                        System.currentTimeMillis(),
                        ProbeLevel.OK,
                        "CAST_EUREKA",
                        "Cast receiver: $name${if (buildVer.isNotBlank()) " ($buildVer)" else ""}"
                    )
                )
            }
            name
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Classifies the underlying daemon stack strictly from measured wire facts (zero brand hardcoding). */
    fun classifyArchetype(snap: SinkProbeSnapshot): String {
        val srv = snap.ssdpServerHeader.lowercase(Locale.ROOT)
        val apSrv = snap.airPlayServerHeader.lowercase(Locale.ROOT)
        val hasClassicAp = 7000 in snap.openPorts && 7100 in snap.openPorts && !snap.airPlayRequiresFairPlay
        val hasDlna = snap.upnpServices.any { it.contains("AVTransport", true) } || 60099 in snap.openPorts
        return when {
            snap.hostUnreachable -> "Host unreachable (TCP timeout / Miracast P2P)"
            hasClassicAp && ("microstack" in srv || "220.68" in apSrv) -> "ActionsMicro / Classic AirPlay + Legacy DLNA"
            hasClassicAp -> "Classic AirPlay (7000+7100)" + if (hasDlna) " + DLNA" else ""
            snap.tizenOs.isNotBlank() || (8001 in snap.openPorts && 9197 in snap.openPorts) ->
                "Tizen SmartTV (${snap.tizenOs.ifBlank { "REST:8001" }} + UPnP)"
            snap.castTls8009Open && (6466 in snap.openPorts || 6467 in snap.openPorts || snap.androidTvCertCn.isNotBlank()) ->
                "AndroidTV / Google Cast (8009 + RemoteV2)"
            snap.castTls8009Open -> "Google Cast Receiver (8009)" + if (hasDlna) " + DLNA" else ""
            snap.webOsDetected || 3000 in snap.openPorts || 3001 in snap.openPorts ->
                "LG webOS SSAP" + if (snap.msMice7250Open) " + MS-MICE" else if (hasDlna) " + DLNA" else ""
            snap.vidaaDetected || 36669 in snap.openPorts ->
                "Hisense VIDAA (:36669)" + if (hasDlna) " + DLNA" else ""
            snap.rokuModel.isNotBlank() || 8060 in snap.openPorts -> "Roku ECP (:8060)"
            snap.msMice7250Open -> "MS-MICE Wireless Display (:7250)"
            "cling" in srv && snap.airPlayPort > 0 ->
                "Android Cling DLNA + AirTunes (${snap.airPlayPort})"
            hasDlna && snap.airPlayPort > 0 -> "DLNA Renderer + AirPlay (:${snap.airPlayPort})"
            hasDlna -> "UPnP / DLNA MediaRenderer"
            snap.airPlayRequiresFairPlay -> "Paired/FairPlay AirPlay Only"
            snap.openPorts.isEmpty() -> "No open casting daemons (Universal Browser QR ready)"
            else -> "Unknown stack (ports=${snap.openPorts.take(6).joinToString(",")})"
        }
    }

    /** Bounded body read: stops after [maxChars] so a hostile receiver can't OOM the probe with an endless body. */
    private fun readBoundedUtf8(stream: InputStream, maxChars: Int): String =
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

    private fun fetchRawSingleShot(host: String, port: Int, request: String, wifiNet: Network? = null): String = runCatching {
        Socket().use { sock ->
            ProbeNet.bindTo(wifiNet, sock)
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

    private fun buildRtspGetInfoRequest(): ByteArray {
        val body = com.entropic.cast.stream.BinaryPlist.build(
            com.entropic.cast.stream.BinaryPlist.dict(
                "qualifier" to com.entropic.cast.stream.BinaryPlist.Value.Arr(
                    listOf(com.entropic.cast.stream.BinaryPlist.Value.Str("txtAirPlay"))
                )
            )
        )
        val head = ("GET /info RTSP/1.0\r\n" +
            "CSeq: 2\r\n" +
            "User-Agent: AirPlay/320.20\r\n" +
            "Content-Type: application/x-apple-binary-plist\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        return ByteArray(head.size + body.size).also {
            System.arraycopy(head, 0, it, 0, head.size)
            System.arraycopy(body, 0, it, head.size, body.size)
        }
    }

    private fun fetchRawBinarySingleShot(host: String, port: Int, request: ByteArray, wifiNet: Network? = null): ByteArray? = runCatching {
        Socket().use { sock ->
            ProbeNet.bindTo(wifiNet, sock)
            sock.connect(InetSocketAddress(host, port), 1200)
            sock.soTimeout = 1000
            sock.getOutputStream().write(request)
            sock.getOutputStream().flush()
            val inp = sock.getInputStream()
            val out = java.io.ByteArrayOutputStream(2048)
            val buf = ByteArray(1024)
            while (out.size() < 16_384) {
                val n = try {
                    inp.read(buf)
                } catch (_: SocketTimeoutException) {
                    break
                }
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()

    private fun findHttpHeaderBodySplit(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == 0x0D.toByte() && bytes[i + 1] == 0x0A.toByte() &&
                bytes[i + 2] == 0x0D.toByte() && bytes[i + 3] == 0x0A.toByte()
            ) {
                return i + 4
            }
        }
        return -1
    }
}
