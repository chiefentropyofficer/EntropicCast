package com.entropic.cast.stream

import java.util.Locale

/**
 * Parameterized MPEG-TS streaming profiles for EntropicCast.
 *
 * - [MPEG_TS] preserves the field-proven Andowl Q-713 baseline verbatim
 *   (1,799,999,984 B declared length @ 4 Mbps null-padded CBR on /stream.ts).
 * - [MPEG_TS_LIVE] serves modern strict TVs / Cling / Samsung UPnP renderers
 *   with an endless, non-seekable live transport stream on /live.ts (no Content-Length,
 *   no DIDL size/duration, no DLNA.ORG_PN, DLNA.ORG_FLAGS=0170...).
 */
data class MuxProfile(
    val id: String,
    val modeKey: String,
    val streamPath: String,
    val declareLength: Boolean,
    val declaredDurationSec: Int,
    val fixedMuxRateBps: Long,
    val dlnaOrgOp: String,
    val acceptRanges: String,
    val ptsLeadsPcrTicks: Long,
    val pcrOnEveryFrame: Boolean,
    val filterCodecConfig: Boolean,
    val exactRationalPacing: Boolean,
    val omitDlnaOrgPn: Boolean = false,
    val dlnaOrgFlags: String = "01500000000000000000000000000000",
    val mimeType: String = "video/mp2t"
) {
    /** Fixed mux rate in bytes/sec (0 if not CBR-padded). */
    val fixedMuxRateBytesPerSec: Long
        get() = if (declareLength && fixedMuxRateBps > 0L) fixedMuxRateBps / 8L else 0L

    /**
     * Exact Content-Length: fixed mux rate * duration, rounded down to a
     * multiple of 188 bytes and capped strictly below 2^31 bytes.
     */
    val declaredContentLengthBytes: Long?
        get() {
            if (!declareLength) return null
            val maxSigned32Ts = (Int.MAX_VALUE.toLong() / TS_PACKET_SIZE) * TS_PACKET_SIZE
            val raw = (fixedMuxRateBytesPerSec * declaredDurationSec).coerceAtMost(maxSigned32Ts)
            return (raw / TS_PACKET_SIZE) * TS_PACKET_SIZE
        }

    /** DLNA protocolInfo string matching HTTP contentFeatures.dlna.org exactly. */
    fun dlnaContentFeatures(): String = if (omitDlnaOrgPn) {
        "DLNA.ORG_OP=$dlnaOrgOp;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=$dlnaOrgFlags"
    } else {
        "DLNA.ORG_PN=AVC_TS_MP_HD_AAC_MULT5;DLNA.ORG_OP=$dlnaOrgOp;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=$dlnaOrgFlags"
    }

    /** UPnP DIDL-Lite protocolInfo attribute value. */
    fun didlProtocolInfo(): String =
        "http-get:*:$mimeType:${dlnaContentFeatures()}"

    /** Extra DIDL `<res>` attributes (`size=... duration=...`). */
    fun didlResSizeAndDurationAttrs(): String {
        val len = declaredContentLengthBytes ?: return ""
        val h = declaredDurationSec / 3600
        val m = (declaredDurationSec % 3600) / 60
        val s = declaredDurationSec % 60
        val dur = String.format(Locale.US, "%d:%02d:%02d.000", h, m, s)
        return " size=\"$len\" duration=\"$dur\""
    }

    /**
     * Wall-clock due time (ms) for video frame [frameIndex] anchored at [t0Ms].
     *
     * ALWAYS exact-rational: `(1000 * frameIndex) / fps`. Integer-dividing the frame period
     * first (`1000 / fps`, e.g. 33 ms at 30 fps) produced frames at 30.303 fps while the muxer
     * stamps a fixed `90000 / fps` tick step (a 30.000 fps timeline) — a ~1% video-vs-audio
     * PTS clock skew (0.6 s A/V drift per minute in the sized-TS pattern mode), since audio
     * pacing is exact-rational by construction. Never reintroduce the lossy form.
     */
    fun videoFrameDueMs(t0Ms: Long, frameIndex: Long, fps: Int): Long =
        t0Ms + (1000L * frameIndex) / fps

    /** Target cumulative byte count after [elapsedMs] for null-packet CBR padding. */
    fun targetBytesForElapsedMs(elapsedMs: Long): Long {
        if (!declareLength || fixedMuxRateBytesPerSec <= 0L) return 0L
        val maxLen = declaredContentLengthBytes ?: Long.MAX_VALUE
        val raw = (fixedMuxRateBytesPerSec * elapsedMs.coerceAtLeast(0L)) / 1000L
        return ((raw / TS_PACKET_SIZE) * TS_PACKET_SIZE).coerceAtMost(maxLen)
    }

    companion object {
        const val TS_PACKET_SIZE = 188L
        const val PID_NULL = 0x1FFF
        const val DEFAULT_DURATION_SEC = 3600 // 1 hour (1,799,999,984 B @ 4 Mbps < 2^31 B)

        /** Field-proven sized MPEG-TS profile served at /stream.ts (Andowl Q-713 baseline — DO NOT MUTATE). */
        val MPEG_TS = MuxProfile(
            id = "MPEG-TS",
            modeKey = "ts",
            streamPath = "/stream.ts",
            declareLength = true,
            declaredDurationSec = DEFAULT_DURATION_SEC,
            fixedMuxRateBps = 4_000_000L,
            dlnaOrgOp = "00",
            acceptRanges = "none",
            ptsLeadsPcrTicks = 0L,
            pcrOnEveryFrame = false,
            filterCodecConfig = false,
            exactRationalPacing = false,
            omitDlnaOrgPn = false,
            dlnaOrgFlags = "01500000000000000000000000000000"
        )

        /** Endless live MPEG-TS profile for modern strict TVs / Cling / Samsung UPnP renderers. */
        val MPEG_TS_LIVE = MuxProfile(
            id = "MPEG-TS-LIVE",
            modeKey = "ts_live",
            streamPath = "/live.ts",
            declareLength = false,
            declaredDurationSec = 0,
            fixedMuxRateBps = 0L,
            dlnaOrgOp = "00",
            acceptRanges = "none",
            ptsLeadsPcrTicks = 0L,
            pcrOnEveryFrame = true,
            filterCodecConfig = true,
            exactRationalPacing = true,
            omitDlnaOrgPn = true,
            dlnaOrgFlags = "01700000000000000000000000000000"
        )
    }
}
