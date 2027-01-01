package com.entropic.cast.log

import java.io.File
import java.nio.file.Files

/**
 * M-9/M-15 regression gate for SessionTimeline attempt tokens and honest slice accounting
 * (plain-JVM main() runner; init(File) is the plain-JVM master-log sink overload):
 *  - beginAttempt() tokens + sliceSince correctness.
 *  - An attempt emitting >80 events KEEPS its opening events in the slice (the old
 *    fabricated `currentSeq() - 80` window lost them).
 *  - Ring wraparound is EXPLICITLY flagged (attemptSlice.wrapped + a TIMELINE error line),
 *    never a silently truncated/empty causal window.
 *  - Pre-init dropped lines are counted in the dropped-events accounting (Low-25) and the
 *    accounting is flushed to the master log file.
 */
private var failures = 0

private fun assertTimeline(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

private fun waitFor(deadlineMs: Long, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + deadlineMs
    while (System.currentTimeMillis() < end) {
        if (cond()) return true
        Thread.sleep(50L)
    }
    return cond()
}

fun main() {
    // ---------------- S1 (Low-25): pre-init lines are counted as dropped, not silently lost
    SessionTimeline.state("PRE_INIT", "before-init-1")
    SessionTimeline.tx("PRE_INIT", "before-init-2")
    SessionTimeline.err("PRE_INIT", "before-init-3")
    assertTimeline(
        "S1: pre-init lines counted in the dropped-events accounting",
        SessionTimeline.droppedEventsCount() == 3L,
        "dropped=${SessionTimeline.droppedEventsCount()}"
    )

    // ---------------- S2: init(File) + beginAttempt/sliceSince correctness
    val dir = Files.createTempDirectory("timeline-attempt").toFile()
    val logFile = File(dir, "EntropicCast_Timeline.log")
    SessionTimeline.init(dir)
    assertTimeline(
        "S2: init(File) starts the session and queues the SESSION line",
        SessionTimeline.currentSeq() >= 4L, // 3 pre-init events + 1 SESSION line
        "seq=${SessionTimeline.currentSeq()}"
    )

    val token = SessionTimeline.beginAttempt()
    assertTimeline(
        "S2b: beginAttempt returns the CURRENT sequence at call",
        token == SessionTimeline.currentSeq(),
        "token=$token seq=${SessionTimeline.currentSeq()}"
    )

    // ---------------- S3: >80-event attempt keeps its OPENING events in the slice
    for (i in 1..120) {
        SessionTimeline.state("ATTEMPT", "event-$i")
    }
    val slice = SessionTimeline.sliceSince(token)
    assertTimeline(
        "S3: attempt emitting 120 events slices ALL 120 (the fabricated -80 window lost the opening 40)",
        slice.size == 120,
        "n=${slice.size}"
    )
    assertTimeline(
        "S3b: the slice's first event is the attempt's OPENING event",
        slice.firstOrNull()?.detail == "event-1" && slice.lastOrNull()?.detail == "event-120",
        "first=${slice.firstOrNull()?.detail} last=${slice.lastOrNull()?.detail}"
    )

    val midSeq = SessionTimeline.currentSeq()
    SessionTimeline.state("AFTER", "x")
    val bounded = SessionTimeline.attemptSlice(token, midSeq)
    assertTimeline(
        "S3c: attemptSlice honours endSeq (bounded window, no wrap)",
        bounded.events.size == 120 && !bounded.wrapped && bounded.lostEvents == 0L,
        "n=${bounded.events.size} wrapped=${bounded.wrapped} lost=${bounded.lostEvents}"
    )

    // ---------------- S4: ring wraparound is flagged HONESTLY, never silent
    // 120 (S3) + 1 (AFTER) = 121 post-token events exist; flood 2100 more -> 2221 total,
    // ring keeps the newest 2000 -> 221 opening events evicted from this attempt's window.
    for (i in 1..2100) {
        SessionTimeline.state("FLOOD", "f-$i")
    }
    val wrappedSlice = SessionTimeline.attemptSlice(token)
    assertTimeline(
        "S4: attemptSlice flags the wrap and counts the evicted opening events",
        wrappedSlice.wrapped && wrappedSlice.lostEvents == 221L && wrappedSlice.events.size == 2000,
        "wrapped=${wrappedSlice.wrapped} lost=${wrappedSlice.lostEvents} n=${wrappedSlice.events.size}"
    )
    assertTimeline(
        "S4b: the wrapped slice is the RETAINED TAIL (first retained event is f-101 after 120+1 evicted)",
        wrappedSlice.events.firstOrNull()?.detail == "f-101",
        "first=${wrappedSlice.events.firstOrNull()?.detail}"
    )
    // sliceSince on a wrapped window logs the truncation explicitly (M-15)...
    SessionTimeline.sliceSince(token)
    assertTimeline(
        "S4c: sliceSince logs the wrap as a TIMELINE error (never a silently truncated window)",
        SessionTimeline.recentEvents(200).any { it.tag == "TIMELINE" && it.detail.contains("wrapped") },
        "recent=${SessionTimeline.recentEvents(20).filter { it.tag == "TIMELINE" }.map { it.detail }}"
    )
    // ...and the master-log FILE receives the wrap error + the dropped-accounting WARN too.
    assertTimeline(
        "S4d: the master log file records the wrap error",
        waitFor(10_000) { logFile.isFile && logFile.readText().contains("Attempt slice wrapped") },
        "file=${logFile.isFile} size=${if (logFile.isFile) logFile.length() else -1}"
    )

    // ---------------- S5: dropped accounting is flushed into the master log file
    assertTimeline(
        "S5: the pre-init dropped=3 WARN line is flushed to the master log file",
        waitFor(10_000) { logFile.isFile && logFile.readText().contains("dropped=3") },
        "text=${if (logFile.isFile) logFile.readText().take(400) else "<no file>"}"
    )
    assertTimeline(
        "S5b: post-init lines reached the master log file",
        logFile.readText().contains("event-120") && logFile.readText().contains("Session started"),
        ""
    )

    runCatching { dir.deleteRecursively() }
    println("----")
    println(if (failures == 0) "ALL SESSION TIMELINE ATTEMPT CHECKS PASSED" else "$failures SESSION TIMELINE ATTEMPT FAILURES")
    if (failures > 0) kotlin.system.exitProcess(1)
}
