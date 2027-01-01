package com.entropic.cast.stream

import java.util.concurrent.atomic.AtomicLong

/**
 * Monotonic generation-lease for the local stream servers (C-1 / H-2 / Low-7).
 *
 * Every session that starts OR REUSES a server [acquire]s a strictly newer generation
 * token; a session may tear the server down via [invalidateIfCurrent] only while its
 * token is still the newest one. When cast B preempts cast A, B's acquire makes A's
 * token stale, so A's deferred (deliberately slow, control-first) stop no-ops instead of
 * killing the server out from under B's live cast.
 *
 * [invalidateIfCurrent] is a single-lock check-and-invalidate: there is no window in
 * which a concurrent [acquire] can hand the token on while a stale check still matches,
 * so a check-then-stop built on it is atomic against concurrent starts.
 *
 * Pure JVM (no Android imports) so the lease semantics are unit-testable; the server
 * delegates to it while holding its own lifecycle lock.
 */
class ServerLease {
    private val gen = AtomicLong(0L)

    /** The current generation token (0 before the first acquire). */
    fun currentGen(): Long = gen.get()

    /**
     * Atomically issues the next strictly-newer generation token. Callers hold their
     * server lifecycle lock so the token handoff is ordered with the state it authorizes
     * (the lock nesting lifecycle-lock -> lease-lock is one-directional and deadlock-free).
     */
    fun acquire(): Long = synchronized(this) { gen.incrementAndGet() }

    /**
     * Single-lock check-and-invalidate: returns true — and invalidates [expectedGen],
     * making every other outstanding token stale — iff [expectedGen] is still the current
     * generation. The caller that receives true exclusively owns the stop; a stale token
     * returns false and the caller's deferred stop must no-op.
     */
    fun invalidateIfCurrent(expectedGen: Long): Boolean = synchronized(this) {
        if (gen.get() != expectedGen) return false
        gen.incrementAndGet()
        true
    }
}
