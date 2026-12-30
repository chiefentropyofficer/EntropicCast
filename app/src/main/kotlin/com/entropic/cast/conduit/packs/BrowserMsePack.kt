package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector

/**
 * Zero-install low-latency Browser Mirror pack for Samsung Tizen TVs (Branch 2).
 *
 * Ranks TWO genuinely distinct browser mirror engines on Tizen TVs:
 *  1. **#1 EntropicDirect Zero-Buffer Mirror (`/direct` + `/ws/direct`)**:
 *     Bypasses `<video>` / MSE / AVPlay's 1.74 s buffer completely via aspect-cropped
 *     ImageReader capture + dirty-rect JPEG push + 1-2 frame Paint-ACK backpressure
 *     directly into `<canvas>` (~50-120 ms glass-to-glass, plus live WebRTC probe).
 *  2. **#2 Tizen Browser Mirror (Low-Lat MSE, `/cast` + `/ws/cast`)**:
 *     Native 1080p High-Profile H.264 fMP4 over WebSocket into W3C MSE with locked
 *     real-PTS timing as fallback when smooth 1080p video playback is preferred.
 */
object BrowserMsePack : ReceiverPack {
    override val packId = "tizen_browser_mse"
    override val label = "EntropicDirect & Tizen Browser Mirror"

