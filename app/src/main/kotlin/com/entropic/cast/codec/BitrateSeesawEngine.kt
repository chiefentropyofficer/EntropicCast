package com.entropic.cast.codec

import com.entropic.cast.model.SeesawPhase
import com.entropic.cast.model.SeesawSnapshot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Variable Bitrate Seesaw Engine.
 *
 * Never locks to a static 4 Mbps. Continuously balances latency against fidelity:
 *  - Always favors latency when delay approaches or crosses the target ceiling (125 ms)
 *  - Protects a usability floor so text/UI remain legible
 *  - Computes an upper breaking threshold from real Wi-Fi link speed & RSSI headroom
 *  - Scales bitrate-per-FPS segment by frame activity / motion complexity (still screen vs motion)
 *  - Handles brief jitter vs sustained break recovery cleanly
 */
class BitrateSeesawEngine(
    private val targetLatencyCeilingMs: Float = 125f,
    private val idealLatencyMs: Float = 55f,
    private val usabilityFloorBps: Int = 650_000,
    private val hardMaxBps: Int = 12_000_000
) {
    private var currentBitrateBps: Int = 2_400_000
    private var currentFps: Int = 30
    private var smoothedLatencyMs: Float = 45f
    private var smoothedActivity: Float = 0.35f
    private var consecutiveOverBudget: Int = 0

    fun reset(initialBps: Int = 2_400_000) {
        currentBitrateBps = initialBps.coerceIn(usabilityFloorBps, hardMaxBps)
        currentFps = 30
        smoothedLatencyMs = 45f
        smoothedActivity = 0.35f
        consecutiveOverBudget = 0
    }

    /**
     * Computes the next bitrate/fps target from live radio, latency, and frame activity signals.
     *
     * @param measuredLatencyMs latest RTT or encode-to-send queue delay sample
     * @param linkSpeedMbps Wi-Fi PHY link speed from WifiInfo
     * @param rssiDbm Wi-Fi RSSI in dBm
     * @param frameActivity normalized content delta [0.0 = completely static, 1.0 = full-screen motion]
     * @param droppedFrames frames dropped since previous tick
     */
    fun step(
        measuredLatencyMs: Float,
        linkSpeedMbps: Int,
        rssiDbm: Int,
        frameActivity: Float,
        droppedFrames: Int = 0
    ): SeesawSnapshot {
        val clampedActivity = frameActivity.coerceIn(0f, 1f)
        smoothedLatencyMs = (smoothedLatencyMs * 0.65f) + (measuredLatencyMs.coerceAtLeast(1f) * 0.35f)
        smoothedActivity = (smoothedActivity * 0.60f) + (clampedActivity * 0.40f)

        val upperCeiling = computeUpperBreakingThresholdBps(linkSpeedMbps, rssiDbm)
        // Content-weighted ceiling: static screens need far fewer bits per FPS segment than motion.
        val complexityFactor = 0.28f + (0.72f * smoothedActivity)
        val contentDesiredBps = (upperCeiling * complexityFactor).roundToInt()
            .coerceIn(usabilityFloorBps, upperCeiling)

        val latencyRatio = smoothedLatencyMs / targetLatencyCeilingMs
        val phase: SeesawPhase
        val reason: String

        if (droppedFrames >= 2 || smoothedLatencyMs >= targetLatencyCeilingMs * 1.15f) {
            consecutiveOverBudget++
            // Sharp drop to shed radio queue quickly — latency wins the seesaw.
            val cut = if (consecutiveOverBudget >= 2) 0.62f else 0.74f
            currentBitrateBps = max(usabilityFloorBps, (currentBitrateBps * cut).roundToInt())
            currentFps = if (currentBitrateBps <= usabilityFloorBps + 250_000) 20 else 24
            phase = SeesawPhase.BREAK_RECOVERY
            reason = "Over ${targetLatencyCeilingMs.toInt()}ms budget (drops=$droppedFrames) — cutting queue"
        } else if (latencyRatio > 0.80f || droppedFrames == 1) {
            consecutiveOverBudget++
            currentBitrateBps = max(usabilityFloorBps, (currentBitrateBps * 0.86f).roundToInt())
            currentFps = if (smoothedLatencyMs > 105f) 24 else 30
            phase = SeesawPhase.THROTTLING
            reason = "Near ceiling (${smoothedLatencyMs.roundToInt()}ms) — trading fidelity for lag"
        } else if (currentBitrateBps <= usabilityFloorBps && smoothedActivity > 0.5f) {
            consecutiveOverBudget = 0
            currentBitrateBps = usabilityFloorBps
            currentFps = 24
            phase = SeesawPhase.FLOOR_GUARD
            reason = "Holding usability floor to keep UI readable"
        } else if (smoothedLatencyMs <= idealLatencyMs && currentBitrateBps < contentDesiredBps) {
            consecutiveOverBudget = 0
            // Additive climb scaled by how much room exists below the upper breaking threshold.
            val stepUp = ((contentDesiredBps - currentBitrateBps) * 0.22f).roundToInt().coerceAtLeast(120_000)
            currentBitrateBps = min(contentDesiredBps, currentBitrateBps + stepUp)
            currentFps = if (smoothedActivity < 0.12f) 15 else 30
            phase = SeesawPhase.CLIMBING
            reason = "Headroom available (${smoothedLatencyMs.roundToInt()}ms) — lifting fidelity"
        } else {
            consecutiveOverBudget = 0
            // Pull down gently if frame activity fell (still screen optimization).
            val delta = contentDesiredBps - currentBitrateBps
            currentBitrateBps = (currentBitrateBps + (delta * 0.18f).roundToInt())
                .coerceIn(usabilityFloorBps, upperCeiling)
            currentFps = if (smoothedActivity < 0.12f) 15 else 30
            phase = SeesawPhase.BALANCED
            reason = if (smoothedActivity < 0.12f) "Still screen — trimming idle bitrate" else "Seesaw steady"
        }

        val bitsPerFrame = (currentBitrateBps / currentFps.coerceAtLeast(1))
        return SeesawSnapshot(
            targetBitrateBps = currentBitrateBps,
            targetFps = currentFps,
            bitsPerFrame = bitsPerFrame,
            upperCeilingBps = upperCeiling,
            usabilityFloorBps = usabilityFloorBps,
            measuredLatencyMs = smoothedLatencyMs,
            linkSpeedMbps = linkSpeedMbps,
            rssiDbm = rssiDbm,
            activityScore = smoothedActivity,
            phase = phase,
            reason = reason
        )
    }

    /**
     * Derives the practical wireless breaking threshold from PHY link speed and RSSI.
     * Reserves generous airtime margin for Wi-Fi contention and retries on 2.4 GHz.
     */
    private fun computeUpperBreakingThresholdBps(linkSpeedMbps: Int, rssiDbm: Int): Int {
        val rawPhyBps = linkSpeedMbps.coerceIn(6, 600) * 1_000_000f
        val rssiQuality = when {
            rssiDbm >= -55 -> 0.22f
            rssiDbm >= -65 -> 0.17f
            rssiDbm >= -75 -> 0.12f
            rssiDbm >= -85 -> 0.07f
            else -> 0.04f
        }
        return (rawPhyBps * rssiQuality).roundToInt().coerceIn(usabilityFloorBps, hardMaxBps)
    }
}
