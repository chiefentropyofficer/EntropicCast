package com.entropic.cast.stream

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin wire protocol, aspect-cropped capture sizing, dirty-rectangle diffing,
 * and paint-ACK backpressure pacing for EntropicDirect (Branch 2 zero-buffer mirror).
 *
 * Zero Android dependencies so every invariant is unit-testable on the plain JVM.
 *
 * Binary Frame (Phone -> TV, 12-byte big-endian header + JPEG bytes):
 *   [0]      magic = 0x45 ('E')
 *   [1]      type  = 0x01 (full frame JPEG) | 0x02 (dirty-rect JPEG tile) | 0x03/0x04 (WebP, disabled)
 *   [2..3]   frameId (uint16)
 *   [4..5]   x (uint16)
 *   [6..7]   y (uint16)
 *   [8..9]   w (uint16)
 *   [10..11] h (uint16)
 *   [12..]   JPEG payload
 *
 * Binary Paint-ACK (TV -> Phone, 4 bytes):
 *   [0]      magic = 0x41 ('A')
 *   [1..2]   frameId (uint16)
 *   [3]      tvDecodeMs (uint8, clamped 0..255)
 */
object DirectFrameProtocol {
    const val MAGIC_FRAME: Byte = 0x45 // 'E'
    const val MAGIC_ACK: Byte = 0x41   // 'A'
    const val TYPE_FULL_JPEG: Byte = 0x01
    const val TYPE_TILE_JPEG: Byte = 0x02
    const val TYPE_FULL_WEBP: Byte = 0x03
    const val TYPE_TILE_WEBP: Byte = 0x04
    const val HEADER_SIZE: Int = 12
    const val ACK_SIZE: Int = 4

    /** Default pixel budget (~700K active pixels -> ~568x1232 portrait or ~1112x624 landscape). */
    const val DEFAULT_MAX_PIXELS: Int = 700_000
    const val DEFAULT_MAX_DIM: Int = 1280

    /** High-fidelity EntropicDirect v2 pixel budget (~1.28M active pixels -> crisp 768x1664 portrait / 1504x848 landscape). */
    const val HIGH_RES_MAX_PIXELS: Int = 1_280_000
    const val HIGH_RES_MAX_DIM: Int = 1920

    data class DirtyRect(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val isFullFrame: Boolean
    )

    data class PaintAck(
        val frameId: Int,
        val tvDecodeMs: Int
    )

    /**
     * Computes JPEG/WebP MCU-aligned (multiple of 8) capture dimensions matching the phone's exact
     * aspect ratio with zero black pillarbox/letterbox waste.
     */
    fun computeCaptureSize(
        contentW: Int,
        contentH: Int,
        maxPixels: Int = DEFAULT_MAX_PIXELS,
        maxDim: Int = DEFAULT_MAX_DIM
    ): Pair<Int, Int> {
        val cw = contentW.coerceAtLeast(240)
        val ch = contentH.coerceAtLeast(240)
        val pixels = cw.toDouble() * ch.toDouble()
        val pixelScale = if (pixels > maxPixels) sqrt(maxPixels.toDouble() / pixels) else 1.0
        val dimScale = minOf(1.0, maxDim.toDouble() / maxOf(cw, ch).toDouble())
        val scale = minOf(pixelScale, dimScale)
        val w = align8((cw * scale).roundToInt()).coerceIn(240, maxDim)
        val h = align8((ch * scale).roundToInt()).coerceIn(240, maxDim)
        return w to h
    }

    /** Crisp HD capture sizing for EntropicDirect v2 (especially effective with WebP + Settle frame). */
    fun computeHighResCaptureSize(contentW: Int, contentH: Int): Pair<Int, Int> =
        computeCaptureSize(contentW, contentH, maxPixels = HIGH_RES_MAX_PIXELS, maxDim = HIGH_RES_MAX_DIM)

