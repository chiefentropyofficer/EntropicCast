package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector

/**
 * LG webOS SSAP (`:3001` WSS / `:3000` WS) constructor pack for ALL 2015–2026 LG Smart TVs.
 * Opens LG's native Web Browser directly into EntropicDirect v2 (`/direct`) for zero-lag HD mirroring
 * or hardened MSE (`/cast`) fallback.
 */
object LgWebOsPack : ReceiverPack {
    override val packId = "lg_webos_ssap"
    override val label = "LG webOS SSAP Mirror"

    override fun matches(vec: SinkVector): Boolean = vec.hasWebOsSsap

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_LG_WEBOS_PAIR",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "LG webOS SSAP Pair (Accept once)",
                description = "LG Connect Apps LAN WebSocket (:3001/:3000) with cached client-key in Glovebox.",
                priority = 97,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasWebOsSsap },
                provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_WEBOS_REMOTE),
                params = mapOf("authMode" to "webos_ssap"),
                weightPoints = 10,
                realizationRatio = 0.97
            )
        )

        CastSlot.TALK -> listOf(
            CastRecipe(
                id = "TALK_WEBOS_SSAP_DIRECT",
                slot = CastSlot.TALK,
                packId = packId,
                title = "webOS SSAP -> EntropicDirect (/direct)",
                description = "Calls ssap://system.launcher/open straight into zero-buffer HD Canvas mirror.",
                priority = 98,
                requires = { v, caps -> CastCapToken.TRUST_WEBOS_REMOTE in caps && v.hasWebOsSsap },
                provides = setOf(CastCapToken.LG_WEBOS_READY),
                params = mapOf("lane" to "webos_direct"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 20,
                realizationRatio = 0.97
            ),
            CastRecipe(
                id = "TALK_WEBOS_SSAP_MSE",
                slot = CastSlot.TALK,
                packId = packId,
                title = "webOS SSAP -> Browser MSE (/cast)",
                description = "Calls ssap://system.launcher/open into hardened H.264 fMP4 MSE player.",
                priority = 88,
                requires = { v, caps -> CastCapToken.TRUST_WEBOS_REMOTE in caps && v.hasWebOsSsap },
                provides = setOf(CastCapToken.LG_WEBOS_READY),
                params = mapOf("lane" to "webos_mse"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 20,
                realizationRatio = 0.88
            )
        )

        CastSlot.VIDEO -> listOf(
            CastRecipe(
                id = "VIDEO_WEBOS_DIRECT_HD",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "HD Direct Push + Crisp Settle (WebP)",
                description = "1.28M px aspect-cropped motion + 140ms q=94 crisp settle frame on webOS browser.",
                priority = 98,
                requires = { _, caps -> CastCapToken.LG_WEBOS_READY in caps },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                conflictsWith = setOf("TALK_WEBOS_SSAP_MSE", "PACK_WEBOS_MSE"),
                params = mapOf("lane" to "webos_direct", "width" to "1504", "height" to "848", "fps" to "30"),
                weightPoints = 20,
                realizationRatio = 0.98
            ),
            CastRecipe(
                id = "VIDEO_WEBOS_MSE_720P30",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "720p30 5M Main (webOS MSE)",
                description = "1280x720@30 5 Mbps Main L3.1 H.264 fMP4 for LG webOS MSE.",
                priority = 88,
                requires = { v, caps -> CastCapToken.LG_WEBOS_READY in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_720P),
                conflictsWith = setOf("TALK_WEBOS_SSAP_DIRECT", "PACK_WEBOS_DIRECT"),
                params = mapOf("lane" to "webos_mse", "width" to "1280", "height" to "720", "fps" to "30", "bitrateBps" to "5000000", "iFrameSec" to "1", "bitrateMode" to "vbr", "profile" to "main"),
                weightPoints = 20,
                realizationRatio = 0.88
            )
        )

        CastSlot.PACK -> listOf(
            CastRecipe(
                id = "PACK_WEBOS_DIRECT",
                slot = CastSlot.PACK,
                packId = packId,
                title = "EntropicDirect v2 Canvas Push (WebP)",
                description = "Zero-buffer WebP/JPEG dirty-rect + HD settle frames straight into <canvas>.",
                priority = 98,
                requires = { _, caps -> CastCapToken.LG_WEBOS_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_DIRECT_FRAME_READY),
                conflictsWith = setOf("TALK_WEBOS_SSAP_MSE", "VIDEO_WEBOS_MSE_720P30"),
                params = mapOf("lane" to "webos_direct", "path" to "/direct"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.98
            ),
            CastRecipe(
                id = "PACK_WEBOS_MSE",
                slot = CastSlot.PACK,
                packId = packId,
                title = "Single-Frame fMP4 (webOS MSE)",
                description = "Hardened ISO BMFF moof+mdat fragments streamed over WebSocket.",
                priority = 88,
                requires = { _, caps -> CastCapToken.LG_WEBOS_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_FMP4_MSE_READY),
                conflictsWith = setOf("TALK_WEBOS_SSAP_DIRECT", "VIDEO_WEBOS_DIRECT_HD"),
                params = mapOf("lane" to "webos_mse", "path" to "/cast"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 15,
                realizationRatio = 0.88
            )
        )

        CastSlot.SEND -> listOf(
            CastRecipe(
                id = "SEND_WEBOS_DIRECT_WS",
                slot = CastSlot.SEND,
                packId = packId,
                title = "WebSocket Paint-ACK Push (webOS)",
                description = "1-2 frame Paint-ACK flow control with auto-WebP compression.",
                priority = 98,
                requires = { _, caps ->
                    CastCapToken.LG_WEBOS_READY in caps && CastCapToken.PACK_DIRECT_FRAME_READY in caps
                },
                provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                params = mapOf("queueDepth" to "2"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.97
            ),
            CastRecipe(
                id = "SEND_WEBOS_MSE_WS",
                slot = CastSlot.SEND,
                packId = packId,
                title = "WebSocket MSE Push (webOS)",
                description = "Binary fMP4 WebSocket push with 4-frame live-edge drop-to-IDR queue.",
                priority = 88,
                requires = { _, caps ->
                    CastCapToken.LG_WEBOS_READY in caps && CastCapToken.PACK_FMP4_MSE_READY in caps
                },
                provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                params = mapOf("queueDepth" to "4"),
                latencyClass = LatencyClass.LOW_LATENCY,
                weightPoints = 15,
                realizationRatio = 0.88
            )
        )

        CastSlot.SUSTAIN -> listOf(
            CastRecipe(
                id = "SUSTAIN_WEBOS_SSAP_CLOSE",
                slot = CastSlot.SUSTAIN,
                packId = packId,
                title = "WS Ping + ssap://system.launcher/close",
                description = "WebSocket keepalive with clean LG webOS browser close on exit.",
                priority = 96,
                requires = { _, caps -> CastCapToken.LG_WEBOS_READY in caps && CastCapToken.SEND_WS_LOW_LAT in caps },
                provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                params = mapOf("hbMs" to "2000"),
                weightPoints = 10,
                realizationRatio = 0.96
            )
        )

        else -> emptyList()
    }
}
