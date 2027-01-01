package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit M-14 (revised in R3-M13, re-encoded in R4-1/R4-12): the
 * pure VPN-interception classifier requires the all-dead + reset pattern across a BROAD
 * sample of HTTP-PROBED ports (breadth is probed evidence, not raw open-port count —
 * a daemon-rich TV with >=10 open non-HTTP daemons is not an interceptor), and treats a
 * phone-side RFC 6598 CGNAT link address as CORROBORATION at the minimum sample —
 * never as a sufficient signal on its own (consumer CPE assigns 100.64.0.0/10 with no
 * VPN at all; a healthy sweep is never discarded on the link address alone).
 * Plain offline hosts stay Unreachable, healthy TVs and ambiguous patterns stay OK.
 */
private var vpnFailures = 0

private fun assertVpn(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { vpnFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // Interceptor with broad PROBED evidence: many probed ports, all dead, resets.
    assertVpn(
        "Full interceptor (whole sweep open, 35 probed, all dead) still classifies VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 58, httpProbedCount = 35, httpDeadCount = 35, httpResetCount = 12) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "Legacy-scale case (15+ probed, all dead, resets) classifies VPN_BLOCKED even with a small open set",
        VpnHeuristics.classify(openPortCount = 16, httpProbedCount = 15, httpDeadCount = 15, httpResetCount = 3) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "R4-12: breadth bar is inclusive (exactly 10 probed, all dead, reset) -> VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 12, httpProbedCount = 10, httpDeadCount = 10, httpResetCount = 1) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "R4-12: 9 probed all-dead + resets falls below the probed-breadth bar -> OK",
        VpnHeuristics.classify(openPortCount = 12, httpProbedCount = 9, httpDeadCount = 9, httpResetCount = 4) == VpnVerdict.OK
    )

    // R3-M13: the daemon-rich TV false positive — narrow all-dead pattern with resets
    // (six RST-ing non-HTTP daemons on a TV with few other open ports) is NOT a VPN.
    assertVpn(
        "R3-M13: daemon-rich TV (6 dead of 6, resets, only 6-9 open) stays OK",
        VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 6, httpDeadCount = 6, httpResetCount = 6) == VpnVerdict.OK
    )
    assertVpn(
        "R3-M13: narrow all-dead below the breadth bar stays OK",
        VpnHeuristics.classify(openPortCount = 9, httpProbedCount = 9, httpDeadCount = 9, httpResetCount = 4) == VpnVerdict.OK
    )

    // R4-12: the one-size-up false positive — a TV with MANY open ports (TLS/binary
    // short-circuits + RST-ing daemons) whose small PROBED subset all dies. The old
    // openPortCount>=10 term classified this as VPN; breadth must be probed evidence.
    assertVpn(
        "R4-12: daemon-rich TV with 14 open ports but only 7 probed (all dead) stays OK",
        VpnHeuristics.classify(openPortCount = 14, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 2) == VpnVerdict.OK
    )
    assertVpn(
        "R4-12: 20 open ports (16 TLS/binary) with 6 probed all-dead stays OK",
        VpnHeuristics.classify(openPortCount = 20, httpProbedCount = 6, httpDeadCount = 6, httpResetCount = 6) == VpnVerdict.OK
    )

    // R4-1 (HIGH): the phone's own CGNAT link address CORROBORATES — never suffices.
    assertVpn(
        "R4-1: CGNAT link alone with a quiet sweep (no probed ports) -> OK, never VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 4, httpProbedCount = 2, httpDeadCount = 0, httpResetCount = 0, phoneIp = "100.100.1.7") == VpnVerdict.OK
    )
    assertVpn(
        "R4-1: CGNAT link with a HEALTHY sweep (some probes alive) -> OK — a healthy sweep is never discarded",
        VpnHeuristics.classify(openPortCount = 12, httpProbedCount = 6, httpDeadCount = 3, httpResetCount = 2, phoneIp = "100.64.0.1") == VpnVerdict.OK
    )
    assertVpn(
        "R4-1: CGNAT corroborates an all-dead+reset pattern at the minimum sample (6 probed) -> VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 6, httpDeadCount = 6, httpResetCount = 6, phoneIp = "100.100.1.7") == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "R4-1: CGNAT does NOT waive the minimum sample (5 probed all-dead) -> OK",
        VpnHeuristics.classify(openPortCount = 6, httpProbedCount = 5, httpDeadCount = 5, httpResetCount = 5, phoneIp = "100.64.0.1") == VpnVerdict.OK
    )
    assertVpn(
        "R4-1: CGNAT does NOT waive the reset requirement (all dead, no reset) -> OK",
        VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 0, phoneIp = "100.127.255.255") == VpnVerdict.OK
    )
    assertVpn(
        "R4-1: /10 upper bound — 100.127.255.255 corroborates a 7-probed all-dead pattern; 100.128.0.1 does not",
        VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 2, phoneIp = "100.127.255.255") == VpnVerdict.VPN_BLOCKED &&
            VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 2, phoneIp = "100.128.0.1") == VpnVerdict.OK
    )
    assertVpn(
        "R4-1: /10 lower bound — 100.64.0.1 corroborates; an ordinary 192.168.x link does not",
        VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 2, phoneIp = "100.64.0.1") == VpnVerdict.VPN_BLOCKED &&
            VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 2, phoneIp = "192.168.1.20") == VpnVerdict.OK
    )

    // Plain offline host: nothing answered TCP at all -> Unreachable (never VPN).
    assertVpn(
        "Plain offline host (0 open ports) classifies UNREACHABLE",
        VpnHeuristics.classify(openPortCount = 0, httpProbedCount = 0, httpDeadCount = 0, httpResetCount = 0) == VpnVerdict.UNREACHABLE
    )

    // Healthy TV: some HTTP daemons answer through the LAN -> no interception verdict.
    assertVpn(
        "Healthy TV (3 of 8 HTTP probes alive) classifies OK",
        VpnHeuristics.classify(openPortCount = 12, httpProbedCount = 8, httpDeadCount = 5, httpResetCount = 2) == VpnVerdict.OK
    )

    // Honest ambiguity guards.
    assertVpn(
        "Below the 6-port minimum sample (5 dead with resets) -> no verdict",
        VpnHeuristics.classify(openPortCount = 5, httpProbedCount = 5, httpDeadCount = 5, httpResetCount = 4) == VpnVerdict.OK
    )
    assertVpn(
        "All-dead WITHOUT any reset (silent daemons, ambiguous) -> no verdict",
        VpnHeuristics.classify(openPortCount = 19, httpProbedCount = 9, httpDeadCount = 9, httpResetCount = 0) == VpnVerdict.OK
    )
    assertVpn(
        "Dead count below probed count with reset support still needs ALL dead",
        VpnHeuristics.classify(openPortCount = 10, httpProbedCount = 7, httpDeadCount = 6, httpResetCount = 3) == VpnVerdict.OK
    )

    // Documented threshold constants stay honest.
    assertVpn(
        "Thresholds: MIN=6, BROAD_FOOTPRINT_PROBED=10 (LEGACY subsumed by the probed-breadth bar in R4-12)",
        VpnHeuristics.MIN_INTERCEPT_SAMPLE == 6 &&
            VpnHeuristics.BROAD_FOOTPRINT_PROBED_PORTS == 10
    )

    // R5-13: the deciding-basis query. Corroboration (probed below the breadth bar +
    // CGNAT link) is the classifier's least-certain path — callers must be able to say
    // so in their logs/badges instead of asserting interception with full confidence.
    assertVpn(
        "R5-13: a below-breadth all-dead sample with a CGNAT link IS corroboration-decided",
        VpnHeuristics.decidedByCgnatCorroboration(6, "100.64.0.1") &&
            VpnHeuristics.decidedByCgnatCorroboration(9, "100.100.1.7")
    )
    assertVpn(
        "R5-13: breadth-decided verdicts (>=10 probed) are NOT corroboration-decided even on a CGNAT link",
        !VpnHeuristics.decidedByCgnatCorroboration(10, "100.100.1.7") &&
            !VpnHeuristics.decidedByCgnatCorroboration(35, "100.127.255.255")
    )
    assertVpn(
        "R5-13: no CGNAT link -> never corroboration-decided",
        !VpnHeuristics.decidedByCgnatCorroboration(7, "192.168.1.20") &&
            !VpnHeuristics.decidedByCgnatCorroboration(7, "")
    )
    assertVpn(
        "R5-13: below the minimum sample -> never corroboration-decided (no verdict is possible at all)",
        !VpnHeuristics.decidedByCgnatCorroboration(5, "100.64.0.1")
    )
    assertVpn(
        "R5-13: consistency with classify — every corroboration-decided case that shows the all-dead+reset pattern yields VPN_BLOCKED, and the basis flag matches the (6..9)-probed CGNAT corroboration assertions above",
        VpnHeuristics.classify(8, 6, 6, 6, phoneIp = "100.100.1.7") == VpnVerdict.VPN_BLOCKED &&
            VpnHeuristics.decidedByCgnatCorroboration(6, "100.100.1.7") &&
            VpnHeuristics.classify(8, 9, 9, 4, phoneIp = "100.64.0.1") == VpnVerdict.VPN_BLOCKED &&
            VpnHeuristics.decidedByCgnatCorroboration(9, "100.64.0.1")
    )

    println(if (vpnFailures == 0) "VPN_HEURISTICS G0: ALL PASS" else "VPN_HEURISTICS G0: $vpnFailures FAILURE(S)")
    if (vpnFailures > 0) kotlin.system.exitProcess(1)
}
