package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.stream.MuxProfile

/**
 * DLNA/UPnP AVTransport viewing-floor pack (~14-15s latency floor).
 * Preserves MuxProfile.MPEG_TS verbatim (1 h sized CBR stream, 1,799,999,984 B).
 */
object DlnaFloorPack : ReceiverPack {
    override val packId = "dlna_floor"
    override val label = "DLNA / UPnP Floor"

    override fun matches(vec: SinkVector): Boolean = vec.hasDlnaPort

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_DLNA_OPEN",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "Open DLNA AVTransport",
                description = "Unauthenticated UPnP MediaRenderer endpoint.",
                priority = 70,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasDlnaPort },
                provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_DLNA_OPEN),
                weightPoints = 10,
                realizationRatio = 0.80
            )
        )

        CastSlot.TALK -> listOf(
            CastRecipe(
                id = "TALK_UPNP_AVTRANSPORT",
                slot = CastSlot.TALK,
                packId = packId,
                title = "UPnP SetAVTransportURI + Play",
                description = "Starts playback via AVTransport SOAP controlURL.",
                priority = 60,
                requires = { v, caps -> CastCapToken.TRUST_DLNA_OPEN in caps && v.hasDlnaPort },
                provides = setOf(CastCapToken.UPNP_AVTRANSPORT_READY),
                params = mapOf("controlUrl" to vec.avTransportControlUrl),
                latencyClass = LatencyClass.VIEWING_FLOOR,
                weightPoints = 20,
                realizationRatio = 0.65
            )
        )

        CastSlot.VIDEO -> listOf(
            CastRecipe(
                id = "VIDEO_DLNA_720P30_3M_CBR",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "720p30 3M CBR (MPEG-TS)",
                description = "1280x720@30, 3 Mbps CBR, 1s IDR for sized TS viewing.",
                priority = 70,
                requires = { v, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_CBR_READY, CastCapToken.ENC_720P),
                params = mapOf("lane" to "ts"),
                weightPoints = 20,
                realizationRatio = 0.60
            ),
            CastRecipe(
                id = "VIDEO_DLNA_HLS_720P30",
                slot = CastSlot.VIDEO,
                packId = packId,
                title = "720p30 Live (HLS)",
                description = "1280x720@30 segmented H.264 stream for HLS viewing.",
                priority = 65,
                requires = { v, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && v.hasHwAvcEncoder },
                provides = setOf(CastCapToken.ENC_HLS_CBR_READY, CastCapToken.ENC_720P),
                params = mapOf("lane" to "hls"),
                weightPoints = 20,
                realizationRatio = 0.55
            )
        )

        CastSlot.PACK -> listOf(
            CastRecipe(
                id = "PACK_MPEGTS_SIZED_1H",
                slot = CastSlot.PACK,
                packId = packId,
                title = "Sized MPEG-TS (1h CBR)",
                description = "PID 0x1FFF null-padded 1,799,999,984 B MPEG-TS stream.",
                priority = 70,
                requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.ENC_CBR_READY in caps },
                provides = setOf(CastCapToken.PACK_TS_SIZED_READY),
                params = mapOf("lane" to "ts", "path" to MuxProfile.MPEG_TS.streamPath),
                muxProfile = MuxProfile.MPEG_TS,
                weightPoints = 15,
                realizationRatio = 0.60
            ),
            CastRecipe(
                id = "PACK_HLS_TS_LIVE",
                slot = CastSlot.PACK,
                packId = packId,
                title = "Live HLS Segments",
                description = "2s MPEG-TS segments with sliding live.m3u8 playlist.",
                priority = 65,
                requires = { _, caps -> CastCapToken.UPNP_AVTRANSPORT_READY in caps && CastCapToken.ENC_HLS_CBR_READY in caps },
                provides = setOf(CastCapToken.PACK_HLS_READY),
                params = mapOf("lane" to "hls", "path" to "/live.m3u8"),
                weightPoints = 15,
                realizationRatio = 0.55
            )
        )

        CastSlot.SEND -> listOf(
            CastRecipe(
                id = "SEND_HTTP_SIZED_CBR",
                slot = CastSlot.SEND,
                packId = packId,
                title = "HTTP Pull (Sized MPEG-TS)",
                description = "Receiver pulls /stream.ts with declared Content-Length.",
                priority = 70,
                requires = { _, caps -> CastCapToken.PACK_TS_SIZED_READY in caps },
                provides = setOf(CastCapToken.SEND_HTTP_PULL),
                latencyClass = LatencyClass.VIEWING_FLOOR,
                weightPoints = 15,
                realizationRatio = 0.55
            ),
            CastRecipe(
                id = "SEND_HTTP_HLS_SEGMENTS",
                slot = CastSlot.SEND,
                packId = packId,
                title = "HTTP Pull (HLS Playlist)",
                description = "Receiver polls /live.m3u8 and fetches segments.",
                priority = 65,
                requires = { _, caps -> CastCapToken.PACK_HLS_READY in caps },
                provides = setOf(CastCapToken.SEND_HTTP_PULL),
                latencyClass = LatencyClass.VIEWING_FLOOR,
                weightPoints = 15,
                realizationRatio = 0.50
            )
        )

        CastSlot.SUSTAIN -> listOf(
            CastRecipe(
                id = "SUSTAIN_DLNA_POLL_AND_STOP",
                slot = CastSlot.SUSTAIN,
                packId = packId,
                title = "AVTransport Poll + Fail-safe Stop",
                description = "Polls transport state and sends UPnP Stop on any exit.",
                priority = 70,
                requires = { _, caps -> CastCapToken.SEND_HTTP_PULL in caps },
                provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                params = mapOf("pollMs" to "1000"),
                weightPoints = 10,
                realizationRatio = 0.65
            )
        )

        else -> emptyList()
    }
}
