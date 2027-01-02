package com.entropic.cast.conduit

import android.media.MediaCodecInfo
import com.entropic.cast.stream.AirPlayVideoProfile
import com.entropic.cast.stream.MuxProfile

enum class CaptureSource { LIVE_SCREEN, TEST_PATTERN }

enum class RangePolicy { REJECT_NONZERO_416, IGNORE_RETURN_200_LIVE }

enum class DidlMode { WITH_PN_SIZED, LIVE_NO_PN, EMPTY_METADATA }

enum class TalkProtocol {
    GOOGLE_CAST_STREAMING,
    AIRPLAY_CLASSIC,
    AIRPLAY_DYNAMIC,
    UPNP_AVTRANSPORT,
    TIZEN_BROWSER_MSE,
    GOOGLE_CAST_V2,
    LG_WEBOS_SSAP,
    HISENSE_VIDAA_MQTT,
    ROKU_ECP,
    UNIVERSAL_BROWSER_QR,
    MIRACAST_OS_HANDOFF
}

enum class PackContainer {
    CAST_RTP_AES_CTR,
    AIRPLAY_128_AVCC,
    MPEG_TS_SIZED_1H,
    MPEG_TS_LIVE_ENDLESS,
    HLS_LIVE,
    FMP4_HTTP_LIVE,
    FMP4_WS_MSE,
    DIRECT_FRAME_WS,
    RTSP_RTP_H264,
    MJPEG_LIVE,
    OS_MIRACAST_WFD
}

data class LinkPlan(
    val recipeId: String,
    val linkType: String,
    val targetHost: String,
    val maxBitrateCeilingBps: Int
)

data class TrustPlan(
    val recipeId: String,
    val authMode: String,
    val openLawful: Boolean
)

data class TalkPlan(
    val recipeId: String,
    val protocol: TalkProtocol,
    val rtspPort: Int,
    val mirrorPort: Int,
    val avTransportControlUrl: String,
    val connectionManagerControlUrl: String,
    val avTransportEventSubUrl: String,
    val stopBeforeSetUri: Boolean,
    val settleDelayMs: Long,
    val rtspMaxAttempts: Int,
    val rtspCooldownMs: Long,
    val tizenTokenAuth: Boolean = false,
    val tizenAuthToken: String = "",
    val airPlayPreferHap: Boolean = false,
    val airPlayEncryptVideo: Boolean = false,
    val webOsClientKey: String = "",
    val webOsPreferTls: Boolean = true,
    val castAppId: String = "",
    val rokuChannelId: String = "",
    val rtspServerPort: Int = 8554
)

data class SurfacePlan(
    val recipeId: String,
    val surfaceLabel: String,
    val requiresCors: Boolean,
    val encryptAirPlayVideo: Boolean
)

data class VideoPlan(
    val recipeId: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val bitrateMode: Int,
    val iFrameIntervalSec: Int,
    val repeatPreviousFrameAfterUs: Long,
    val avcProfile: Int?,
    val avcLevel: Int?,
    val prependHeaderToSyncFrames: Boolean,
    val captureSource: CaptureSource,
    val airPlayProfile: AirPlayVideoProfile
)

data class PackPlan(
    val recipeId: String,
    val container: PackContainer,
    val useQ3232Timestamps: Boolean,
    val muxProfile: MuxProfile?,
    val streamPath: String,
    val didlMode: DidlMode,
    val mimeType: String,
    val hlsSegmentSec: Int,
    val hlsStartSegments: Int,
    val hlsWindowSize: Int = 3
)

data class SendPlan(
    val recipeId: String,
    val queueDepth: Int,
    val poolEnabled: Boolean,
    val rangePolicy: RangePolicy,
    val httpPort: Int
)

data class SustainPlan(
    val recipeId: String,
    val heartbeatMs: Long,
    val rtspKeepAliveMs: Long,
    val mirrorLatencyMs: Int,
    val avTransportPollMs: Long,
    val useGenaSubscribe: Boolean,
    val noFetchTimeoutMs: Long
)

