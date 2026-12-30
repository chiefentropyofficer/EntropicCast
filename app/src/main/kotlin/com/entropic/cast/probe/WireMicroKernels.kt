package com.entropic.cast.probe

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.stream.CastV2Protocol
import com.entropic.cast.stream.HisenseVidaaLauncher
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Measured wire-level result of probing Hisense VIDAA MQTT port `:36669`.
 * Distinguishes open pre-2022 VIDAA brokers from 2022-2026 VIDAA U4+ mutual-TLS brokers.
 */
enum class VidaaMqttState(val wireName: String, val isLaunchableWithoutCert: Boolean) {
    UNKNOWN("unknown", false),
    OPEN_TLS("open_tls", true),
    OPEN_PLAIN("open_plain", true),
    MTLS_CERT_REQUIRED("mtls_cert_required", false),
    AUTH_REJECTED("auth_rejected", false),
    UNREACHABLE("unreachable", false);

    companion object {
        fun fromWire(s: String): VidaaMqttState =
            entries.firstOrNull { it.wireName.equals(s.trim(), ignoreCase = true) } ?: UNKNOWN
    }
}

/**
 * Parsed UPnP ConnectionManager#GetProtocolInfo wire capabilities:
 * separates actual transport schemes (http-get vs rtsp-rtp-udp) from MIME types.
 */
data class UpnpProtocolInfoResult(
    val schemes: List<String> = emptyList(),
    val mimes: List<String> = emptyList()
) {
    val supportsRtspScheme: Boolean
        get() = schemes.any { it.contains("rtsp", ignoreCase = true) }

    val supportsHttpScheme: Boolean
        get() = schemes.isEmpty() || schemes.any { it.contains("http", ignoreCase = true) }
}

/**
 * User-visible warning/blocker classification shown as a warning badge (`⚠ ...`)
 * on any receiver that is blocked by encryption, FairPlay DRM, mutual TLS, or VPN hijack.
 */
enum class WarningSeverity { NONE, CAUTION, BLOCKED }

data class DisplayWarning(
    val severity: WarningSeverity = WarningSeverity.NONE,
    val badge: String = "",
    val detail: String = ""
) {
    val hasWarning: Boolean get() = severity != WarningSeverity.NONE && badge.isNotBlank()
}

/**
 * Non-intrusive, stateless W0/W1/W2 wire micro-kernels run during Probe & ConduitCube Build.
 * Every kernel executes strictly read-only wire checks (zero TV pairing popups, zero screen hijack).
 */
object WireMicroKernels {

