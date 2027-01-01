package com.entropic.cast.capture

/**
 * H-5 regression gate for the process-wide capture-ownership refcount guarding the ONE
 * ScreenCaptureService foreground service.
 *
 * Scenario under test (audit H-5): MainActivity and CastBridgeRuntime each own a
 * ScreenCaptureHub while ScreenCaptureService's foreground state is process-global.
 * When a second consented projection makes Android 14+ auto-stop the first, the dying
 * session's release must NOT stop the FGS while the new projection still holds a
 * refcount; only the last release may stop it. ScreenCaptureService.stop()'s guard is
 * modeled here exactly as implemented: "stop allowed iff activeCount == 0".
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

fun main() {
    // ------------------------------------------ 1. Basic register/unregister
    val own = CaptureOwnership()
    check("Registry starts with zero active sessions", own.activeCount == 0, "got ${own.activeCount}")
    check("acquire returns the new refcount (1)", own.acquire(1) == 1)
    check("activeCount reflects one registered session", own.activeCount == 1)
    check("isActive sees the registered session", own.isActive(1))
    check("release returns the remaining refcount (0)", own.release(1) == 0)
    check("activeCount back to zero after the last release", own.activeCount == 0)

    // ------------------------------------------ 2. H-5 core: dying session must not kill the FGS
    // UI hub (session 1) is casting; the user consents to a bridge cast (session 2);
    // the second getMediaProjection() auto-stops session 1's projection, so session 1
    // releases while session 2 is still live.
    own.acquire(1)
    own.acquire(2)
    check("Two concurrent owners count as two", own.activeCount == 2)
    val countAfterFirstRevoke = own.release(1)
    val stopAllowedAfterFirstRevoke = countAfterFirstRevoke == 0
    check("H-5: first owner's revoke leaves a live refcount", countAfterFirstRevoke == 1, "got $countAfterFirstRevoke")
    check(
        "H-5: FGS stop guard keeps the service while session 2 is live",
        !stopAllowedAfterFirstRevoke,
        "stop allowed with ${own.activeCount} session(s) active"
    )
    check("H-5: last release drops the count to zero", own.release(2) == 0)
    check("H-5: FGS stop allowed only after the final release", own.activeCount == 0)

    // Reverse handover (bridge cast active, UI cast takes over) is symmetric.
    own.acquire(2)
    own.acquire(1)
    check("H-5: reverse handover — bridge's revoke keeps the UI refcount", own.release(2) == 1)
    check("H-5: reverse handover — final UI release reaches zero", own.release(1) == 0)

    // ------------------------------------------ 3. Double / spurious release is a safe no-op
    own.acquire(1)
    own.release(1)
    check("Double release is a safe no-op", own.release(1) == 0)
    check("Spurious release of an unknown session is a safe no-op", own.release(99) == 0)
    check("No-op releases never resurrect a session", !own.isActive(1) && !own.isActive(99))
    check("No-op releases never drive the count negative", own.activeCount == 0)

    // ------------------------------------------ 4. Duplicate acquire / re-acquire
    own.acquire(1)
    own.acquire(1)
    check("Duplicate acquire of a live session does not double-count", own.activeCount == 1)
    own.release(1)
    check("One release fully retires a duplicated session", own.activeCount == 0 && !own.isActive(1))
    own.acquire(1)
    check("Re-acquire after a full release works", own.activeCount == 1 && own.isActive(1))
    own.release(1)

    // ------------------------------------------ 5. Three concurrent owners
    own.acquire(1)
    own.acquire(2)
    own.acquire(3)
    check("Three owners count as three", own.activeCount == 3)
    check("Middle owner's revoke keeps two live", own.release(2) == 2)
    check("First owner's revoke keeps one live", own.release(1) == 1)
    check("Final owner's revoke reaches zero", own.release(3) == 0)

    // ------------------------------------------ 6. Session ids and the process instance
    val a = CaptureOwnership.newSessionId()
    val b = CaptureOwnership.newSessionId()
    val c = CaptureOwnership.newSessionId()
    check("newSessionId issues unique ids", a != b && b != c && a != c, "got $a/$b/$c")
    val before = CaptureOwnership.PROCESS.activeCount
    CaptureOwnership.PROCESS.acquire(77)
    check(
        "Process registry acquire/release round-trips",
        CaptureOwnership.PROCESS.activeCount == before + 1 && CaptureOwnership.PROCESS.release(77) == before
    )
    check("Process registry back to its prior count", CaptureOwnership.PROCESS.activeCount == before)

    // ------------------------------------------ 7. Atomicity under concurrent hammering
    // 4 threads x 500 acquire/release cycles of distinct ids must end at exactly zero
    // (the registry is hit from binder threads, the main thread and pacer threads).
    val hammer = CaptureOwnership()
    val threads = (1..4).map { t ->
        Thread {
            repeat(500) { i ->
                val id = t * 1_000_000 + i
                hammer.acquire(id)
                hammer.release(id)
            }
        }
    }
    threads.forEach { it.start() }
    threads.forEach { it.join(10_000L) }
    check("Concurrent hammering leaves no leaked registrations", hammer.activeCount == 0, "got ${hammer.activeCount}")
    check("Concurrent hammering finished (no dead/stuck threads)", threads.all { !it.isAlive })

    println(if (failures == 0) "CAPTURE OWNERSHIP H-5: ALL PASS" else "CAPTURE OWNERSHIP H-5: $failures FAILURE(S)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
