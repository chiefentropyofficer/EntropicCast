package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.stream.MuxProfile

/**
 * DLNA / UPnP AVTransport constructor pack with distinct real wire strategies:
 *  - Endless Live MPEG-TS (modern strict TVs / Cling / Samsung UPnP, ~2-5s)
 *  - Fast Live HLS (1s segments, 2-seg start, ~3-5s)
 *  - Sized 1h CBR MPEG-TS (legacy Intel MicroStack / Android 4.x — preserves MuxProfile.MPEG_TS verbatim)
 *  - Cushioned Live HLS (2s segments, 6-seg start — ultra-safe compatibility floor)
 *  - Baseline & 540p strict-decoder VIDEO fallbacks + Stop-before-SetURI TALK constructor.
 */
object DlnaFloorPack : ReceiverPack {
    override val packId = "dlna_floor"
    override val label = "DLNA / UPnP AVTransport"

    override fun matches(vec: SinkVector): Boolean = vec.hasDlnaPort

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> {
        val preferLiveTs = vec.prefersEndlessLiveTs
        val liveTsPrio = if (preferLiveTs) 82 else 62
        val sizedTsPrio = if (preferLiveTs) 60 else 80
        val fastHlsPrio = if (preferLiveTs) 76 else 50
        val cushionHlsPrio = if (preferLiveTs) 56 else 72

        return when (slot) {
            CastSlot.TRUST -> listOf(
                CastRecipe(
                    id = "TRUST_DLNA_OPEN",
                    slot = CastSlot.TRUST,
                    packId = packId,
                    title = "Open DLNA AVTransport",
                    description = "Unauthenticated UPnP MediaRenderer endpoint.",
                    priority = 75,
                    requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasDlnaPort },
                    provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_DLNA_OPEN),
                    params = mapOf("authMode" to "dlna_open"),
                    weightPoints = 10,
                    realizationRatio = 0.85
                )
            )

