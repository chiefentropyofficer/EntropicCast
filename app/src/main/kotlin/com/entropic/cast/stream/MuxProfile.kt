package com.entropic.cast.stream

import java.util.Locale

/**
 * Finalized MPEG-TS streaming profile for EntropicCast.
 *
 * Field-proven on the Andowl Q-713 (2026-12-28 master log, S20261228-150134):
 * - The receiver's Android 4.1.1 DLNA player requires declared Content-Length
 *   plus DIDL size/duration attributes; without them (the removed TS-TIMED
 *   experiment) it looped 3,000 KB buffering cycles with 0 frames.
 * - With declared length and PID 0x1FFF null-packet CBR padding at 4 Mbps,
 *   the receiver probed the tail, reported duration, and rendered smoothly
 *   until EOF.
 * - Default duration is set to 1 hour (1,799,999,984 B @ 4 Mbps, exact
 *   multiple of 188 B, safely below 2^31 B) so playback no longer stops at 60 s.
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
    val exactRationalPacing: Boolean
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
    fun dlnaContentFeatures(): String =
        "DLNA.ORG_PN=AVC_TS_MP_HD_AAC_MULT5;DLNA.ORG_OP=$dlnaOrgOp;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01500000000000000000000000000000"

    /** UPnP DIDL-Lite protocolInfo attribute value. */
    fun didlProtocolInfo(): String =
        "http-get:*:video/mp2t:${dlnaContentFeatures()}"

    /** Extra DIDL `<res>` attributes (`size=... duration=...`). */
    fun didlResSizeAndDurationAttrs(): String {
        val len = declaredContentLengthBytes ?: return ""
        val h = declaredDurationSec / 3600
        val m = (declaredDurationSec % 3600) / 60
        val s = declaredDurationSec % 60
        val dur = String.format(Locale.US, "%d:%02d:%02d.000", h, m, s)
        return " size=\"$len\" duration=\"$dur\""
    }

    /** Wall-clock due time (ms) for video frame [frameIndex] anchored at [t0Ms]. */
    fun videoFrameDueMs(t0Ms: Long, frameIndex: Long, fps: Int): Long =
        if (exactRationalPacing) t0Ms + (1000L * frameIndex) / fps
        else t0Ms + frameIndex * (1000L / fps)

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

        /** Finalized sized MPEG-TS profile served at /stream.ts. */
        val MPEG_TS = MuxProfile(
            id = "MPEG-TS",
            modeKey = "ts",
            streamPath = "/stream.ts",
            declareLength = true,
            declaredDurationSec = DEFAULT_DURATION_SEC,
            fixedMuxRateBps = 4_000_000L, // 500 KB/s (above 3 Mbps video + AAC + TS overhead)
            dlnaOrgOp = "00",
            acceptRanges = "none",
            ptsLeadsPcrTicks = 0L,
            pcrOnEveryFrame = false,
            filterCodecConfig = false,
            exactRationalPacing = false
        )
    }
}
