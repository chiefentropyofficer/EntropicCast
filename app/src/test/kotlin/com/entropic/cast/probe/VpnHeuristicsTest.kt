package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit M-14 (revised in R3-M13): the pure VPN-interception
 * classifier combines the all-dead + reset pattern with either a BROAD open-port
 * footprint (interceptors accept SYN on nearly everything) or the legacy large
 * sample — a narrow all-dead pattern is a daemon-rich TV, not a VPN verdict — and
 * treats a phone-side RFC 6598 CGNAT link address as a sufficient signal on its own.
 * Plain offline hosts stay Unreachable, healthy TVs and ambiguous patterns stay OK.
 */
private var vpnFailures = 0

private fun assertVpn(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { vpnFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // Interceptor with a broad footprint: all HTTP probed dead + resets + many open ports.
    assertVpn(
        "Broad interceptor (6 dead of 6 probed, 1 reset, 10+ open) classifies VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 12, httpProbedCount = 6, httpDeadCount = 6, httpResetCount = 1) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "Broad interceptor with dead+reset mix (7 of 7 dead, 14 open)",
        VpnHeuristics.classify(openPortCount = 14, httpProbedCount = 7, httpDeadCount = 7, httpResetCount = 2) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "Full interceptor (whole sweep open, 35 probed, all dead) still classifies VPN_BLOCKED",
        VpnHeuristics.classify(openPortCount = 58, httpProbedCount = 35, httpDeadCount = 35, httpResetCount = 12) == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "Legacy-scale case (15+ probed, all dead, resets) classifies VPN_BLOCKED even with a small open set",
        VpnHeuristics.classify(openPortCount = 16, httpProbedCount = 15, httpDeadCount = 15, httpResetCount = 3) == VpnVerdict.VPN_BLOCKED
    )

    // R3-M13: the daemon-rich TV false positive — narrow all-dead pattern with resets
    // (six RST-ing non-HTTP daemons on a TV with few other open ports) is NOT a VPN.
    assertVpn(
        "R3-M13: daemon-rich TV (6 dead of 6, resets, only 6-9 open) stays OK",
        VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 6, httpDeadCount = 6, httpResetCount = 6) == VpnVerdict.OK
    )
    assertVpn(
        "R3-M13: narrow all-dead below the broad-footprint bar stays OK",
        VpnHeuristics.classify(openPortCount = 9, httpProbedCount = 9, httpDeadCount = 9, httpResetCount = 4) == VpnVerdict.OK
    )

    // R3-M13b: the phone's own CGNAT link address is a sufficient signal on its own.
    assertVpn(
        "R3-M13b: phone IP inside 100.64.0.0/10 -> VPN_BLOCKED even with a quiet sweep",
        VpnHeuristics.classify(openPortCount = 4, httpProbedCount = 2, httpDeadCount = 0, httpResetCount = 0, phoneIp = "100.100.1.7") == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "R3-M13b: phone IP inside the CGNAT block lower bound (100.64.0.1)",
        VpnHeuristics.classify(openPortCount = 4, httpProbedCount = 2, httpDeadCount = 0, httpResetCount = 0, phoneIp = "100.64.0.1") == VpnVerdict.VPN_BLOCKED
    )
    assertVpn(
        "R3-M13b: ordinary phone IP (192.168.x.x) adds no CGNAT signal",
        VpnHeuristics.classify(openPortCount = 8, httpProbedCount = 6, httpDeadCount = 6, httpResetCount = 6, phoneIp = "192.168.1.20") == VpnVerdict.OK
    )
    assertVpn(
        "R3-M13b: 100.127.255.255 is inside the /10; 100.128.0.1 is outside",
        VpnHeuristics.classify(openPortCount = 4, httpProbedCount = 2, httpDeadCount = 0, httpResetCount = 0, phoneIp = "100.127.255.255") == VpnVerdict.VPN_BLOCKED &&
            VpnHeuristics.classify(openPortCount = 4, httpProbedCount = 2, httpDeadCount = 0, httpResetCount = 0, phoneIp = "100.128.0.1") == VpnVerdict.OK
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
        "Thresholds: MIN=6, BROAD_FOOTPRINT=10, LEGACY=15",
        VpnHeuristics.MIN_INTERCEPT_SAMPLE == 6 &&
            VpnHeuristics.BROAD_FOOTPRINT_OPEN_PORTS == 10 &&
            VpnHeuristics.LEGACY_LARGE_SAMPLE == 15
    )

    println(if (vpnFailures == 0) "VPN_HEURISTICS G0: ALL PASS" else "VPN_HEURISTICS G0: $vpnFailures FAILURE(S)")
    if (vpnFailures > 0) kotlin.system.exitProcess(1)
}
