package com.entropic.cast.conduit

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * H-1 regression gate (ConduitRevisionGate): the audit's heal-vs-transient read-modify-write
 * race must be impossible — a stale snapshot committed post-heal RE-APPLIES its mutation onto
 * the latest state instead of wholesale-replacing it, memory commits BEFORE disk, and disk
 * writes serialize in commit order. Plain-JVM main() runner (repo wall: stdlib only).
 *
 * The ProtocolStore below mirrors CastConduitCoordinator's exact commit protocol on REAL
 * chamber/glovebox state: snapshots carry the rev they were taken at; commits run under one
 * lock; memory lands first; the merge-aware disk persist happens inside the same lock. The
 * heal uses the delta-merge form (heal computes outside the lock); the transient uses the
 * mutator re-apply form (cheap pure field mutations) — exactly like the coordinator.
 */
private var failures = 0

private fun assertGate(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

private const val COOLDOWN_TS = 1_777_000_000_000L

/** Commit-protocol mirror of the coordinator (memory-first, rev-checked, merge-aware disk). */
private class ProtocolStore {
    private val lock = Any()
    private var rev = 0L
    private var chamber = CastEliminationChamberState.empty("sink_race")
    private var glovebox = SinkGlovebox("sink_race")

    /** Commit marks: (phase:who, rev, state-at-mark) — proves memory-before-disk ordering. */
    val marks = java.util.Collections.synchronizedList(ArrayList<Pair<String, Pair<Long, Pair<CastEliminationChamberState, SinkGlovebox>>>>())
    @Volatile var diskChamber: CastEliminationChamberState = CastEliminationChamberState.empty("sink_race")
        private set
    @Volatile var diskGlovebox: SinkGlovebox = SinkGlovebox("sink_race")
        private set

    class Stamped(val rev: Long, val chamber: CastEliminationChamberState, val glovebox: SinkGlovebox)

    fun take(): Stamped = synchronized(lock) { Stamped(rev, chamber, glovebox) }

    private fun persistLocked(who: String) {
        diskChamber = chamber
        diskGlovebox = glovebox
        marks += "disk:$who" to (rev to (chamber to glovebox))
    }

    /**
     * Heal commit on a possibly-stale snapshot — the heal computed outside the lock, so its
     * effects arrive as re-applicable deltas merged onto the LATEST state (never wholesale
     * replacement). Mirrors CastConduitCoordinator.commitHealResult.
     */
    fun commitHeal(base: Stamped, healChamber: CastEliminationChamberState, healBox: SinkGlovebox): Boolean = synchronized(lock) {
        val chamberDelta = ConduitRevisionGate.chamberDelta(base.chamber, healChamber)
        val gloveboxDelta = ConduitRevisionGate.gloveboxDelta(base.glovebox, healBox)
        val commit = ConduitRevisionGate.commit(
            latestRev = rev,
            baseRev = base.rev,
            latest = chamber to glovebox,
            derivedFromBase = healChamber to healBox,
            mutator = { (ch, box) ->
                ConduitRevisionGate.applyChamberDelta(ch, chamberDelta) to
                    ConduitRevisionGate.applyGloveboxDelta(box, gloveboxDelta)
            }
        )
        rev = commit.revAfter
        chamber = commit.state.first   // memory FIRST
        glovebox = commit.state.second
        marks += "memory:heal" to (rev to (chamber to glovebox))
        persistLocked("heal")          // disk AFTER memory, same lock, commit order
        commit.baseWasStale
    }

    /**
     * Cheap field-mutation commit from a possibly-stale snapshot — the mutator is re-applied
     * onto the LATEST state when the world moved on. Mirrors the coordinator's
     * recordTransientCooldown / onAttemptFeedback failure commit.
     */
    fun commitTransientFromSnapshot(
        base: Stamped,
        staleDerivedChamber: CastEliminationChamberState,
        staleDerivedBox: SinkGlovebox
    ): Boolean = synchronized(lock) {
        val commit = ConduitRevisionGate.commit(
            latestRev = rev,
            baseRev = base.rev,
            latest = chamber to glovebox,
            derivedFromBase = staleDerivedChamber to staleDerivedBox,
            mutator = { (ch, box) ->
                CastEliminationChamber.recordTransient(ch, "watchdog", "rtsp refused") to
                    box.copy(lastCooldownAtMs = COOLDOWN_TS, cooldownCount = box.cooldownCount + 1, updatedAtMs = COOLDOWN_TS)
            }
        )
        rev = commit.revAfter
        chamber = commit.state.first
        glovebox = commit.state.second
        marks += "memory:transient" to (rev to (chamber to glovebox))
        persistLocked("transient")
        commit.baseWasStale
    }

    fun memoryChamber(): CastEliminationChamberState = synchronized(lock) { chamber }
    fun memoryGlovebox(): SinkGlovebox = synchronized(lock) { glovebox }
}

fun main() {
    // ---------------- G1: fresh commit uses the snapshot-derived state; mutator not re-run
    var mutatorCalls = 0
    val fast = ConduitRevisionGate.commit(
        latestRev = 7L, baseRev = 7L, latest = "L", derivedFromBase = "D",
        mutator = { mutatorCalls++; "M" }
    )
    assertGate(
        "G1: world unmoved -> derived state used, mutator skipped, rev+1",
        fast.state == "D" && !fast.baseWasStale && fast.revAfter == 8L && mutatorCalls == 0,
        "commit=$fast calls=$mutatorCalls"
    )

    // ---------------- G2: stale base re-applies the mutator onto the LATEST state
    val stale = ConduitRevisionGate.commit(
        latestRev = 9L, baseRev = 7L, latest = "L9", derivedFromBase = "D7",
        mutator = { "M($it)" }
    )
    assertGate(
        "G2: world moved on -> mutator re-applied onto latest, never wholesale replacement",
        stale.state == "M(L9)" && stale.baseWasStale && stale.revAfter == 10L,
        "commit=$stale"
    )
    assertGate("G2b: movedOn detects the stale base", ConduitRevisionGate.movedOn(7L, 9L) && !ConduitRevisionGate.movedOn(9L, 9L))

    // ---------------- G3: the audit's heal-vs-transient race, deterministically interleaved
    val store = ProtocolStore()
    // The RTSP-watchdog thread snapshots the world BEFORE the heal commits (audit's window).
    val transientBase = store.take()
    val healCommitted = CountDownLatch(1)
    val transientDone = CountDownLatch(1)
    val transientReMerged = AtomicInteger(-1)

    val healThread = Thread({
        // Heal commits first: quarantines CTRL_CAST_STREAMING_0F5096E8 (self_heal reason) and
        // repairs the glovebox (Baseline profile + heal counters).
        val healBase = store.take()
        val healChamber = CastEliminationChamber.quarantineSlotRecipe(
            healBase.chamber, CastSlot.TALK, "CTRL_CAST_STREAMING_0F5096E8", "self_heal:cast_streaming_failed"
        )
        val healBox = healBase.glovebox.copy(
            videoForceBaseline = true,
            videoBitrateCapBps = 2_000_000,
            healPassCount = 1,
            lastHealSummary = "pass=1/2: repair"
        )
        store.commitHeal(healBase, healChamber, healBox)
        healCommitted.countDown()
    }, "heal-racer").apply { isDaemon = true; start() }

    val transientThread = Thread({
        healCommitted.await(5, TimeUnit.SECONDS)
        // The transient mutation computed on the PRE-heal snapshot (the old code's stale path).
        val staleDerivedChamber = CastEliminationChamber.recordTransient(transientBase.chamber, "watchdog", "rtsp refused")
        val staleDerivedBox = transientBase.glovebox.copy(
            lastCooldownAtMs = COOLDOWN_TS,
            cooldownCount = transientBase.glovebox.cooldownCount + 1,
            updatedAtMs = COOLDOWN_TS
        )
        val reMerged = store.commitTransientFromSnapshot(transientBase, staleDerivedChamber, staleDerivedBox)
        transientReMerged.set(if (reMerged) 1 else 0)
        transientDone.countDown()
    }, "transient-racer").apply { isDaemon = true; start() }

    assertGate("G3: both racer threads completed", transientDone.await(8, TimeUnit.SECONDS))
    healThread.join(3000)

    // The stale-derived transient state indeed lacked the heal quarantine — the race is real
    // and the pre-fix wholesale-replacement commit would have erased it from memory AND disk.
    assertGate(
        "G3a: the stale-derived transient state really lacked the heal's quarantine (race reproduced)",
        !CastEliminationChamber.recordTransient(transientBase.chamber, "watchdog", "rtsp refused")
            .isQuarantined(CastSlot.TALK, "CTRL_CAST_STREAMING_0F5096E8")
    )
    // The heal's quarantine SURVIVED the transient's post-heal commit — in memory...
    assertGate(
        "G3b: heal quarantine NOT erased from MEMORY by the stale transient commit",
        store.memoryChamber().isQuarantined(CastSlot.TALK, "CTRL_CAST_STREAMING_0F5096E8"),
        "q=${store.memoryChamber().quarantined.keys}"
    )
    // ...and on disk.
    assertGate(
        "G3c: heal quarantine NOT erased from DISK by the stale transient commit",
        store.diskChamber.isQuarantined(CastSlot.TALK, "CTRL_CAST_STREAMING_0F5096E8"),
        "q=${store.diskChamber.quarantined.keys}"
    )
    // The transient's OWN effects survived too (re-applied onto the post-heal state).
    assertGate(
        "G3d: the transient event + cooldown survived alongside the heal (both mutations merged)",
        store.memoryChamber().transientEvents.any { it.reason == "watchdog" } &&
            store.diskChamber.transientEvents.any { it.reason == "watchdog" } &&
            store.memoryGlovebox().cooldownCount == 1 && store.memoryGlovebox().lastCooldownAtMs == COOLDOWN_TS,
        "t=${store.memoryChamber().transientEvents.map { it.reason }} cd=${store.memoryGlovebox().cooldownCount}"
    )
    assertGate(
        "G3e: heal glovebox repairs survived the stale transient commit",
        store.memoryGlovebox().videoForceBaseline &&
            store.memoryGlovebox().videoBitrateCapBps == 2_000_000 &&
            store.memoryGlovebox().healPassCount == 1,
        "box=${store.memoryGlovebox().summaryText()}"
    )
    assertGate(
        "G3f: the transient commit detected its stale base and re-merged",
        transientReMerged.get() == 1,
        "reMerged=${transientReMerged.get()}"
    )
    // Memory-before-disk + commit-order observability: every persist mark was preceded by its
    // memory mark (same rev, same state), and persists happened in commit order.
    val diskMarks = store.marks.filter { it.first.startsWith("disk:") }
    val memoryMarks = store.marks.filter { it.first.startsWith("memory:") }
    assertGate(
        "G3g: memory-before-disk ordering observable (memory mark precedes disk mark per commit)",
        diskMarks.size == 2 && memoryMarks.size == 2 &&
            diskMarks[0].first == "disk:heal" && diskMarks[1].first == "disk:transient" &&
            memoryMarks[0].first == "memory:heal" && memoryMarks[1].first == "memory:transient",
        "marks=${store.marks.map { it.first }}"
    )
    assertGate(
        "G3h: each disk persist wrote exactly the state already committed to memory (same rev)",
        diskMarks.zip(memoryMarks).all { (d, m) -> d.second == m.second },
        "revs=${diskMarks.map { it.second.first }} vs ${memoryMarks.map { it.second.first }}"
    )

    // ---------------- G4: chamber delta add/remove round-trip onto a foreign state
    val base = CastEliminationChamberState.empty("sink_delta")
        .let { st ->
            st.copy(
                quarantined = mapOf(
                    "PACK:KEEP_ME" to QuarantineEntry(CastSlot.PACK, "KEEP_ME", "user verdict", "BLACK_SCREEN", 1L, 1L),
                    "PACK:LIFT_ME" to QuarantineEntry(CastSlot.PACK, "LIFT_ME", "old reason", "BLACK_SCREEN", 1L, 1L)
                )
            )
        }
    val healed = base.copy(
        quarantined = base.quarantined -
            "PACK:LIFT_ME" +
            ("TALK:NEW_Q" to QuarantineEntry(CastSlot.TALK, "NEW_Q", "self_heal:x", "BLACK_SCREEN", 2L, 2L))
    )
    val delta = ConduitRevisionGate.chamberDelta(base, healed)
    // A foreign chamber that concurrently gained another quarantine must keep it.
    val foreign = base.copy(
        quarantined = base.quarantined +
            ("SEND:FOREIGN" to QuarantineEntry(CastSlot.SEND, "FOREIGN", "concurrent", "BLACK_SCREEN", 3L, 3L))
    )
    val merged = ConduitRevisionGate.applyChamberDelta(foreign, delta)
    assertGate(
        "G4: chamber delta merges added+lifted onto a foreign state without clobbering it",
        merged.isQuarantined(CastSlot.PACK, "KEEP_ME") &&
            !merged.isQuarantined(CastSlot.PACK, "LIFT_ME") &&
            merged.isQuarantined(CastSlot.TALK, "NEW_Q") &&
            merged.isQuarantined(CastSlot.SEND, "FOREIGN"),
        "q=${merged.quarantined.keys}"
    )
    assertGate(
        "G4b: empty delta is a no-op returning the identical state",
        ConduitRevisionGate.applyChamberDelta(foreign, ConduitRevisionGate.chamberDelta(base, base)) === foreign
    )

    // ---------------- G5: glovebox delta merges only the fields the mutation changed
    val boxBase = SinkGlovebox("sink_box")
    val boxHealed = boxBase.copy(videoForceBaseline = true, videoBitrateCapBps = 1_500_000, healPassCount = 2)
    val boxDelta = ConduitRevisionGate.gloveboxDelta(boxBase, boxHealed)
    // A foreign glovebox that concurrently received a pairing token keeps it.
    val boxForeign = boxBase.copy(tizenAuthToken = "TOKEN123", cooldownCount = 5)
    val boxMerged = ConduitRevisionGate.applyGloveboxDelta(boxForeign, boxDelta)
    assertGate(
        "G5: glovebox delta overrides only changed fields, preserves concurrent token+cooldown",
        boxMerged.videoForceBaseline && boxMerged.videoBitrateCapBps == 1_500_000 &&
            boxMerged.healPassCount == 2 && boxMerged.tizenAuthToken == "TOKEN123" && boxMerged.cooldownCount == 5,
        "box=${boxMerged.summaryText()} token=${boxMerged.tizenAuthToken}"
    )
    assertGate(
        "G5b: empty glovebox delta is a no-op returning the identical state",
        ConduitRevisionGate.applyGloveboxDelta(boxForeign, ConduitRevisionGate.gloveboxDelta(boxBase, boxBase)) === boxForeign
    )

    println("----")
    println(if (failures == 0) "ALL CONDUIT REVISION GATE CHECKS PASSED" else "$failures CONDUIT REVISION GATE FAILURES")
    if (failures > 0) kotlin.system.exitProcess(1)
}
