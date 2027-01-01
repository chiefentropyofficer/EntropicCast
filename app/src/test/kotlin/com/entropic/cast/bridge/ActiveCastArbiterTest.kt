package com.entropic.cast.bridge

/**
 * M-24 regression gate for the single-cast arbiter between the app UI ("ui") and the
 * headless bridge runtime ("bridge").
 *
 * Contract under test: a new claimant PREEMPTS the current owner — the previous owner's
 * onPreempted hook runs synchronously on the claiming thread so it stops its cast
 * cleanly; release is idempotent; a release after preemption (or by a non-owner) is a
 * no-op; a same-owner re-claim refreshes the hook without preempting itself; and a
 * mis-wired hook that re-claims from inside preemption cannot recurse forever.
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

fun main() {
    val arb = ActiveCastArbiter()

    // ------------------------------------------ 1. Basic claim/release
    check("No owner initially", arb.currentOwner() == null, "got ${arb.currentOwner()}")
    var uiHookCount = 0
    arb.claim("ui") { uiHookCount++ }
    check("Claim sets the owner", arb.currentOwner() == "ui")
    check("First claim on an empty arbiter dispatches nothing", uiHookCount == 0, "hook ran $uiHookCount time(s)")
    arb.release("ui")
    check("Release clears the owner", arb.currentOwner() == null)
    arb.release("ui")
    check("Release is idempotent", arb.currentOwner() == null)

    // ------------------------------------------ 2. Preemption is synchronous
    var bridgeHookDone = false
    arb.claim("bridge") { bridgeHookDone = true }
    check("Bridge claim takes over the empty arbiter", arb.currentOwner() == "bridge")
    var uiHookRan = 0
    arb.claim("ui") { uiHookRan++ }
    check(
        "Preemption dispatches the previous owner's hook synchronously (before claim returns)",
        bridgeHookDone,
        "bridge hook had not run when claim('ui') returned"
    )
    check("Preempting claim installs the new owner", arb.currentOwner() == "ui")
    check(
        "Preempting claim runs the PREVIOUS owner's hook, not its own newly registered one",
        uiHookRan == 0,
        "new owner's own hook ran $uiHookRan time(s)"
    )

    // ------------------------------------------ 3. Release semantics after preemption
    arb.release("bridge")
    check("Release by an already-preempted owner is a no-op (new owner survives)", arb.currentOwner() == "ui")
    arb.release("bridge")
    check("Repeated stale releases stay no-ops", arb.currentOwner() == "ui")
    arb.release("ui")
    check("Real owner's release clears the claim", arb.currentOwner() == null)

    // Release by a non-owner never clears the real owner.
    arb.claim("ui") { }
    arb.release("bridge")
    check("Release by a non-owner is ignored", arb.currentOwner() == "ui")
    arb.release("ui")

    // ------------------------------------------ 4. Same-owner re-claim refreshes the hook
    var hookA = 0
    var hookB = 0
    arb.claim("ui") { hookA++ }
    arb.claim("ui") { hookB++ }
    check("Re-claim by the current owner does not invoke the old hook", hookA == 0, "hookA=$hookA")
    check("Re-claim by the current owner keeps the owner in place", arb.currentOwner() == "ui")
    arb.claim("bridge") { }
    check("Preemption after a re-claim invokes the REFRESHED hook only", hookB == 1 && hookA == 0, "A=$hookA B=$hookB")
    arb.release("bridge")

    // ------------------------------------------ 5. Recursion guard: hook that re-claims must not hang
    var nestedClaimReturned = false
    var nestedDispatchHappened = false
    arb.claim("outer") {
        // A mis-wired preemption stop path that (against the wiring contract) re-claims
        // from inside its own dispatch: must not recurse forever.
        arb.claim("inner") { nestedDispatchHappened = true }
        nestedClaimReturned = true
    }
    arb.claim("challenger") { }
    check("Re-entrancy guard: the nested claim returns instead of recursing", nestedClaimReturned)
    check(
        "Re-entrancy guard: nested claim takes ownership without dispatching",
        arb.currentOwner() == "inner" && !nestedDispatchHappened,
        "owner=${arb.currentOwner()} dispatched=$nestedDispatchHappened"
    )
    arb.release("inner")

    // The guard resets after the preemption completes: the next takeover dispatches again.
    var xHook = 0
    arb.claim("x") { xHook++ }
    arb.claim("y") { }
    check("Guard resets — the next preemption dispatches normally again", xHook == 1, "x hook ran $xHook time(s)")
    arb.release("y")

    // ------------------------------------------ 6. Multi-owner ping-pong keeps exactly one winner
    var uiStops = 0
    var bridgeStops = 0
    arb.claim("ui") { uiStops++ }
    arb.claim("bridge") { bridgeStops++ }
    check("Bridge takeover stops the UI cast exactly once", uiStops == 1 && bridgeStops == 0, "ui=$uiStops bridge=$bridgeStops")
    arb.claim("ui") { uiStops++ }
    check("UI takeover stops the bridge cast exactly once", bridgeStops == 1 && uiStops == 1, "ui=$uiStops bridge=$bridgeStops")
    arb.claim("bridge") { bridgeStops++ }
    check("Second bridge takeover stops the new UI cast exactly once", uiStops == 2 && bridgeStops == 1, "ui=$uiStops bridge=$bridgeStops")
    check("Ping-pong ends with the last claimant owning the cast", arb.currentOwner() == "bridge")
    arb.release("bridge")

    // ------------------------------------------ 7. Concurrent claiming stays consistent
    val shared = ActiveCastArbiter()
    val done = java.util.concurrent.atomic.AtomicInteger(0)
    val workers = (1..3).map { t ->
        Thread {
            repeat(200) { _ ->
                shared.claim("owner-$t") { }
                shared.release("owner-$t")
            }
            done.incrementAndGet()
        }
    }
    workers.forEach { it.start() }
    workers.forEach { it.join(10_000L) }
    check("Concurrent claim/release finishes without deadlock", done.get() == 3)
    check("Concurrent claim/release leaves no owner behind", shared.currentOwner() == null, "got ${shared.currentOwner()}")

    // ------------------------------------------ 8. R4-8 claim tokens
    // A stale same-tag start must only be able to drop ITS OWN registration — the single
    // owner tag alone cannot distinguish it from the newer same-tag claim that replaced it.
    val tok = ActiveCastArbiter()
    val staleToken = tok.claim("bridge") { }
    check("Claim returns a token", staleToken > 0, "token=$staleToken")
    // A newer bridge start re-claims the same tag (hook refresh, no dispatch).
    var newerHook = 0
    val newerToken = tok.claim("bridge") { newerHook++ }
    check("Newer same-tag claim gets a distinct token", newerToken != staleToken, "$staleToken vs $newerToken")
    check("Newer claim keeps the tag", tok.currentOwner() == "bridge")
    // The STALE start's token-checked release must NOT drop the newer claim.
    tok.release("bridge", staleToken)
    check("R4-8: stale token-checked release leaves the newer same-tag claim in place", tok.currentOwner() == "bridge")
    // The newer claim's own token-checked release does clear it.
    tok.release("bridge", newerToken)
    check("R4-8: current token's release clears the claim", tok.currentOwner() == null)
    // The token-less stop-path release still drops whatever the tag holds (stopBridgeCast
    // semantics: nothing of that owner is live anymore).
    val t2 = tok.claim("bridge") { }
    tok.release("bridge")
    check("R4-8: token-less release (stop path) still clears the tag", tok.currentOwner() == null)
    // Token mismatch across owners stays a no-op (owner check first).
    val t3 = tok.claim("ui") { }
    tok.release("bridge", t2)
    check("R4-8: token release by a non-owner is still a no-op", tok.currentOwner() == "ui")
    tok.release("ui", t3)
    check("R4-8: token cleanup", tok.currentOwner() == null)

    // ------------------------------------------ 9. R5-2: currentClaimTokenOf (stop-path snapshot)
    // A stop path snapshots its token at entry, then releases token-checked AFTER the
    // heavy teardown — the snapshot must return -1 for a non-owner and the LIVE token
    // for the owner, and the R5-2 interleaving (newer same-tag claim during teardown)
    // must survive the stale stop's release.
    val tok2 = ActiveCastArbiter()
    check("R5-2: currentClaimTokenOf is -1 with no owner", tok2.currentClaimTokenOf("bridge") == -1L)
    val stopToken = tok2.claim("bridge") { }
    check("R5-2: currentClaimTokenOf returns the live claim's token for the owner",
        tok2.currentClaimTokenOf("bridge") == stopToken, "got ${tok2.currentClaimTokenOf("bridge")} want $stopToken")
    check("R5-2: currentClaimTokenOf is -1 for a non-owner while another owns",
        tok2.currentClaimTokenOf("ui") == -1L)
    // The R5-2 interleaving: a quick re-tap re-claims the same tag DURING the stop's
    // teardown (stopAll join) — the newer claim gets a fresh token.
    val reToken = tok2.claim("bridge") { }
    check("R5-2: re-claim during teardown mints a distinct token", reToken != stopToken)
    // The stale stop's token-checked release (snapshot taken at ENTRY) must not drop it.
    tok2.release("bridge", stopToken)
    check("R5-2: stale stop's token-checked release leaves the re-claim live", tok2.currentOwner() == "bridge")
    check("R5-2: snapshot after re-claim returns the NEW token",
        tok2.currentClaimTokenOf("bridge") == reToken)
    tok2.release("bridge", reToken)
    check("R5-2: the re-claim's own release clears it", tok2.currentOwner() == null)
    check("R5-2: -1 token degrades to the tag-only no-op for a non-owner",
        run { tok2.release("bridge", -1L); tok2.currentOwner() == null })

    println(if (failures == 0) "ACTIVE CAST ARBITER M-24: ALL PASS" else "ACTIVE CAST ARBITER M-24: $failures FAILURE(S)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
