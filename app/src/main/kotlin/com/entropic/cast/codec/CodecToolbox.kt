package com.entropic.cast.codec

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import com.entropic.cast.model.EncoderCandidate

/**
 * Hardware-first MediaCodec encoder discovery, blueprinted directly from
 * EntropicLinux's MediaCodecVaServer.kt.
 *
 * [discoverVideoEncoders] feeds the encoder inventory MainActivity surfaces in its
 * diagnostics pane and CastConduitCoordinator consumes for pipeline assembly. No
 * pipeline reconfigures an encoder in flight today, so this toolbox deliberately
 * exposes discovery only.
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

            val isHw = info.isHardwareAccelerated
            val isVendor = info.isVendor
            val isLowLat = runCatching {
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            }.getOrDefault(false)

            var score = 0
            if (isHw) score += 1000
            if (isVendor) score += 200
            if (isLowLat) score += 120
            if (runCatching { vCaps.isSizeSupported(width, height) }.getOrDefault(false)) {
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
}
