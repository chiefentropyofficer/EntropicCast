package com.entropic.cast.stream

import java.util.Locale

/**
 * Encapsulates the behavioral differences between the two experimental MPEG-TS
 * implementations required by EntropicCast Spec v5 Section 9:
 *
 * - [TS_SIZED]: declares Content-Length, DIDL size and duration on the fly;
 *   pads to a fixed mux rate with null packets (PID 0x1FFF) so total length
 *   is an exact multiple of 188 bytes and below 2^31 bytes. Uses existing muxer
 *   timing (PCR == PTS on keyframes only).
 * - [TS_TIMED]: omits Content-Length as today, keeps DLNA.ORG_OP agreeing
 *   between DIDL and HTTP, offsets both video and audio PTS ahead of PCR by
 *   700 ms (63,000 ticks @ 90 kHz), emits PCR on every video frame, skips
 *   BUFFER_FLAG_CODEC_CONFIG buffers, and paces frames with exact rational math
 *   (1000 * n / 30 ms).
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
     * Exact Content-Length for [TS_SIZED]: fixed mux rate * duration, rounded
     * down to a multiple of 188 bytes and capped strictly below 2^31 bytes.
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

    /** Extra DIDL `<res>` attributes (`size=... duration=...`) when length is declared. */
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
     * When [exactRationalPacing] is enabled, computes `1000 * n / fps` without
     * integer-truncating the frame period first (`33` ms vs `33.333...` ms).
     */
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
        const val PTS_LEAD_700MS_TICKS = 63_000L // 0.7 s * 90,000 Hz

        val TS_SIZED = MuxProfile(
            id = "TS-SIZED",
            modeKey = "ts-sized",
            streamPath = "/stream-sized.ts",
            declareLength = true,
            declaredDurationSec = 60,
            fixedMuxRateBps = 4_000_000L, // 500 KB/s (above 3 Mbps video + AAC + TS overhead)
            dlnaOrgOp = "00",
            acceptRanges = "none",
            ptsLeadsPcrTicks = 0L,
            pcrOnEveryFrame = false,
            filterCodecConfig = false,
            exactRationalPacing = false
        )

        val TS_TIMED = MuxProfile(
            id = "TS-TIMED",
            modeKey = "ts-timed",
            streamPath = "/stream-timed.ts",
            declareLength = false,
            declaredDurationSec = 0,
            fixedMuxRateBps = 0L,
            dlnaOrgOp = "00",
            acceptRanges = "none",
            ptsLeadsPcrTicks = PTS_LEAD_700MS_TICKS,
            pcrOnEveryFrame = true,
            filterCodecConfig = true,
            exactRationalPacing = true
        )

        fun fromModeKey(modeKey: String): MuxProfile = when (modeKey) {
            TS_SIZED.modeKey -> TS_SIZED
            TS_TIMED.modeKey -> TS_TIMED
            else -> TS_TIMED
        }

        fun fromRequestLine(reqLine: String): MuxProfile = when {
            reqLine.contains(TS_SIZED.streamPath) -> TS_SIZED
            reqLine.contains(TS_TIMED.streamPath) -> TS_TIMED
            else -> TS_TIMED
        }
    }
}
