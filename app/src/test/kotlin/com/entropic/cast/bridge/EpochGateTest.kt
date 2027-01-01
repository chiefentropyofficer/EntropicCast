package com.entropic.cast.bridge

/**
 * M-22 regression gate for the stop-cancels-in-flight-starts epoch gate.
 *
 * The two audit races, modeled exactly as CastBridgeRuntime uses the gate:
 *  (a) Stop tapped while the consent dialog is up, then consent granted — the late
 *      grant must not start a cast (startCast captured a token; stopCast bumped).
 *  (b) stopCast lands mid-startup — the worker must not publish PHASE_CASTING or any
 *      other state field afterwards (token captured before launch, re-checked before
 *      every publication).
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

fun main() {
    val gate = EpochGate()

    // ------------------------------------------ 1. Basics
    val t0 = gate.begin()
    check("begin() returns the initial epoch (0)", t0 == 0L, "got $t0")
    check("Captured token is current before any bump", gate.isCurrent(t0))
    val e1 = gate.bump()
    check("bump() returns the new, increased epoch", e1 == 1L && e1 > t0, "got $e1")
    check("A single bump invalidates the pre-bump token", !gate.isCurrent(t0))
    check("A fresh capture after the bump is current", gate.isCurrent(gate.begin()))
    check("current() matches the bumped epoch", gate.current() == e1)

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
    gate.bump() // clean up for the next section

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

    // A grant that is NOT followed by a stop still launches and publishes normally.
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
    check("begin() after the bumps returns the newest epoch", gate.begin() == m3)

    // ------------------------------------------ 5. Interleaved starts: one stop cancels ALL in-flight starts
    val s1 = gate.begin()
    val s2 = gate.begin()
    check("Two starts without a stop share the same epoch", s1 == s2 && gate.isCurrent(s1))
    gate.bump()
    check("One stop invalidates every in-flight token", !gate.isCurrent(s1) && !gate.isCurrent(s2))

    // ------------------------------------------ 6. Fresh gate instance is independent
    val gate2 = EpochGate()
    check("A fresh gate starts at epoch 0", gate2.begin() == 0L && gate2.isCurrent(0L))
    gate.bump()
    check("Bumping one gate never affects another instance", gate2.isCurrent(0L))

    println(if (failures == 0) "EPOCH GATE M-22: ALL PASS" else "EPOCH GATE M-22: $failures FAILURE(S)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
