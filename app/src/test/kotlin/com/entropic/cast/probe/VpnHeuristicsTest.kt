package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit M-14: the pure VPN-interception classifier must catch
 * selective interceptors (>= 6 open-but-HTTP-dead ports with at least one reset —
 * the old >= 15-probed-ports gate missed them), keep classifying plain offline hosts
 * as Unreachable, and stay silent (OK) for healthy TVs and ambiguous silent-daemon
 * patterns.
 */
private var vpnFailures = 0

private fun assertVpn(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { vpnFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // Selective interceptor (the headline M-14 case): 6 open-but-HTTP-dead ports -> VPN,
    // previously mis-badged as "Unreachable" because the legacy gate required >= 15.
    assertVpn(
        "Selective interceptor (6 dead ports, 1 reset) classifies VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 6, httpProbedCount = 6, httpDeadCount = 6, httpResetCount = 1) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "Selective interceptor with dead+reset mix (5 timeouts + 2 resets of 7 probed)",
        VpnHeuristics.classify(openPortCount = 7, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 2) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "Full interceptor (whole sweep open, 35 probed, all dead) still classifies VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 58, httpProbedCount = 35, httpDeadCount = 35, httpResetCount = 12) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "Legacy-scale case (15+ probed, all dead, resets) still classifies VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 20, httpProbedCount = 15, httpDeadCount = 15, httpResetCount = 3) == VpnVerdict.VPN_BLOCKED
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

    // Honest ambiguity guards: below-minimum samples and all-silent patterns stay OK.
    assertVpn(
        "Below the 6-port minimum sample (5 dead with resets) -> no verdict",
        VpnHeuristics.classify(openPortCount = 5, httpProbedCount = 5, httpDeadCount = 5, httpResetCount = 4) == VpnVerdict.OK
    )
    assertVpn(
        "All-dead WITHOUT any reset (silent daemons, ambiguous) -> no verdict",
        VpnHeuristics.classify(openPortCount = 9, httpProbedCount = 9, httpDeadCount = 9, httpResetCount = 0) == VpnVerdict.OK
    )
    assertVpn(
        "Dead count below probed count with reset support still needs ALL dead",
        VpnHeuristics.classify(openPortCount = 10, httpProbedCount = 7, httpDeadCount = 6, httpResetCount = 3) == VpnVerdict.OK
    )

    // Documented threshold constant stays honest (>= 6, down from the legacy 15).
    assertVpn("MIN_INTERCEPT_SAMPLE is 6 (documented selective-interceptor threshold)", VpnHeuristics.MIN_INTERCEPT_SAMPLE == 6)

    println(if (vpnFailures == 0) "VPN_HEURISTICS G0: ALL PASS" else "VPN_HEURISTICS G0: $vpnFailures FAILURE(S)")
    if (vpnFailures > 0) kotlin.system.exitProcess(1)
}
