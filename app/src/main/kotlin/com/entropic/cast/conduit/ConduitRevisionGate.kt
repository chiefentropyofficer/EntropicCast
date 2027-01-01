package com.entropic.cast.conduit

/**
 * H-1 (audit): pure revision/merge mechanics for lost-update-safe conduit state commits.
 *
 * The pre-fix CastConduitCoordinator mutation paths (heal, transient cooldown, seal, token
 * saves) persisted stale-derived whole states guarded only by `targetGen` — a snapshot taken
 * before a concurrent commit and committed after it wholesale-replaced the newer state, so a
 * pre-heal transient snapshot could erase the heal's quarantines from memory AND disk.
 *
 * The coordinator now stamps every snapshot with a monotonic `conduitRev`, commits
 * IN-MEMORY state under its lock FIRST (bumping the revision), and only then persists.
 * [commit] is the commit core: when the world moved on between a mutation's snapshot and
 * its commit, the mutation is RE-APPLIED onto the LATEST state instead of replacing it.
 *
 * Expensive mutations that run outside the lock (self-heal) cannot be re-run, so their
 * effects are captured as re-applicable [ChamberDelta] / [GloveboxDelta] diffs ([chamberDelta],
 * [gloveboxDelta]) that [applyChamberDelta] / [applyGloveboxDelta] merge onto any newer state.
 *
 * Everything here is pure JVM logic (no Android imports) so the race protocol itself is
 * unit-testable on plain JVM (ConduitRevisionGateTest).
 */
object ConduitRevisionGate {

    /** True when the world moved on between a mutation's snapshot ([baseRev]) and its commit ([latestRev]). */
    fun movedOn(baseRev: Long, latestRev: Long): Boolean = baseRev != latestRev

    /** A committed mutation's outcome: the state to keep in memory AND persist. */
    data class Commit<S>(
        val state: S,
        val baseWasStale: Boolean,
        val revAfter: Long
    )

    /**
     * Commit core. [derivedFromBase] is the state the caller precomputed from its snapshot
     * (e.g. `recordFailure(snapshot, ...)`); [mutator] re-expresses the SAME mutation as a
     * pure state -> state function. When the revision moved on since the snapshot, the
     * mutator is RE-APPLIED onto [latest] so concurrently committed mutations survive;
     * otherwise the precomputed state is used as-is. Either way the revision advances by one.
     */
    fun <S> commit(
        latestRev: Long,
        baseRev: Long,
        latest: S,
        derivedFromBase: S,
        mutator: (S) -> S
    ): Commit<S> {
        val stale = movedOn(baseRev, latestRev)
        val next = if (stale) mutator(latest) else derivedFromBase
        return Commit(next, stale, latestRev + 1L)
    }

    /**
     * Quarantine-set diff between the state a mutation read ([base]) and the state it
     * produced ([updated]): entries added or re-recorded by the mutation, and entries the
     * mutation deliberately lifted. Re-applying this delta onto any newer chamber reproduces
     * the mutation's quarantine effects without discarding quarantines someone else added.
     */
    data class ChamberDelta(
        val addedQuarantines: Map<String, QuarantineEntry>,
        val removedQuarantineKeys: Set<String>
    ) {
        val isEmpty: Boolean get() = addedQuarantines.isEmpty() && removedQuarantineKeys.isEmpty()
    }

    fun chamberDelta(base: CastEliminationChamberState, updated: CastEliminationChamberState): ChamberDelta {
        val added = LinkedHashMap<String, QuarantineEntry>()
        for ((key, entry) in updated.quarantined) {
            if (base.quarantined[key] != entry) added[key] = entry
        }
        val removed = LinkedHashSet<String>()
        for (key in base.quarantined.keys) {
            if (!updated.quarantined.containsKey(key)) removed += key
        }
        return ChamberDelta(added, removed)
    }

    /**
     * Merges [delta] onto [state]: lifted keys are removed, added/re-recorded keys override.
     * Untouched keys (including quarantines committed concurrently by the other coordinator
     * instance or a racing thread) survive. Returns [state] unchanged when the delta is a no-op.
     */
    fun applyChamberDelta(state: CastEliminationChamberState, delta: ChamberDelta): CastEliminationChamberState {
        if (delta.isEmpty) return state
        val merged = LinkedHashMap(state.quarantined)
        for (key in delta.removedQuarantineKeys) merged.remove(key)
        for ((key, entry) in delta.addedQuarantines) merged[key] = entry
        if (merged == state.quarantined) return state
        return state.copy(quarantined = merged, updatedAtMs = System.currentTimeMillis())
    }

