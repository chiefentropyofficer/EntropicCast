package com.entropic.cast.probe

/**
 * Pure verdict of the VPN/proxy classification: OK (no interception verdict), UNREACHABLE, or VPN_BLOCKED.
 * Kept separate from `WarningSeverity` — this is a wire-behavior classification that
 * feeds `proxyIntercepted`, not a UI badge on its own.
 */
enum class VpnVerdict { OK, UNREACHABLE, VPN_BLOCKED }

/**
 * Pure behavioral classifier for local VPN / proxy LAN interception from the measured
 * HTTP-probe pattern of a TCP port sweep (audit M-14, revised in R3-M13, R4-1 and R4-12).
 *
 * Wire rationale for the thresholds (kept deliberately conservative and honest):
 *  - A local VPN/firewall interceptor ACCEPTS every TCP connect (its local proxy socket
 *    takes the SYN) and then kills or stalls the actual LAN request. Its signature is
 *    open-but-HTTP-dead ports, including at least one TCP RST, seen across a BROAD
 *    sample of the HTTP-probed open ports.
 *  - ALL probed ports must be dead: a LAN where any TV HTTP daemon still answers
 *    through the VPN is not fully intercepted.
 *  - At least one RESET is required: an interceptor actively kills connections, while a
 *    silent firewall drop or a sleeping daemon just times out — that stays ambiguous
 *    (no verdict) rather than a false VPN accusation.
 *  - R3-M13: a NARROW all-dead pattern is a daemon-rich TV, not a VPN verdict — TVs
 *    legitimately RST a plain `GET /` on their non-HTTP daemons (554, 5000, 7236,
 *    9000, ...), and six such RSTs must not discard the whole probe result.
 *  - R4-12: the breadth bar is measured in HTTP-PROBED ports
 *    ([BROAD_FOOTPRINT_PROBED_PORTS]+ probed), not raw open ports — the old
 *    openPortCount term let a daemon-rich TV with >=10 OPEN ports (mostly TLS/binary
 *    short-circuits and RST-ing daemons) count as "broad" while only a handful were
 *    actually probed. An interceptor's breadth is visible in what was probed and died,
 *    because it kills every probe — a TV's is not, because its HTTP daemons answer.
 *  - R4-1 (HIGH): a phone-side RFC 6598 CGNAT link address (100.64.0.0/10) is a
 *    CORROBORATING signal, never a sufficient one. Consumer ISPs hand out 100.64.0.0/10
 *    to ordinary LAN clients with no VPN anywhere (Starlink routers in bypass mode, some
 *    5G-home CPE in IP-passthrough) — as a sufficient verdict the check made the app
 *    wrongly unusable on an entire class of real home LANs, and it MISSED the overlay
 *    case it was named for (Tailscale renumbers the tun interface while the Wi-Fi link
 *    stays 192.168.x). With CGNAT present, the all-dead+reset pattern at the minimum
 *    sample is enough (the suspicion is elevated, so less behavioral evidence tips it)
 *    — but a healthy sweep (any port answering) is NEVER discarded on the link address
 *    alone, and the link address alone never produces a verdict.
 */
object VpnHeuristics {

    /** Minimum HTTP-probed open ports before an all-dead pattern counts as interception evidence. */
    const val MIN_INTERCEPT_SAMPLE = 6

    /**
     * R4-12: breadth bar in HTTP-PROBED ports. An interceptor takes the SYN on (nearly)
     * every port and kills every actual request, so >=10 probed open ports that ALL died
     * with at least one reset is its fingerprint; a TV whose 10+ open ports include its
     * HTTP daemons answers on at least one of them and stays OK.
     */
    const val BROAD_FOOTPRINT_PROBED_PORTS = 10

    /**
     * R8-M3: the dead-probe count fed into [classify] must include the accept-then-FIN
     * interceptor shape — a TCP-open port whose GET returned ZERO bytes
     * ([PortVerdict.TCP_ONLY_SILENT]). "No usable HTTP reply" covers the clean silent
     * EOF exactly as it covers reset and read timeout; the old inline count in
     * CastProbeEngine omitted the silent verdict, so a mostly-FIN interceptor that
     * reset at least one connection could never reach the all-dead pattern and escaped
     * classification entirely (no `⚠ VPN blocked` badge; the solver then ran against
     * dead lanes). A FIN-only interceptor with zero resets still stays OK by design —
     * the >=1 reset stays the corroborating kill signal.
     */
    fun deadHttpProbeCount(probes: List<com.entropic.cast.model.PortProbeResult>): Int = probes.count {
        it.verdict == com.entropic.cast.model.PortVerdict.CLOSED_OR_REFUSED ||
            it.verdict == com.entropic.cast.model.PortVerdict.TIMEOUT ||
            it.verdict == com.entropic.cast.model.PortVerdict.TCP_ONLY_SILENT
    }

    /**
     * @param openPortCount total TCP-open ports found by the sweep (0 -> UNREACHABLE)
     * @param httpProbedCount open ports that were actually probed with a plain HTTP GET
     * @param httpDeadCount HTTP probes that produced no usable HTTP reply (reset OR read timeout)
     * @param httpResetCount subset of the dead probes that were terminated by a TCP reset
     * @param phoneIp the PHONE's own link address ("" when unknown) — never a TV's IP.
     * R4-1: only corroborates (see class doc); never sufficient on its own.
     */
    fun classify(
        openPortCount: Int,
        httpProbedCount: Int,
        httpDeadCount: Int,
        httpResetCount: Int,
        phoneIp: String = ""
    ): VpnVerdict {
        if (openPortCount <= 0) return VpnVerdict.UNREACHABLE
        val allDeadPattern = httpProbedCount >= MIN_INTERCEPT_SAMPLE &&
            httpDeadCount >= httpProbedCount &&
            httpResetCount > 0
        if (!allDeadPattern) {
            // R4-1: a healthy or ambiguous sweep is NEVER discarded — not even on a
            // CGNAT-renumbered link. The link address can only tip an already-suspicious
            // pattern over the line, never create one.
            return VpnVerdict.OK
        }
        val broadProbed = httpProbedCount >= BROAD_FOOTPRINT_PROBED_PORTS
        val linkCgnat = phoneIp.isNotBlank() && LanPrefix.isCgnat(phoneIp)
        // R4-12: breadth is probed evidence. R4-1: CGNAT corroborates at the minimum
        // sample (6) instead of the breadth bar (10).
        return if (broadProbed || linkCgnat) VpnVerdict.VPN_BLOCKED else VpnVerdict.OK
    }

    /**
     * R5-13: true when a VPN_BLOCKED verdict for these inputs was decided by CGNAT link
     * CORROBORATION rather than probed breadth — i.e. the all-dead+reset pattern held,
     * the probed sample sits below the breadth bar, and the phone's link address is
     * inside 100.64.0.0/10. Callers log/qualify the verdict with this basis:
     * corroboration is the classifier's least-certain path, because consumer CPE
     * (Starlink bypass, 5G-home IP-passthrough) assigns this range with no VPN at all.
     */
    fun decidedByCgnatCorroboration(httpProbedCount: Int, phoneIp: String): Boolean =
        httpProbedCount >= MIN_INTERCEPT_SAMPLE &&
            httpProbedCount < BROAD_FOOTPRINT_PROBED_PORTS &&
            phoneIp.isNotBlank() &&
            LanPrefix.isCgnat(phoneIp)
}
