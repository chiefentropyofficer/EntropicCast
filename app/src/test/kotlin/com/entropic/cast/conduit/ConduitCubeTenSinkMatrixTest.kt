package com.entropic.cast.conduit

import com.entropic.cast.log.SessionTimeline

/**
 * Plain-JVM G0 integration proof across the ENTIRE 2015-2026 10-sink hardware matrix +
 * MasterLogSelfHealer recovery verification:
 *  1. Andowl Q-713 SoftAP (Classic AirPlay + Legacy MicroStack DLNA) -> baseline preserved untouched!
 *  2. Samsung UA40N5300 Tizen (REST :8001/:8002 + UPnP) -> #1 EntropicDirect HD, #2 DLNA RTSP, #3 Tizen MSE
 *  3. Xiaomi Mi TV Stick (Google Cast v2 :8009 + AndroidTV RemoteV2) -> #1 Cast EntropicDirect, #2 CC1AD845 HLS, #3 CC1AD845 TS
 *  4. JVC TV-KD2 (Cling DLNA, no Cast/AirPlay) -> #1 DLNA RTSP, #2 DLNA Live TS, #3 DLNA Fast HLS
 *  5. LG webOS 2024 (SSAP :3001 + DLNA) -> #1 LG webOS EntropicDirect HD
 *  6. Hisense VIDAA U6 (MQTT :36669 + DLNA) -> #1 Hisense VIDAA EntropicDirect HD
 *  7. Roku TV (ECP :8060 + Media Assistant 782875) -> #1 Roku ECP HLS Deeplink (ch 782875)
 *  8. Open AirPlay 2 / UxPlay dynamic port (:40955, HAP/Curve25519) -> #1 AirPlay Dynamic
 *  9. FairPlay-only browserless Apple TV (:7000 FairPlay only) -> Honest DRM wall (blockedByDrmWall=true)
 * 10. Generic unknown LAN TV / Fire TV Silk (no vendor ports) -> #1 Universal Browser Mirror (QR / LAN URL)
 *
 * Plus Self-Healer verification:
 *  - RTSP no-connect quarantines PACK_RTSP_RTP_H264 and heals straight to Live MPEG-TS!
 *  - Cast DashCast LAUNCH_ERROR quarantines DashCast TALK and heals straight to CC1AD845 HLS!
 */
private var matrixFailures = 0

private fun assertMatrix(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { matrixFailures++; println("FAIL  $name  $detail") }
}

private fun verifyAllValid(label: String, vec: SinkVector, cands: List<CompiledCastAdapter>) {
    for (c in cands) {
        val check = CastCubeCompiler.validateSelection(vec, c.recipes)
        assertMatrix("$label valid 7-slot DAG (${c.displayTitle()})", check.valid, check.errors.joinToString("; "))
    }
}