    /**
     * Fits the phone's exact aspect ratio inside the TV browser's physical viewport (`viewportW x viewportH`)
     * while respecting [HIGH_RES_MAX_PIXELS] and [HIGH_RES_MAX_DIM]. Avoids sending 1664px-tall frames to a
     * 748px-tall TV browser (which wastes 4x bandwidth and forces blurry low-quality compression).
     */
    fun computeViewportFitCaptureSize(
        contentW: Int,
        contentH: Int,
        viewportW: Int,
        viewportH: Int,
        maxPixels: Int = HIGH_RES_MAX_PIXELS,
        maxDim: Int = HIGH_RES_MAX_DIM
    ): Pair<Int, Int> {
        val cw = contentW.coerceAtLeast(240)
        val ch = contentH.coerceAtLeast(240)
        val (baseW, baseH) = computeCaptureSize(cw, ch, maxPixels = maxPixels, maxDim = maxDim)
        if (viewportW < 320 || viewportH < 240) return baseW to baseH
        val fitScale = minOf(1.0, viewportW.toDouble() / baseW.toDouble(), viewportH.toDouble() / baseH.toDouble())
        if (fitScale >= 0.98) return baseW to baseH
        val w = align8((baseW * fitScale).roundToInt()).coerceIn(240, maxDim)
        val h = align8((baseH * fitScale).roundToInt()).coerceIn(240, maxDim)
        return w to h
    }

    private fun align8(v: Int): Int = ((v + 4) / 8) * 8

    /** Packs a 12-byte EntropicDirect frame header + JPEG payload into a single WebSocket binary frame. */
    fun buildFramePacket(
        type: Byte,
        frameId: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        jpegBytes: ByteArray,
        jpegLen: Int = jpegBytes.size
    ): ByteArray {
        val safeLen = jpegLen.coerceIn(0, jpegBytes.size)
        val pkt = ByteArray(HEADER_SIZE + safeLen)
        pkt[0] = MAGIC_FRAME
        pkt[1] = type
        pkt[2] = ((frameId ushr 8) and 0xFF).toByte()
        pkt[3] = (frameId and 0xFF).toByte()
        pkt[4] = ((x ushr 8) and 0xFF).toByte()
        pkt[5] = (x and 0xFF).toByte()
        pkt[6] = ((y ushr 8) and 0xFF).toByte()
        pkt[7] = (y and 0xFF).toByte()
        pkt[8] = ((w ushr 8) and 0xFF).toByte()
        pkt[9] = (w and 0xFF).toByte()
        pkt[10] = ((h ushr 8) and 0xFF).toByte()
        pkt[11] = (h and 0xFF).toByte()
        if (safeLen > 0) {
            System.arraycopy(jpegBytes, 0, pkt, HEADER_SIZE, safeLen)
        }
        return pkt
    }

    /** Parses a 4-byte Paint-ACK binary frame sent by the TV browser inside requestAnimationFrame. */
    fun parsePaintAck(payload: ByteArray): PaintAck? {
        if (payload.size < ACK_SIZE || payload[0] != MAGIC_ACK) return null
        val frameId = ((payload[1].toInt() and 0xFF) shl 8) or (payload[2].toInt() and 0xFF)
        val decodeMs = payload[3].toInt() and 0xFF
        return PaintAck(frameId = frameId, tvDecodeMs = decodeMs)
    }

    /**
     * Sub-millisecond strided dirty-rectangle detector on ARGB_8888 pixel arrays.
     *  - Returns `null` when both frames are visually identical (skip sending!).
     *  - Returns a tight 8px-aligned [DirtyRect] when < 48% of the screen changed.
     *  - Returns a full-frame [DirtyRect] when >= 48% changed (scrolling/video/app switch).
     */
    fun findDirtyRect(
        prev: IntArray,
        curr: IntArray,
        width: Int,
        height: Int,
        strideStep: Int = 4
    ): DirtyRect? {
        val total = width.toLong() * height.toLong()
        if (width <= 0 || height <= 0 || prev.size.toLong() < total || curr.size.toLong() < total) {
            return DirtyRect(0, 0, width.coerceAtLeast(0), height.coerceAtLeast(0), isFullFrame = true)
        }
        val step = strideStep.coerceIn(1, 8)
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1

        var y = 0
        while (y < height) {
            val rowOff = y * width
            var x = 0
            while (x < width) {
                val idx = rowOff + x
                if (prev[idx] != curr[idx]) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
                x += step
            }
            y += step
        }

        if (maxX < 0) return null

        // Expand slightly to cover stride step + JPEG 8x8 block bleed, aligned to multiples of 8
        val pad = step + 8
        val rx0 = ((minX - pad).coerceAtLeast(0) / 8) * 8
        val ry0 = ((minY - pad).coerceAtLeast(0) / 8) * 8
        val rx1 = (((maxX + pad + 7) / 8) * 8).coerceAtMost(width)
        val ry1 = (((maxY + pad + 7) / 8) * 8).coerceAtMost(height)
        val rw = (rx1 - rx0).coerceAtLeast(8).coerceAtMost(width - rx0)
        val rh = (ry1 - ry0).coerceAtLeast(8).coerceAtMost(height - ry0)

        val areaRatio = (rw.toDouble() * rh.toDouble()) / total.toDouble()
        return if (areaRatio >= 0.48) {
            DirtyRect(0, 0, width, height, isFullFrame = true)
        } else {
            DirtyRect(rx0, ry0, rw, rh, isFullFrame = false)
        }
    }

