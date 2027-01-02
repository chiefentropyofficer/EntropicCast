package com.entropic.cast.bridge

/**
 * Single-cast arbitration between the app UI and the headless bridge runtime (M-24).
 *
 * MainActivity and CastBridgeRuntime each run a full parallel singleton stack (handler,
 * hub, stream server); without arbitration a bridge cast and a UI cast collide on fixed
 * ports (8088) and on the process-wide capture foreground service. Every start path
 * calls [claim] with its owner tag before launching; a new claimant PREEMPTS the current
 * owner by invoking its onPreempted hook synchronously on the claiming thread (outside
 * the lock), so the previous owner stops its cast/teardown cleanly before the new one
 * starts. [release] is idempotent, and a release after a preemption is a no-op (the new
 * owner already replaced the registration).
 *
 * R4-8 claim tokens: the single owner tag cannot tell a STALE start's release from the
 * release of the newer same-tag start that legitimately holds the claim — a stale
 * bridge start releasing "bridge" would drop a newer bridge start's registration and
 * leave its live cast unarbitrated. [claim] therefore returns a per-claim token, and
 * [release] accepts it: a token-checked release only clears the registration that token
 * belongs to. R5-2 correction: even a STOP path can no longer use the tag-only form
 * blindly — a quick re-tap re-claims the same tag DURING the stop's heavy teardown, and
 * the teardown-completing release would drop the fresh claim. Stop paths snapshot
 * [currentClaimTokenOf] at entry and release token-checked; the tag-only form remains
 * only for paths that know no newer same-tag claim can exist (process teardown).
 *
 * Wiring contract:
 *  - claim ONLY from a start path; an onPreempted hook is a pure stop path and must
 *    NEVER re-claim — the re-entrancy guard below turns an accidental re-claim into a
 *    silent ownership transfer instead of an infinite preempt ping-pong.
 *
 * Pure Kotlin, JVM-testable (ActiveCastArbiterTest).
 */
class ActiveCastArbiter {

    private val lock = Any()
    private var owner: String? = null
    private var onPreempted: (() -> Unit)? = null

    /** R4-8: token of the registration currently held under [owner]. */
    private var currentClaimToken: Long = 0L

    // Re-entrancy guard: a claim made from inside another owner's preemption dispatch
    // (i.e. a stop path that wrongly re-claims) updates the registered owner but never
    // dispatches the displaced owner's hook, so mis-wired preemption cannot recurse.
    private val dispatching: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    /** Current owner tag, or null when no owner holds the single-cast claim. */
    fun currentOwner(): String? = synchronized(lock) { owner }

    /**
     * Claims the single active cast for [ownerTag]. If a different owner held the claim,
     * its onPreempted hook runs synchronously on the calling thread before this returns.
     * Re-claiming by the current owner only refreshes the hook — a start switching
     * pipelines must not preempt itself. Returns this claim's token (R4-8): pass it to
     * [release] so a stale start can only ever drop ITS OWN registration, never the
     * newer same-tag claim that replaced it.
     */
    fun claim(ownerTag: String, onPreempted: () -> Unit): Long {
        var prevHook: (() -> Unit)? = null
        var dispatch = false
        val myToken: Long
        synchronized(lock) {
            myToken = ++currentClaimToken
            if (owner == ownerTag) {
                this.onPreempted = onPreempted
            } else {
                prevHook = this.onPreempted
                owner = ownerTag
                this.onPreempted = onPreempted
                // (get() is typed Boolean? by the android.jar surface; withInitial never
                // returns null in practice — `!= true` keeps the null case on the
                // dispatch path rather than a compile warning.)
                dispatch = prevHook != null && dispatching.get() != true
            }
        }
        if (dispatch) {
            dispatching.set(true)
            try {
                runCatching { prevHook?.invoke() }
            } finally {
                dispatching.set(false)
            }
        }
        return myToken
    }

    /**
     * Drops [ownerTag]'s claim. Idempotent; a no-op when another owner has already taken
     * over (preemption replaces the registration) or when [ownerTag] never held it.
     * With [claimToken] (R4-8): clears the registration only when that exact claim still
     * holds the tag — a stale same-tag start cannot drop the newer claim that replaced
     * it. Per R5-2, stop paths must snapshot [currentClaimTokenOf] and pass it here;
     * the token-less form is reserved for process teardown.
     */
    fun release(ownerTag: String, claimToken: Long = UNCONDITIONAL_RELEASE) {
        synchronized(lock) {
            if (owner != ownerTag) return
            if (claimToken != UNCONDITIONAL_RELEASE && (claimToken < 0L || claimToken != currentClaimToken)) return
            owner = null
            onPreempted = null
        }
    }

    /**
     * R5-2: token of the registration [ownerTag] currently holds, or [NO_CLAIM] (-1) when it
     * does not own. Lets a stop path snapshot its claim BEFORE a heavy teardown and release
     * token-checked afterwards — a newer same-tag claim made during the teardown gets a
     * fresh token and the stale stop's release no-ops against it instead of dropping
     * the live cast's registration.
     */
    fun currentClaimTokenOf(ownerTag: String): Long = synchronized(lock) {
        if (owner == ownerTag) currentClaimToken else NO_CLAIM
    }

    companion object {
        /** Sentinel returned by [currentClaimTokenOf] when the tag does not own; passing it to [release] is a no-op. */
        const val NO_CLAIM: Long = -1L
        /** Default token for 1-arg [release] reserved for process teardown. */
        const val UNCONDITIONAL_RELEASE: Long = Long.MIN_VALUE
        /** The one process-wide arbiter the app UI and the bridge runtime share. */
        val PROCESS: ActiveCastArbiter = ActiveCastArbiter()
    }
}
