package com.entropic.cast.conduit

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.probe.VidaaMqttState
import com.entropic.cast.probe.WarningSeverity
import com.entropic.cast.stream.CastV2Protocol

/**
 * Plain-JVM G0 integration proof across the ENTIRE 2015-2026 13-archetype hardware matrix,
 * true orthogonal cross-bank composition proof, and MasterLogSelfHealer v2 verification:
 *
 *  1. Andowl Q-713 SoftAP (Classic AirPlay + Legacy MicroStack DLNA) -> #1 AirPlay Classic 720p, #2 Sized 1h TS, NO Fast 1s HLS / NO RTSP
 *  2. Samsung UA40N5300 Tizen (:8001/:8002 + UPnP HTTP-only) -> #1 Tizen Direct HD, #2 Tizen MSE, #3 DLNA Live TS
 *  3. Xiaomi Mi TV Stick (Cast :8009, 0F5096E8 + CC1AD845) -> #1 Cast Streaming 0F5096E8 RTP, #2 CC1AD845 HLS, #3 CC1AD845 fMP4 (ZERO video/mp2t!)
 *  4. JVC TV-KD2 HTTP-only UPnP (schemes=[http-get]) -> #1 DLNA Live TS, #2 DLNA Fast HLS, #3 DLNA Live fMP4 (ZERO unadvertised RTSP!)
 *  5. JVC/Android/Kodi RTSP-advertised UPnP (schemes=[http-get, rtsp-rtp-udp]) -> #1 DLNA Realtime RTSP, #2 Live TS, #3 Fast HLS
 *  6. LG webOS 2024 (:3001 + UPnP) -> #1 LG webOS Direct HD, #2 LG webOS MSE, #3 DLNA Live TS
 *  7. Hisense VIDAA Open MQTT (OPEN_TLS) -> #1 Hisense VIDAA Direct HD, #2 VIDAA MSE
 *  8. Hisense VIDAA mTLS (MTLS_CERT_REQUIRED, no DLNA) -> ZERO dead MQTT, `⚠ VIDAA mTLS` warning, #1 Universal QR Direct HD
 *  9. Roku TV with Media Assistant 782875 -> #1 Roku ECP Live HLS (ch 782875)
 * 10. Bare Roku TV (no media channel installed) -> ZERO dead ECP, `⚠ Roku locked` warning, #1 Universal QR, #2 Miracast OS
 * 11. UxPlay / Open AirPlay Dynamic (:40955, HAP/Curve25519) -> #1 AirPlay Dynamic bootUs, #2 AirPlay Dynamic AES-CTR
 * 12. FairPlay-only Apple TV -> Honest DRM wall (blockedByDrmWall=true, `⚠ Encrypted / DRM` warning)
 * 13. Generic unknown Smart TV / Fire TV Silk -> #1 Universal Browser QR Direct HD, #2 MSE, #3 MJPEG
 * 14. Dynamic Orthogonal Cross-Bank Proof: registering a 15-line mock browser control bank automatically inherits
 *     ALL 3 MediaPipelineBank browser containers + Slot 7 lifecycle with ZERO media code written!
 * 15. Self-Heal A (RTSP_REJECTED), Self-Heal B (CAST_STREAMING_FAILED -> CC1AD845 HLS), Self-Heal C (BROWSER_DIRECT_FAILED -> MSE).
 */
private var matrixFailures = 0

private fun assertMatrix(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { matrixFailures++; println("FAIL  $name  $detail") }
}

private fun verifyAllValid(label: String, vec: SinkVector, cands: List<CompiledCastAdapter>) {
    for (c in cands) {
        val check = CastCubeCompiler.validateSelection(vec, c.recipes)
        assertMatrix("$label valid 8-slot DAG (${c.displayTitle()})", check.valid && c.recipes.size == 8, check.errors.joinToString("; "))
    }
}