fun main() {
    // 1. Andowl Q-713 SoftAP (baseline MUST remain #1 AirPlay Classic 720p, #2 Sized 1h TS, #3 Cushioned HLS)
    val andowl = SinkVector(
        fingerprint = "sink_andowl",
        displayLabel = "Andowl Q-713",
        targetHost = "192.0.2.1",
        wifiConnected = true,
        hasInternet = false,
        phoneIp = "192.0.2.2",
        gatewayIp = "192.0.2.1",
        openPorts = listOf(7000, 7100, 60099),
        ssdpServerHeader = "Android/4.4 UPnP/1.0 MicroStack/1.0",
        upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
        avTransportControlUrl = "http://192.0.2.1:60099/AVTransport/control",
        airPlayPort = 7000,
        airPlayRtspResponded = true,
        port7100DirectXmlOk = true,
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val andowlRes = CastCubeCompiler.compile(CompileRequest(andowl))
    val andowlTop = CastCubeCompiler.pickTopDistinct(andowlRes.candidates, 3)
    verifyAllValid("Andowl", andowl, andowlTop)
    assertMatrix("1. Andowl #1 is AirPlay Classic", andowlTop.firstOrNull()?.diversityGroupKey() == "airplay_classic", "${andowlTop.map { it.diversityGroupKey() }}")
    assertMatrix("1. Andowl excludes RTSP (legacy MicroStack)", andowlRes.candidates.none { it.diversityGroupKey() == "dlna_rtsp_mirror" })
    assertMatrix("1. Andowl includes Sized 1h MPEG-TS", andowlTop.any { it.diversityGroupKey() == "dlna_ts_sized" }, "${andowlTop.map { it.diversityGroupKey() }}")

    // 2. Samsung UA40N5300 Tizen
    val samsung = SinkVector(
        fingerprint = "sink_samsung",
        displayLabel = "Samsung UA40N5300",
        targetHost = "192.0.2.123",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(8001, 8002, 9197),
        ssdpServerHeader = "Linux/4.1 UPnP/1.0 Samsung_UPnP_SDK/1.0",
        upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
        avTransportControlUrl = "http://192.0.2.123:9197/upnp/control/AVTransport1",
        tizenOs = "Tizen",
        tizenModel = "UA40N5300",
        tizenTokenAuth = true,
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val samRes = CastCubeCompiler.compile(CompileRequest(samsung))
    val samTop = CastCubeCompiler.pickTopDistinct(samRes.candidates, 3)
    verifyAllValid("Samsung", samsung, samTop)
    assertMatrix("2. Samsung #1 is EntropicDirect HD", samTop.firstOrNull()?.diversityGroupKey() == "tizen_direct", "${samTop.map { it.diversityGroupKey() }}")
    val samIr0 = CastPipelineIrCompiler.compileIr(samTop[0], samsung, SinkGlovebox(samsung.fingerprint))
    assertMatrix("2. Samsung #1 IR compiles TIZEN_BROWSER_MSE + DIRECT_FRAME_WS", samIr0.talk.protocol == TalkProtocol.TIZEN_BROWSER_MSE && samIr0.pack.container == PackContainer.DIRECT_FRAME_WS)

    // 3. Xiaomi Mi TV Stick (real probed profile from user log: ports 6466, 6467, 8008, 8009, 9000)
    val miStick = SinkVector(
        fingerprint = "sink_mistick",
        displayLabel = "Mi TV Stick",
        targetHost = "192.0.2.159",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(6466, 6467, 8008, 8009, 9000),
        castTls8009Open = true,
        androidTvCertCn = "CN=atvremote/aquaman/MiTV-AESP0",
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val miRes = CastCubeCompiler.compile(CompileRequest(miStick))
    val miTop = CastCubeCompiler.pickTopDistinct(miRes.candidates, 3)
    verifyAllValid("MiStick", miStick, miTop)
    assertMatrix(
        "3. Mi TV Stick top-3 are Cast Direct -> Cast HLS -> Cast TS",
        miTop.map { it.diversityGroupKey() } == listOf("cast_direct", "cast_hls", "cast_ts"),
        "${miTop.map { it.diversityGroupKey() }}"
    )
    val miIrDirect = CastPipelineIrCompiler.compileIr(miTop[0], miStick, SinkGlovebox(miStick.fingerprint, castCustomAppId = "ABCD1234"))
    assertMatrix("3. Mi TV Stick honors custom Cast App ID override", miIrDirect.talk.protocol == TalkProtocol.GOOGLE_CAST_V2 && miIrDirect.talk.castAppId == "ABCD1234", "${miIrDirect.talk}")
    val miIrHls = CastPipelineIrCompiler.compileIr(miTop[1], miStick, SinkGlovebox(miStick.fingerprint))
    assertMatrix("3. Mi TV Stick #2 compiles CC1AD845 + HLS_LIVE", miIrHls.talk.castAppId == "CC1AD845" && miIrHls.pack.container == PackContainer.HLS_LIVE)

    // 4. JVC TV-KD2 (Cling DLNA)
    val jvc = SinkVector(
        fingerprint = "sink_jvc",
        displayLabel = "TV-KD2",
        targetHost = "192.0.2.142",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 2437,
        openPorts = listOf(49152),
        ssdpServerHeader = "Android/11 UPnP/1.0 Cling/2.0",
        upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
        avTransportControlUrl = "http://192.0.2.142:49152/dev/avt/control",
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val jvcRes = CastCubeCompiler.compile(CompileRequest(jvc))
    val jvcTop = CastCubeCompiler.pickTopDistinct(jvcRes.candidates, 3)
    verifyAllValid("JVC", jvc, jvcTop)
    assertMatrix(
        "4. JVC TV-KD2 top-3 are DLNA RTSP -> Live TS -> Fast HLS",
        jvcTop.map { it.diversityGroupKey() } == listOf("dlna_rtsp_mirror", "dlna_ts_live", "dlna_hls_fast"),
        "${jvcTop.map { it.diversityGroupKey() }}"
    )
    val jvcRtspIr = CastPipelineIrCompiler.compileIr(jvcTop[0], jvc, SinkGlovebox(jvc.fingerprint))
    assertMatrix("4. JVC #1 IR compiles UPNP_AVTRANSPORT + RTSP_RTP_H264", jvcRtspIr.talk.protocol == TalkProtocol.UPNP_AVTRANSPORT && jvcRtspIr.pack.container == PackContainer.RTSP_RTP_H264)

    // 5. LG webOS 2024
    val lg = SinkVector(
        fingerprint = "sink_lg",
        displayLabel = "LG OLED C4",
        targetHost = "192.0.2.160",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5240,
        openPorts = listOf(3000, 3001, 49152),
        webOsDetected = true,
        upnpServices = listOf("AVTransport:1"),
        avTransportControlUrl = "http://192.0.2.160:49152/avt",
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val lgRes = CastCubeCompiler.compile(CompileRequest(lg))
    val lgTop = CastCubeCompiler.pickTopDistinct(lgRes.candidates, 3)
    verifyAllValid("LGwebOS", lg, lgTop)
    assertMatrix("5. LG webOS #1 is webos_direct", lgTop.firstOrNull()?.diversityGroupKey() == "webos_direct", "${lgTop.map { it.diversityGroupKey() }}")
    val lgIr = CastPipelineIrCompiler.compileIr(lgTop[0], lg, SinkGlovebox(lg.fingerprint, webOsClientKey = "k-999"))
    assertMatrix("5. LG webOS #1 IR carries cached client-key", lgIr.talk.protocol == TalkProtocol.LG_WEBOS_SSAP && lgIr.talk.webOsClientKey == "k-999")

    // 6. Hisense VIDAA U6
    val hisense = SinkVector(
        fingerprint = "sink_hisense",
        displayLabel = "Hisense U6K VIDAA",
        targetHost = "192.0.2.170",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(36669, 49152),
        vidaaDetected = true,
        upnpServices = listOf("AVTransport:1"),
        avTransportControlUrl = "http://192.0.2.170:49152/avt",
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val hisRes = CastCubeCompiler.compile(CompileRequest(hisense))
    val hisTop = CastCubeCompiler.pickTopDistinct(hisRes.candidates, 3)
    verifyAllValid("HisenseVIDAA", hisense, hisTop)
    assertMatrix("6. Hisense VIDAA #1 is vidaa_direct", hisTop.firstOrNull()?.diversityGroupKey() == "vidaa_direct", "${hisTop.map { it.diversityGroupKey() }}")

    // 7. Roku TV
    val roku = SinkVector(
        fingerprint = "sink_roku",
        displayLabel = "TCL Roku TV",
        targetHost = "192.0.2.180",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(8060),
        rokuModel = "TCL 4K Roku TV",
        rokuMediaChannels = listOf("782875"),
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val rokuRes = CastCubeCompiler.compile(CompileRequest(roku))
    val rokuTop = CastCubeCompiler.pickTopDistinct(rokuRes.candidates, 3)
    verifyAllValid("RokuECP", roku, rokuTop)
    assertMatrix("7. Roku #1 is roku_ecp", rokuTop.firstOrNull()?.diversityGroupKey() == "roku_ecp", "${rokuTop.map { it.diversityGroupKey() }}")
    val rokuIr = CastPipelineIrCompiler.compileIr(rokuTop[0], roku, SinkGlovebox(roku.fingerprint))
    assertMatrix("7. Roku #1 picks Media Assistant 782875", rokuIr.talk.protocol == TalkProtocol.ROKU_ECP && rokuIr.talk.rokuChannelId == "782875")

    // 8. Dynamic Open AirPlay 2 / UxPlay
    val uxplay = SinkVector(
        fingerprint = "sink_uxplay",
        displayLabel = "UxPlay Receiver",
        targetHost = "192.0.2.190",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(40955),
        airPlayPort = 40955,
        airPlayHapPairable = true,
        airPlayRtspResponded = true,
        mdnsTxt = mapOf("et" to "0,3,5", "features" to "0x5A7FFFF7,0x1E"),
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val uxRes = CastCubeCompiler.compile(CompileRequest(uxplay))
    val uxTop = CastCubeCompiler.pickTopDistinct(uxRes.candidates, 3)
    verifyAllValid("UxPlay", uxplay, uxTop)
    assertMatrix("8. UxPlay #1 is airplay_dynamic", uxTop.firstOrNull()?.laneKey() == "airplay_dynamic", "${uxTop.map { it.diversityGroupKey() }}")

    // 9. FairPlay-only Apple TV (honest DRM wall)
    val appleTv = SinkVector(
        fingerprint = "sink_appletv",
        displayLabel = "Apple TV 4K",
        targetHost = "192.0.2.200",
        wifiConnected = true,
        hasInternet = true,
        openPorts = listOf(7000),
        airPlayPort = 7000,
        airPlayRequiresFairPlay = true,
        airPlayHapPairable = false,
        airPlayRtspResponded = false
    )
    val atvRes = CastCubeCompiler.compile(CompileRequest(appleTv))
    assertMatrix("9. FairPlay-only Apple TV reports honest blockedByDrmWall=true", atvRes.blockedByDrmWall && atvRes.candidates.isEmpty(), "blocked=${atvRes.blockedByDrmWall} count=${atvRes.candidates.size}")

    // 10. Generic unknown LAN TV / Fire TV Silk (no vendor ports at all)
    val genericTv = SinkVector(
        fingerprint = "sink_generic",
        displayLabel = "Fire TV / Generic Browser Display",
        targetHost = "192.0.2.210",
        wifiConnected = true,
        hasInternet = true,
        openPorts = emptyList()
    )
    val genRes = CastCubeCompiler.compile(CompileRequest(genericTv))
    val genTop = CastCubeCompiler.pickTopDistinct(genRes.candidates, 3)
    verifyAllValid("GenericTV", genericTv, genTop)
    assertMatrix("10. Unknown generic display solves cleanly to Universal Browser QR", genTop.firstOrNull()?.diversityGroupKey() == "universal_direct", "${genTop.map { it.diversityGroupKey() }}")

    // 11. Self-healer test A: RTSP no-connect on JVC quarantines PACK_RTSP_RTP_H264 and heals to Live TS
    val rtspFailEvents = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.STATE, "RTSP_NO_CLIENT", "TV DLNA did not connect to rtsp://192.0.2.10:8554/live within 4.5s")
    )
    val rtspAnalysis = LogCausalAnalyzer.analyze(rtspFailEvents, jvcRtspIr, VisualFeedback.BLACK_SCREEN, jvc)
    assertMatrix("Self-Heal A detects RTSP_REJECTED symptom", WireSymptom.RTSP_REJECTED in rtspAnalysis.symptoms, "${rtspAnalysis.symptoms}")
    val rtspHeal = MasterLogSelfHealer.heal(
        vec = jvc,
        chamber = CastEliminationChamberState.empty(jvc.fingerprint),
        glovebox = SinkGlovebox(jvc.fingerprint),
        attempts = listOf(AttemptRecord(jvcTop[0], jvcRtspIr, 1L, 2L, VisualFeedback.BLACK_SCREEN, rtspAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(jvcRtspIr.irHash)
    )
    assertMatrix(
        "Self-Heal A quarantines RTSP and heals cleanly to Live TS / HLS",
        rtspHeal.status == HealStatus.HEALED &&
            rtspHeal.updatedChamber.isQuarantined(CastSlot.PACK, "PACK_RTSP_RTP_H264") &&
            rtspHeal.healedCandidates.none { it.diversityGroupKey() == "dlna_rtsp_mirror" },
        "status=${rtspHeal.status} cands=${rtspHeal.healedCandidates.map { it.diversityGroupKey() }}"
    )

    // 12. Self-healer test B: DashCast LAUNCH_ERROR on Mi Stick quarantines DashCast TALK and heals to CC1AD845
    val miIr0 = CastPipelineIrCompiler.compileIr(miTop[0], miStick, SinkGlovebox(miStick.fingerprint))
    val castErrEvents = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.ERR, "CASTV2_ERR", "LAUNCH_ERROR NOT_FOUND app=84912283")
    )
    val castAnalysis = LogCausalAnalyzer.analyze(castErrEvents, miIr0, VisualFeedback.BLACK_SCREEN, miStick)
    assertMatrix("Self-Heal B detects CAST_DASHCAST_FAILED symptom", WireSymptom.CAST_DASHCAST_FAILED in castAnalysis.symptoms, "${castAnalysis.symptoms}")
    val castHeal = MasterLogSelfHealer.heal(
        vec = miStick,
        chamber = CastEliminationChamberState.empty(miStick.fingerprint),
        glovebox = SinkGlovebox(miStick.fingerprint),
        attempts = listOf(AttemptRecord(miTop[0], miIr0, 1L, 2L, VisualFeedback.BLACK_SCREEN, castAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(miIr0.irHash)
    )
    assertMatrix(
        "Self-Heal B quarantines DashCast and heals straight to CC1AD845 HLS",
        castHeal.status == HealStatus.HEALED &&
            castHeal.updatedChamber.isQuarantined(CastSlot.TALK, "TALK_CAST_V2_DASHCAST_DIRECT") &&
            castHeal.healedCandidates.firstOrNull()?.diversityGroupKey() == "cast_hls",
        "status=${castHeal.status} cands=${castHeal.healedCandidates.map { it.diversityGroupKey() }}"
    )

    println(if (matrixFailures == 0) "CONDUIT_10_SINK_MATRIX G0: ALL PASS" else "CONDUIT_10_SINK_MATRIX G0: $matrixFailures FAILURE(S)")
    if (matrixFailures > 0) kotlin.system.exitProcess(1)
}
