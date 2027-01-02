package com.entropic.cast.probe

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.stream.CastV2Protocol
import com.entropic.cast.stream.HisenseVidaaLauncher
import android.net.Network
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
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
        if ((bytes[1].toInt() and 0xFF) != 0x02) return VidaaMqttState.UNREACHABLE
        val rc = bytes[3].toInt() and 0xFF
        return when (rc) {
            0 -> if (isTls) VidaaMqttState.OPEN_TLS else VidaaMqttState.OPEN_PLAIN
            // 4 = bad user/pass, 5 = not authorized: genuine credential rejection
            4, 5 -> VidaaMqttState.AUTH_REJECTED
            // 1 = unacceptable protocol version, 2 = client identifier rejected, 3 = server unavailable:
            // the broker answered but refused our CONNECT for non-credential reasons — NOT an auth wall,
            // so report UNREACHABLE (the exact rc is surfaced in the probe log by connackRcDetail)
            else -> VidaaMqttState.UNREACHABLE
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
     * Pure-JVM classifier deciding whether a TLS failure on VIDAA `:36669` carries a TLS alert that
     * unambiguously indicates a mutual-TLS client-cert wall: only `certificate_required` (server demands
     * a client cert) and `bad_certificate` (server rejected the presented cert) qualify (case-insensitive).
     *
     * Everything else — `handshake_failure`, generic `tlsv1 alert`/`sslv3 alert` cipher or TLS-version
     * rejections, plain resets/closes — returns false, because those are equally consistent with a
     * pre-2022 plain-TCP broker rejecting a TLS ClientHello; plain TCP (Step 2) must always be probed
     * before any mTLS verdict is reported.
     */
    fun isExplicitMtlsCertAlert(tlsErrorMessage: String): Boolean {
        val msg = tlsErrorMessage.lowercase(Locale.ROOT)
        return "certificate_required" in msg || "bad_certificate" in msg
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
     * Pure-JVM combiner for the full VIDAA `:36669` probe sequence (audit Low-22):
     * plain-TCP Step 2 now ALWAYS runs, so a TLS-leg CONNACK can no longer short-circuit
     * the probe before any verdict. Plain TCP still always wins (pre-2022 brokers that
     * reset TLS ClientHellos are the launchable case); a TLS-broker CONNACK verdict is
     * used only when plain TCP produced nothing usable; and an mTLS verdict still
     * additionally requires the plain leg to be dead (see [resolveVidaaFallbackState]).
     */
    fun resolveVidaaTlsConnackState(
        tlsConnackState: VidaaMqttState?,
        sawTlsError: Boolean,
        sawExplicitMtlsAlert: Boolean,
        plainTcpState: VidaaMqttState
    ): VidaaMqttState = when {
        plainTcpState.isLaunchableWithoutCert || plainTcpState == VidaaMqttState.AUTH_REJECTED -> plainTcpState
        tlsConnackState != null &&
            (tlsConnackState.isLaunchableWithoutCert || tlsConnackState == VidaaMqttState.AUTH_REJECTED) ->
            tlsConnackState
        else -> resolveVidaaFallbackState(sawTlsError, sawExplicitMtlsAlert, plainTcpState)
    }

    /**
     * W1 silent micro-kernel: probes Hisense VIDAA `:36669` with a real MQTT 3.1.1 CONNECT packet
     * to distinguish open pre-2022 brokers (plain TCP or TLS) from 2022-2026 VIDAA U4+ mutual-TLS brokers.
     * Both legs pin their raw socket to [wifiNetwork] (audit H-3) so an active VPN cannot
     * silently tunnel the probe away from the Wi-Fi link the sweep validated.
     */
    fun probeVidaaMqttConnack(
        host: String,
        port: Int = HisenseVidaaLauncher.MQTT_PORT,
        onLog: (ProbeLogEntry) -> Unit,
        wifiNetwork: Network? = null
    ): VidaaMqttState {
        val connectPkt = HisenseVidaaLauncher.buildMqttConnectPacket("entropic-w1-probe")
        val discPkt = HisenseVidaaLauncher.buildMqttDisconnectPacket()
        var sawTlsError = false
        var sawExplicitMtlsAlert = false
        var tlsConnackState: VidaaMqttState? = null

        // 1. Try TLS first (standard VIDAA U3/U4+)
        var tcpConnected = false
        try {
            val ctx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(TrustAllProbeManager), SecureRandom())
            }
            Socket().use { raw ->
                ProbeNet.bindTo(wifiNetwork, raw)
                raw.connect(InetSocketAddress(host, port), 1400)
                tcpConnected = true
                raw.soTimeout = 1500
                val tls = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
                tls.use { s ->
                    s.startHandshake()
                    val out = s.outputStream
                    out.write(connectPkt)
                    out.flush()
                    // A CONNACK is exactly 4 bytes; a short/fragmented read must not be mistaken for a broker state
                    val connack = readExact(s.inputStream, 4)
                    runCatching { out.write(discPkt); out.flush() }
                    if (connack != null && (connack[1].toInt() and 0xFF) == 0x02) {
                        val state = parseMqttConnack(connack, isTls = true)
                        onLog(ProbeLogEntry(System.currentTimeMillis(), if (state.isLaunchableWithoutCert) ProbeLevel.OK else ProbeLevel.WARN, "W1_VIDAA", "MQTT TLS :$port -> ${state.wireName}${connackRcDetail(connack)}"))
                        // No early return (audit Low-22): plain-TCP Step 2 below must ALWAYS run
                        // before any verdict — a 4-byte TLS answer (even a non-CONNACK one, or a
                        // CONNACK with rc=1-3 that collapses to UNREACHABLE) must not skip it.
                        tlsConnackState = state
                    } else {
                        sawTlsError = true
                    }
                }
            }
        } catch (he: SSLHandshakeException) {
            sawTlsError = tcpConnected
            if (isExplicitMtlsCertAlert(he.message.orEmpty())) {
                sawExplicitMtlsAlert = true
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "W1_VIDAA", "MQTT :$port TLS handshake returned an explicit client-certificate alert (${he.message})"))
            }
            // A TLS close/reset/alert alone proves nothing (pre-2022 plain-TCP brokers reset TLS ClientHellos,
            // and cipher/TLS-version rejections are not client-cert walls) -> always test Step 2!
        } catch (_: Throwable) {
            if (tcpConnected) sawTlsError = true
        }

        // 2. Always try plain TCP MQTT (pre-2022 VIDAA firmware) before any verdict — plain TCP always wins
        val plainState = try {
            Socket().use { s ->
                ProbeNet.bindTo(wifiNetwork, s)
                s.connect(InetSocketAddress(host, port), 1200)
                s.soTimeout = 1200
                s.getOutputStream().write(connectPkt)
                s.getOutputStream().flush()
                val connack = readExact(s.getInputStream(), 4)
                runCatching { s.getOutputStream().write(discPkt); s.getOutputStream().flush() }
                if (connack != null && (connack[1].toInt() and 0xFF) == 0x02) {
                    val state = parseMqttConnack(connack, isTls = false)
                    val rcDetail = connackRcDetail(connack)
                    if (rcDetail.isNotEmpty()) {
                        // rc 1-3 (bad version / client ID / unavailable): keep the exact code visible
                        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "W1_VIDAA", "MQTT plain :$port -> ${state.wireName}$rcDetail"))
                    }
                    state
                } else {
                    VidaaMqttState.UNREACHABLE
                }
            }
        } catch (_: Throwable) {
            VidaaMqttState.UNREACHABLE
        }
        val resolved = resolveVidaaTlsConnackState(tlsConnackState, sawTlsError, sawExplicitMtlsAlert, plainState)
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
     * The raw socket is pinned to [wifiNetwork] (audit H-3) BEFORE connect so the probe
     * cannot silently route through a VPN tunnel while the gating sweep stayed on Wi-Fi.
     */
    fun probeCastAppAvailability(
        host: String,
        port: Int = CastV2Protocol.PORT,
        appIds: List<String> = listOf(
            CastV2Protocol.APP_CHROME_MIRRORING,
            CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER,
            CastV2Protocol.APP_DASHCAST
        ),
        onLog: (ProbeLogEntry) -> Unit,
        wifiNetwork: Network? = null
    ): Map<String, Boolean> {
        return try {
            val ctx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(TrustAllProbeManager), SecureRandom())
            }
            Socket().use { raw ->
                ProbeNet.bindTo(wifiNetwork, raw)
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
                    // Overall read deadline (below) plus the socket read timeout keep a chatty
                    // receiver from hanging the probe past ~2.2s.
                    val deadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(2200L)
                    var parsed = emptyMap<String, Boolean>()
                    while (System.nanoTime() - deadlineNs < 0L) {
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
                        // Parse first: only a payload carrying real APP_AVAILABLE/APP_UNAVAILABLE entries
                        // ends the probe — a message merely mentioning "availability" must not.
                        val availability = parseCastAppAvailabilityJson(payload)
                        if (availability.isNotEmpty()) {
                            parsed = availability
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
        vidaaMqttState == VidaaMqttState.AUTH_REJECTED -> DisplayWarning(
            severity = WarningSeverity.CAUTION,
            badge = "⚠ VIDAA auth",
            detail = if (!hasAlternativeOpenLane) {
                "Hisense VIDAA :36669 rejected credentials; use Universal Browser QR or OS Miracast."
            } else {
                "VIDAA :36669 remote launch rejected credentials; open DLNA / Browser QR lanes remain available."
            }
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
     * The open-lane allowlist is the shared [ReceiverLabels.OPEN_LANES] registry (audit M-18),
     * which covers every label the scanner can emit — including DIAL, MS-MICE, AndroidTV,
     * Vizio and VIDAA. R3-M14: `RAOP` is deliberately NOT an open lane (audio-only, commonly
     * FairPlay-gated) — a device advertising `_raop._tcp` alongside FairPlay-only `_airplay._tcp`
     * has no open VIDEO lane and stays BLOCKED here until the deep probe corrects it.
     */
    fun classifyEarlyMdnsWarning(services: Set<String>, txt: Map<String, String>): DisplayWarning {
        val hasOpenSvc = services.any { it in ReceiverLabels.OPEN_LANES }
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

    /** Reads exactly [count] bytes, looping over short reads until 4 bytes, EOF (null), or a read timeout
     *  (propagated as an exception) — mirrors `HisenseVidaaLauncher.readExact`. */
    private fun readExact(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) return null
            off += n
        }
        return buf
    }

    /** rc 1-3 (bad protocol version / client ID / unavailable) collapse to UNREACHABLE — keep the exact code visible in logs. */
    private fun connackRcDetail(connack: ByteArray): String {
        if (connack.size < 4) return ""
        val rc = connack[3].toInt() and 0xFF
        return if (rc in 1..3) " (CONNACK rc=$rc)" else ""
    }
}