            CastSlot.TALK -> listOf(
                CastRecipe(
                    id = "TALK_UPNP_AVTRANSPORT",
                    slot = CastSlot.TALK,
                    packId = packId,
                    title = "UPnP SetAVTransportURI + Play",
                    description = "Direct AVTransport SOAP controlURL activation.",
                    priority = 72,
                    requires = { v, caps -> CastCapToken.TRUST_DLNA_OPEN in caps && v.hasDlnaPort },
                    provides = setOf(CastCapToken.UPNP_AVTRANSPORT_READY),
                    params = mapOf("controlUrl" to vec.avTransportControlUrl, "stopFirst" to "false"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 20,
                    realizationRatio = 0.78
                ),
                CastRecipe(
                    id = "TALK_UPNP_AVT_STOP_FIRST",
                    slot = CastSlot.TALK,
                    packId = packId,
                    title = "UPnP Stop -> SetURI -> Play",
                    description = "Sends Stop before SetAVTransportURI to clear UPnP 701 busy transitions.",
                    priority = 64,
                    requires = { v, caps -> CastCapToken.TRUST_DLNA_OPEN in caps && v.hasDlnaPort },
                    provides = setOf(CastCapToken.UPNP_AVTRANSPORT_READY),
                    params = mapOf("controlUrl" to vec.avTransportControlUrl, "stopFirst" to "true"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 20,
                    realizationRatio = 0.74
                )
            )

            CastSlot.VIDEO -> listOf(
                CastRecipe(
                    id = "VIDEO_DLNA_1080P30_8M_HIGH",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "1080p30 8M High (Crisp)",
                    description = "Native 1920x1080@30, 8 Mbps High L4.1, 0 B-frames, QP-capped for sharp text.",
                    priority = 88,
                    requires = { v, caps ->
                        CastCapToken.UPNP_AVTRANSPORT_READY in caps &&
                            v.hasHwAvcEncoder &&
                            !v.hasLegacyMicroStack &&
                            v.encoderMaxWidth >= 1920 &&
                            v.encoderMaxHeight >= 1080
                    },
                    provides = setOf(CastCapToken.ENC_CBR_READY, CastCapToken.ENC_1080P),
                    params = mapOf(
                        "lane" to "ts",
                        "width" to "1920",
                        "height" to "1080",
                        "fps" to "30",
                        "bitrateBps" to "8000000",
                        "iFrameSec" to "1",
                        "bitrateMode" to "vbr",
                        "profile" to "high"
                    ),
                    weightPoints = 20,
                    realizationRatio = 0.90
                ),
                CastRecipe(
                    id = "VIDEO_DLNA_HLS_1080P30_8M_HIGH",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "1080p30 8M High HLS",
                    description = "Native 1920x1080@30, 8 Mbps High L4.1, 0 B-frames, QP-capped segmented live HLS.",
                    priority = 84,
                    requires = { v, caps ->
                        CastCapToken.UPNP_AVTRANSPORT_READY in caps &&
                            v.hasHwAvcEncoder &&
                            !v.hasLegacyMicroStack &&
                            v.encoderMaxWidth >= 1920 &&
                            v.encoderMaxHeight >= 1080
                    },
                    provides = setOf(CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_1080P),
                    params = mapOf(
                        "lane" to "hls",
                        "width" to "1920",
                        "height" to "1080",
                        "fps" to "30",
                        "bitrateBps" to "8000000",
                        "iFrameSec" to "1",
                        "bitrateMode" to "vbr",
                        "profile" to "high"
                    ),
                    weightPoints = 20,
                    realizationRatio = 0.86
                ),
                CastRecipe(
                    id = "VIDEO_DLNA_720P30_3M_CBR",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "720p30 5M High (Compat)",
                    description = "1280x720@30, 5 Mbps High (capped 3M CBR Main on sized TS), 0 B-frames.",
                    priority = 76,
                    requires = { v, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && v.hasHwAvcEncoder },
                    provides = setOf(CastCapToken.ENC_CBR_READY, CastCapToken.ENC_720P),
                    params = mapOf(
                        "lane" to "ts",
                        "width" to "1280",
                        "height" to "720",
                        "fps" to "30",
                        "bitrateBps" to "5000000",
                        "iFrameSec" to "1",
                        "bitrateMode" to "vbr",
                        "profile" to "high"
                    ),
                    weightPoints = 20,
                    realizationRatio = 0.80
                ),
                CastRecipe(
                    id = "VIDEO_DLNA_HLS_720P30",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "720p30 5M HLS (Compat)",
                    description = "1280x720@30 5 Mbps High segmented H.264 stream (0 B-frames) for live HLS.",
                    priority = 72,
                    requires = { v, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && v.hasHwAvcEncoder },
                    provides = setOf(CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_720P),
                    params = mapOf(
                        "lane" to "hls",
                        "width" to "1280",
                        "height" to "720",
                        "fps" to "30",
                        "bitrateBps" to "5000000",
                        "iFrameSec" to "1",
                        "bitrateMode" to "vbr",
                        "profile" to "high"
                    ),
                    weightPoints = 20,
                    realizationRatio = 0.76
                ),
                CastRecipe(
                    id = "VIDEO_DLNA_720P30_BASE_2M_CBR",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "720p30 Baseline 2M",
                    description = "Strict H.264 Baseline L3.1 at 2 Mbps for picky TV hardware decoders.",
                    priority = 60,
                    requires = { v, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && v.hasHwAvcEncoder },
                    provides = setOf(CastCapToken.ENC_CBR_READY, CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_720P, CastCapToken.ENC_BASELINE),
                    params = mapOf(
                        "lane" to "ts",
                        "width" to "1280",
                        "height" to "720",
                        "fps" to "30",
                        "bitrateBps" to "2000000",
                        "iFrameSec" to "1",
                        "bitrateMode" to "cbr",
                        "profile" to "baseline"
                    ),
                    weightPoints = 20,
                    realizationRatio = 0.70
                ),
                CastRecipe(
                    id = "VIDEO_DLNA_540P30_BASE_1500K_CBR",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "540p30 Baseline 1.5M",
                    description = "Low-bandwidth 960x540 Baseline L3.1 recovery floor.",
                    priority = 50,
                    requires = { v, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && v.hasHwAvcEncoder },
                    provides = setOf(CastCapToken.ENC_CBR_READY, CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_540P, CastCapToken.ENC_BASELINE),
                    params = mapOf(
                        "lane" to "ts",
                        "width" to "960",
                        "height" to "540",
                        "fps" to "30",
                        "bitrateBps" to "1500000",
                        "iFrameSec" to "1",
                        "bitrateMode" to "cbr",
                        "profile" to "baseline"
                    ),
                    weightPoints = 20,
                    realizationRatio = 0.60
                )
            )

            CastSlot.PACK -> listOf(
                CastRecipe(
                    id = "PACK_RTSP_RTP_H264",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "Realtime RTSP/RTP H.264 (~200ms)",
                    description = "RFC 6184 RTP/H.264 live stream (UDP + TCP Interleaved) bypassing HTTP prebuffering.",
                    priority = 92,
                    requires = { v, caps -> !v.hasLegacyMicroStack && CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.ENC_CBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_RTSP_H264_READY),
                    params = mapOf("lane" to "dlna_rtsp", "path" to "/live"),
                    latencyClass = LatencyClass.REALTIME_MIRROR,
                    weightPoints = 15,
                    realizationRatio = 0.92
                ),
                CastRecipe(
                    id = "PACK_MPEGTS_LIVE_ENDLESS",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "Endless Live MPEG-TS",
                    description = "No Content-Length, no DLNA.ORG_PN, OP=00 FLAGS=0170 for modern strict TVs.",
                    priority = liveTsPrio,
                    requires = { v, caps -> !v.hasLegacyMicroStack && CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.ENC_CBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_TS_LIVE_READY),
                    params = mapOf("lane" to "ts_live", "path" to MuxProfile.MPEG_TS_LIVE.streamPath),
                    muxProfile = MuxProfile.MPEG_TS_LIVE,
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 15,
                    realizationRatio = 0.82
                ),
                CastRecipe(
                    id = "PACK_HLS_FAST_1S",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "Fast Live HLS (1s segs)",
                    description = "1s MPEG-TS segments with 2-segment quick live start and 3-segment sliding window.",
                    priority = fastHlsPrio,
                    requires = { v, caps -> !v.hasLegacyMicroStack && CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.ENC_HLS_CBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_HLS_READY),
                    params = mapOf("lane" to "hls", "path" to "/live.m3u8", "hlsSegSec" to "1", "hlsStartSegs" to "2", "hlsWindowSize" to "3"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 15,
                    realizationRatio = 0.78
                ),
                CastRecipe(
                    id = "PACK_MPEGTS_SIZED_1H",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "Sized MPEG-TS (1h CBR)",
                    description = "Field-proven PID 0x1FFF null-padded 1,799,999,984 B TS for legacy MicroStack.",
                    priority = sizedTsPrio,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.ENC_CBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_TS_SIZED_READY),
                    params = mapOf("lane" to "ts", "path" to MuxProfile.MPEG_TS.streamPath),
                    muxProfile = MuxProfile.MPEG_TS,
                    latencyClass = LatencyClass.VIEWING_FLOOR,
                    weightPoints = 15,
                    realizationRatio = 0.65
                ),
                CastRecipe(
                    id = "PACK_HLS_CUSHION_2S",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "Cushioned Live HLS (2s segs)",
                    description = "2s segments with 4-segment start cushion and 6-segment (12s) sliding window for older HLS players.",
                    priority = cushionHlsPrio,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.ENC_HLS_CBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_HLS_READY),
                    params = mapOf("lane" to "hls", "path" to "/live.m3u8", "hlsSegSec" to "2", "hlsStartSegs" to "4", "hlsWindowSize" to "6"),
                    latencyClass = LatencyClass.VIEWING_FLOOR,
                    weightPoints = 15,
                    realizationRatio = 0.60
                )
            )

            CastSlot.SEND -> listOf(
                CastRecipe(
                    id = "SEND_RTSP_RTP_LIVE",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "RTSP 1.0 + RTP/H.264 Push (:8554)",
                    description = "Serves rtsp://<phone>:8554/live over UDP or TCP Interleaved with immediate IDR on PLAY.",
                    priority = 92,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.PACK_RTSP_H264_READY in caps },
                    provides = setOf(CastCapToken.SEND_RTSP_RTP, CastCapToken.SEND_HTTP_PULL),
                    params = mapOf("rangePolicy" to "200_IGNORE"),
                    latencyClass = LatencyClass.REALTIME_MIRROR,
                    weightPoints = 15,
                    realizationRatio = 0.92
                ),
                CastRecipe(
                    id = "SEND_HTTP_LIVE_416",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "HTTP Live (416 on tail Range)",
                    description = "Streams /live.ts endlessly and returns 416 for non-zero Range seeks.",
                    priority = 80,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.PACK_TS_LIVE_READY in caps },
                    provides = setOf(CastCapToken.SEND_HTTP_LIVE, CastCapToken.SEND_HTTP_PULL),
                    params = mapOf("rangePolicy" to "416_NONZERO"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 15,
                    realizationRatio = 0.80
                ),
                CastRecipe(
                    id = "SEND_HTTP_LIVE_200",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "HTTP Live (200 ignore Range)",
                    description = "Streams /live.ts from live IDR as 200 OK even if TV sends Range.",
                    priority = 66,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.PACK_TS_LIVE_READY in caps },
                    provides = setOf(CastCapToken.SEND_HTTP_LIVE, CastCapToken.SEND_HTTP_PULL),
                    params = mapOf("rangePolicy" to "200_IGNORE"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 15,
                    realizationRatio = 0.72
                ),
                CastRecipe(
                    id = "SEND_HTTP_SIZED_CBR",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "HTTP Sized CBR (416 tail guard)",
                    description = "Serves /stream.ts with declared Content-Length and 416 tail seek guard.",
                    priority = 70,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.PACK_TS_SIZED_READY in caps },
                    provides = setOf(CastCapToken.SEND_HTTP_PULL),
                    params = mapOf("rangePolicy" to "416_NONZERO"),
                    latencyClass = LatencyClass.VIEWING_FLOOR,
                    weightPoints = 15,
                    realizationRatio = 0.65
                ),
                CastRecipe(
                    id = "SEND_HTTP_HLS_SEGMENTS",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "HTTP Pull (HLS Playlist)",
                    description = "Serves sliding /live.m3u8 playlist and MPEG-TS segments.",
                    priority = 72,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.PACK_HLS_READY in caps },
                    provides = setOf(CastCapToken.SEND_HTTP_PULL),
                    params = mapOf("rangePolicy" to "416_NONZERO"),
                    latencyClass = LatencyClass.LOW_LATENCY,
                    weightPoints = 15,
                    realizationRatio = 0.72
                )
            )

            CastSlot.SUSTAIN -> listOf(
                CastRecipe(
                    id = "SUSTAIN_DLNA_POLL_AND_STOP",
                    slot = CastSlot.SUSTAIN,
                    packId = packId,
                    title = "AVTransport 1s Poll + Fail-safe Stop",
                    description = "Polls AVTransport every 1s (no buggy GENA) and sends UPnP Stop on exit.",
                    priority = 78,
                    requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.SEND_HTTP_PULL in caps },
                    provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                    params = mapOf("pollMs" to "1000", "useGena" to "false"),
                    weightPoints = 10,
                    realizationRatio = 0.78
                )
            )

            else -> emptyList()
        }
    }
}
