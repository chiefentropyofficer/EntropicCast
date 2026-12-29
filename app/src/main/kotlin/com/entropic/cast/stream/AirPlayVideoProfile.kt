package com.entropic.cast.stream

import android.media.MediaCodecInfo

/**
 * Parameterized AirPlay H.264 encoder recipe (D8).
 * [DEFAULT_720P] preserves the field-proven Andowl Q-713 baseline verbatim.
 */
data class AirPlayVideoProfile(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val iFrameIntervalSec: Int,
    val bitrateMode: Int,
    val repeatPreviousFrameAfterUs: Long,
    val avcProfile: Int? = null,
    val avcLevel: Int? = null
) {
    companion object {
        val DEFAULT_720P = AirPlayVideoProfile(
            id = "720p30_default_4m_vbr",
            label = "720p30 Default (4M VBR)",
            width = 1280,
            height = 720,
            fps = 30,
            bitrateBps = 4_000_000,
            iFrameIntervalSec = 2,
            bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            repeatPreviousFrameAfterUs = 100_000L
        )

        val BASELINE_720P = DEFAULT_720P.copy(
            id = "720p30_baseline_4m_vbr",
            label = "720p30 Baseline (4M VBR)",
            avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
            avcLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel31
        )

        val DEFAULT_1080P = DEFAULT_720P.copy(
            id = "1080p30_default_6m_vbr",
            label = "1080p30 Default (6M VBR)",
            width = 1920,
            height = 1080,
            bitrateBps = 6_000_000
        )

        val PRESETS: List<AirPlayVideoProfile> = listOf(DEFAULT_720P, BASELINE_720P, DEFAULT_1080P)
    }
}
