package com.entropic.cast.bridge

/**
 * M-22 + R3-M7 regression gate for the bridge cast epoch gate.
 *
 * The two audit races, modeled exactly as CastBridgeRuntime uses the gate:
 *  (a) Stop tapped while the consent dialog is up, then consent granted — the late
 *      grant must not start a cast (startCast captured a token; stopCast bumped).
 *  (b) stopCast lands mid-startup — the worker must not publish PHASE_CASTING or any
 *      other state field afterwards (token captured before launch, re-checked before
 *      every publication).
 * R3-M7: begin() BUMPS — every start owns a uniquely fresh token, so two OVERLAPPING
 * starts (no intervening stop) are mutually exclusive too: the second start invalidates
 * the first exactly like a stop would, instead of both passing every gate on the same
 * shared token and tearing down each other's live session.
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

fun main() {
    val gate = EpochGate()

    // ------------------------------------------ 1. Basics (R3-M7: begin bumps)
    val t0 = gate.begin()
    check("begin() returns a fresh, uniquely-owned token (first = 1)", t0 == 1L, "got $t0")
    check("Captured token is current before any further begin/bump", gate.isCurrent(t0))
    val e1 = gate.bump()
    check("bump() returns the new, increased epoch", e1 == 2L && e1 > t0, "got $e1")
    check("A single bump invalidates the pre-bump token", !gate.isCurrent(t0))
    val t1 = gate.begin()
    check("A fresh capture after the bump is current", gate.isCurrent(t1))
    check("current() matches the newest epoch", gate.current() == t1)

    // ------------------------------------------ 2. Race (a): stop during consent -> later grant must not start
    // startCast captures its token and hands EntropicUI a PendingIntent; the user taps
    // Stop while the system dialog is up (stopCast bumps); the grant arrives afterwards
    // and onMediaProjectionResult re-checks the captured token before launching.
    val startToken = gate.begin()
    gate.bump() // stopCast() while the consent dialog is up
    var grantLaunchedCast = false
    if (gate.isCurrent(startToken)) grantLaunchedCast = true
    check("Race (a): stop during consent invalidates the start token", !gate.isCurrent(startToken))
    check("Race (a): the late grant must not start a cast", !grantLaunchedCast)
    val retryToken = gate.begin()
    check("Race (a): a fresh start after the stop is allowed again", gate.isCurrent(retryToken))

    // ------------------------------------------ 3. Race (b): stop mid-startup -> worker must not publish
    // launchWithPermission captured the token before the worker ran; stopCast lands
    // while startPipeline is mid-handshake; the worker re-checks before publishing
    // PHASE_CASTING.
    val workerToken = gate.begin()
    var publishedCasting = false
    // ... worker runs launcher.startPipeline(...) ...
    gate.bump() // stopCast() lands mid-startup
    // ... onStartOutcome arrives; worker re-checks before publishing:
    if (gate.isCurrent(workerToken)) publishedCasting = true
    check("Race (b): worker must not publish CASTING after a mid-startup stop", !publishedCasting)

    // The same re-check gates the pre-launch path (before hub.startSession/startPipeline).
    val token2 = gate.begin()
    var launched = false
    gate.bump()
    if (gate.isCurrent(token2)) launched = true
    check("Race (b): pre-launch re-check refuses to launch after a stop", !launched)

    // A grant that is NOT followed by a stop/bump still launches and publishes normally.
    val okToken = gate.begin()
    var publishedOk = false
    if (gate.isCurrent(okToken)) publishedOk = true
    check("No-stop start path publishes normally (no false cancellation)", publishedOk && gate.isCurrent(okToken))

    // ------------------------------------------ 4. Monotonicity and multi-bump invalidation
    val m0 = gate.current()
    val m1 = gate.bump()
    val m2 = gate.bump()
    val m3 = gate.bump()
    check("Epoch increases strictly monotonically", m0 < m1 && m1 < m2 && m2 < m3, "$m0/$m1/$m2/$m3")
    check(
        "Every older token stays dead after later bumps; only the newest is current",
        !gate.isCurrent(m0) && !gate.isCurrent(m1) && !gate.isCurrent(m2) && gate.isCurrent(m3)
    )
    check("begin() after the bumps returns a NEWEST-plus-one token (never re-shares)", gate.begin() == m3 + 1L)

    // ------------------------------------------ 5. R3-M7: overlapping starts are mutually exclusive
    // Two start_cast intents without an intervening stop (double Cast tap, both consents
    // granted): each begin() owns a unique token; the SECOND start invalidates the
    // first's, so only one pipeline can ever proceed past the gates.
    val s1 = gate.begin()
    val s2 = gate.begin()
    check("R3-M7: two overlapping starts own DIFFERENT tokens (no sharing)", s1 != s2 && s2 > s1, "s1=$s1 s2=$s2")
    check("R3-M7: the earlier start's token is dead once the second begins", !gate.isCurrent(s1))
    check("R3-M7: only the newest start's token is current", gate.isCurrent(s2))
    gate.bump()
    check("One stop still invalidates every in-flight token", !gate.isCurrent(s2))

    // ------------------------------------------ 6. Fresh gate instance is independent
    val gate2 = EpochGate()
    val f0 = gate2.begin()
    check("A fresh gate's first begin() is 1 and current", f0 == 1L && gate2.isCurrent(f0), "got $f0")
    gate.bump()
    check("Bumping one gate never affects another instance", gate2.isCurrent(f0))

    println(if (failures == 0) "EPOCH GATE M-22: ALL PASS" else "EPOCH GATE M-22: $failures FAILURE(S)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
