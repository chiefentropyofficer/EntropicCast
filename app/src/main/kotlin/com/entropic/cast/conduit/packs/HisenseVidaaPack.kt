package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector

/**
 * Hisense VIDAA OS (`:36669` MQTT/TLS) constructor pack for 2016–2026 Hisense Smart TVs.
 * Launches the stock VIDAA Browser directly to EntropicDirect v2 (`/direct`) for zero-lag mirroring.
 */
object HisenseVidaaPack : ReceiverPack {
    override val packId = "hisense_vidaa"
    override val label = "Hisense VIDAA Browser Mirror"

    override fun matches(vec: SinkVector): Boolean = vec.hasHisenseVidaa

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_VIDAA_MQTT",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "Hisense VIDAA Local MQTT (:36669)",
                description = "Standard local RemoteNow MQTT broker (TLS with plain-TCP fallback).",
                priority = 94,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasHisenseVidaa },
                provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_VIDAA_REMOTE),
                params = mapOf("authMode" to "vidaa_mqtt"),
                weightPoints = 10,
                realizationRatio = 0.94
            )
        )

        CastSlot.TALK -> listOf(
            CastRecipe(
                id = "TALK_VIDAA_MQTT_DIRECT",
                slot = CastSlot.TALK,
                packId = packId,
                title = "VIDAA MQTT -> EntropicDirect (/direct)",
                description = "Publishes launchapp(Browser) over :36669 straight to zero-lag HD Canvas mirror.",
                priority = 95,
                requires = { v, caps -> CastCapToken.TRUST_VIDAA_REMOTE in caps && v.hasHisenseVidaa },
                provides = setOf(CastCapToken.HISENSE_VIDAA_READY),
                params = mapOf("lane" to "vidaa_direct"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 20,
                realizationRatio = 0.94
            )
        )

        CastSlot.VIDEO -> listOf(
            CastRecipe(
                id = "VIDEO_VIDAA_DIRECT_HD",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "HD Direct Push + Crisp Settle (WebP/JPEG)",
                description = "1.28M px aspect-cropped motion + 140ms q=94 crisp settle frame on VIDAA browser.",
                priority = 95,
                requires = { _, caps -> CastCapToken.HISENSE_VIDAA_READY in caps },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                params = mapOf("lane" to "vidaa_direct", "width" to "1504", "height" to "848", "fps" to "30"),
                weightPoints = 20,
                realizationRatio = 0.95
            )
        )

        CastSlot.PACK -> listOf(
            CastRecipe(
                id = "PACK_VIDAA_DIRECT",
                slot = CastSlot.PACK,
                packId = packId,
                title = "EntropicDirect v2 Canvas Push",
                description = "Zero-buffer WebP/JPEG dirty-rect + HD settle frames directly into VIDAA browser.",
                priority = 95,
                requires = { _, caps -> CastCapToken.HISENSE_VIDAA_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_DIRECT_FRAME_READY),
                params = mapOf("lane" to "vidaa_direct", "path" to "/direct"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.95
            )
        )

        CastSlot.SEND -> listOf(
            CastRecipe(
                id = "SEND_VIDAA_WS_PUSH",
                slot = CastSlot.SEND,
                packId = packId,
                title = "WebSocket Paint-ACK Push (VIDAA)",
                description = "1-2 frame Paint-ACK flow control with auto-WebP compression.",
                priority = 95,
                requires = { _, caps -> CastCapToken.HISENSE_VIDAA_READY in caps && CastCapToken.PACK_DIRECT_FRAME_READY in caps },
                provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                params = mapOf("queueDepth" to "2"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.95
            )
        )

        CastSlot.SUSTAIN -> listOf(
            CastRecipe(
                id = "SUSTAIN_VIDAA_MQTT_EXIT",
                slot = CastSlot.SUSTAIN,
                packId = packId,
                title = "WS Ping + VIDAA KEY_EXIT",
                description = "WebSocket keepalive + clean MQTT KEY_EXIT teardown on Stop.",
                priority = 94,
                requires = { _, caps -> CastCapToken.HISENSE_VIDAA_READY in caps && CastCapToken.SEND_WS_LOW_LAT in caps },
                provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                params = mapOf("hbMs" to "2000"),
                weightPoints = 10,
                realizationRatio = 0.94
            )
        )

        else -> emptyList()
    }
}
