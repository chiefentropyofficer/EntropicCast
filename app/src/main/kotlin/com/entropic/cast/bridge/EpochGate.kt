package com.entropic.cast.bridge

/**
 * Monotonic cancellation token for bridge cast starts (M-22).
 *
 * CastBridgeRuntime.stopCast() bumps the epoch; every start captures the current epoch
 * with [begin] before doing work and re-checks [isCurrent] before launching the pipeline
 * and again before publishing any state field (PHASE_CASTING included). A stop that lands
 * while the consent dialog is up (late grant) or mid-startup (worker mid-startPipeline)
 * invalidates the captured token, so a cast the user explicitly stopped can never begin
 * or flip state back to CASTING afterwards.
 *
 * Pure Kotlin, JVM-testable (EpochGateTest).
 */
class EpochGate {

    private val lock = Any()
    private var epoch: Long = 0L

    /** Captures the current epoch for an operation about to start. */
    fun begin(): Long = synchronized(lock) { epoch }

    /**
     * Invalidates every previously captured token and returns the new epoch.
     * Monotonically increasing; every [begin] made before this call goes stale.
     */
    fun bump(): Long = synchronized(lock) { ++epoch }

    /** True while [token] is still the current epoch (no bump happened since capture). */
    fun isCurrent(token: Long): Boolean = synchronized(lock) { epoch == token }

    /** The current epoch value. */
    fun current(): Long = synchronized(lock) { epoch }
}