    override fun matches(vec: SinkVector): Boolean = vec.hasTizenRemote

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_TIZEN_REMOTE",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "Tizen LAN Remote (Allow once)",
                description = "Samsung TV remote control channel (:8002 WSS / :8001 WS) with cached pairing token.",
                priority = 98,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasTizenRemote },
                provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_TIZEN_REMOTE),
                params = mapOf("authMode" to "tizen_remote_allow"),
                weightPoints = 10,
                realizationRatio = 0.98
            )
        )

        CastSlot.TALK -> listOf(
            CastRecipe(
                id = "TALK_TIZEN_WSS_DIRECT",
                slot = CastSlot.TALK,
                packId = packId,
                title = "Tizen WSS -> EntropicDirect (/direct)",
                description = "Launches org.tizen.browser straight into zero-buffer Canvas Paint-ACK mirror.",
                priority = 100,
                requires = { v, caps -> CastCapToken.TRUST_TIZEN_REMOTE in caps && v.hasTizenRemote },
                provides = setOf(CastCapToken.TIZEN_BROWSER_READY),
                params = mapOf("lane" to "tizen_direct"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 20,
                realizationRatio = 0.98
            ),
            CastRecipe(
                id = "TALK_TIZEN_WSS_BROWSER",
                slot = CastSlot.TALK,
                packId = packId,
                title = "Tizen WSS -> MSE Browser (/cast)",
                description = "Launches org.tizen.browser directly to local HTTP/WS fMP4 MSE mirror page.",
                priority = 92,
                requires = { v, caps -> CastCapToken.TRUST_TIZEN_REMOTE in caps && v.hasTizenRemote },
                provides = setOf(CastCapToken.TIZEN_BROWSER_READY),
                params = mapOf("lane" to "tizen_mse"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 20,
                realizationRatio = 0.90
            )
        )

        CastSlot.VIDEO -> listOf(
            CastRecipe(
                id = "VIDEO_DIRECT_ADAPTIVE_CROPPED",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "HD Direct Push + Crisp Settle (WebP/JPEG)",
                description = "1.28M px aspect-cropped motion + 140ms q=94 crisp settle frame, dirty-rect WebP/JPEG tiles.",
                priority = 100,
                requires = { _, caps -> CastCapToken.TIZEN_BROWSER_READY in caps },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                conflictsWith = setOf("TALK_TIZEN_WSS_BROWSER", "PACK_FMP4_WS_MSE"),
                params = mapOf(
                    "lane" to "tizen_direct",
                    "width" to "1504",
                    "height" to "848",
                    "fps" to "30",
                    "bitrateBps" to "8000000",
                    "iFrameSec" to "1",
                    "bitrateMode" to "vbr",
                    "profile" to "high"
                ),
                weightPoints = 20,
                realizationRatio = 1.0
            ),
            CastRecipe(
                id = "VIDEO_MSE_1080P30_8M_HIGH",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "1080p30 8M High (MSE)",
                description = "Native 1920x1080@30, 8 Mbps High L4.1, 0 B-frames, real-PTS locked.",
                priority = 92,
                requires = { v, caps ->
                    CastCapToken.TIZEN_BROWSER_READY in caps &&
                        v.hasHwAvcEncoder &&
                        v.encoderMaxWidth >= 1920 &&
                        v.encoderMaxHeight >= 1080
                },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                conflictsWith = setOf("TALK_TIZEN_WSS_DIRECT", "PACK_DIRECT_FRAME_WS"),
                params = mapOf(
                    "lane" to "tizen_mse",
                    "width" to "1920",
                    "height" to "1080",
                    "fps" to "30",
                    "bitrateBps" to "8000000",
                    "iFrameSec" to "2",
                    "bitrateMode" to "vbr",
                    "profile" to "high"
                ),
                weightPoints = 20,
                realizationRatio = 0.94
            ),
            CastRecipe(
                id = "VIDEO_MSE_720P30_5M_HIGH",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "720p30 5M High (MSE Compat)",
                description = "1280x720@30, 5 Mbps High L3.1, 0 B-frames fallback for MSE browser decoders.",
                priority = 82,
                requires = { v, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_720P),
                conflictsWith = setOf("TALK_TIZEN_WSS_DIRECT", "PACK_DIRECT_FRAME_WS"),
                params = mapOf(
                    "lane" to "tizen_mse",
                    "width" to "1280",
                    "height" to "720",
                    "fps" to "30",
                    "bitrateBps" to "5000000",
                    "iFrameSec" to "2",
                    "bitrateMode" to "vbr",
                    "profile" to "high"
                ),
                weightPoints = 20,
                realizationRatio = 0.88
            )
        )

        CastSlot.PACK -> listOf(
            CastRecipe(
                id = "PACK_DIRECT_FRAME_WS",
                slot = CastSlot.PACK,
                packId = packId,
                title = "EntropicDirect v2 Canvas Push (WebP)",
                description = "12B binary header + adaptive WebP/JPEG full/dirty-tile + settle frames straight to <canvas>.",
                priority = 100,
                requires = { _, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_DIRECT_FRAME_READY),
                conflictsWith = setOf("TALK_TIZEN_WSS_BROWSER", "VIDEO_MSE_1080P30_8M_HIGH", "VIDEO_MSE_720P30_5M_HIGH"),
                params = mapOf("lane" to "tizen_direct", "path" to "/direct"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 1.0
            ),
            CastRecipe(
                id = "PACK_FMP4_WS_MSE",
                slot = CastSlot.PACK,
                packId = packId,
                title = "Single-Frame fMP4 (W3C MSE)",
                description = "Gapless ISO BMFF moof+mdat fragments streamed straight to Chromium SourceBuffer.",
                priority = 92,
                requires = { _, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_FMP4_MSE_READY),
                conflictsWith = setOf("TALK_TIZEN_WSS_DIRECT", "VIDEO_DIRECT_ADAPTIVE_CROPPED"),
                params = mapOf("lane" to "tizen_mse", "path" to "/cast"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 15,
                realizationRatio = 0.90
            )
        )

        CastSlot.SEND -> listOf(
            CastRecipe(
                id = "SEND_WS_DIRECT_PAINT_ACK",
                slot = CastSlot.SEND,
                packId = packId,
                title = "WebSocket Push (1-2 Frame Paint-ACK)",
                description = "rAF Paint-ACK flow control + adaptive quality locks glass-to-glass at ~50-120 ms.",
                priority = 100,
                requires = { _, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && CastCapToken.PACK_DIRECT_FRAME_READY in caps },
                provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                params = mapOf("queueDepth" to "2"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 1.0
            ),
            CastRecipe(
                id = "SEND_WS_MSE_LOW_LAT",
                slot = CastSlot.SEND,
                packId = packId,
                title = "WebSocket Push (Drop-to-IDR)",
                description = "RFC 6455 binary WebSocket with 4-frame live-edge drop-to-IDR queue.",
                priority = 92,
                requires = { _, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && CastCapToken.PACK_FMP4_MSE_READY in caps },
                provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                params = mapOf("queueDepth" to "4"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 15,
                realizationRatio = 0.90
            )
        )

        CastSlot.SUSTAIN -> listOf(
            CastRecipe(
                id = "SUSTAIN_TIZEN_WS_EXIT",
                slot = CastSlot.SUSTAIN,
                packId = packId,
                title = "WS Ping/Pong + Clean KEY_EXIT",
                description = "Zero-drift browser keepalive with clean Tizen KEY_EXIT browser teardown on Stop.",
                priority = 98,
                requires = { _, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && CastCapToken.SEND_WS_LOW_LAT in caps },
                provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                params = mapOf("hbMs" to "2000"),
                weightPoints = 10,
                realizationRatio = 0.98
            )
        )

        else -> emptyList()
    }
}
