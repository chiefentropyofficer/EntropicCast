package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.stream.RokuEcpLauncher

/**
 * Roku External Control Protocol (`:8060` HTTP REST) constructor pack for ALL 2015–2026
 * Roku TVs (TCL, Hisense, Sharp, Onn) and Roku streaming players.
 */
object RokuEcpPack : ReceiverPack {
    override val packId = "roku_ecp"
    override val label = "Roku ECP (:8060)"

    override fun matches(vec: SinkVector): Boolean = vec.hasRokuEcp

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> {
        val ch = RokuEcpLauncher.pickBestChannelId(vec.rokuMediaChannels)
        return when (slot) {
            CastSlot.TRUST -> listOf(
                CastRecipe(
                    id = "TRUST_ROKU_ECP_OPEN",
                    slot = CastSlot.TRUST,
                    packId = packId,
                    title = "Open Roku ECP (:8060)",
                    description = "Unauthenticated LAN Roku External Control Protocol REST API.",
                    priority = 84,
                    requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasRokuEcp },
                    provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_ROKU_ECP),
                    params = mapOf("authMode" to "roku_ecp"),
                    weightPoints = 10,
                    realizationRatio = 0.85
                )
            )

            CastSlot.TALK -> listOf(
                CastRecipe(
                    id = "TALK_ROKU_ECP_DEEPLINK",
                    slot = CastSlot.TALK,
                    packId = packId,
                    title = "Roku ECP Deeplink (ch $ch)",
                    description = "POST :8060/launch/$ch (Media Assistant / Mass TV / legacy Play on Roku).",
                    priority = 84,
                    requires = { v, caps -> CastCapToken.TRUST_ROKU_ECP in caps && v.hasRokuEcp },
                    provides = setOf(CastCapToken.ROKU_ECP_READY),
                    params = mapOf("lane" to "roku_ecp", "rokuChannel" to ch),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 20,
                    realizationRatio = 0.82
                )
            )

            CastSlot.VIDEO -> listOf(
                CastRecipe(
                    id = "VIDEO_ROKU_HLS_720P30",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "720p30 4M Main (Roku HLS)",
                    description = "1280x720@30 4 Mbps Main L3.1, 1s GOP, 0 B-frames for Roku Video node.",
                    priority = 84,
                    requires = { v, caps -> CastCapToken.ROKU_ECP_READY in caps && v.hasHwAvcEncoder },
                    provides = setOf(CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_720P),
                    params = mapOf(
                        "lane" to "roku_ecp",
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
                    id = "PACK_ROKU_HLS_1S",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "Live HLS (1s segs -> Roku)",
                    description = "1s MPEG-TS HLS segments with 2-segment quick start for Roku ECP.",
                    priority = 84,
                    requires = { _, caps -> CastCapToken.ROKU_ECP_READY in caps && CastCapToken.ENC_HLS_CBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_HLS_READY),
                    params = mapOf("lane" to "roku_ecp", "path" to "/live.m3u8", "hlsSegSec" to "1", "hlsStartSegs" to "2", "hlsWindowSize" to "4"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 15,
                    realizationRatio = 0.82
                )
            )

            CastSlot.SEND -> listOf(
                CastRecipe(
                    id = "SEND_ROKU_HTTP_HLS",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "HTTP Live Pull (Roku ECP)",
                    description = "Serves sliding /live.m3u8 + TS segments over local LAN HTTP.",
                    priority = 84,
                    requires = { _, caps -> CastCapToken.ROKU_ECP_READY in caps && CastCapToken.PACK_HLS_READY in caps },
                    provides = setOf(CastCapToken.SEND_HTTP_PULL),
                    params = mapOf("rangePolicy" to "200_IGNORE"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 15,
                    realizationRatio = 0.82
                )
            )

            CastSlot.SUSTAIN -> listOf(
                CastRecipe(
                    id = "SUSTAIN_ROKU_HOME_EXIT",
                    slot = CastSlot.SUSTAIN,
                    packId = packId,
                    title = "ECP /keypress/Home on Stop",
                    description = "Returns Roku cleanly to Home screen when cast stops.",
                    priority = 84,
                    requires = { _, caps -> CastCapToken.ROKU_ECP_READY in caps && CastCapToken.SEND_HTTP_PULL in caps },
                    provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                    params = mapOf("hbMs" to "2000"),
                    weightPoints = 10,
                    realizationRatio = 0.84
                )
            )

            else -> emptyList()
        }
    }
}