    /**
     * Stateful paint-ACK flow-control and adaptive JPEG quality regulator.
     * Enforces an absolute ceiling of 1-2 in-flight frames so receiver lag cannot accumulate.
     */
    class PacingController(
        initialQuality: Int = 88
    ) {
        private val sentAtMs = LongArray(256)
        private val sentIds = IntArray(256) { -1 }
        private var inFlightCount: Int = 0
        private var oldestSentMs: Long = 0L
        private var nextFrameId: Int = 1

        var quality: Int = initialQuality.coerceIn(MIN_QUALITY, MAX_QUALITY)
            private set
        var smoothedRttMs: Double = 35.0
            private set
        var lastTvDecodeMs: Int = 0
            private set
        var maxInFlight: Int = 2
            private set

        @Synchronized
        fun canSendNow(nowMs: Long): Boolean {
            if (inFlightCount > 0 && oldestSentMs > 0L && nowMs - oldestSentMs >= ACK_WATCHDOG_MS) {
                // Recover cleanly if a TV browser tab briefly dropped an ACK
                inFlightCount = 0
                oldestSentMs = 0L
                sentIds.fill(-1)
                sentAtMs.fill(0L)
            }
            return inFlightCount < maxInFlight
        }

        @Synchronized
        fun currentInFlight(): Int = inFlightCount

        @Synchronized
        fun allocateAndMarkSent(nowMs: Long): Int {
            val id = nextFrameId
            nextFrameId = (nextFrameId + 1) and 0xFFFF
            if (nextFrameId == 0) nextFrameId = 1
            val slot = id and 0xFF
            sentIds[slot] = id
            sentAtMs[slot] = nowMs
            if (inFlightCount == 0) oldestSentMs = nowMs
            inFlightCount++
            return id
        }

        @Synchronized
        fun onPaintAck(ack: PaintAck, nowMs: Long): Long {
            lastTvDecodeMs = ack.tvDecodeMs
            val slot = ack.frameId and 0xFF
            val matched = sentIds[slot] == ack.frameId && sentAtMs[slot] > 0L
            val rtt = if (matched) {
                val measured = (nowMs - sentAtMs[slot]).coerceIn(1L, 2_000L)
                sentAtMs[slot] = 0L
                if (inFlightCount > 0) inFlightCount--
                if (inFlightCount == 0) {
                    oldestSentMs = 0L
                } else {
                    var minSent = Long.MAX_VALUE
                    for (t in sentAtMs) {
                        if (t > 0L && t < minSent) minSent = t
                    }
                    oldestSentMs = if (minSent == Long.MAX_VALUE) 0L else minSent
                }
                measured
            } else {
                smoothedRttMs.toLong()
            }
            smoothedRttMs = smoothedRttMs * 0.72 + rtt * 0.28
            // Lock in-flight window to 1 whenever RTT rises so glass-to-glass stays snappy
            maxInFlight = if (smoothedRttMs >= 80.0) 1 else 2
            quality = when {
                smoothedRttMs < 55.0 -> (quality + 2).coerceAtMost(MAX_QUALITY)
                smoothedRttMs > 155.0 -> (quality - 4).coerceAtLeast(MIN_QUALITY)
                smoothedRttMs > 105.0 -> (quality - 2).coerceAtLeast(MIN_QUALITY)
                else -> quality
            }
            return rtt
        }

        @Synchronized
        fun reset() {
            inFlightCount = 0
            oldestSentMs = 0L
            sentIds.fill(-1)
            sentAtMs.fill(0L)
        }

        companion object {
            const val MIN_QUALITY = 82
            const val MAX_QUALITY = 95
            const val SETTLE_QUALITY = 96
            const val SETTLE_IDLE_MS = 140L
            const val ACK_WATCHDOG_MS = 450L
        }
    }
}
