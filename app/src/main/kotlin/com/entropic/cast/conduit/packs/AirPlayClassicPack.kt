package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.stream.AirPlayVideoProfile

/**
 * Classic unencrypted AirPlay mirroring pack (RTSP control -> TCP 7100, 128B header + AVCC).
 * Uses discovered AirPlay RTSP port (7000 or dynamic) and measured wire facts — zero model-name switches.
 */
object AirPlayClassicPack : ReceiverPack {
    override val packId = "airplay_classic"
    override val label = "AirPlay Classic Mirror"

    override fun matches(vec: SinkVector): Boolean = vec.hasAirPlayPorts

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_AIRPLAY_UNENCRYPTED",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "Unencrypted AirPlay",
                description = "AirPlay control & TCP 7100 open without FairPlay enforcement.",
                priority = 100,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasAirPlayPorts && !v.airPlayRequiresFairPlay },
                provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_AIRPLAY_CLEAR),
                params = mapOf("authMode" to "airplay_clear"),
                weightPoints = 10,
                realizationRatio = 1.0
            )
        )

        CastSlot.TALK -> listOf(
            CastRecipe(
                id = "TALK_RTSP_7000_THEN_7100",
                slot = CastSlot.TALK,
                packId = packId,
                title = "RTSP ${vec.effectiveAirPlayRtspPort} -> TCP 7100",
                description = "Mandatory RTSP handshake activating classic mirroring TCP 7100.",
                priority = 100,
                requires = { v, caps ->
                    CastCapToken.TRUST_AIRPLAY_CLEAR in caps &&
                        v.hasAirPlayPorts &&
                        !v.rtsp7000HardRefused
                },
                provides = setOf(CastCapToken.RTSP_7000_READY, CastCapToken.CLASSIC_7100_OPEN),
                params = mapOf(
                    "lane" to "airplay",
                    "rtspPort" to vec.effectiveAirPlayRtspPort.toString(),
                    "mirrorPort" to "7100"
                ),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 20,
                realizationRatio = 1.0
            )
        )

        CastSlot.VIDEO -> listOf(
            CastRecipe(
                id = "VIDEO_AIRPLAY_720P30_DEFAULT_4M_VBR",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = AirPlayVideoProfile.DEFAULT_720P.label,
                description = "Field-proven 1280x720@30, 4 Mbps VBR, 2s IDR, 100ms repeat.",
                priority = 100,
                requires = { v, caps -> CastCapToken.CLASSIC_7100_OPEN in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_720P),
                params = mapOf("videoProfile" to AirPlayVideoProfile.DEFAULT_720P.id),
                videoProfile = AirPlayVideoProfile.DEFAULT_720P,
                weightPoints = 20,
                realizationRatio = 1.0
            ),
            CastRecipe(
                id = "VIDEO_AIRPLAY_720P30_BASE_4M_VBR",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = AirPlayVideoProfile.BASELINE_720P.label,
                description = "Strict H.264 Baseline L3.1 fallback for older decoders.",
                priority = 88,
                requires = { v, caps -> CastCapToken.CLASSIC_7100_OPEN in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_720P, CastCapToken.ENC_BASELINE),
                params = mapOf("videoProfile" to AirPlayVideoProfile.BASELINE_720P.id),
                videoProfile = AirPlayVideoProfile.BASELINE_720P,
                weightPoints = 20,
                realizationRatio = 0.92
            ),
            CastRecipe(
                id = "VIDEO_AIRPLAY_1080P30_DEFAULT_6M_VBR",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = AirPlayVideoProfile.DEFAULT_1080P.label,
                description = "1920x1080@30, 6 Mbps VBR for receivers that tolerate 1080p.",
                priority = 78,
                requires = { v, caps ->
                    CastCapToken.CLASSIC_7100_OPEN in caps &&
                        v.hasHwAvcEncoder &&
                        v.encoderMaxWidth >= 1920 &&
                        v.encoderMaxHeight >= 1080
                },
                provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                params = mapOf("videoProfile" to AirPlayVideoProfile.DEFAULT_1080P.id),
                videoProfile = AirPlayVideoProfile.DEFAULT_1080P,
                weightPoints = 20,
                realizationRatio = 0.95
            )
        )

        CastSlot.PACK -> listOf(
            CastRecipe(
                id = "PACK_AIRPLAY_128_AVCC_BOOTUS",
                slot = CastSlot.PACK,
                packId = packId,
                title = "AirPlay 128B AVCC (bootUs)",
                description = "128-byte LE header + AVCC NALs with boot-time us timestamps.",
                priority = 100,
                requires = { _, caps -> CastCapToken.CLASSIC_7100_OPEN in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_AVCC_READY),
                params = mapOf("tsMode" to "bootUs", "framing" to "airplay_128_avcc"),
                useQ3232Timestamps = false,
                weightPoints = 15,
                realizationRatio = 1.0
            ),
            CastRecipe(
                id = "PACK_AIRPLAY_128_AVCC_Q3232",
                slot = CastSlot.PACK,
                packId = packId,
                title = "AirPlay 128B AVCC (q3232)",
                description = "128-byte LE header + AVCC NALs with NTP 32.32 fixed-point timestamps.",
                priority = 85,
                requires = { _, caps -> CastCapToken.CLASSIC_7100_OPEN in caps && CastCapToken.ENC_VBR_READY in caps },
                provides = setOf(CastCapToken.PACK_AVCC_READY),
                params = mapOf("tsMode" to "q3232", "framing" to "airplay_128_avcc"),
                useQ3232Timestamps = true,
                weightPoints = 15,
                realizationRatio = 0.95
            )
        )

        CastSlot.SEND -> listOf(
            CastRecipe(
                id = "SEND_TCP7100_BOUNDED_DROP_IDR",
                slot = CastSlot.SEND,
                packId = packId,
                title = "TCP 7100 Bounded Writer (Drop-to-IDR)",
                description = "Dedicated TX thread with 2-frame drop-to-IDR queue and pooled slabs (D5/D6).",
                priority = 100,
                requires = { _, caps -> CastCapToken.CLASSIC_7100_OPEN in caps && CastCapToken.PACK_AVCC_READY in caps },
                provides = setOf(CastCapToken.SEND_LIVE_MIRROR),
                params = mapOf("queueDepth" to "2", "poolEnabled" to "true"),
                latencyClass = LatencyClass.REALTIME_MIRROR,
                weightPoints = 15,
                realizationRatio = 1.0
            )
        )

        CastSlot.SUSTAIN -> listOf(
            CastRecipe(
                id = "SUSTAIN_AIRPLAY_HB1S_RTSP3S_ABORT",
                slot = CastSlot.SUSTAIN,
                packId = packId,
                title = "HB 1s + RTSP 3s + Ordered Abort",
                description = "1 Hz heartbeat, 3 s keepalive, closes 7100 before TEARDOWN on stop.",
                priority = 100,
                requires = { _, caps -> CastCapToken.CLASSIC_7100_OPEN in caps && CastCapToken.SEND_LIVE_MIRROR in caps },
                provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                params = mapOf("hbMs" to "1000", "keepAliveMs" to "3000", "teardownAfter7100" to "true"),
                weightPoints = 10,
                realizationRatio = 1.0
            )
        )

        else -> emptyList()
    }
}
