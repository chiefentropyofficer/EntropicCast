package com.entropic.cast.capture

import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide refcount of live screen-capture sessions sharing the ONE
 * ScreenCaptureService foreground service (H-5).
 *
 * MainActivity and CastBridgeRuntime each construct their own ScreenCaptureHub, but
 * ScreenCaptureService's foreground state is process-global companion statics. On
 * Android 14+ starting a second MediaProjection auto-stops the first, so the dying
 * session's teardown must not stop the single foreground service the NEW projection
 * legally requires. Every hub now registers its session id here BEFORE calling
 * getMediaProjection() and unregisters on every release path (including the
 * MediaProjection.Callback.onStop path); the shared service may only be stopped once
 * the last session has unregistered.
 *
 * All operations are atomic and safe from any thread. Pure Kotlin, JVM-testable
 * (CaptureOwnershipTest).
 */
class CaptureOwnership {

    private val lock = Any()
    private val activeSessions = LinkedHashSet<Int>()

    /**
     * R6 (L-15): serializes a dying session's (ownership release -> service stop) pair
     * against a NEW session's foreground fast-path check in
     * `ScreenCaptureService.startAndAwait`. Without this, the fast path could observe
     * stale foreground state in the gap between an old session's ownership release and
     * its service stop (the arbiter's same-tag refresh path is the one window the
     * process-wide single-cast lock does not cover), hand the new projection a service
     * that is about to die, and fail `getMediaProjection()` spuriously.
     *
     * Lock order: transitionLock -> {ownership lock, service stateLock} — never the
     * reverse anywhere.
     */
    val transitionLock = Any()

    /**
     * Registers [sessionId] as a live capture owner and returns the number of active
     * sessions (>= 1). Re-registering an already-active session keeps the count
     * unchanged — one hub owns at most one projection at a time.
     */
    fun acquire(sessionId: Int): Int = synchronized(lock) {
        activeSessions.add(sessionId)
        activeSessions.size
    }

    /**
     * Unregisters [sessionId] and returns the number of sessions still active.
     * Releasing an unknown or already-released session is a safe no-op.
     */
    fun release(sessionId: Int): Int = synchronized(lock) {
        activeSessions.remove(sessionId)
        activeSessions.size
    }

    /** Number of currently registered capture sessions. */
    val activeCount: Int
        get() = synchronized(lock) { activeSessions.size }

    /** True while [sessionId] is currently registered. */
    fun isActive(sessionId: Int): Boolean = synchronized(lock) { activeSessions.contains(sessionId) }

    companion object {
        private val nextSessionId = AtomicInteger(1)

        /** Issues a fresh unique session id for a capture owner (one per hub instance). */
        fun newSessionId(): Int = nextSessionId.getAndIncrement()

        /** The one process-wide registry both hub instances route through. */
        val PROCESS: CaptureOwnership = CaptureOwnership()
    }
}
