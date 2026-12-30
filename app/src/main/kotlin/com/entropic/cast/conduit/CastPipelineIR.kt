package com.entropic.cast.conduit

import android.media.MediaCodecInfo
import com.entropic.cast.stream.AirPlayVideoProfile
import com.entropic.cast.stream.MuxProfile

enum class CaptureSource { LIVE_SCREEN, TEST_PATTERN }

enum class RangePolicy { REJECT_NONZERO_416, IGNORE_RETURN_200_LIVE }

enum class DidlMode { WITH_PN_SIZED, LIVE_NO_PN, EMPTY_METADATA }

enum class TalkProtocol {
    AIRPLAY_CLASSIC,
    AIRPLAY_DYNAMIC,
    UPNP_AVTRANSPORT,
    TIZEN_BROWSER_MSE,
    GOOGLE_CAST_V2,
    LG_WEBOS_SSAP,
    HISENSE_VIDAA_MQTT,
    ROKU_ECP,
    UNIVERSAL_BROWSER_QR
}

enum class PackContainer {
    AIRPLAY_128_AVCC,
    MPEG_TS_SIZED_1H,
    MPEG_TS_LIVE_ENDLESS,
    HLS_LIVE,
    FMP4_WS_MSE,
    DIRECT_FRAME_WS,
    RTSP_RTP_H264,
    MJPEG_LIVE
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
 * Concrete executable IR compiled from all 7 ConduitCube constructor slots + SinkGlovebox.
 * Every single slot feeds real runtime parameters (zero decorative/ignored slots).
 */
data class CastPipelineIR(
    val fingerprint: String,
    val adapterKey: String,
    val link: LinkPlan,
    val trust: TrustPlan,
    val talk: TalkPlan,
    val video: VideoPlan,
    val pack: PackPlan,
    val send: SendPlan,
    val sustain: SustainPlan,
    val irHash: String
) {
    fun slotSummaryLines(): List<String> {
        val talkInfo = when (talk.protocol) {
            TalkProtocol.AIRPLAY_CLASSIC -> "rtsp=${talk.rtspPort}->${talk.mirrorPort}"
            TalkProtocol.AIRPLAY_DYNAMIC -> "dynRtsp=${talk.rtspPort}->dataPort hap=${talk.airPlayPreferHap} encVid=${talk.airPlayEncryptVideo}"
            TalkProtocol.TIZEN_BROWSER_MSE -> "tizenWs=${if (talk.tizenTokenAuth) "8002/TLS" else "8001/WS"} path=${pack.streamPath} paired=${talk.tizenAuthToken.isNotBlank()}"
            TalkProtocol.GOOGLE_CAST_V2 -> "castV2=:8009 app=${talk.castAppId} path=${pack.streamPath}"
            TalkProtocol.LG_WEBOS_SSAP -> "webosSsap=${if (talk.webOsPreferTls) "3001/TLS" else "3000/WS"} path=${pack.streamPath} paired=${talk.webOsClientKey.isNotBlank()}"
            TalkProtocol.HISENSE_VIDAA_MQTT -> "vidaaMqtt=:36669 path=${pack.streamPath}"
            TalkProtocol.ROKU_ECP -> "rokuEcp=:8060 ch=${talk.rokuChannelId} path=${pack.streamPath}"
            TalkProtocol.UNIVERSAL_BROWSER_QR -> "qrUrl=http://:${send.httpPort}${pack.streamPath}"
            TalkProtocol.UPNP_AVTRANSPORT -> "stopFirst=${talk.stopBeforeSetUri} url=${talk.avTransportControlUrl.ifBlank { ":60099" }}"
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
            "0 LINK    : ${link.recipeId} (${link.linkType}, cap=${link.maxBitrateCeilingBps / 1000}k)",
            "1 TRUST   : ${trust.recipeId} (${trust.authMode})",
            "2 TALK    : ${talk.recipeId} ($talkInfo)",
            "3 VIDEO   : ${video.recipeId} (${video.width}x${video.height}@${video.fps} ${video.bitrateBps / 1000}k $profLabel ${video.captureSource.name})",
            "4 PACK    : ${pack.recipeId} (${pack.container.name} path=${pack.streamPath} didl=${pack.didlMode.name} mime=${pack.mimeType}$packExtra)",
            "5 SEND    : ${send.recipeId} (q=${send.queueDepth} range=${send.rangePolicy.name} http=${send.httpPort})",
            "6 SUSTAIN : ${sustain.recipeId} (hb=${sustain.heartbeatMs}ms ka=${sustain.rtspKeepAliveMs}ms poll=${sustain.avTransportPollMs}ms gena=${sustain.useGenaSubscribe})"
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
        val videoR = adapter.recipes[CastSlot.VIDEO]
        val packR = adapter.recipes[CastSlot.PACK]
        val sendR = adapter.recipes[CastSlot.SEND]
        val sustainR = adapter.recipes[CastSlot.SUSTAIN]

        val linkType = linkR?.params?.get("linkType") ?: "manual"
        val linkCeil = when (linkType) {
            "lan_5g" -> 12_000_000
            "softap" -> 8_000_000
            "lan_24g" -> when {
                vec.rssiDbm in -120..-78 -> 3_000_000
                vec.rssiDbm in -77..-72 -> 5_000_000
                else -> 8_000_000
            }
            else -> 8_000_000
        }
        val linkPlan = LinkPlan(
            recipeId = linkR?.id ?: "LINK_MANUAL_DIRECT",
            linkType = linkType,
            targetHost = vec.targetHost,
            maxBitrateCeilingBps = linkCeil
        )

        val trustPlan = TrustPlan(
            recipeId = trustR?.id ?: "TRUST_OPEN",
            authMode = trustR?.params?.get("authMode") ?: if (trustR?.id == "TRUST_AIRPLAY_UNENCRYPTED") "airplay_clear" else "dlna_open",
            openLawful = trustR?.id != "TRUST_REFUSE_DRM_WALL"
        )

        val lane = adapter.laneKey()
        val isAirPlayClassic = lane == "airplay"
        val isAirPlayDynamic = lane == "airplay_dynamic"
        val isAirPlay = isAirPlayClassic || isAirPlayDynamic
        val isTizenDirect = lane == "tizen_direct"
        val isTizenMse = lane == "tizen_mse"
        val isTizenBrowser = isTizenDirect || isTizenMse
        val isCastDirect = lane == "cast_direct"
        val isCastHls = lane == "cast_hls"
        val isCastTs = lane == "cast_ts"
        val isCastV2 = isCastDirect || isCastHls || isCastTs || lane == "cast_media"
        val isWebOsDirect = lane == "webos_direct"
        val isWebOsMse = lane == "webos_mse"
        val isWebOs = isWebOsDirect || isWebOsMse
        val isVidaaDirect = lane == "vidaa_direct"
        val isRokuEcp = lane == "roku_ecp"
        val isUniversalDirect = lane == "universal_direct"
        val isRtspPack = packR?.id == "PACK_RTSP_RTP_H264"

        val talkProtocol = when {
            isAirPlayClassic -> TalkProtocol.AIRPLAY_CLASSIC
            isAirPlayDynamic -> TalkProtocol.AIRPLAY_DYNAMIC
            isTizenBrowser -> TalkProtocol.TIZEN_BROWSER_MSE
            isCastV2 -> TalkProtocol.GOOGLE_CAST_V2
            isWebOs -> TalkProtocol.LG_WEBOS_SSAP
            isVidaaDirect -> TalkProtocol.HISENSE_VIDAA_MQTT
            isRokuEcp -> TalkProtocol.ROKU_ECP
            isUniversalDirect -> TalkProtocol.UNIVERSAL_BROWSER_QR
            else -> TalkProtocol.UPNP_AVTRANSPORT
        }
        val resolvedAvt = glovebox.avTransportControlUrl.ifBlank {
            talkR?.params?.get("controlUrl").orEmpty().ifBlank { vec.avTransportControlUrl }
        }
        val resolvedCm = glovebox.connectionManagerControlUrl.ifBlank { vec.connectionManagerControlUrl }
        val resolvedEv = glovebox.avTransportEventSubUrl.ifBlank { vec.avTransportEventSubUrl }
        val stopFirst = glovebox.dlnaStopBeforeSetUri || talkR?.params?.get("stopFirst") == "true"
        val settleMs = when {
            !vec.hasLegacyMicroStack -> 700L
            stopFirst -> 450L
            else -> 300L
        }
        val useTizenTls = vec.tizenTokenAuth || (8002 in vec.openPorts)
        val useWebOsTls = (3001 in vec.openPorts) || (3000 !in vec.openPorts)
        val resolvedCastAppId = when {
            isCastDirect -> glovebox.castCustomAppId.trim().ifBlank { talkR?.params?.get("castAppId").orEmpty() }
            isCastV2 -> talkR?.params?.get("castAppId").orEmpty()
            else -> ""
        }
        val resolvedRokuCh = talkR?.params?.get("rokuChannel").orEmpty()
        val preferHap = talkR?.params?.get("preferHap") == "true" || trustR?.params?.get("preferHap") == "true"
        val encryptVid = packR?.params?.get("encryptVideo") == "true"
        val talkPlan = TalkPlan(
            recipeId = talkR?.id ?: "TALK_UNKNOWN",
            protocol = talkProtocol,
            rtspPort = talkR?.params?.get("rtspPort")?.toIntOrNull() ?: vec.effectiveAirPlayRtspPort,
            mirrorPort = talkR?.params?.get("mirrorPort")?.toIntOrNull() ?: if (isAirPlayDynamic) 0 else 7100,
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

        val baseProfile = videoR?.videoProfile ?: run {
            val w = videoR?.params?.get("width")?.toIntOrNull() ?: 1280
            val h = videoR?.params?.get("height")?.toIntOrNull() ?: 720
            val fps = videoR?.params?.get("fps")?.toIntOrNull() ?: 30
            val bps = videoR?.params?.get("bitrateBps")?.toIntOrNull() ?: 5_000_000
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
                id = videoR?.id ?: "dlna_default_720p",
                label = videoR?.title ?: "720p30",
                width = w,
                height = h,
                fps = fps,
                bitrateBps = bps,
                iFrameIntervalSec = iSec,
                bitrateMode = if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                repeatPreviousFrameAfterUs = if (isAirPlay || isRtspPack) 100_000L else 250_000L,
                avcProfile = prof,
                avcLevel = lvl
            )
        }
        val effectiveBps = listOfNotNull(
            baseProfile.bitrateBps,
            linkCeil.takeIf { !isAirPlay || baseProfile.bitrateBps > it },
            glovebox.videoBitrateCapBps.takeIf { it > 0 }
        ).minOrNull()?.coerceAtLeast(1_000_000) ?: baseProfile.bitrateBps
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

        val container = when {
            isAirPlay -> PackContainer.AIRPLAY_128_AVCC
            isTizenDirect || isCastDirect || isWebOsDirect || isVidaaDirect || isUniversalDirect -> PackContainer.DIRECT_FRAME_WS
            isTizenMse || isWebOsMse -> PackContainer.FMP4_WS_MSE
            isRtspPack -> PackContainer.RTSP_RTP_H264
            packR?.muxProfile?.modeKey == MuxProfile.MPEG_TS_LIVE.modeKey || isCastTs -> PackContainer.MPEG_TS_LIVE_ENDLESS
            packR?.muxProfile != null -> PackContainer.MPEG_TS_SIZED_1H
            else -> PackContainer.HLS_LIVE
        }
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
        val effectiveMime = glovebox.dlnaMimeOverride.takeIf {
            it.isNotBlank() &&
                container != PackContainer.HLS_LIVE &&
                container != PackContainer.FMP4_WS_MSE &&
                container != PackContainer.DIRECT_FRAME_WS &&
                container != PackContainer.RTSP_RTP_H264 &&
                container != PackContainer.MJPEG_LIVE
        } ?: when (container) {
            PackContainer.HLS_LIVE -> "application/vnd.apple.mpegurl"
            PackContainer.FMP4_WS_MSE -> "video/mp4"
            PackContainer.DIRECT_FRAME_WS -> "image/webp"
            PackContainer.RTSP_RTP_H264 -> "video/H264"
            PackContainer.MJPEG_LIVE -> "multipart/x-mixed-replace"
            PackContainer.MPEG_TS_SIZED_1H -> baseMux?.mimeType ?: "video/mp2t"
            else -> probedTsMime
        }
        val effectiveMux = baseMux?.let { mp ->
            if (mp.modeKey == MuxProfile.MPEG_TS.modeKey && !glovebox.dlnaOmitOrgPn && effectiveMime == mp.mimeType) {
                // Keep Q-713 MuxProfile.MPEG_TS instance completely untouched
                mp
            } else {
                mp.copy(
                    omitDlnaOrgPn = mp.omitDlnaOrgPn || glovebox.dlnaOmitOrgPn,
                    mimeType = effectiveMime
                )
            }
        }
        val didlMode = when {
            glovebox.dlnaEmptyDidl -> DidlMode.EMPTY_METADATA
            container == PackContainer.MPEG_TS_LIVE_ENDLESS || container == PackContainer.RTSP_RTP_H264 || glovebox.dlnaOmitOrgPn -> DidlMode.LIVE_NO_PN
            else -> DidlMode.WITH_PN_SIZED
        }
        val hlsSegSec = glovebox.hlsSegmentSecOverride.takeIf { it > 0 }
            ?: packR?.params?.get("hlsSegSec")?.toIntOrNull() ?: 2
        val hlsStartSegs = glovebox.hlsStartSegmentsOverride.takeIf { it > 0 }
            ?: packR?.params?.get("hlsStartSegs")?.toIntOrNull() ?: 2
        val defaultHlsWin = if (hlsSegSec >= 2) 6 else 3
        val hlsWindowSize = (packR?.params?.get("hlsWindowSize")?.toIntOrNull() ?: defaultHlsWin).coerceIn(3, 8)
        val defaultStreamPath = when (container) {
            PackContainer.DIRECT_FRAME_WS -> "/direct"
            PackContainer.FMP4_WS_MSE -> "/cast"
            PackContainer.RTSP_RTP_H264 -> "/live"
            PackContainer.MJPEG_LIVE -> "/live.mjpeg"
            PackContainer.MPEG_TS_LIVE_ENDLESS -> MuxProfile.MPEG_TS_LIVE.streamPath
            PackContainer.MPEG_TS_SIZED_1H -> MuxProfile.MPEG_TS.streamPath
            else -> "/live.m3u8"
        }
        val packPlan = PackPlan(
            recipeId = packR?.id ?: "PACK_UNKNOWN",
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

        val rangePolicy = when {
            glovebox.dlnaRangePolicy == "200_IGNORE" || sendR?.params?.get("rangePolicy") == "200_IGNORE" ->
                RangePolicy.IGNORE_RETURN_200_LIVE
            else -> RangePolicy.REJECT_NONZERO_416
        }
        val sendPlan = SendPlan(
            recipeId = sendR?.id ?: "SEND_UNKNOWN",
            queueDepth = sendR?.params?.get("queueDepth")?.toIntOrNull() ?: 2,
            poolEnabled = sendR?.params?.get("poolEnabled") != "false",
            rangePolicy = rangePolicy,
            httpPort = glovebox.dlnaHttpPortOverride.takeIf { it in 1024..65535 } ?: 8088
        )

        val sustainPlan = SustainPlan(
            recipeId = sustainR?.id ?: "SUSTAIN_UNKNOWN",
            heartbeatMs = sustainR?.params?.get("hbMs")?.toLongOrNull() ?: 1000L,
            rtspKeepAliveMs = sustainR?.params?.get("keepAliveMs")?.toLongOrNull() ?: 3000L,
            mirrorLatencyMs = glovebox.mirrorLatencyMs,
            avTransportPollMs = sustainR?.params?.get("pollMs")?.toLongOrNull() ?: 1000L,
            useGenaSubscribe = glovebox.dlnaUseGena || sustainR?.params?.get("useGena") == "true",
            noFetchTimeoutMs = 9_000L
        )

        val canonical = listOf(
            linkPlan.recipeId, linkPlan.maxBitrateCeilingBps,
            trustPlan.recipeId,
            talkPlan.recipeId, talkPlan.protocol.name, talkPlan.rtspPort, talkPlan.mirrorPort,
            talkPlan.avTransportControlUrl, talkPlan.stopBeforeSetUri, talkPlan.rtspMaxAttempts,
            talkPlan.rtspCooldownMs, talkPlan.tizenTokenAuth, talkPlan.airPlayPreferHap,
            talkPlan.airPlayEncryptVideo, talkPlan.webOsPreferTls, talkPlan.castAppId,
            talkPlan.rokuChannelId, talkPlan.rtspServerPort,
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
            video = videoPlan,
            pack = packPlan,
            send = sendPlan,
            sustain = sustainPlan,
            irHash = irHash
        )
    }
}
