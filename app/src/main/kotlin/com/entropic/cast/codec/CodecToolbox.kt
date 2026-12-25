package com.entropic.cast.codec

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import com.entropic.cast.model.EncoderCandidate

/**
 * Hardware-first MediaCodec discovery and live reconfiguration toolbox,
 * blueprinted directly from EntropicLinux's MediaCodecVaServer.kt.
 *
 * Uses live PARAMETER_KEY_VIDEO_BITRATE and PARAMETER_KEY_REQUEST_SYNC_FRAME
 * so the BitrateSeesawEngine can swing bitrate smoothly without tearing down
 * the encoder session.
 */
object CodecToolbox {

    const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
    const val MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC

    fun discoverVideoEncoders(mime: String = MIME_AVC, width: Int = 1280, height: Int = 720): List<EncoderCandidate> {
        val list = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        val results = ArrayList<EncoderCandidate>()
        for (info in list) {
            if (!info.isEncoder) continue
            val matchedMime = info.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) }
                ?: continue
            val caps = runCatching { info.getCapabilitiesForType(matchedMime) }.getOrNull() ?: continue
            val vCaps = caps.videoCapabilities ?: continue

            val nameLower = info.name.lowercase()
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                !nameLower.startsWith("omx.google.") && !nameLower.startsWith("c2.android.")
            }
            val isVendor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isVendor
            } else {
                isHw
            }
            val isLowLat = runCatching {
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            }.getOrDefault(false)

            var score = 0
            if (isHw) score += 1000
            if (isVendor) score += 200
            if (isLowLat) score += 120
            if (vCaps.supportedWidths.upper >= width && vCaps.supportedHeights.upper >= height) {
                score += 80
            }

            results += EncoderCandidate(
                name = info.name,
                mime = matchedMime,
                isHardware = isHw,
                isVendor = isVendor,
                isLowLatency = isLowLat,
                maxWidth = vCaps.supportedWidths.upper,
                maxHeight = vCaps.supportedHeights.upper,
                maxBitrateBps = vCaps.bitrateRange.upper,
                score = score
            )
        }
        return results.sortedByDescending { it.score }
    }

    fun buildLowLatencyFormat(
        width: Int,
        height: Int,
        fps: Int,
        initialBitrateBps: Int,
        mime: String = MIME_AVC,
        iFrameIntervalSec: Int = 2
    ): MediaFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, initialBitrateBps)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec)
        setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
        }
    }

    fun applyLiveBitrate(codec: MediaCodec, targetBitrateBps: Int, requestIdr: Boolean = false) {
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, targetBitrateBps.coerceAtLeast(250_000))
            if (requestIdr) {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
        }
        runCatching { codec.setParameters(params) }
    }
}
