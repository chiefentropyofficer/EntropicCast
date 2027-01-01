package com.entropic.cast.stream

import java.util.concurrent.ConcurrentSkipListSet

/**
 * G0 gate for the [ServerLease] generation-token semantics (C-1 / H-2 / Low-7):
 *  - same-port reuse still bumps the lease, so a preempted session's stale token makes its
 *    deferred stop no-op while the current owner's stop succeeds;
 *  - a multithreaded hammer of stop/start can never kill a successor and never loses the
 *    final owner's stop (no lost-stop anomaly);
 *  - the RTSP lease is fully independent of the HTTP lease (H-2).
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var leaseFailures = 0

private fun assertL(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { leaseFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // ---- C-1: same-port reuse bumps the lease (stale deferred stop no-ops) ----
    val lease = ServerLease()
    assertL("lease starts at generation 0 (HTTP server never started)", lease.currentGen() == 0L)
    val g1 = lease.acquire()
    val g2 = lease.acquire()
    assertL("each acquire (start OR same-port reuse) returns a strictly newer gen", g1 == 1L && g2 == 2L && g2 > g1, "g1=$g1 g2=$g2")
    assertL("preempted session's stale deferred stop no-ops", !lease.invalidateIfCurrent(g1))
    assertL("stale stop is idempotent (still no-ops)", !lease.invalidateIfCurrent(g1))
    assertL("current owner's deferred stop succeeds", lease.invalidateIfCurrent(g2))
    assertL("gen advanced past the stopped generation", lease.currentGen() > g2, "gen=${lease.currentGen()}")
    assertL("a stop token is single-use", !lease.invalidateIfCurrent(g2))

    // Deterministic interleaving: stop -> start keeps the gen strictly monotonic.
    val seq = ServerLease()
    val a = seq.acquire()
    val b = seq.acquire()
    assertL("preempted session's stop no-ops after reuse", !seq.invalidateIfCurrent(a))
    assertL("successor's stop stops", seq.invalidateIfCurrent(b))
    val c = seq.acquire()
    assertL("gen strictly increases across stop + start", c == 4L, "c=$c")

    // ---- multithreaded hammer: no lost stop, no successor kill ----
    val hammered = ServerLease()
    val acquired = ConcurrentSkipListSet<Long>()
    val hammerThreads = 8
    val iterations = 2000
    val threads = (0 until hammerThreads).map { t ->
        Thread {
            repeat(iterations) { i ->
                val g = hammered.acquire()
                acquired.add(g)
                if ((t + i) % 3 == 0) {
                    // Deferred stop: only ever succeeds while g is still the newest gen.
                    hammered.invalidateIfCurrent(g)
                }
            }
        }
    }
    threads.forEach { it.start() }
    threads.forEach { it.join() }
    assertL("hammer: every acquire returned a unique, never-repeated gen", acquired.size == hammerThreads * iterations, "unique=${acquired.size}")
    // The current gen (or its post-stop successor) is the ONLY gen that may still stop —
    // every other acquired gen is stale and must no-op, or a successor could be killed.
    val currentAfterHammer = hammered.currentGen()
    var staleStopWon = false
    for (g in acquired) {
        if (g == currentAfterHammer) continue
        if (hammered.invalidateIfCurrent(g)) staleStopWon = true
    }
    assertL("hammer: no stale gen can stop after the fact (cannot kill a successor)", !staleStopWon)
    val finalGen = hammered.acquire()
    assertL("hammer: no lost stop — the current owner can always still stop", hammered.invalidateIfCurrent(finalGen))

    // ---- H-2: the RTSP lease is independent of the HTTP server lease ----
    val httpLease = ServerLease()
    val rtspLease = ServerLease()
    val httpGen = httpLease.acquire()
    val rtspGen = rtspLease.acquire()
    assertL(
        "RTSP lease issues its own gen 1 even when the HTTP lease never started (never piggybacks on HTTP gen 0)",
        rtspGen == 1L && httpLease.currentGen() == httpGen
    )
    httpLease.acquire() // successor HTTP session bumps the HTTP lease only
    assertL("HTTP lease bump does not invalidate the RTSP token", rtspLease.invalidateIfCurrent(rtspGen))
    assertL("HTTP lease bump did invalidate the older HTTP token", !httpLease.invalidateIfCurrent(httpGen))

    println(if (leaseFailures == 0) "SERVER_LEASE G0: ALL PASS" else "SERVER_LEASE G0: $leaseFailures FAILURE(S)")
    if (leaseFailures > 0) kotlin.system.exitProcess(1)
}
