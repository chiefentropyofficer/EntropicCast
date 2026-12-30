package com.entropic.cast.stream

import com.entropic.cast.ui.QrMatrixEncoder

/**
 * Plain-JVM verification gate for Phase 4 Universal Drivers & Phase 1 Offline QR Encoder:
 *  - LG webOS SSAP register / open / close JSON builders
 *  - Hisense VIDAA MQTT 3.1.1 binary CONNECT / PUBLISH / DISCONNECT packet framing
 *  - Roku ECP `/query/apps` XML parsing, channel ranking, & deeplink builder
 *  - EntropicDirect v2 HD sizing (`computeHighResCaptureSize`) + WebP frame types (`0x03`/`0x04`)
 *  - Pure-Kotlin ISO/IEC 18004 QR Code matrix encoder (finder patterns, alignment, dark module)
 */
private var uFailures = 0

private fun assertU(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { uFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // 1. LG webOS SSAP JSON builders
    val regNew = LgWebOsLauncher.buildRegisterJson("")
    val regCached = LgWebOsLauncher.buildRegisterJson("abc123key")
    assertU("webOS register omits client-key when empty", !regNew.contains("client-key") && regNew.contains("\"LAUNCH\""))
    assertU("webOS register includes cached client-key", regCached.contains("\"client-key\":\"abc123key\""))
    val openJson = LgWebOsLauncher.buildOpenBrowserJson("http://192.0.2.10:8088/direct")
    assertU("webOS openBrowser targets ssap://system.launcher/open", openJson.contains("ssap://system.launcher/open") && openJson.contains("/direct"))
    assertU("webOS closeBrowser targets com.webos.app.browser", LgWebOsLauncher.buildCloseBrowserJson().contains("com.webos.app.browser"))

    // 2. Hisense VIDAA MQTT 3.1.1 framing
    val connPkt = HisenseVidaaLauncher.buildMqttConnectPacket("EntropicCast")
    assertU("MQTT CONNECT starts with fixed header 0x10 and 'MQTT' level 4", connPkt[0] == 0x10.toByte() && String(connPkt, Charsets.UTF_8).contains("MQTT"))
    val pubPkt = HisenseVidaaLauncher.buildMqttPublishPacket(
        "/remoteapp/tv/ui_service/EntropicCast/actions/launchapp",
        HisenseVidaaLauncher.buildLaunchBrowserJson("http://192.0.2.10:8088/direct")
    )
    assertU("MQTT PUBLISH starts with 0x30 and embeds Browser URL", pubPkt[0] == 0x30.toByte() && String(pubPkt, Charsets.UTF_8).contains("http://192.0.2.10:8088/direct"))
    val discPkt = HisenseVidaaLauncher.buildMqttDisconnectPacket()
    assertU("MQTT DISCONNECT is exact 2 bytes [0xE0, 0x00]", discPkt.contentEquals(byteArrayOf(0xE0.toByte(), 0x00)))

    // 3. Roku ECP XML parser & deeplink builder
    val sampleXml = """
        <apps>
          <app id="12" type="appl" version="5.1">Netflix</app>
          <app id="782875" type="appl" version="1.2">Media Assistant</app>
          <app id="883989" type="appl" version="2.0">Mass TV</app>
        </apps>
    """.trimIndent()
    val apps = RokuEcpLauncher.parseInstalledAppsXml(sampleXml)
    assertU("Roku parses 3 installed apps from XML", apps.size == 3 && apps[1].id == "782875" && apps[1].name == "Media Assistant", "$apps")
    assertU("Roku prefers Media Assistant (782875) over Mass TV", RokuEcpLauncher.pickBestChannelId(listOf("883989", "782875")) == "782875")
    assertU("Roku falls back to legacy 15985 when none installed", RokuEcpLauncher.pickBestChannelId(emptyList()) == "15985")
    val dlModern = RokuEcpLauncher.buildDeeplinkUrl("192.0.2.50", 8060, "782875", "http://192.0.2.10:8088/live.m3u8")
    assertU("Roku modern deeplink uses /launch/782875 & videoFormat=hls", dlModern.contains("/launch/782875?") && dlModern.contains("videoFormat=hls"), dlModern)
    val dlLegacy = RokuEcpLauncher.buildDeeplinkUrl("192.0.2.50", 8060, "15985", "http://192.0.2.10:8088/live.m3u8")
    assertU("Roku legacy deeplink uses /input/15985", dlLegacy.contains("/input/15985?"), dlLegacy)

    // 4. EntropicDirect v2 HD capture sizing + WebP frame packet
    val (hdW, hdH) = DirectFrameProtocol.computeHighResCaptureSize(1080, 2340)
    assertU("Direct v2 HD portrait is 8-aligned & > 1.0M px <= 1.28M px", hdW % 8 == 0 && hdH % 8 == 0 && hdW * hdH in 1_000_000..1_290_000, "${hdW}x$hdH=${hdW * hdH}")
    val webpPkt = DirectFrameProtocol.buildFramePacket(DirectFrameProtocol.TYPE_FULL_WEBP, 42, 0, 0, hdW, hdH, byteArrayOf(0x52, 0x49, 0x46, 0x46))
    assertU("Direct v2 WebP full-frame header uses type=0x03", webpPkt[0] == DirectFrameProtocol.MAGIC_FRAME && webpPkt[1] == DirectFrameProtocol.TYPE_FULL_WEBP)

    // 5. Offline QR Code Matrix Encoder (ISO/IEC 18004)
    val qr = QrMatrixEncoder.encode("http://192.0.2.10:8088/direct")
    assertU("QR encodes LAN URL into valid square Version 2/3 matrix", qr != null && qr.size in setOf(25, 29) && qr.modules.size == qr.size * qr.size, "size=${qr?.size}")
    if (qr != null) {
        // Verify top-left, top-right, bottom-left 7x7 finder corners (outer ring dark, inner 3x3 center dark)
        val n = qr.size
        val finderOk = qr[0, 0] && qr[6, 0] && qr[0, 6] && qr[3, 3] &&
            qr[n - 1, 0] && qr[n - 7, 0] && qr[n - 4, 3] &&
            qr[0, n - 1] && qr[0, n - 7] && qr[3, n - 4] &&
            qr[8, n - 8] // mandatory dark module at (8, 4*V + 9) = (8, n - 8)
        assertU("QR matrix contains valid 3 finder patterns + dark module", finderOk)
    }

    println(if (uFailures == 0) "UNIVERSAL_LAUNCHERS_AND_QR G0: ALL PASS" else "UNIVERSAL_LAUNCHERS_AND_QR G0: $uFailures FAILURE(S)")
    if (uFailures > 0) kotlin.system.exitProcess(1)
}
