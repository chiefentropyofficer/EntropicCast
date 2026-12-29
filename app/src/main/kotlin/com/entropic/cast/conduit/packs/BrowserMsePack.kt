package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector

/**
 * Zero-install low-latency Browser Mirror pack for Samsung Tizen TVs (Batch 2).
 *
 * Launches Tizen's stock `org.tizen.browser` via Samsung's official user-approved LAN remote
 * WebSocket (`:8002` WSS / `:8001` WS) directly to `http://<phone-ip>:8088/cast`, streaming
 * native 1080p High-Profile H.264 single-frame fMP4 fragments over WebSocket into W3C MSE.
 * Bypasses Tizen's hardcoded ~4.4 s DLNA AVPlay buffer floor (~150-350 ms glass-to-glass).
 */
object BrowserMsePack : ReceiverPack {
    override val packId = "tizen_browser_mse"
    override val label = "Tizen Browser Mirror (Low-Lat MSE)"

    override fun matches(vec: SinkVector): Boolean = vec.hasTizenRemote

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_TIZEN_REMOTE",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "Tizen LAN Remote (Allow once)",
                description = "Samsung TV remote control channel (:8002 WSS / :8001 WS) with cached pairing token.",
                priority = 96,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasTizenRemote },
                provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_TIZEN_REMOTE),
                params = mapOf("authMode" to "tizen_remote_allow"),
                weightPoints = 10,
                realizationRatio = 0.95
            )
        )

        CastSlot.TALK -> listOf(
            CastRecipe(
                id = "TALK_TIZEN_WSS_BROWSER",
                slot = CastSlot.TALK,
                packId = packId,
                title = "Tizen WSS -> Browser (/cast)",
                description = "Launches org.tizen.browser directly to local HTTP/WS fMP4 mirror page.",
                priority = 96,
                requires = { v, caps -> CastCapToken.TRUST_TIZEN_REMOTE in caps && v.hasTizenRemote },
                provides = setOf(CastCapToken.TIZEN_BROWSER_READY),
                params = mapOf("lane" to "tizen_mse"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 20,
                realizationRatio = 0.95
            )
        )

        CastSlot.VIDEO -> listOf(
            CastRecipe(
                id = "VIDEO_MSE_1080P30_8M_HIGH",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "1080p30 8M High (Low-Lat)",
                description = "Native 1920x1080@30, 8 Mbps High L4.1, 0 B-frames, QP-capped for razor-sharp UI.",
                priority = 96,
                requires = { v, caps ->
                    CastCapToken.TIZEN_BROWSER_READY in caps &&
                        v.hasHwAvcEncoder &&
                        v.encoderMaxWidth >= 1920 &&
                        v.encoderMaxHeight >= 1080
                },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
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
                realizationRatio = 0.98
            ),
            CastRecipe(
                id = "VIDEO_MSE_720P30_5M_HIGH",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "720p30 5M High (Compat)",
                description = "1280x720@30, 5 Mbps High L3.1, 0 B-frames fallback for MSE browser decoders.",
                priority = 84,
                requires = { v, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_720P),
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
                realizationRatio = 0.90
            )
        )

        CastSlot.PACK -> listOf(
            CastRecipe(
                id = "PACK_FMP4_WS_MSE",
                slot = CastSlot.PACK,
                packId = packId,
                title = "Single-Frame fMP4 (W3C MSE)",
                description = "Gapless ISO BMFF moof+mdat fragments streamed straight to Chromium SourceBuffer.",
                priority = 96,
                requires = { _, caps -> CastCapToken.TIZEN_BROWSER_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_FMP4_MSE_READY),
                params = mapOf("lane" to "tizen_mse", "path" to "/cast"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.95
            )
        )

        CastSlot.SEND -> listOf(
            CastRecipe(
                id = "SEND_WS_MSE_LOW_LAT",
                slot = CastSlot.SEND,
                packId = packId,
                title = "WebSocket Push (Drop-to-IDR)",
                description = "RFC 6455 binary WebSocket with 4-frame live-edge drop-to-IDR queue.",
                priority = 96,
                requires = { _, caps -> CastCapToken.PACK_FMP4_MSE_READY in caps },
                provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                params = mapOf("queueDepth" to "4"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 0.95
            )
        )

        CastSlot.SUSTAIN -> listOf(
            CastRecipe(
                id = "SUSTAIN_TIZEN_WS_EXIT",
                slot = CastSlot.SUSTAIN,
                packId = packId,
                title = "WS Ping/Pong + Clean KEY_EXIT",
                description = "Live-edge MSE chaser with clean Tizen KEY_EXIT browser teardown on Stop.",
                priority = 96,
                requires = { _, caps -> CastCapToken.SEND_WS_LOW_LAT in caps },
                provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                params = mapOf("hbMs" to "2000"),
                weightPoints = 10,
                realizationRatio = 0.95
            )
        )

        else -> emptyList()
    }
}
