package com.entropic.cast.conduit

import android.media.MediaCodecInfo
import com.entropic.cast.stream.AirPlayVideoProfile
import com.entropic.cast.stream.MuxProfile

enum class CaptureSource { LIVE_SCREEN, TEST_PATTERN }

enum class RangePolicy { REJECT_NONZERO_416, IGNORE_RETURN_200_LIVE }

enum class DidlMode { WITH_PN_SIZED, LIVE_NO_PN, EMPTY_METADATA }

enum class TalkProtocol { AIRPLAY_CLASSIC, UPNP_AVTRANSPORT }

enum class PackContainer { AIRPLAY_128_AVCC, MPEG_TS_SIZED_1H, MPEG_TS_LIVE_ENDLESS, HLS_LIVE }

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
    val rtspCooldownMs: Long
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
    val hlsStartSegments: Int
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
    fun slotSummaryLines(): List<String> = listOf(
        "0 LINK    : ${link.recipeId} (${link.linkType}, cap=${link.maxBitrateCeilingBps / 1000}k)",
        "1 TRUST   : ${trust.recipeId} (${trust.authMode})",
        "2 TALK    : ${talk.recipeId} (${if (talk.protocol == TalkProtocol.AIRPLAY_CLASSIC) "rtsp=${talk.rtspPort}->${talk.mirrorPort}" else "stopFirst=${talk.stopBeforeSetUri} url=${talk.avTransportControlUrl.ifBlank { ":60099" }}"})",
        "3 VIDEO   : ${video.recipeId} (${video.width}x${video.height}@${video.fps} ${video.bitrateBps / 1000}k ${if (video.avcProfile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline) "Base" else "Def"} ${video.captureSource.name})",
        "4 PACK    : ${pack.recipeId} (${pack.container.name} path=${pack.streamPath} didl=${pack.didlMode.name} mime=${pack.mimeType}${if (pack.container == PackContainer.HLS_LIVE) " ${pack.hlsSegmentSec}s/${pack.hlsStartSegments}seg" else ""})",
        "5 SEND    : ${send.recipeId} (q=${send.queueDepth} range=${send.rangePolicy.name} http=${send.httpPort})",
        "6 SUSTAIN : ${sustain.recipeId} (hb=${sustain.heartbeatMs}ms ka=${sustain.rtspKeepAliveMs}ms poll=${sustain.avTransportPollMs}ms gena=${sustain.useGenaSubscribe})"
    )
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
            "lan_5g" -> 8_000_000
            "softap" -> 6_000_000
            "lan_24g" -> if (vec.rssiDbm in -120..-75) 2_500_000 else 4_000_000
            else -> 4_000_000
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

        val isAirPlay = adapter.laneKey() == "airplay"
        val talkProtocol = if (isAirPlay) TalkProtocol.AIRPLAY_CLASSIC else TalkProtocol.UPNP_AVTRANSPORT
        val resolvedAvt = glovebox.avTransportControlUrl.ifBlank {
            talkR?.params?.get("controlUrl").orEmpty().ifBlank { vec.avTransportControlUrl }
        }
        val resolvedCm = glovebox.connectionManagerControlUrl.ifBlank { vec.connectionManagerControlUrl }
        val resolvedEv = glovebox.avTransportEventSubUrl.ifBlank { vec.avTransportEventSubUrl }
        val stopFirst = glovebox.dlnaStopBeforeSetUri || talkR?.params?.get("stopFirst") == "true"
        val talkPlan = TalkPlan(
            recipeId = talkR?.id ?: "TALK_UNKNOWN",
            protocol = talkProtocol,
            rtspPort = talkR?.params?.get("rtspPort")?.toIntOrNull() ?: vec.effectiveAirPlayRtspPort,
            mirrorPort = talkR?.params?.get("mirrorPort")?.toIntOrNull() ?: 7100,
            avTransportControlUrl = resolvedAvt,
            connectionManagerControlUrl = resolvedCm,
            avTransportEventSubUrl = resolvedEv,
            stopBeforeSetUri = stopFirst,
            settleDelayMs = if (stopFirst) 450L else 300L,
            rtspMaxAttempts = glovebox.rtspMaxAttempts,
            rtspCooldownMs = glovebox.rtspCooldownMs
        )

        val baseProfile = videoR?.videoProfile ?: run {
            val w = videoR?.params?.get("width")?.toIntOrNull() ?: 1280
            val h = videoR?.params?.get("height")?.toIntOrNull() ?: 720
            val fps = videoR?.params?.get("fps")?.toIntOrNull() ?: 30
            val bps = videoR?.params?.get("bitrateBps")?.toIntOrNull() ?: 3_000_000
            val iSec = videoR?.params?.get("iFrameSec")?.toIntOrNull() ?: 1
            val cbr = videoR?.params?.get("bitrateMode") != "vbr"
            val forceBase = videoR?.params?.get("profile") == "baseline"
            AirPlayVideoProfile(
                id = videoR?.id ?: "dlna_default_720p",
                label = videoR?.title ?: "720p30",
                width = w,
                height = h,
                fps = fps,
                bitrateBps = bps,
                iFrameIntervalSec = iSec,
                bitrateMode = if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                repeatPreviousFrameAfterUs = if (isAirPlay) 100_000L else 33_333L,
                avcProfile = if (forceBase) MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline else null,
                avcLevel = if (forceBase) MediaCodecInfo.CodecProfileLevel.AVCLevel31 else null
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
            avcLevel = if (forceBase) MediaCodecInfo.CodecProfileLevel.AVCLevel31 else baseProfile.avcLevel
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
            packR?.muxProfile?.modeKey == MuxProfile.MPEG_TS_LIVE.modeKey -> PackContainer.MPEG_TS_LIVE_ENDLESS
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
        val effectiveMime = glovebox.dlnaMimeOverride.takeIf { it.isNotBlank() && container != PackContainer.HLS_LIVE }
            ?: when (container) {
                PackContainer.HLS_LIVE -> "application/vnd.apple.mpegurl"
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
            container == PackContainer.MPEG_TS_LIVE_ENDLESS || glovebox.dlnaOmitOrgPn -> DidlMode.LIVE_NO_PN
            else -> DidlMode.WITH_PN_SIZED
        }
        val hlsSegSec = glovebox.hlsSegmentSecOverride.takeIf { it > 0 }
            ?: packR?.params?.get("hlsSegSec")?.toIntOrNull() ?: 2
        val hlsStartSegs = glovebox.hlsStartSegmentsOverride.takeIf { it > 0 }
            ?: packR?.params?.get("hlsStartSegs")?.toIntOrNull() ?: 2
        val packPlan = PackPlan(
            recipeId = packR?.id ?: "PACK_UNKNOWN",
            container = container,
            useQ3232Timestamps = packR?.useQ3232Timestamps ?: false,
            muxProfile = effectiveMux,
            streamPath = effectiveMux?.streamPath ?: packR?.params?.get("path") ?: "/live.m3u8",
            didlMode = didlMode,
            mimeType = effectiveMime,
            hlsSegmentSec = hlsSegSec.coerceIn(1, 4),
            hlsStartSegments = hlsStartSegs.coerceIn(1, 6)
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
            talkPlan.recipeId, talkPlan.rtspPort, talkPlan.mirrorPort, talkPlan.avTransportControlUrl, talkPlan.stopBeforeSetUri, talkPlan.rtspMaxAttempts, talkPlan.rtspCooldownMs,
            videoPlan.recipeId, videoPlan.width, videoPlan.height, videoPlan.bitrateBps, videoPlan.avcProfile, videoPlan.captureSource.name,
            packPlan.recipeId, packPlan.container.name, packPlan.useQ3232Timestamps, packPlan.didlMode.name, packPlan.mimeType, packPlan.hlsSegmentSec, packPlan.hlsStartSegments,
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