/**
 * Concrete executable IR compiled declaratively from ALL 8 ConduitCube constructor slots
 * + SinkGlovebox. Every slot feeds real runtime parameters (zero magic lane strings).
 */
data class CastPipelineIR(
    val fingerprint: String,
    val adapterKey: String,
    val link: LinkPlan,
    val trust: TrustPlan,
    val talk: TalkPlan,
    val surface: SurfacePlan,
    val video: VideoPlan,
    val pack: PackPlan,
    val send: SendPlan,
    val sustain: SustainPlan,
    val irHash: String
) {
    fun slotSummaryLines(): List<String> {
        val talkInfo = when (talk.protocol) {
            TalkProtocol.GOOGLE_CAST_STREAMING -> "castRtp=:8009 app=${talk.castAppId} udp+rtcp"
            TalkProtocol.AIRPLAY_CLASSIC -> "rtsp=${talk.rtspPort}->${talk.mirrorPort}"
            TalkProtocol.AIRPLAY_DYNAMIC -> "dynRtsp=${talk.rtspPort}->dataPort hap=${talk.airPlayPreferHap} encVid=${talk.airPlayEncryptVideo}"
            TalkProtocol.TIZEN_BROWSER_MSE -> "tizenWs=${if (talk.tizenTokenAuth) "8002/TLS" else "8001/WS"} path=${pack.streamPath} paired=${talk.tizenAuthToken.isNotBlank()}"
            TalkProtocol.GOOGLE_CAST_V2 -> "castV2=:8009 app=${talk.castAppId} path=${pack.streamPath}"
            TalkProtocol.LG_WEBOS_SSAP -> "webosSsap=${if (talk.webOsPreferTls) "3001/TLS" else "3000/WS"} path=${pack.streamPath} paired=${talk.webOsClientKey.isNotBlank()}"
            TalkProtocol.HISENSE_VIDAA_MQTT -> "vidaaMqtt=:36669 path=${pack.streamPath}"
            TalkProtocol.ROKU_ECP -> "rokuEcp=:8060 ch=${talk.rokuChannelId} path=${pack.streamPath}"
            TalkProtocol.UNIVERSAL_BROWSER_QR -> "qrUrl=http://:${send.httpPort}${pack.streamPath}"
            TalkProtocol.UPNP_AVTRANSPORT -> "stopFirst=${talk.stopBeforeSetUri} url=${talk.avTransportControlUrl.ifBlank { ":60099" }}"
            TalkProtocol.MIRACAST_OS_HANDOFF -> "android.settings.CAST_SETTINGS"
        }
        val profLabel = when (video.avcProfile) {
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline -> "Base"
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain -> "Main"
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh -> "High"
            else -> "Def"
        }
        val packExtra = if (pack.container == PackContainer.HLS_LIVE) {
            " ${pack.hlsSegmentSec}s/${pack.hlsStartSegments}seg/win${pack.hlsWindowSize}"
        } else ""
        return listOf(
            "0 LINK : ${link.recipeId} (${link.linkType}, cap=${link.maxBitrateCeilingBps / 1000}k)",
            "1 AUTH : ${trust.recipeId} (${trust.authMode})",
            "2 CTRL : ${talk.recipeId} ($talkInfo)",
            "3 SURF : ${surface.recipeId} (${surface.surfaceLabel} cors=${surface.requiresCors})",
            "4 ENC  : ${video.recipeId} (${video.width}x${video.height}@${video.fps} ${video.bitrateBps / 1000}k $profLabel ${video.captureSource.name})",
            "5 CONT : ${pack.recipeId} (${pack.container.name} path=${pack.streamPath} didl=${pack.didlMode.name} mime=${pack.mimeType}$packExtra)",
            "6 TX   : ${send.recipeId} (q=${send.queueDepth} range=${send.rangePolicy.name} http=${send.httpPort})",
            "7 LIFE : ${sustain.recipeId} (hb=${sustain.heartbeatMs}ms ka=${sustain.rtspKeepAliveMs}ms poll=${sustain.avTransportPollMs}ms)"
        )
    }
}

object CastPipelineIrCompiler {

