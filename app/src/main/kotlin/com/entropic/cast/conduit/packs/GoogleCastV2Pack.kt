package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.stream.CastV2Protocol
import com.entropic.cast.stream.MuxProfile

/**
 * Pure-Kotlin Google Cast v2 (`:8009` TLS + Protobuf) constructor pack covering ALL
 * 2015–2026 Chromecasts, Xiaomi Mi TV Stick / Mi Box, Nvidia Shield, Sony/TCL/Hisense/Skyworth
 * Android TV and Google TV devices with ZERO receiver APK installs.
 *
 * Ranks 3 genuinely distinct Cast v2 strategies:
 *  1. **#1 Cast -> EntropicDirect Zero-Lag (DashCast `84912283` / Custom Web Receiver)** (`REALTIME_MIRROR`)
 *  2. **#2 Cast -> Default Media Receiver HLS (`CC1AD845`, CORS 1s segments)** (`LOW_LATENCY`, 0 registration)
 *  3. **#3 Cast -> Default Media Receiver Live TS (`CC1AD845`, endless `/live.ts`)** (`LOW_LATENCY`, fallback)
 */
object GoogleCastV2Pack : ReceiverPack {
    override val packId = "google_cast_v2"
    override val label = "Google Cast v2 (:8009)"

    override fun matches(vec: SinkVector): Boolean = vec.hasGoogleCast

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_CAST_V2_OPEN",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "Open Cast v2 TLS (:8009)",
                description = "Standard Cast v2 TLS channel (no proprietary DRM keys required for Web Receiver or CC1AD845).",
                priority = 96,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasGoogleCast },
                provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_CAST_OPEN),
                params = mapOf("authMode" to "cast_v2_tls"),
                weightPoints = 10,
                realizationRatio = 0.96
            )
        )

        CastSlot.TALK -> listOf(
            CastRecipe(
                id = "TALK_CAST_V2_DASHCAST_DIRECT",
                slot = CastSlot.TALK,
                packId = packId,
                title = "Cast v2 -> EntropicDirect Web Receiver",
                description = "Launches DashCast (${CastV2Protocol.APP_DASHCAST}) or custom Cast Web Receiver straight into /direct zero-lag canvas.",
                priority = 98,
                requires = { v, caps -> CastCapToken.TRUST_CAST_OPEN in caps && v.hasGoogleCast },
                provides = setOf(CastCapToken.CAST_V2_DASHCAST_READY),
                params = mapOf("lane" to "cast_direct", "castAppId" to CastV2Protocol.APP_DASHCAST),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 20,
                realizationRatio = 0.96
            ),
            CastRecipe(
                id = "TALK_CAST_V2_DEFAULT_MEDIA",
                slot = CastSlot.TALK,
                packId = packId,
                title = "Cast v2 -> Default Media Receiver (CC1AD845)",
                description = "Launches Google's built-in CC1AD845 receiver over :8009 (100% zero-registration fallback).",
                priority = 86,
                requires = { v, caps -> CastCapToken.TRUST_CAST_OPEN in caps && v.hasGoogleCast },
                provides = setOf(CastCapToken.CAST_V2_MEDIA_READY),
                params = mapOf("lane" to "cast_media", "castAppId" to CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 20,
                realizationRatio = 0.84
            )
        )

        CastSlot.VIDEO -> listOf(
            CastRecipe(
                id = "VIDEO_CAST_DIRECT_HD_SETTLE",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "HD Direct Push + Crisp Settle (WebP/JPEG)",
                description = "1.28M px aspect-cropped motion + 140ms q=94 crisp settle frame over Cast Chromium.",
                priority = 98,
                requires = { _, caps -> CastCapToken.CAST_V2_DASHCAST_READY in caps },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                params = mapOf("lane" to "cast_direct", "width" to "1504", "height" to "848", "fps" to "30"),
                weightPoints = 20,
                realizationRatio = 0.98
            ),
            CastRecipe(
                id = "VIDEO_CAST_HLS_1080P30_6M",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "1080p30 6M High (Cast HLS)",
                description = "1920x1080@30 6 Mbps High L4.1, 1s GOP, 0 B-frames for Cast Default Media Receiver.",
                priority = 88,
                requires = { v, caps ->
                    CastCapToken.CAST_V2_MEDIA_READY in caps && v.hasHwAvcEncoder && v.encoderMaxWidth >= 1920 && v.encoderMaxHeight >= 1080
                },
                provides = setOf(CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_CBR_READY, CastCapToken.ENC_1080P),
                params = mapOf(
                    "lane" to "cast_media",
                    "width" to "1920",
                    "height" to "1080",
                    "fps" to "30",
                    "bitrateBps" to "6000000",
                    "iFrameSec" to "1",
                    "bitrateMode" to "vbr",
                    "profile" to "high"
                ),
                weightPoints = 20,
                realizationRatio = 0.88
            ),
            CastRecipe(
                id = "VIDEO_CAST_HLS_720P30_4M",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "720p30 4M Main (Cast Compat)",
                description = "1280x720@30 4 Mbps Main L3.1 fallback for lower-power sticks (Mi TV Stick 1080p).",
                priority = 82,
                requires = { v, caps -> CastCapToken.CAST_V2_MEDIA_READY in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_CBR_READY, CastCapToken.ENC_720P),
                params = mapOf(
                    "lane" to "cast_media",
                    "width" to "1280",
                    "height" to "720",
                    "fps" to "30",
                    "bitrateBps" to "4000000",
                    "iFrameSec" to "1",
                    "bitrateMode" to "vbr",
                    "profile" to "main"
                ),
                weightPoints = 20,
                realizationRatio = 0.82
            )
        )

        CastSlot.PACK -> listOf(
            CastRecipe(
                id = "PACK_CAST_DIRECT_WS",
                slot = CastSlot.PACK,
                packId = packId,
                title = "EntropicDirect v2 Canvas Push (WebP)",
                description = "Zero-buffer WebP/JPEG full+dirty-tile frames with Paint-ACK directly inside Cast Chromium.",
                priority = 98,
                requires = { _, caps -> CastCapToken.CAST_V2_DASHCAST_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_DIRECT_FRAME_READY),
                params = mapOf("lane" to "cast_direct", "path" to "/direct"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.98
            ),
            CastRecipe(
                id = "PACK_CAST_HLS_CORS_1S",
                slot = CastSlot.PACK,
                packId = packId,
                title = "CORS Live HLS (1s segs -> CC1AD845)",
                description = "1s MPEG-TS HLS segments with Access-Control-Allow-Origin:* for Google Cast CC1AD845.",
                priority = 86,
                requires = { _, caps -> CastCapToken.CAST_V2_MEDIA_READY in caps && CastCapToken.ENC_HLS_CBR_READY in caps },
                provides = setOf(CastCapToken.PACK_HLS_READY),
                params = mapOf("lane" to "cast_hls", "path" to "/live.m3u8", "hlsSegSec" to "1", "hlsStartSegs" to "2", "hlsWindowSize" to "3"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 15,
                realizationRatio = 0.84
            ),
            CastRecipe(
                id = "PACK_CAST_TS_CORS_LIVE",
                slot = CastSlot.PACK,
                packId = packId,
                title = "CORS Endless Live TS (-> CC1AD845)",
                description = "Continuous 1s-GOP MPEG-TS with CORS headers for Cast Default Media Receiver.",
                priority = 76,
                requires = { _, caps -> CastCapToken.CAST_V2_MEDIA_READY in caps && CastCapToken.ENC_CBR_READY in caps },
                provides = setOf(CastCapToken.PACK_TS_LIVE_READY),
                params = mapOf("lane" to "cast_ts", "path" to MuxProfile.MPEG_TS_LIVE.streamPath),
                muxProfile = MuxProfile.MPEG_TS_LIVE,
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 15,
                realizationRatio = 0.76
            )
        )

        CastSlot.SEND -> listOf(
            CastRecipe(
                id = "SEND_CAST_DIRECT_PAINT_ACK",
                slot = CastSlot.SEND,
                packId = packId,
                title = "WebSocket Paint-ACK (1-2 Frame Cap)",
                description = "Zero-queue Paint-ACK push over LAN WebSocket inside Cast Web Receiver.",
                priority = 98,
                requires = { _, caps -> CastCapToken.CAST_V2_DASHCAST_READY in caps && CastCapToken.PACK_DIRECT_FRAME_READY in caps },
                provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                params = mapOf("queueDepth" to "2"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.98
            ),
            CastRecipe(
                id = "SEND_CAST_HTTP_CORS_PULL",
                slot = CastSlot.SEND,
                packId = packId,
                title = "HTTP CORS Pull (Cast Receiver)",
                description = "Serves CORS-enabled /live.m3u8 or /live.ts directly to CC1AD845.",
                priority = 84,
                requires = { _, caps ->
                    CastCapToken.CAST_V2_MEDIA_READY in caps &&
                        (CastCapToken.PACK_HLS_READY in caps || CastCapToken.PACK_TS_LIVE_READY in caps)
                },
                provides = setOf(CastCapToken.SEND_HTTP_PULL),
                params = mapOf("rangePolicy" to "200_IGNORE"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 15,
                realizationRatio = 0.84
            )
        )

        CastSlot.SUSTAIN -> listOf(
            CastRecipe(
                id = "SUSTAIN_CAST_V2_HEARTBEAT_STOP",
                slot = CastSlot.SUSTAIN,
                packId = packId,
                title = "Cast v2 4.5s PING/PONG + Clean STOP",
                description = "Maintains Cast v2 TLS heartbeat and sends receiver STOP on exit.",
                priority = 96,
                requires = { _, caps ->
                    (CastCapToken.CAST_V2_DASHCAST_READY in caps && CastCapToken.SEND_WS_LOW_LAT in caps) ||
                        (CastCapToken.CAST_V2_MEDIA_READY in caps && CastCapToken.SEND_HTTP_PULL in caps)
                },
                provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                params = mapOf("hbMs" to "4500"),
                weightPoints = 10,
                realizationRatio = 0.96
            )
        )

        else -> emptyList()
    }
}