    /**
     * Field-level SinkGlovebox diff: one patch per field the mutation actually changed.
     * Explicit (no reflection, no org.json — the SDK's android.jar stubs org.json at plain-JVM
     * runtime, and this gate must stay pure JVM), and every unchanged field of the newer
     * state survives the merge. When adding a SinkGlovebox field, add one line here.
     */
    class GloveboxDelta internal constructor(val patches: List<(SinkGlovebox) -> SinkGlovebox>) {
        val isEmpty: Boolean get() = patches.isEmpty()
    }

    fun gloveboxDelta(base: SinkGlovebox, updated: SinkGlovebox): GloveboxDelta {
        val patches = ArrayList<(SinkGlovebox) -> SinkGlovebox>(8)
        fun <T> field(a: T, b: T, set: (SinkGlovebox, T) -> SinkGlovebox) {
            if (a != b) patches += { s -> set(s, b) }
        }
        field(base.rtspCooldownMs, updated.rtspCooldownMs) { s, v -> s.copy(rtspCooldownMs = v) }
        field(base.rtspMaxAttempts, updated.rtspMaxAttempts) { s, v -> s.copy(rtspMaxAttempts = v) }
        field(base.mirrorLatencyMs, updated.mirrorLatencyMs) { s, v -> s.copy(mirrorLatencyMs = v) }
        field(base.postStreamReplyExpected, updated.postStreamReplyExpected) { s, v -> s.copy(postStreamReplyExpected = v) }
        field(base.pollsTimingPort7010, updated.pollsTimingPort7010) { s, v -> s.copy(pollsTimingPort7010 = v) }
        field(base.avTransportControlUrl, updated.avTransportControlUrl) { s, v -> s.copy(avTransportControlUrl = v) }
        field(base.connectionManagerControlUrl, updated.connectionManagerControlUrl) { s, v -> s.copy(connectionManagerControlUrl = v) }
        field(base.avTransportEventSubUrl, updated.avTransportEventSubUrl) { s, v -> s.copy(avTransportEventSubUrl = v) }
        field(base.dlnaStopBeforeSetUri, updated.dlnaStopBeforeSetUri) { s, v -> s.copy(dlnaStopBeforeSetUri = v) }
        field(base.dlnaStopFirstMode, updated.dlnaStopFirstMode) { s, v -> s.copy(dlnaStopFirstMode = v) }
        field(base.dlnaOmitOrgPn, updated.dlnaOmitOrgPn) { s, v -> s.copy(dlnaOmitOrgPn = v) }
        field(base.dlnaEmptyDidl, updated.dlnaEmptyDidl) { s, v -> s.copy(dlnaEmptyDidl = v) }
        field(base.dlnaMimeOverride, updated.dlnaMimeOverride) { s, v -> s.copy(dlnaMimeOverride = v) }
        field(base.dlnaRangePolicy, updated.dlnaRangePolicy) { s, v -> s.copy(dlnaRangePolicy = v) }
        field(base.dlnaUseGena, updated.dlnaUseGena) { s, v -> s.copy(dlnaUseGena = v) }
        field(base.dlnaHttpPortOverride, updated.dlnaHttpPortOverride) { s, v -> s.copy(dlnaHttpPortOverride = v) }
        field(base.hlsSegmentSecOverride, updated.hlsSegmentSecOverride) { s, v -> s.copy(hlsSegmentSecOverride = v) }
        field(base.hlsStartSegmentsOverride, updated.hlsStartSegmentsOverride) { s, v -> s.copy(hlsStartSegmentsOverride = v) }
        field(base.videoForceBaseline, updated.videoForceBaseline) { s, v -> s.copy(videoForceBaseline = v) }
        field(base.videoBitrateCapBps, updated.videoBitrateCapBps) { s, v -> s.copy(videoBitrateCapBps = v) }
        field(base.tizenAuthToken, updated.tizenAuthToken) { s, v -> s.copy(tizenAuthToken = v) }
        field(base.webOsClientKey, updated.webOsClientKey) { s, v -> s.copy(webOsClientKey = v) }
        field(base.castCustomAppId, updated.castCustomAppId) { s, v -> s.copy(castCustomAppId = v) }
        field(base.healPassCount, updated.healPassCount) { s, v -> s.copy(healPassCount = v) }
        field(base.lastHealSummary, updated.lastHealSummary) { s, v -> s.copy(lastHealSummary = v) }
        field(base.lastCooldownAtMs, updated.lastCooldownAtMs) { s, v -> s.copy(lastCooldownAtMs = v) }
        field(base.cooldownCount, updated.cooldownCount) { s, v -> s.copy(cooldownCount = v) }
        return GloveboxDelta(patches)
    }

    /** Folds [delta]'s changed fields onto [state]; unchanged (concurrently committed) fields survive. */
    fun applyGloveboxDelta(state: SinkGlovebox, delta: GloveboxDelta): SinkGlovebox {
        if (delta.isEmpty) return state
        var next = state
        for (patch in delta.patches) next = patch(next)
        return next
    }
}
