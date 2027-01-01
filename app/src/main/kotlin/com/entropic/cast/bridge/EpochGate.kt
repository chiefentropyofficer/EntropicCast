package com.entropic.cast.bridge

/**
 * Monotonic cancellation token for bridge cast starts (M-22, R3-M7).
 *
 * Every start — including overlapping starts without an intervening stop — must own a
 * token that is uniquely its own, so [begin] BUMPS the epoch and returns the new value:
 * a second start invalidates the first's token exactly like a stop does (R3-M7 fixed the
 * per-stop-only bump, where two overlapping start_cast intents captured the SAME token,
 * both passed every gate, and the second worker's hub.startSession released the first
 * cast's live session mid-stream). stopCast() bumps too. Every gated site re-checks
 * [isCurrent] before launching the pipeline and again before publishing any state field
 * (PHASE_CASTING included). A stop — or a newer start — that lands while the consent
 * dialog is up or mid-startup invalidates the captured token, so a cast the user
 * explicitly stopped (or superseded) can never begin or flip state back.
 *
 * Pure Kotlin, JVM-testable (EpochGateTest).
 */
class EpochGate {

    private val lock = Any()
    private var epoch: Long = 0L

    /**
     * Begins an operation: bumps the epoch and returns the new, uniquely-owned token.
     * Every token captured before this call (by an earlier start or the previous stop's
     * bump) goes stale — overlapping starts are mutually invisible no longer.
     */
    fun begin(): Long = synchronized(lock) { ++epoch }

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