    private val SINK_TAG_RX =
        Regex("<(?:[A-Za-z0-9_.-]+:)?Sink[^>]*>([\\s\\S]*?)</(?:[A-Za-z0-9_.-]+:)?Sink>", RegexOption.IGNORE_CASE)
    private val AVAIL_ENTRY_RX =
        Regex(""""([A-Za-z0-9_-]{4,16})"\s*:\s*"(APP_AVAILABLE|APP_UNAVAILABLE)"""", RegexOption.IGNORE_CASE)

    /** Pure-JVM parser for UPnP ConnectionManager#GetProtocolInfo XML response. */
    fun parseUpnpProtocolInfoXml(soapXml: String): UpnpProtocolInfoResult {
        if (soapXml.isBlank()) return UpnpProtocolInfoResult()
        val sinkText = SINK_TAG_RX.find(soapXml)?.groupValues?.get(1).orEmpty()
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        if (sinkText.isBlank()) return UpnpProtocolInfoResult()
        val schemes = LinkedHashSet<String>()
        val mimes = LinkedHashSet<String>()
        for (item in sinkText.split(',')) {
            val parts = item.trim().split(':')
            if (parts.isNotEmpty() && parts[0].isNotBlank()) {
                val scheme = parts[0].trim().lowercase(Locale.ROOT)
                if (scheme.length in 2..24 && scheme.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                    schemes += scheme
                }
            }
            if (parts.size >= 3 && parts[2].contains('/')) {
                mimes += parts[2].trim().lowercase(Locale.ROOT)
            }
        }
        return UpnpProtocolInfoResult(schemes = schemes.toList(), mimes = mimes.toList())
    }

    /** Pure-JVM parser for a 4-byte MQTT 3.1.1 CONNACK packet (`0x20 0x02 <flags> <returnCode>`). */
    fun parseMqttConnack(bytes: ByteArray, isTls: Boolean): VidaaMqttState {
        if (bytes.size < 4) return VidaaMqttState.UNREACHABLE
        val pktType = (bytes[0].toInt() and 0xF0) ushr 4
        if (pktType != 2) return VidaaMqttState.UNREACHABLE // 2 = CONNACK
        val rc = bytes[3].toInt() and 0xFF
        return when (rc) {
            0 -> if (isTls) VidaaMqttState.OPEN_TLS else VidaaMqttState.OPEN_PLAIN
            4, 5 -> VidaaMqttState.AUTH_REJECTED // bad user/pass or not authorized
            else -> VidaaMqttState.AUTH_REJECTED
        }
    }

    /** Pure-JVM parser for Google Cast `GET_APP_AVAILABILITY` JSON reply. */
    fun parseCastAppAvailabilityJson(json: String): Map<String, Boolean> {
        if (json.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, Boolean>()
        for (m in AVAIL_ENTRY_RX.findAll(json)) {
            val appId = m.groupValues[1].uppercase(Locale.ROOT)
            val state = m.groupValues[2].uppercase(Locale.ROOT)
            out[appId] = (state == "APP_AVAILABLE")
        }
        return out
    }

    /**
     * Pure-JVM classifier deciding whether a TLS failure on VIDAA `:36669` represents an
     * unmistakable mutual-TLS client-cert wall vs a pre-2022 plain-TCP broker that reset a TLS ClientHello.
     */
    fun isExplicitMtlsCertAlert(tlsErrorMessage: String): Boolean {
        val msg = tlsErrorMessage.lowercase(Locale.ROOT)
        return "certificate_required" in msg ||
            "bad_certificate" in msg ||
            "handshake_failure" in msg ||
            "ssl_error_certificate" in msg ||
            ("certificate" in msg && "alert" in msg) ||
            "tlsv1 alert" in msg ||
            "sslv3 alert" in msg
    }

    /**
     * Pure-JVM combiner for Step 1 (TLS error) + Step 2 (plain TCP MQTT result) on VIDAA `:36669`.
     * Plain-TCP pre-2022 VIDAA brokers close/reset a TLS ClientHello, so plain TCP `OPEN_PLAIN`
     * ALWAYS wins; only if plain TCP also returns no CONNACK after a TLS close/alert do we report `MTLS_CERT_REQUIRED`.
     */
    fun resolveVidaaFallbackState(
        sawTlsError: Boolean,
        sawExplicitMtlsAlert: Boolean,
        plainTcpState: VidaaMqttState
    ): VidaaMqttState = when {
        plainTcpState.isLaunchableWithoutCert || plainTcpState == VidaaMqttState.AUTH_REJECTED -> plainTcpState
        sawExplicitMtlsAlert || sawTlsError -> VidaaMqttState.MTLS_CERT_REQUIRED
        else -> VidaaMqttState.UNREACHABLE
    }

    /**
     * W1 silent micro-kernel: probes Hisense VIDAA `:36669` with a real MQTT 3.1.1 CONNECT packet
     * to distinguish open pre-2022 brokers (plain TCP or TLS) from 2022-2026 VIDAA U4+ mutual-TLS brokers.
     */
    fun probeVidaaMqttConnack(
        host: String,
        port: Int = HisenseVidaaLauncher.MQTT_PORT,
        onLog: (ProbeLogEntry) -> Unit
    ): VidaaMqttState {
        val connectPkt = HisenseVidaaLauncher.buildMqttConnectPacket("entropic-w1-probe")
        val discPkt = HisenseVidaaLauncher.buildMqttDisconnectPacket()
        var sawTlsError = false

        // 1. Try TLS first (standard VIDAA U3/U4+)
        var tcpConnected = false
        try {
            val ctx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(TrustAllProbeManager), SecureRandom())
            }
            val raw = Socket()
            raw.connect(InetSocketAddress(host, port), 1400)
            tcpConnected = true
            raw.soTimeout = 1500
            val tls = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            tls.use { s ->
                s.startHandshake()
                val out = s.outputStream
                out.write(connectPkt)
                out.flush()
                val buf = ByteArray(16)
                val n = s.inputStream.read(buf)
                runCatching { out.write(discPkt); out.flush() }
                if (n >= 4) {
                    val state = parseMqttConnack(buf.copyOf(n), isTls = true)
                    onLog(ProbeLogEntry(System.currentTimeMillis(), if (state.isLaunchableWithoutCert) ProbeLevel.OK else ProbeLevel.WARN, "W1_VIDAA", "MQTT TLS :$port -> ${state.wireName}"))
                    return state
                }
                sawTlsError = true
            }
        } catch (he: SSLHandshakeException) {
            sawTlsError = tcpConnected
            if (isExplicitMtlsCertAlert(he.message.orEmpty())) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "W1_VIDAA", "MQTT :$port requires VIDAA U4+ mutual-TLS client certificate (${he.message})"))
                return VidaaMqttState.MTLS_CERT_REQUIRED
            }
            // Connection closed/reset may be a pre-2022 plain-TCP MQTT broker rejecting TLS ClientHello -> always test Step 2!
        } catch (_: Throwable) {
            if (tcpConnected) sawTlsError = true
        }

        // 2. Always try plain TCP MQTT (pre-2022 VIDAA firmware) before concluding mTLS
        val plainState = try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 1200)
                s.soTimeout = 1200
                s.getOutputStream().write(connectPkt)
                s.getOutputStream().flush()
                val buf = ByteArray(16)
                val n = s.getInputStream().read(buf)
                runCatching { s.getOutputStream().write(discPkt); s.getOutputStream().flush() }
                if (n >= 4) parseMqttConnack(buf.copyOf(n), isTls = false) else VidaaMqttState.UNREACHABLE
            }
        } catch (_: Throwable) {
            VidaaMqttState.UNREACHABLE
        }
        val resolved = resolveVidaaFallbackState(sawTlsError, sawExplicitMtlsAlert = false, plainTcpState = plainState)
        onLog(
            ProbeLogEntry(
                System.currentTimeMillis(),
                if (resolved.isLaunchableWithoutCert) ProbeLevel.OK else ProbeLevel.WARN,
                "W1_VIDAA",
                "MQTT :$port fallback -> ${resolved.wireName}"
            )
        )
        return resolved
    }

    /**
     * W1 silent micro-kernel: queries Google Cast `:8009` via `GET_APP_AVAILABILITY`
     * for Chrome Mirroring (`0F5096E8`), Default Media Receiver (`CC1AD845`), and DashCast (`84912283`).
     * Completely invisible on the TV screen — never launches or interrupts active TV content.
     */
    fun probeCastAppAvailability(
        host: String,
        port: Int = CastV2Protocol.PORT,
        appIds: List<String> = listOf(
            CastV2Protocol.APP_CHROME_MIRRORING,
            CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER,
            CastV2Protocol.APP_DASHCAST
        ),
        onLog: (ProbeLogEntry) -> Unit
    ): Map<String, Boolean> {
        return try {
            val ctx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(TrustAllProbeManager), SecureRandom())
            }
            val raw = Socket()
            raw.connect(InetSocketAddress(host, port), 1800)
            raw.soTimeout = 2000
            val tls = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            tls.use { s ->
                s.startHandshake()
                val out = BufferedOutputStream(s.outputStream, 2048)
                val inp = BufferedInputStream(s.inputStream, 4096)
                val src = "sender-w1-probe"
                CastV2Protocol.writeFramed(
                    out,
                    CastV2Protocol.CastMessage(
                        sourceId = src,
                        destinationId = CastV2Protocol.RECEIVER_DEFAULT_ID,
                        namespace = CastV2Protocol.NS_CONNECTION,
                        payloadUtf8 = CastV2Protocol.connectJson()
                    )
                )
                CastV2Protocol.writeFramed(
                    out,
                    CastV2Protocol.CastMessage(
                        sourceId = src,
                        destinationId = CastV2Protocol.RECEIVER_DEFAULT_ID,
                        namespace = CastV2Protocol.NS_RECEIVER,
                        payloadUtf8 = CastV2Protocol.getAppAvailabilityJson(1, appIds)
                    )
                )
                val deadline = System.currentTimeMillis() + 2200L
                var parsed = emptyMap<String, Boolean>()
                while (System.currentTimeMillis() < deadline) {
                    val msg = runCatching { CastV2Protocol.readFramed(inp) }.getOrNull() ?: break
                    val payload = msg.payloadUtf8.orEmpty()
                    if (msg.namespace == CastV2Protocol.NS_HEARTBEAT && payload.contains("\"PING\"")) {
                        CastV2Protocol.writeFramed(
                            out,
                            CastV2Protocol.CastMessage(
                                sourceId = src,
                                destinationId = msg.sourceId.ifBlank { CastV2Protocol.RECEIVER_DEFAULT_ID },
                                namespace = CastV2Protocol.NS_HEARTBEAT,
                                payloadUtf8 = CastV2Protocol.pongJson()
                            )
                        )
                        continue
                    }
                    if (payload.contains("GET_APP_AVAILABILITY", ignoreCase = true) ||
                        payload.contains("availability", ignoreCase = true)
                    ) {
                        parsed = parseCastAppAvailabilityJson(payload)
                        break
                    }
                }
                runCatching {
                    CastV2Protocol.writeFramed(
                        out,
                        CastV2Protocol.CastMessage(
                            sourceId = src,
                            destinationId = CastV2Protocol.RECEIVER_DEFAULT_ID,
                            namespace = CastV2Protocol.NS_CONNECTION,
                            payloadUtf8 = CastV2Protocol.closeJson()
                        )
                    )
                }
                if (parsed.isNotEmpty()) {
                    val summary = parsed.entries.joinToString(" ") { "${it.key}=${if (it.value) "OK" else "NO"}" }
                    onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "W1_CAST", "App availability: $summary"))
                } else {
                    onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "W1_CAST", "TLS :$port open (no explicit GET_APP_AVAILABILITY reply)"))
                }
                parsed
            }
        } catch (t: Throwable) {
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "W1_CAST", "Cast W1 probe failed: ${t.message}"))
            emptyMap()
        }
    }

    /**
     * Classifies whether a display is blocked or partially restricted by encryption, FairPlay DRM,
     * mutual-TLS certificates, VPN interception, or closed auth — producing the `⚠` warning badge
     * displayed directly on the device in the chooser and Home target card.
     */
    fun classifyDisplayWarning(
        proxyIntercepted: Boolean,
        hostUnreachable: Boolean,
        drmWallDetected: Boolean,
        airPlayRequiresFairPlay: Boolean,
        hasAlternativeOpenLane: Boolean,
        vidaaMqttState: VidaaMqttState,
        hasRokuPort: Boolean,
        rokuHasMediaChannel: Boolean
    ): DisplayWarning = when {
        proxyIntercepted -> DisplayWarning(
            severity = WarningSeverity.BLOCKED,
            badge = "⚠ VPN blocked",
            detail = "Local VPN/firewall is hijacking LAN traffic. Exclude EntropicCast from VPN and re-probe."
        )
        drmWallDetected -> DisplayWarning(
            severity = WarningSeverity.BLOCKED,
            badge = "⚠ Encrypted / DRM",
            detail = "Receiver enforces FairPlay/closed DRM with no open Cast, DLNA, browser, or clear AirPlay lane."
        )
        hostUnreachable -> DisplayWarning(
            severity = WarningSeverity.CAUTION,
            badge = "⚠ Unreachable",
            detail = "Host did not answer LAN TCP probes (TV may be off or in Wi-Fi Direct / Miracast mode)."
        )
        vidaaMqttState == VidaaMqttState.MTLS_CERT_REQUIRED && !hasAlternativeOpenLane -> DisplayWarning(
            severity = WarningSeverity.CAUTION,
            badge = "⚠ VIDAA mTLS",
            detail = "Hisense VIDAA U4+ requires a mutual-TLS client cert on :36669; use Universal Browser QR or OS Miracast."
        )
        vidaaMqttState == VidaaMqttState.MTLS_CERT_REQUIRED -> DisplayWarning(
            severity = WarningSeverity.CAUTION,
            badge = "⚠ VIDAA mTLS",
            detail = "VIDAA :36669 remote launch requires mTLS cert; open DLNA / Browser QR lanes remain available."
        )
        airPlayRequiresFairPlay && hasAlternativeOpenLane -> DisplayWarning(
            severity = WarningSeverity.CAUTION,
            badge = "⚠ AirPlay encrypted",
            detail = "AirPlay on this TV requires FairPlay/paired encryption; ConduitCube will route via open lanes."
        )
        hasRokuPort && !rokuHasMediaChannel && !hasAlternativeOpenLane -> DisplayWarning(
            severity = WarningSeverity.CAUTION,
            badge = "⚠ Roku locked",
            detail = "No Roku cast channel (782875 / 883989) installed; use OS Wireless Display (Miracast) or Universal QR."
        )
        else -> DisplayWarning()
    }

    /**
     * Quick mDNS-level warning hint for the multi-display chooser BEFORE a full TCP probe runs,
     * spotting FairPlay-only AirPlay devices from their advertised `et=` TXT encryption types.
     */
    fun classifyEarlyMdnsWarning(services: Set<String>, txt: Map<String, String>): DisplayWarning {
        val hasOpenSvc = services.any {
            it == "Cast" || it == "DLNA" || it == "Tizen" || it == "webOS" || it == "Roku" || it == "UPnP" || it == "EntropicSink"
        }
        val etRaw = txt["et"].orEmpty()
        if (etRaw.isNotBlank()) {
            val parts = etRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val hasClear = "0" in parts
            val hasFairPlay = "1" in parts || "3" in parts || "4" in parts || "5" in parts
            if (hasFairPlay && !hasClear) {
                return if (!hasOpenSvc) {
                    DisplayWarning(
                        severity = WarningSeverity.BLOCKED,
                        badge = "⚠ Encrypted / DRM",
                        detail = "Advertises FairPlay/MFi encryption (et=$etRaw) with no open protocol detected."
                    )
                } else {
                    DisplayWarning(
                        severity = WarningSeverity.CAUTION,
                        badge = "⚠ AirPlay encrypted",
                        detail = "AirPlay advertises FairPlay (et=$etRaw); other open services are present."
                    )
                }
            }
        }
        return DisplayWarning()
    }

    private val TrustAllProbeManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