    fun compileIr(
        adapter: CompiledCastAdapter,
        vec: SinkVector,
        glovebox: SinkGlovebox,
        captureSource: CaptureSource = CaptureSource.LIVE_SCREEN
    ): CastPipelineIR {
        val linkR = adapter.recipes[CastSlot.LINK]
        val trustR = adapter.recipes[CastSlot.TRUST]
        val talkR = adapter.recipes[CastSlot.TALK]
        val surfR = adapter.recipes[CastSlot.SURFACE]
        val videoR = adapter.recipes[CastSlot.VIDEO]
        val packR = adapter.recipes[CastSlot.PACK]
        val sendR = adapter.recipes[CastSlot.SEND]
        val sustainR = adapter.recipes[CastSlot.SUSTAIN]

        // Slot 0: LINK
        val linkType = linkR?.params?.get("linkType") ?: "manual"
        val linkCeil = when (linkType) {
            "lan_5g" -> 12_000_000
            "softap" -> 8_000_000
            // R6: unknown RSSI (the -127 sentinel — location permission revoked on API 33+)
            // is NOT excellent signal: fall to the conservative middle tier instead of the
            // top 8 Mbps ceiling; measured readings below -120 keep the weakest tier.
            "lan_24g" -> when {
                vec.rssiDbm in -77..-72 -> 5_000_000
                vec.rssiDbm in -120..-78 -> 3_000_000
                // R7-M2: the -127 sentinel (no measurement — location permission revoked
                // on API 33+, or a persisted vector from before the sentinel-aware JSON
                // default) is NOT excellent signal: conservative middle tier.
                vec.rssiDbm == -127 -> 5_000_000
                // R7-M2: MEASURED deep-floor readings (-126..-121, below the weak band)
                // belong to the weakest tier — the old `else` swallowed them into the
                // TOP ceiling.
                vec.rssiDbm <= -121 -> 3_000_000
                // Measured strong (-71..-1). 0/+ is a HAL glitch or a hand-built vector:
                // physically absurd readings are unknown, not excellent.
                vec.rssiDbm < 0 -> 8_000_000
                else -> 5_000_000
            }
            else -> 8_000_000
        }
        val linkPlan = LinkPlan(
            recipeId = linkR?.id ?: "LINK_MANUAL_DIRECT",
            linkType = linkType,
            targetHost = vec.targetHost,
            maxBitrateCeilingBps = linkCeil
        )

        // Slot 1: AUTH / TRUST
        val trustPlan = TrustPlan(
            recipeId = trustR?.id ?: "AUTH_OPEN_LAN",
            authMode = trustR?.params?.get("authMode") ?: "open_lan",
            openLawful = trustR?.id != "TRUST_REFUSE_DRM_WALL"
        )

        // Slot 2: CONTROL PROTOCOL (pure declarative — zero magic lane string parsing!)
        val talkProtocol = talkR?.talkProtocol ?: TalkProtocol.UNIVERSAL_BROWSER_QR
        val isAirPlay = talkProtocol == TalkProtocol.AIRPLAY_CLASSIC || talkProtocol == TalkProtocol.AIRPLAY_DYNAMIC
        val isCastStreaming = talkProtocol == TalkProtocol.GOOGLE_CAST_STREAMING
        val isCastCustomWeb = talkR?.id == "CTRL_CAST_WEB_RECEIVER"

        val resolvedAvt = glovebox.avTransportControlUrl.ifBlank {
            talkR?.params?.get("controlUrl").orEmpty().ifBlank { vec.avTransportControlUrl }
        }
        val resolvedCm = glovebox.connectionManagerControlUrl.ifBlank { vec.connectionManagerControlUrl }
        val resolvedEv = glovebox.avTransportEventSubUrl.ifBlank { vec.avTransportEventSubUrl }
        val stopFirst = when (glovebox.dlnaStopFirstMode) {
            "FORCE_OFF" -> false
            "FORCE_ON" -> true
            else -> glovebox.dlnaStopBeforeSetUri || talkR?.params?.get("stopFirst") == "true"
        }
        val settleMs = when {
            !vec.hasLegacyMicroStack -> 700L
            stopFirst -> 450L
            else -> 300L
        }
        val useTizenTls = vec.tizenTokenAuth || (8002 in vec.openPorts)
        val useWebOsTls = (3001 in vec.openPorts) || (3000 !in vec.openPorts)
        val resolvedCastAppId = when {
            isCastCustomWeb -> glovebox.castCustomAppId.trim().ifBlank { talkR?.params?.get("castAppId").orEmpty() }
            talkProtocol == TalkProtocol.GOOGLE_CAST_STREAMING || talkProtocol == TalkProtocol.GOOGLE_CAST_V2 ->
                talkR?.params?.get("castAppId").orEmpty()
            else -> ""
        }
        val resolvedRokuCh = talkR?.params?.get("rokuChannel").orEmpty()
        val preferHap = talkR?.params?.get("preferHap") == "true" || trustR?.params?.get("preferHap") == "true"
        val encryptVid = packR?.params?.get("encryptVideo") == "true" || surfR?.params?.get("encryptVideo") == "true"

        val talkPlan = TalkPlan(
            recipeId = talkR?.id ?: "CTRL_UNKNOWN",
            protocol = talkProtocol,
            rtspPort = talkR?.params?.get("rtspPort")?.toIntOrNull() ?: vec.effectiveAirPlayRtspPort,
            mirrorPort = talkR?.params?.get("mirrorPort")?.toIntOrNull()
                ?: if (talkProtocol == TalkProtocol.AIRPLAY_DYNAMIC) 0 else 7100,
            avTransportControlUrl = resolvedAvt,
            connectionManagerControlUrl = resolvedCm,
            avTransportEventSubUrl = resolvedEv,
            stopBeforeSetUri = stopFirst,
            settleDelayMs = settleMs,
            rtspMaxAttempts = glovebox.rtspMaxAttempts,
            rtspCooldownMs = glovebox.rtspCooldownMs,
            tizenTokenAuth = useTizenTls,
            tizenAuthToken = glovebox.tizenAuthToken,
            airPlayPreferHap = preferHap,
            airPlayEncryptVideo = encryptVid,
            webOsClientKey = glovebox.webOsClientKey,
            webOsPreferTls = useWebOsTls,
            castAppId = resolvedCastAppId,
            rokuChannelId = resolvedRokuCh,
            rtspServerPort = 8554
        )

        // Slot 3: SURFACE
        val surfacePlan = SurfacePlan(
            recipeId = surfR?.id ?: "SURF_UNKNOWN",
            surfaceLabel = surfR?.shortLabelTag ?: "Surface",
            requiresCors = surfR?.provides?.contains(CastCapToken.CONSTR_REQUIRES_CORS) == true,
            encryptAirPlayVideo = encryptVid
        )

        // Slot 5 container resolved declaratively so Slot 4 repeat interval can reference it cleanly
        val container = packR?.packContainer ?: PackContainer.HLS_LIVE
        val isRealtimeVideo = isAirPlay || isCastStreaming || container == PackContainer.RTSP_RTP_H264

        // Slot 4: VIDEO ENCODER
        val baseProfile = videoR?.videoProfile ?: run {
            val w = videoR?.params?.get("width")?.toIntOrNull() ?: 1280
            val h = videoR?.params?.get("height")?.toIntOrNull() ?: 720
            val fps = videoR?.params?.get("fps")?.toIntOrNull() ?: 30
            val bps = videoR?.params?.get("bitrateBps")?.toIntOrNull() ?: 4_500_000
            val iSec = videoR?.params?.get("iFrameSec")?.toIntOrNull() ?: 1
            val cbr = videoR?.params?.get("bitrateMode") == "cbr"
            val profStr = videoR?.params?.get("profile").orEmpty()
            val prof = when (profStr) {
                "baseline" -> MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                "main" -> MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                "high" -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                else -> null
            }
            val lvl = when {
                prof == null -> null
                w > 1280 || h > 720 -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
                else -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
            }
            AirPlayVideoProfile(
                id = videoR?.id ?: "enc_default_720p",
                label = videoR?.title ?: "720p30",
                width = w,
                height = h,
                fps = fps,
                bitrateBps = bps,
                iFrameIntervalSec = iSec,
                bitrateMode = if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                repeatPreviousFrameAfterUs = if (isRealtimeVideo) 100_000L else 250_000L,
                avcProfile = prof,
                avcLevel = lvl
            )
        }
        // R8-L7: the 1 Mbps floor must never override a real sub-floor ceiling. The old
        // `min().coerceAtLeast(1_000_000)` lifted a constrained encoder's sub-1M cap UP
        // to 1 Mbps — defeating the very min() it was applied to (encoder-configure
        // failure / bitrate overshoot on low-cap hardware). Floor only when the sub-1M
        // minimum comes from the base profile alone. The old `linkCeil.takeIf { !isAirPlay
        // || base > it }` condition was a no-op for the min (including linkCeil always
        // yields the same minimum), so it is simply dropped here.
        val bitrateCandidates = listOfNotNull(
            baseProfile.bitrateBps,
            linkCeil,
            vec.encoderMaxBitrateBps.takeIf { it > 0 },
            glovebox.videoBitrateCapBps.takeIf { it > 0 }
        )
        val minBps = bitrateCandidates.minOrNull() ?: baseProfile.bitrateBps
        val hardCapBelowFloor = bitrateCandidates.drop(1).any { it in 1 until 1_000_000 }
        val effectiveBps = if (minBps < 1_000_000 && !hardCapBelowFloor) 1_000_000 else minBps
        val forceBase = glovebox.videoForceBaseline || baseProfile.avcProfile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
        val effectiveProfile = baseProfile.copy(
            bitrateBps = effectiveBps,
            avcProfile = if (forceBase) MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline else baseProfile.avcProfile,
            avcLevel = if (forceBase) {
                if (baseProfile.width > 1280 || baseProfile.height > 720) MediaCodecInfo.CodecProfileLevel.AVCLevel41
                else MediaCodecInfo.CodecProfileLevel.AVCLevel31
            } else {
                baseProfile.avcLevel
            }
        )
        val videoPlan = VideoPlan(
            recipeId = videoR?.id ?: effectiveProfile.id,
            width = effectiveProfile.width,
            height = effectiveProfile.height,
            fps = effectiveProfile.fps,
            bitrateBps = effectiveProfile.bitrateBps,
            bitrateMode = effectiveProfile.bitrateMode,
            iFrameIntervalSec = effectiveProfile.iFrameIntervalSec,
            repeatPreviousFrameAfterUs = effectiveProfile.repeatPreviousFrameAfterUs,
            avcProfile = effectiveProfile.avcProfile,
            avcLevel = effectiveProfile.avcLevel,
            prependHeaderToSyncFrames = true,
            captureSource = captureSource,
            airPlayProfile = effectiveProfile
        )

        // Slot 5: CONTAINER / PACK
        val baseMux = packR?.muxProfile
        val sinkSupportsMp2t = vec.dlnaSinkMimes.isEmpty() ||
            vec.dlnaSinkMimes.any {
                it == "video/mp2t" || it == "video/vnd.dlna.mpeg-tts" || it == "*/*" || it == "video/*"
            }
        val probedTsMime = when {
            sinkSupportsMp2t -> baseMux?.mimeType ?: "video/mp2t"
            "video/mpeg" in vec.dlnaSinkMimes -> "video/mpeg"
            else -> baseMux?.mimeType ?: "video/mp2t"
        }
        val isTsContainer = container == PackContainer.MPEG_TS_LIVE_ENDLESS || container == PackContainer.MPEG_TS_SIZED_1H
        val effectiveMime = glovebox.dlnaMimeOverride.takeIf { it.isNotBlank() && isTsContainer } ?: when (container) {
            PackContainer.CAST_RTP_AES_CTR -> "video/H264"
            PackContainer.AIRPLAY_128_AVCC -> "video/avc"
            PackContainer.HLS_LIVE -> "application/vnd.apple.mpegurl"
            PackContainer.FMP4_HTTP_LIVE, PackContainer.FMP4_WS_MSE -> "video/mp4"
            PackContainer.DIRECT_FRAME_WS -> "image/jpeg"
            PackContainer.RTSP_RTP_H264 -> "video/H264"
            PackContainer.MJPEG_LIVE -> "multipart/x-mixed-replace"
            PackContainer.MPEG_TS_SIZED_1H -> baseMux?.mimeType ?: "video/mp2t"
            PackContainer.MPEG_TS_LIVE_ENDLESS -> probedTsMime
            PackContainer.OS_MIRACAST_WFD -> "video/mp2t"
        }
        val effectiveMux = baseMux?.let { mp ->
            if (mp.modeKey == MuxProfile.MPEG_TS.modeKey && !glovebox.dlnaOmitOrgPn && effectiveMime == mp.mimeType) {
                mp // Keep Q-713 MuxProfile.MPEG_TS verified baseline untouched
            } else {
                mp.copy(
                    omitDlnaOrgPn = mp.omitDlnaOrgPn || glovebox.dlnaOmitOrgPn,
                    mimeType = effectiveMime
                )
            }
        }
        val didlMode = when {
            glovebox.dlnaEmptyDidl -> DidlMode.EMPTY_METADATA
            container == PackContainer.MPEG_TS_LIVE_ENDLESS ||
                container == PackContainer.RTSP_RTP_H264 ||
                container == PackContainer.FMP4_HTTP_LIVE ||
                glovebox.dlnaOmitOrgPn -> DidlMode.LIVE_NO_PN
            else -> DidlMode.WITH_PN_SIZED
        }
        val hlsSegSec = glovebox.hlsSegmentSecOverride.takeIf { it > 0 }
            ?: packR?.params?.get("hlsSegSec")?.toIntOrNull() ?: 2
        val hlsStartSegs = (glovebox.hlsStartSegmentsOverride.takeIf { it > 0 }
            ?: packR?.params?.get("hlsStartSegs")?.toIntOrNull() ?: 2).coerceIn(1, 6)
        val defaultHlsWin = if (hlsSegSec >= 2) 6 else 3
        val baseHlsWin = if (glovebox.hlsSegmentSecOverride > 0 || glovebox.hlsStartSegmentsOverride > 0) {
            maxOf(packR?.params?.get("hlsWindowSize")?.toIntOrNull() ?: defaultHlsWin, defaultHlsWin)
        } else {
            packR?.params?.get("hlsWindowSize")?.toIntOrNull() ?: defaultHlsWin
        }
        val hlsWindowSize = maxOf(baseHlsWin, hlsStartSegs).coerceIn(3, 8)
        val defaultStreamPath = when (container) {
            PackContainer.CAST_RTP_AES_CTR -> "/cast-rtp"
            PackContainer.AIRPLAY_128_AVCC -> "/stream"
            PackContainer.DIRECT_FRAME_WS -> "/direct"
            PackContainer.FMP4_WS_MSE -> "/cast"
            PackContainer.FMP4_HTTP_LIVE -> "/live.mp4"
            PackContainer.RTSP_RTP_H264 -> "/live"
            PackContainer.MJPEG_LIVE -> "/live.mjpeg"
            PackContainer.MPEG_TS_LIVE_ENDLESS -> MuxProfile.MPEG_TS_LIVE.streamPath
            PackContainer.MPEG_TS_SIZED_1H -> MuxProfile.MPEG_TS.streamPath
            PackContainer.HLS_LIVE -> "/live.m3u8"
            PackContainer.OS_MIRACAST_WFD -> "/wfd"
        }
        val packPlan = PackPlan(
            recipeId = packR?.id ?: "CONT_UNKNOWN",
            container = container,
            useQ3232Timestamps = packR?.useQ3232Timestamps ?: false,
            muxProfile = effectiveMux,
            streamPath = effectiveMux?.streamPath ?: packR?.params?.get("path") ?: defaultStreamPath,
            didlMode = didlMode,
            mimeType = effectiveMime,
            hlsSegmentSec = hlsSegSec.coerceIn(1, 4),
            hlsStartSegments = hlsStartSegs.coerceIn(1, 6),
            hlsWindowSize = hlsWindowSize
        )

        // Slot 6: TRANSPORT / SEND
        val rangePolicy = when {
            glovebox.dlnaRangePolicy == "200_IGNORE" || sendR?.params?.get("rangePolicy") == "200_IGNORE" ->
                RangePolicy.IGNORE_RETURN_200_LIVE
            else -> RangePolicy.REJECT_NONZERO_416
        }
        val sendPlan = SendPlan(
            recipeId = sendR?.id ?: "TX_UNKNOWN",
            queueDepth = sendR?.params?.get("queueDepth")?.toIntOrNull() ?: 2,
            poolEnabled = sendR?.params?.get("poolEnabled") != "false",
            rangePolicy = rangePolicy,
            httpPort = glovebox.dlnaHttpPortOverride.takeIf { it in 1024..65535 } ?: 8088
        )

        // Slot 7: LIFECYCLE / SUSTAIN
        val sustainPlan = SustainPlan(
            recipeId = sustainR?.id ?: "LIFE_UNKNOWN",
            heartbeatMs = sustainR?.params?.get("hbMs")?.toLongOrNull() ?: 1000L,
            rtspKeepAliveMs = sustainR?.params?.get("keepAliveMs")?.toLongOrNull() ?: 3000L,
            mirrorLatencyMs = glovebox.mirrorLatencyMs,
            avTransportPollMs = sustainR?.params?.get("pollMs")?.toLongOrNull() ?: 1000L,
            useGenaSubscribe = glovebox.dlnaUseGena || sustainR?.params?.get("useGena") == "true",
            noFetchTimeoutMs = 9_000L
        )

        // Low-16: telemetry-only IR properties are INTENTIONALLY EXCLUDED from the irHash
        // identity input — they are written into the IR for diagnostics but affect no runtime
        // behavior, so hashing them only churned novel-IR retry decisions:
        //   TrustPlan.openLawful, VideoPlan.prependHeaderToSyncFrames, SendPlan.poolEnabled,
        //   SurfacePlan.encryptAirPlayVideo.
        // (TalkPlan.airPlayEncryptVideo STAYS in the hash: CastLauncher feeds it into the
        // AirPlay dynamic client's encryption negotiation, so it is behavior-bearing.)
        // NOTE: irHash values change by design whenever this canonical list changes.
        val canonical = listOf(
            linkPlan.recipeId, linkPlan.maxBitrateCeilingBps,
            trustPlan.recipeId,
            talkPlan.recipeId, talkPlan.protocol.name, talkPlan.rtspPort, talkPlan.mirrorPort,
            talkPlan.avTransportControlUrl, talkPlan.stopBeforeSetUri, talkPlan.rtspMaxAttempts,
            talkPlan.rtspCooldownMs, talkPlan.tizenTokenAuth, talkPlan.airPlayPreferHap,
            talkPlan.airPlayEncryptVideo, talkPlan.webOsPreferTls, talkPlan.castAppId,
            talkPlan.rokuChannelId, talkPlan.rtspServerPort,
            surfacePlan.recipeId, surfacePlan.requiresCors,
            videoPlan.recipeId, videoPlan.width, videoPlan.height, videoPlan.bitrateBps, videoPlan.avcProfile, videoPlan.captureSource.name,
            packPlan.recipeId, packPlan.container.name, packPlan.streamPath, packPlan.useQ3232Timestamps, packPlan.didlMode.name, packPlan.mimeType, packPlan.hlsSegmentSec, packPlan.hlsStartSegments, packPlan.hlsWindowSize,
            sendPlan.recipeId, sendPlan.rangePolicy.name, sendPlan.httpPort,
            sustainPlan.recipeId, sustainPlan.useGenaSubscribe, sustainPlan.mirrorLatencyMs
        ).joinToString("|")
        val irHash = SinkFingerprint.sha256Hex(canonical).take(16)

        return CastPipelineIR(
            fingerprint = vec.fingerprint,
            adapterKey = adapter.adapterKey,
            link = linkPlan,
            trust = trustPlan,
            talk = talkPlan,
            surface = surfacePlan,
            video = videoPlan,
            pack = packPlan,
            send = sendPlan,
            sustain = sustainPlan,
            irHash = irHash
        )
    }
}