fun main() {
    // 1. Andowl Q-713 SoftAP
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
    assertMatrix("1. Andowl #1 is AirPlay Classic", andowlTop.firstOrNull()?.recipes?.get(CastSlot.TALK)?.id == "CTRL_AIRPLAY_CLASSIC_7000" && andowlTop.firstOrNull()?.recipes?.get(CastSlot.PACK)?.id == "CONT_AIRPLAY_128B_BOOTUS", "${andowlTop.map { it.diversityGroupKey() }}")
    assertMatrix("1. Andowl #2 is Sized 1h MPEG-TS", andowlTop.getOrNull(1)?.recipes?.get(CastSlot.PACK)?.id == "CONT_MPEGTS_SIZED_1H", "${andowlTop.map { it.diversityGroupKey() }}")
    assertMatrix("1. Andowl excludes RTSP, Fast 1s HLS, and Universal Browser QR on SoftAP", andowlRes.candidates.none {
        it.recipes[CastSlot.PACK]?.id in setOf("CONT_RTSP_RTP_H264", "CONT_HLS_FAST_1S") ||
            it.recipes[CastSlot.TALK]?.id == "CTRL_UNIVERSAL_BROWSER_QR"
    })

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
        dlnaSinkSchemes = listOf("http-get"),
        tizenOs = "Tizen",
        tizenModel = "UA40N5300",
        tizenTokenAuth = true,
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val samRes = CastCubeCompiler.compile(CompileRequest(samsung))
    val samTop = CastCubeCompiler.pickTopDistinct(samRes.candidates, 3)
    verifyAllValid("Samsung", samsung, samTop)
    assertMatrix(
        "2. Samsung top-3 are Tizen Direct -> Tizen MSE -> DLNA Live TS",
        samTop.map { it.diversityGroupKey() } == listOf(
            "CTRL_TIZEN_BROWSER_WS:DIRECT_FRAME_WS",
            "CTRL_TIZEN_BROWSER_WS:FMP4_WS_MSE",
            "CTRL_UPNP_AVTRANSPORT:MPEG_TS_LIVE_ENDLESS"
        ),
        "${samTop.map { it.diversityGroupKey() }}"
    )
    val samIr0 = CastPipelineIrCompiler.compileIr(samTop[0], samsung, SinkGlovebox(samsung.fingerprint))
    assertMatrix("2. Samsung #1 IR compiles TIZEN_BROWSER_MSE + DIRECT_FRAME_WS (8 slots)", samIr0.talk.protocol == TalkProtocol.TIZEN_BROWSER_MSE && samIr0.pack.container == PackContainer.DIRECT_FRAME_WS && samIr0.slotSummaryLines().size == 8)

    // 3. Xiaomi Mi TV Stick (stock :8009 Cast — 0F5096E8 + CC1AD845, NO DashCast, NO video/mp2t!)
    val miStick = SinkVector(
        fingerprint = "sink_mistick",
        displayLabel = "Mi TV Stick",
        targetHost = "192.0.2.159",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(6466, 6467, 8008, 8009, 9000),
        castTls8009Open = true,
        castAvailableApps = mapOf(
            CastV2Protocol.APP_CHROME_MIRRORING to true,
            CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER to true,
            CastV2Protocol.APP_DASHCAST to false
        ),
        androidTvCertCn = "CN=atvremote/aquaman/MiTV-AESP0",
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val miRes = CastCubeCompiler.compile(CompileRequest(miStick))
    val miTop = CastCubeCompiler.pickTopDistinct(miRes.candidates, 3)
    verifyAllValid("MiStick", miStick, miTop)
    assertMatrix(
        "3. Mi TV Stick top-3 are Cast 0F5096E8 RTP -> CC1AD845 HLS -> CC1AD845 fMP4",
        miTop.map { it.diversityGroupKey() } == listOf(
            "CTRL_CAST_STREAMING_0F5096E8:CAST_RTP_AES_CTR",
            "CTRL_CAST_MEDIA_CC1AD845:HLS_LIVE",
            "CTRL_CAST_MEDIA_CC1AD845:FMP4_HTTP_LIVE"
        ),
        "${miTop.map { it.diversityGroupKey() }}"
    )
    assertMatrix(
        "3. Mi TV Stick NEVER proposes video/mp2t on CC1AD845",
        miRes.candidates.none { it.recipes[CastSlot.PACK]?.packContainer in setOf(PackContainer.MPEG_TS_LIVE_ENDLESS, PackContainer.MPEG_TS_SIZED_1H) }
    )
    val miIr0 = CastPipelineIrCompiler.compileIr(miTop[0], miStick, SinkGlovebox(miStick.fingerprint))
    assertMatrix("3. Mi TV Stick #1 compiles GOOGLE_CAST_STREAMING + CAST_RTP_AES_CTR", miIr0.talk.protocol == TalkProtocol.GOOGLE_CAST_STREAMING && miIr0.pack.container == PackContainer.CAST_RTP_AES_CTR && miIr0.talk.castAppId == "0F5096E8")

    // 4. JVC TV-KD2 HTTP-only UPnP (ZERO unadvertised RTSP!)
    val jvcHttp = SinkVector(
        fingerprint = "sink_jvc_http",
        displayLabel = "TV-KD2",
        targetHost = "192.0.2.142",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 2437,
        openPorts = listOf(49152),
        ssdpServerHeader = "Android/11 UPnP/1.0 Cling/2.0",
        upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
        avTransportControlUrl = "http://192.0.2.142:49152/dev/avt/control",
        dlnaSinkSchemes = listOf("http-get"),
        dlnaSinkMimes = listOf("video/mp2t", "video/mp4", "application/vnd.apple.mpegurl"),
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val jvcHttpRes = CastCubeCompiler.compile(CompileRequest(jvcHttp))
    val jvcHttpTop = CastCubeCompiler.pickTopDistinct(jvcHttpRes.candidates, 3)
    verifyAllValid("JVC-HTTP", jvcHttp, jvcHttpTop)
    assertMatrix(
        "4. JVC HTTP-only excludes RTSP & chunked fMP4, solving Live TS -> Fast HLS -> Sized 1h TS",
        jvcHttpTop.map { it.diversityGroupKey() } == listOf(
            "CTRL_UPNP_AVTRANSPORT:MPEG_TS_LIVE_ENDLESS",
            "CTRL_UPNP_AVTRANSPORT:HLS_LIVE",
            "CTRL_UPNP_AVTRANSPORT:MPEG_TS_SIZED_1H"
        ) && jvcHttpRes.candidates.none {
            it.recipes[CastSlot.PACK]?.id in setOf("CONT_RTSP_RTP_H264", "CONT_FMP4_HTTP_CORS")
        },
        "${jvcHttpTop.map { it.diversityGroupKey() }}"
    )

    // 5. JVC/Kodi RTSP-advertised UPnP
    val jvcRtsp = jvcHttp.copy(
        fingerprint = "sink_jvc_rtsp",
        dlnaSinkSchemes = listOf("http-get", "rtsp-rtp-udp")
    )
    val jvcRtspRes = CastCubeCompiler.compile(CompileRequest(jvcRtsp))
    val jvcRtspTop = CastCubeCompiler.pickTopDistinct(jvcRtspRes.candidates, 3)
    verifyAllValid("JVC-RTSP", jvcRtsp, jvcRtspTop)
    assertMatrix(
        "5. RTSP-advertised UPnP top-3 are RTSP -> Live TS -> Fast HLS",
        jvcRtspTop.map { it.diversityGroupKey() } == listOf(
            "CTRL_UPNP_AVTRANSPORT:RTSP_RTP_H264",
            "CTRL_UPNP_AVTRANSPORT:MPEG_TS_LIVE_ENDLESS",
            "CTRL_UPNP_AVTRANSPORT:HLS_LIVE"
        ),
        "${jvcRtspTop.map { it.diversityGroupKey() }}"
    )

    // 6. LG webOS 2024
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
        dlnaSinkSchemes = listOf("http-get"),
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val lgRes = CastCubeCompiler.compile(CompileRequest(lg))
    val lgTop = CastCubeCompiler.pickTopDistinct(lgRes.candidates, 3)
    verifyAllValid("LGwebOS", lg, lgTop)
    assertMatrix("6. LG webOS #1 is Direct HD & #2 is Browser MSE", lgTop.take(2).map { it.diversityGroupKey() } == listOf("CTRL_WEBOS_SSAP_BROWSER:DIRECT_FRAME_WS", "CTRL_WEBOS_SSAP_BROWSER:FMP4_WS_MSE"), "${lgTop.map { it.diversityGroupKey() }}")
    val lgIr = CastPipelineIrCompiler.compileIr(lgTop[0], lg, SinkGlovebox(lg.fingerprint, webOsClientKey = "k-999"))
    assertMatrix("6. LG webOS #1 IR carries cached client-key", lgIr.talk.protocol == TalkProtocol.LG_WEBOS_SSAP && lgIr.talk.webOsClientKey == "k-999")

    // 7. Hisense VIDAA Open MQTT
    val hisenseOpen = SinkVector(
        fingerprint = "sink_hisense_open",
        displayLabel = "Hisense U6K VIDAA",
        targetHost = "192.0.2.170",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(36669, 49152),
        vidaaDetected = true,
        vidaaMqttState = VidaaMqttState.OPEN_TLS.wireName,
        upnpServices = listOf("AVTransport:1"),
        avTransportControlUrl = "http://192.0.2.170:49152/avt",
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val hisOpenRes = CastCubeCompiler.compile(CompileRequest(hisenseOpen))
    val hisOpenTop = CastCubeCompiler.pickTopDistinct(hisOpenRes.candidates, 3)
    verifyAllValid("HisenseOpen", hisenseOpen, hisOpenTop)
    assertMatrix("7. VIDAA Open MQTT #1 is Direct HD", hisOpenTop.firstOrNull()?.diversityGroupKey() == "CTRL_VIDAA_MQTT_BROWSER:DIRECT_FRAME_WS", "${hisOpenTop.map { it.diversityGroupKey() }}")

    // 8. Hisense VIDAA U4+ mTLS Wall (ZERO dead MQTT + `⚠ VIDAA mTLS` warning!)
    val hisenseMtls = SinkVector(
        fingerprint = "sink_hisense_mtls",
        displayLabel = "Hisense U8N VIDAA U7",
        targetHost = "192.0.2.171",
        wifiConnected = true,
        hasInternet = true,
        openPorts = listOf(36669),
        vidaaDetected = true,
        vidaaMqttState = VidaaMqttState.MTLS_CERT_REQUIRED.wireName,
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val hisMtlsRes = CastCubeCompiler.compile(CompileRequest(hisenseMtls))
    val hisMtlsTop = CastCubeCompiler.pickTopDistinct(hisMtlsRes.candidates, 3)
    verifyAllValid("HisenseMtls", hisenseMtls, hisMtlsTop)
    assertMatrix("8. VIDAA mTLS eliminates dead MQTT & sets ⚠ VIDAA mTLS warning", hisMtlsRes.candidates.none { it.recipes[CastSlot.TALK]?.id == "CTRL_VIDAA_MQTT_BROWSER" } && hisenseMtls.displayWarning.badge == "⚠ VIDAA mTLS", "${hisMtlsTop.map { it.diversityGroupKey() }} warn=${hisenseMtls.displayWarning}")

    // 9. Roku TV with Media Assistant 782875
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
    assertMatrix("9. Roku w/ 782875 #1 is Roku ECP Fast HLS", rokuTop.firstOrNull()?.diversityGroupKey() == "CTRL_ROKU_ECP:HLS_LIVE", "${rokuTop.map { it.diversityGroupKey() }}")

    // 10. Bare Roku TV (no media channel installed -> `⚠ Roku locked` + Universal QR + Miracast OS!)
    val bareRoku = roku.copy(fingerprint = "sink_roku_bare", rokuMediaChannels = emptyList())
    val bareRokuRes = CastCubeCompiler.compile(CompileRequest(bareRoku))
    val bareRokuTop = CastCubeCompiler.pickTopDistinct(bareRokuRes.candidates, 3)
    verifyAllValid("BareRoku", bareRoku, bareRokuTop)
    assertMatrix(
        "10. Bare Roku eliminates dead ECP, sets ⚠ Roku locked, offers QR & Miracast OS",
        bareRokuRes.candidates.none { it.recipes[CastSlot.TALK]?.id == "CTRL_ROKU_ECP" } &&
            bareRoku.displayWarning.badge == "⚠ Roku locked" &&
            bareRokuRes.candidates.any { it.recipes[CastSlot.TALK]?.talkProtocol == TalkProtocol.MIRACAST_OS_HANDOFF },
        "${bareRokuTop.map { it.diversityGroupKey() }} warn=${bareRoku.displayWarning}"
    )

    // 11. Dynamic Open AirPlay 2 / UxPlay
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
    assertMatrix("11. UxPlay #1 is AirPlay Dynamic clear & #2 is AES-CTR", uxTop.take(2).map { it.diversityGroupKey() } == listOf("CTRL_AIRPLAY_DYNAMIC_RTSP:AIRPLAY_128_AVCC", "CTRL_AIRPLAY_DYNAMIC_RTSP:AIRPLAY_128_AVCC:AES"), "${uxTop.map { it.diversityGroupKey() }}")

    // 12. FairPlay-only Apple TV -> Honest DRM wall + `⚠ Encrypted / DRM` BLOCKED warning!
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
    assertMatrix(
        "12. FairPlay-only Apple TV reports blockedByDrmWall=true & ⚠ Encrypted / DRM",
        atvRes.blockedByDrmWall && atvRes.candidates.isEmpty() && appleTv.displayWarning.severity == WarningSeverity.BLOCKED && appleTv.displayWarning.badge == "⚠ Encrypted / DRM",
        "blocked=${atvRes.blockedByDrmWall} warn=${appleTv.displayWarning}"
    )

    // 13. Generic unknown LAN TV / Fire TV Silk
    val genericTv = SinkVector(
        fingerprint = "sink_generic",
        displayLabel = "Fire TV / Generic Browser Display",
        targetHost = "192.0.2.210",
        wifiConnected = true,
        hasInternet = true,
        openPorts = emptyList(),
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val genRes = CastCubeCompiler.compile(CompileRequest(genericTv))
    val genTop = CastCubeCompiler.pickTopDistinct(genRes.candidates, 3)
    verifyAllValid("GenericTV", genericTv, genTop)
    assertMatrix(
        "13. Generic unknown display solves QR Direct HD -> QR MSE -> QR MJPEG",
        genTop.map { it.diversityGroupKey() } == listOf(
            "CTRL_UNIVERSAL_BROWSER_QR:DIRECT_FRAME_WS",
            "CTRL_UNIVERSAL_BROWSER_QR:FMP4_WS_MSE",
            "CTRL_UNIVERSAL_BROWSER_QR:MJPEG_LIVE"
        ),
        "${genTop.map { it.diversityGroupKey() }}"
    )

    // 14. TRUE ORTHOGONALITY PROOF: Register a brand-new 15-line mock browser control bank with ZERO media code!
    val mockBank = object : FeatureConstructorBank {
        override val bankId = "bank_mock_firetv_silk"
        override val label = "Mock Fire TV Silk Control"
        override fun matches(vec: SinkVector) = 55555 in vec.openPorts
        override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
            CastSlot.TALK -> listOf(
                CastRecipe(
                    id = "CTRL_MOCK_SILK_LAUNCH",
                    slot = CastSlot.TALK,
                    bankId = bankId,
                    title = "Mock Silk Launch",
                    shortLabelTag = "Mock Silk",
                    description = "Zero-media-code synthetic control bank.",
                    orderHint = 99,
                    requires = { _, caps -> CastCapToken.AUTH_OPEN in caps },
                    provides = setOf(CastCapToken.CTRL_UNIVERSAL_QR),
                    talkProtocol = TalkProtocol.UNIVERSAL_BROWSER_QR,
                    automationTier = AutomationTier.ZERO_TOUCH
                )
            )
            else -> emptyList()
        }
    }
    CastRecipeRegistry.registerExtraBank(mockBank)
    try {
        val mockVec = genericTv.copy(fingerprint = "sink_mock_silk", openPorts = listOf(55555))
        val mockRes = CastCubeCompiler.compile(CompileRequest(mockVec))
        val mockTop = CastCubeCompiler.pickTopDistinct(mockRes.candidates, 3)
        verifyAllValid("MockOrthogonal", mockVec, mockTop)
        val mockComposedPacks = mockRes.candidates
            .filter { it.recipes[CastSlot.TALK]?.id == "CTRL_MOCK_SILK_LAUNCH" }
            .mapNotNull { it.recipes[CastSlot.PACK]?.packContainer }
            .toSet()
        assertMatrix(
            "14. Dynamic 15-line mock browser control bank auto-inherits ALL 3 brand-blind media pipelines!",
            mockTop.take(2).map { it.diversityGroupKey() } == listOf(
                "CTRL_MOCK_SILK_LAUNCH:DIRECT_FRAME_WS",
                "CTRL_MOCK_SILK_LAUNCH:FMP4_WS_MSE"
            ) && mockComposedPacks == setOf(PackContainer.DIRECT_FRAME_WS, PackContainer.FMP4_WS_MSE, PackContainer.MJPEG_LIVE),
            "top=${mockTop.map { it.diversityGroupKey() }} composed=$mockComposedPacks"
        )
    } finally {
        CastRecipeRegistry.unregisterExtraBank(mockBank.bankId)
    }

    // 15A. Self-Heal A: RTSP no-connect on JVC quarantines CONT_RTSP_RTP_H264 and heals to Live TS
    val jvcRtspIr = CastPipelineIrCompiler.compileIr(jvcRtspTop[0], jvcRtsp, SinkGlovebox(jvcRtsp.fingerprint))
    val rtspFailEvents = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.STATE, "RTSP_NO_CLIENT", "TV DLNA did not connect to rtsp://192.0.2.10:8554/live within 4.5s")
    )
    val rtspAnalysis = LogCausalAnalyzer.analyze(rtspFailEvents, jvcRtspIr, VisualFeedback.BLACK_SCREEN, jvcRtsp)
    val rtspHeal = MasterLogSelfHealer.heal(
        vec = jvcRtsp,
        chamber = CastEliminationChamberState.empty(jvcRtsp.fingerprint),
        glovebox = SinkGlovebox(jvcRtsp.fingerprint),
        attempts = listOf(AttemptRecord(jvcRtspTop[0], jvcRtspIr, 1L, 2L, VisualFeedback.BLACK_SCREEN, rtspAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(jvcRtspIr.irHash)
    )
    assertMatrix(
        "15A. Self-Heal quarantines CONT_RTSP_RTP_H264 -> heals to Live TS / HLS",
        rtspHeal.status == HealStatus.HEALED &&
            rtspHeal.updatedChamber.isQuarantined(CastSlot.PACK, "CONT_RTSP_RTP_H264") &&
            rtspHeal.healedCandidates.none { it.recipes[CastSlot.PACK]?.id == "CONT_RTSP_RTP_H264" },
        "status=${rtspHeal.status} cands=${rtspHeal.healedCandidates.map { it.diversityGroupKey() }}"
    )

    // 15B. Self-Heal B: Cast Streaming 0F5096E8 OFFER rejected on Mi Stick heals straight to CC1AD845 CORS HLS!
    val castStrEvents = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.ERR, "CASTV2_ANSWER", "Cast Streaming 0F5096E8 rejected OFFER: unsupported")
    )
    val castStrAnalysis = LogCausalAnalyzer.analyze(castStrEvents, miIr0, VisualFeedback.BLACK_SCREEN, miStick)
    val castStrHeal = MasterLogSelfHealer.heal(
        vec = miStick,
        chamber = CastEliminationChamberState.empty(miStick.fingerprint),
        glovebox = SinkGlovebox(miStick.fingerprint),
        attempts = listOf(AttemptRecord(miTop[0], miIr0, 1L, 2L, VisualFeedback.BLACK_SCREEN, castStrAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(miIr0.irHash)
    )
    assertMatrix(
        "15B. Self-Heal quarantines CTRL_CAST_STREAMING_0F5096E8 -> heals straight to CC1AD845 HLS",
        castStrHeal.status == HealStatus.HEALED &&
            castStrHeal.updatedChamber.isQuarantined(CastSlot.TALK, "CTRL_CAST_STREAMING_0F5096E8") &&
            castStrHeal.healedCandidates.firstOrNull()?.diversityGroupKey() == "CTRL_CAST_MEDIA_CC1AD845:HLS_LIVE",
        "status=${castStrHeal.status} cands=${castStrHeal.healedCandidates.map { it.diversityGroupKey() }}"
    )

    // 15C. Self-Heal C: Brand-blind Browser Direct failure on Samsung heals straight to Browser MSE!
    val directEvents = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.ERR, "WS_DIRECT", "Canvas decode failed")
    )
    val directAnalysis = LogCausalAnalyzer.analyze(directEvents, samIr0, VisualFeedback.BLACK_SCREEN, samsung)
    val directHeal = MasterLogSelfHealer.heal(
        vec = samsung,
        chamber = CastEliminationChamberState.empty(samsung.fingerprint),
        glovebox = SinkGlovebox(samsung.fingerprint),
        attempts = listOf(AttemptRecord(samTop[0], samIr0, 1L, 2L, VisualFeedback.BLACK_SCREEN, directAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(samIr0.irHash)
    )
    assertMatrix(
        "15C. Self-Heal quarantines CONT_DIRECT_FRAME_WS -> heals straight to Samsung Browser MSE",
        directHeal.status == HealStatus.HEALED &&
            directHeal.updatedChamber.isQuarantined(CastSlot.PACK, "CONT_DIRECT_FRAME_WS") &&
            directHeal.healedCandidates.firstOrNull()?.diversityGroupKey() == "CTRL_TIZEN_BROWSER_WS:FMP4_WS_MSE",
        "status=${directHeal.status} cands=${directHeal.healedCandidates.map { it.diversityGroupKey() }}"
    )

    // 15D. Self-Heal D (Defect #8): Tizen pairing failure (TIZEN_WS ERR, httpReqCount=0) triggers CONTROL_LAUNCH_FAILED
    // and quarantines CTRL_TIZEN_BROWSER_WS while keeping CONT_DIRECT_FRAME_WS ALIVE for Universal Browser QR!
    val tizenPairFailEvents = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.ERR, "TIZEN_WS", "unauthorized: user denied remote pairing on TV")
    )
    val tizenPairAnalysis = LogCausalAnalyzer.analyze(tizenPairFailEvents, samIr0, VisualFeedback.BLACK_SCREEN, samsung)
    assertMatrix(
        "15D. Tizen WS pairing error reports CONTROL_LAUNCH_FAILED (NOT BROWSER_DIRECT_FAILED or UPNP_CONTROL_404_OR_REFUSED)",
        WireSymptom.CONTROL_LAUNCH_FAILED in tizenPairAnalysis.symptoms &&
            WireSymptom.BROWSER_DIRECT_FAILED !in tizenPairAnalysis.symptoms &&
            WireSymptom.UPNP_CONTROL_404_OR_REFUSED !in tizenPairAnalysis.symptoms,
        "${tizenPairAnalysis.symptoms}"
    )
    val tizenPairHeal = MasterLogSelfHealer.heal(
        vec = samsung,
        chamber = CastEliminationChamberState.empty(samsung.fingerprint),
        glovebox = SinkGlovebox(samsung.fingerprint),
        attempts = listOf(AttemptRecord(samTop[0], samIr0, 1L, 2L, VisualFeedback.BLACK_SCREEN, tizenPairAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(samIr0.irHash)
    )
    assertMatrix(
        "15D. Self-Heal quarantines CTRL_TIZEN_BROWSER_WS & preserves CONT_DIRECT_FRAME_WS for Universal QR",
        tizenPairHeal.status == HealStatus.HEALED &&
            tizenPairHeal.updatedChamber.isQuarantined(CastSlot.TALK, "CTRL_TIZEN_BROWSER_WS") &&
            !tizenPairHeal.updatedChamber.isQuarantined(CastSlot.PACK, "CONT_DIRECT_FRAME_WS") &&
            tizenPairHeal.healedCandidates.any { it.recipes[CastSlot.TALK]?.id == "CTRL_UPNP_AVTRANSPORT" },
        "status=${tizenPairHeal.status} q=${tizenPairHeal.updatedChamber.quarantined.keys} cands=${tizenPairHeal.healedCandidates.map { it.diversityGroupKey() }}"
    )

    // 15E. Self-Heal E (Defect #8): CAPTURE_OR_ENCODER_ERROR forces Baseline L3.1 + 2 Mbps cap
    val encErrEvents = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.ERR, "CAPTURE", "MediaCodec configure failed: unsupported profile")
    )
    val encErrAnalysis = LogCausalAnalyzer.analyze(encErrEvents, jvcHttpTop.first().let { CastPipelineIrCompiler.compileIr(it, jvcHttp, SinkGlovebox(jvcHttp.fingerprint)) }, VisualFeedback.ERROR, jvcHttp)
    val jvcIr0 = CastPipelineIrCompiler.compileIr(jvcHttpTop[0], jvcHttp, SinkGlovebox(jvcHttp.fingerprint))
    val encErrHeal = MasterLogSelfHealer.heal(
        vec = jvcHttp,
        chamber = CastEliminationChamberState.empty(jvcHttp.fingerprint),
        glovebox = SinkGlovebox(jvcHttp.fingerprint),
        attempts = listOf(AttemptRecord(jvcHttpTop[0], jvcIr0, 1L, 2L, VisualFeedback.ERROR, encErrAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(jvcIr0.irHash)
    )
    assertMatrix(
        "15E. Self-Heal CAPTURE_OR_ENCODER_ERROR sets videoForceBaseline=true & bitrateCap=2Mbps",
        WireSymptom.CAPTURE_OR_ENCODER_ERROR in encErrAnalysis.symptoms &&
            encErrHeal.updatedGlovebox.videoForceBaseline &&
            encErrHeal.updatedGlovebox.videoBitrateCapBps == 2_000_000,
        "syms=${encErrAnalysis.symptoms} box=${encErrHeal.updatedGlovebox.summaryText()}"
    )

    // 16. Slot-1 AUTH_OPEN isolation + zero duplicate paths + post-sort maxCandidates truncation (Defect #5)
    val samDlnaAuthIds = samRes.candidates
        .filter { it.recipes[CastSlot.TALK]?.id == "CTRL_UPNP_AVTRANSPORT" }
        .mapNotNull { it.recipes[CastSlot.TRUST]?.id }
        .toSet()
    assertMatrix("16A. Samsung DLNA uses ONLY AUTH_OPEN_LAN (never AUTH_TIZEN_REMOTE)", samDlnaAuthIds == setOf("AUTH_OPEN_LAN"), "$samDlnaAuthIds")

    val miQrAuthIds = miRes.candidates
        .filter { it.recipes[CastSlot.TALK]?.id == "CTRL_UNIVERSAL_BROWSER_QR" }
        .mapNotNull { it.recipes[CastSlot.TRUST]?.id }
        .toSet()
    assertMatrix("16B. Mi Stick Universal QR uses ONLY AUTH_OPEN_LAN (never AUTH_CAST_V2_TLS)", miQrAuthIds == setOf("AUTH_OPEN_LAN"), "$miQrAuthIds")

    val kitchenSink = SinkVector(
        fingerprint = "sink_kitchen",
        displayLabel = "Kitchen-Sink Multi-Protocol TV",
        targetHost = "192.0.2.250",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(7000, 7100, 8001, 8002, 8009, 3001, 36669, 8060, 49152),
        ssdpServerHeader = "Linux/5.4 UPnP/1.0 Cling/2.0",
        upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
        avTransportControlUrl = "http://192.0.2.250:49152/avt",
        dlnaSinkSchemes = listOf("http-get", "rtsp-rtp-udp"),
        airPlayPort = 7000,
        airPlayRtspResponded = true,
        port7100DirectXmlOk = true,
        castTls8009Open = true,
        castAvailableApps = mapOf(CastV2Protocol.APP_CHROME_MIRRORING to true, CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER to true),
        tizenOs = "Tizen",
        webOsDetected = true,
        vidaaDetected = true,
        vidaaMqttState = VidaaMqttState.OPEN_TLS.wireName,
        rokuModel = "Roku",
        rokuMediaChannels = listOf("782875"),
        wfdMiracastPeerFound = true,
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val ksAll = CastCubeCompiler.compile(CompileRequest(kitchenSink, maxCandidates = 200))
    val ksTuples = ksAll.candidates.map { c ->
        listOf(CastSlot.TALK, CastSlot.SURFACE, CastSlot.VIDEO, CastSlot.PACK, CastSlot.SEND).map { c.recipes[it]?.id }
    }
    assertMatrix(
        "16C. Kitchen-sink TV has ZERO duplicate Slot 2..6 tuples from Slot-1 auth pollution",
        ksTuples.size == ksTuples.toSet().size,
        "total=${ksTuples.size} unique=${ksTuples.toSet().size}"
    )
    val ksTop4 = CastCubeCompiler.compile(CompileRequest(kitchenSink, maxCandidates = 4))
    assertMatrix(
        "16D. Post-sort truncation (maxCandidates=4) preserves top T0 realtime adapters",
        ksTop4.candidates.size == 4 && ksTop4.candidates.all { it.deliveryTier == DeliveryTier.T0_AUTO_HW_REALTIME },
        "${ksTop4.candidates.map { it.deliveryTier to it.diversityGroupKey() }}"
    )

    // 17. Declarative W1 & W3 build kernels without hardcoded recipe IDs (Defect #6)
    val fakeAirPlayTalk = CastRecipe(
        id = "CUSTOM_DYNAMIC_AIRPLAY_CTRL",
        slot = CastSlot.TALK,
        bankId = "custom_bank",
        title = "Custom AirPlay",
        description = "Synthetic test",
        orderHint = 90,
        requires = { _, _ -> true },
        talkProtocol = TalkProtocol.AIRPLAY_CLASSIC,
        probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
    )
    val fakeRtspPack = CastRecipe(
        id = "CUSTOM_DYNAMIC_RTSP_PACK",
        slot = CastSlot.PACK,
        bankId = "custom_bank",
        title = "Custom RTSP",
        description = "Synthetic test",
        orderHint = 90,
        requires = { _, _ -> true },
        packContainer = PackContainer.RTSP_RTP_H264,
        probeKernel = CastProbeKernelId.W3_ENGINE_BIND
    )
    assertMatrix(
        "17. Declarative W1/W3 kernels reject unprobed dynamic AirPlay & RTSP recipes without hardcoded IDs",
        CastCubeCompiler.runSilentBuildKernel(fakeAirPlayTalk, jvcHttp) != null &&
            CastCubeCompiler.runSilentBuildKernel(fakeRtspPack, jvcHttp) != null &&
            CastCubeCompiler.runSilentBuildKernel(fakeRtspPack, jvcRtsp) == null
    )

    // 18. Cross-link Master Stack Blueprint cloning: 5 GHz sealed blueprint -> 2.4 GHz identical TV (Defect #7)
    val sealedSam5g = samTop[0].toResolved(samsung, source = "sight_gate", sightGatePassed = true)
    val samsung24g = samsung.copy(fingerprint = "sink_samsung_24g", frequencyMhz = 2437)
    val cloned24g = CastAdapterStore.cloneBlueprintForSink(sealedSam5g, samsung24g)
    assertMatrix(
        "18. Cross-link Blueprint clones 5GHz Samsung blueprint onto 2.4GHz TV with rebound LINK_WIFI_LAN_24G & updated adapterKey",
        cloned24g != null &&
            cloned24g.recipes[CastSlot.LINK]?.id == "LINK_WIFI_LAN_24G" &&
            cloned24g.recipes[CastSlot.TALK]?.id == sealedSam5g.chosenRecipeIds[CastSlot.TALK] &&
            cloned24g.adapterKey != sealedSam5g.adapterKey &&
            CastCubeCompiler.validateSelection(samsung24g, cloned24g.recipes).valid,
        "cloned=${cloned24g?.chosenRecipeIds} key=${cloned24g?.adapterKey} vs ${sealedSam5g.adapterKey}"
    )

    // 19. SinkVector.hasVidaaOpenMqtt rejects UNKNOWN state (Defect #4c)
    val vidaaUnknown = hisenseOpen.copy(vidaaMqttState = VidaaMqttState.UNKNOWN.wireName)
    assertMatrix("19. SinkVector.hasVidaaOpenMqtt is false when vidaaMqttState == unknown", !vidaaUnknown.hasVidaaOpenMqtt)

    // 20. CastPipelineIrCompiler honors vec.encoderMaxBitrateBps ceiling (Defect #11)
    val lowEncJvc = jvcHttp.copy(encoderMaxBitrateBps = 2_500_000)
    val lowEncIr = CastPipelineIrCompiler.compileIr(jvcHttpTop[0], lowEncJvc, SinkGlovebox(lowEncJvc.fingerprint))
    assertMatrix("20. CastPipelineIrCompiler clamps video bitrate to vec.encoderMaxBitrateBps (2.5Mbps)", lowEncIr.video.bitrateBps <= 2_500_000, "bps=${lowEncIr.video.bitrateBps}")

    println(if (matrixFailures == 0) "CONDUIT_13_ARCHETYPE_ORTHOGONAL_MATRIX G0: ALL PASS" else "CONDUIT_13_ARCHETYPE_ORTHOGONAL_MATRIX G0: $matrixFailures FAILURE(S)")
    if (matrixFailures > 0) kotlin.system.exitProcess(1)
}
