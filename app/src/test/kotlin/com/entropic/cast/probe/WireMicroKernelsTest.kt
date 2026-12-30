package com.entropic.cast.probe

/**
 * Plain-JVM G0 verification gate for W1 WireMicroKernels and DisplayWarning classification:
 *  - UPnP GetProtocolInfo transport scheme (http-get vs rtsp-rtp-udp) & MIME parsing
 *  - Hisense VIDAA MQTT CONNACK classification (OPEN_TLS vs AUTH_REJECTED)
 *  - Google Cast GET_APP_AVAILABILITY response parsing (0F5096E8, CC1AD845, 84912283)
 *  - DisplayWarning & Early mDNS Warning badge classification (`⚠` badges)
 */
private var wmkFailures = 0

private fun assertWmk(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { wmkFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // 1. UPnP GetProtocolInfo: HTTP-only JVC TV vs RTSP-capable renderer
    val httpOnlyXml = """<Sink>http-get:*:video/mp2t:*,http-get:*:video/mp4:*,http-get:*:application/vnd.apple.mpegurl:*</Sink>"""
    val httpRes = WireMicroKernels.parseUpnpProtocolInfoXml(httpOnlyXml)
    assertWmk("HTTP-only UPnP parses scheme=[http-get] without rtsp", "http-get" in httpRes.schemes && !httpRes.supportsRtspScheme, "$httpRes")
    assertWmk("HTTP-only UPnP parses video/mp2t and video/mp4", "video/mp2t" in httpRes.mimes && "video/mp4" in httpRes.mimes, "$httpRes")

    val rtspXml = """<Sink>http-get:*:video/mp2t:*,rtsp-rtp-udp:*:video/H264:*,rtsp-rtp-udp:*:video/mp4:*</Sink>"""
    val rtspRes = WireMicroKernels.parseUpnpProtocolInfoXml(rtspXml)
    assertWmk("RTSP UPnP parses rtsp-rtp-udp scheme and supportsRtspScheme=true", rtspRes.supportsRtspScheme && "rtsp-rtp-udp" in rtspRes.schemes, "$rtspRes")

    // 2. Hisense VIDAA MQTT CONNACK parsing
    val connackOk = byteArrayOf(0x20, 0x02, 0x00, 0x00)
    assertWmk("MQTT CONNACK rc=0 on TLS -> OPEN_TLS", WireMicroKernels.parseMqttConnack(connackOk, isTls = true) == VidaaMqttState.OPEN_TLS)
    assertWmk("MQTT CONNACK rc=0 on Plain -> OPEN_PLAIN", WireMicroKernels.parseMqttConnack(connackOk, isTls = false) == VidaaMqttState.OPEN_PLAIN)
    val connackBadAuth = byteArrayOf(0x20, 0x02, 0x00, 0x05)
    assertWmk("MQTT CONNACK rc=5 -> AUTH_REJECTED", WireMicroKernels.parseMqttConnack(connackBadAuth, isTls = true) == VidaaMqttState.AUTH_REJECTED)

    // 3. Google Cast GET_APP_AVAILABILITY JSON parsing
    val availResp = """{"requestId":2,"responseType":"GET_APP_AVAILABILITY","availability":{"0F5096E8":"APP_AVAILABLE","CC1AD845":"APP_AVAILABLE","84912283":"APP_UNAVAILABLE"}}"""
    val availMap = WireMicroKernels.parseCastAppAvailabilityJson(availResp)
    assertWmk(
        "Cast availability parses 0F5096E8=true, CC1AD845=true, 84912283=false",
        availMap["0F5096E8"] == true && availMap["CC1AD845"] == true && availMap["84912283"] == false,
        "$availMap"
    )

    // 4. DisplayWarning classification (`⚠` warning badges on blocked / encrypted / mTLS / Roku locked / VPN)
    val drmWarn = WireMicroKernels.classifyDisplayWarning(
        proxyIntercepted = false,
        hostUnreachable = false,
        drmWallDetected = true,
        airPlayRequiresFairPlay = true,
        hasAlternativeOpenLane = false,
        vidaaMqttState = VidaaMqttState.UNKNOWN,
        hasRokuPort = false,
        rokuHasMediaChannel = false
    )
    assertWmk("FairPlay-only device gets BLOCKED '⚠ Encrypted / DRM' warning", drmWarn.severity == WarningSeverity.BLOCKED && drmWarn.badge == "⚠ Encrypted / DRM", "$drmWarn")

    val vidaaWarn = WireMicroKernels.classifyDisplayWarning(
        proxyIntercepted = false,
        hostUnreachable = false,
        drmWallDetected = false,
        airPlayRequiresFairPlay = false,
        hasAlternativeOpenLane = false,
        vidaaMqttState = VidaaMqttState.MTLS_CERT_REQUIRED,
        hasRokuPort = false,
        rokuHasMediaChannel = false
    )
    assertWmk("VIDAA mTLS device gets CAUTION '⚠ VIDAA mTLS' warning", vidaaWarn.severity == WarningSeverity.CAUTION && vidaaWarn.badge == "⚠ VIDAA mTLS", "$vidaaWarn")

    val rokuWarn = WireMicroKernels.classifyDisplayWarning(
        proxyIntercepted = false,
        hostUnreachable = false,
        drmWallDetected = false,
        airPlayRequiresFairPlay = false,
        hasAlternativeOpenLane = false,
        vidaaMqttState = VidaaMqttState.UNKNOWN,
        hasRokuPort = true,
        rokuHasMediaChannel = false
    )
    assertWmk("Bare Roku device gets CAUTION '⚠ Roku locked' warning", rokuWarn.severity == WarningSeverity.CAUTION && rokuWarn.badge == "⚠ Roku locked", "$rokuWarn")

    val vpnWarn = WireMicroKernels.classifyDisplayWarning(
        proxyIntercepted = true,
        hostUnreachable = false,
        drmWallDetected = false,
        airPlayRequiresFairPlay = false,
        hasAlternativeOpenLane = true,
        vidaaMqttState = VidaaMqttState.UNKNOWN,
        hasRokuPort = false,
        rokuHasMediaChannel = false
    )
    assertWmk("VPN-intercepted device gets BLOCKED '⚠ VPN blocked' warning", vpnWarn.severity == WarningSeverity.BLOCKED && vpnWarn.badge == "⚠ VPN blocked", "$vpnWarn")

    val openOk = WireMicroKernels.classifyDisplayWarning(
        proxyIntercepted = false,
        hostUnreachable = false,
        drmWallDetected = false,
        airPlayRequiresFairPlay = false,
        hasAlternativeOpenLane = true,
        vidaaMqttState = VidaaMqttState.UNKNOWN,
        hasRokuPort = false,
        rokuHasMediaChannel = false
    )
    assertWmk("Normal open device has WarningSeverity.NONE", !openOk.hasWarning, "$openOk")

    // 5. Early mDNS FairPlay detection right in Display Chooser (before full probe!)
    val earlyAppleTv = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay"),
        txt = mapOf("flags" to "0x4", "features" to "0x5A7FFFF7,0x1E", "et" to "1")
    )
    assertWmk("Early mDNS FairPlay-only AirPlay gets BLOCKED '⚠ Encrypted / DRM'", earlyAppleTv.severity == WarningSeverity.BLOCKED && earlyAppleTv.badge == "⚠ Encrypted / DRM", "$earlyAppleTv")

    val earlySamsungWithFairPlay = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay", "DLNA", "Tizen"),
        txt = mapOf("et" to "1")
    )
    assertWmk("Early mDNS AirPlay+DLNA/Tizen gets CAUTION '⚠ AirPlay encrypted'", earlySamsungWithFairPlay.severity == WarningSeverity.CAUTION && earlySamsungWithFairPlay.badge == "⚠ AirPlay encrypted", "$earlySamsungWithFairPlay")

    // 6. VIDAA plain-TCP fallback after TLS reset vs explicit mTLS cert alert vs unreachable (Defect #4)
    assertWmk(
        "Plain TCP reset / peer close is NOT classified as explicit mTLS cert alert",
        !WireMicroKernels.isExplicitMtlsCertAlert("Connection reset") &&
            !WireMicroKernels.isExplicitMtlsCertAlert("Connection closed by peer") &&
            !WireMicroKernels.isExplicitMtlsCertAlert("EOF")
    )
    assertWmk(
        "TLS certificate_required / bad_certificate IS classified as explicit mTLS cert alert",
        WireMicroKernels.isExplicitMtlsCertAlert("javax.net.ssl.SSLHandshakeException: tlsv1 alert certificate_required") &&
            WireMicroKernels.isExplicitMtlsCertAlert("bad_certificate")
    )
    assertWmk(
        "Pre-2022 VIDAA: TLS reset followed by plain-TCP OPEN_PLAIN resolves to OPEN_PLAIN",
        WireMicroKernels.resolveVidaaFallbackState(sawTlsError = true, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.OPEN_PLAIN) == VidaaMqttState.OPEN_PLAIN
    )
    assertWmk(
        "VIDAA U4+: TLS error followed by plain-TCP UNREACHABLE resolves to MTLS_CERT_REQUIRED",
        WireMicroKernels.resolveVidaaFallbackState(sawTlsError = true, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.MTLS_CERT_REQUIRED
    )
    assertWmk(
        "Closed port 36669 (no TLS handshake reached + plain UNREACHABLE) resolves to UNREACHABLE",
        WireMicroKernels.resolveVidaaFallbackState(sawTlsError = false, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.UNREACHABLE
    )

    println(if (wmkFailures == 0) "WIRE_MICRO_KERNELS G0: ALL PASS" else "WIRE_MICRO_KERNELS G0: $wmkFailures FAILURE(S)")
    if (wmkFailures > 0) kotlin.system.exitProcess(1)
}
