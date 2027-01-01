package com.entropic.cast.probe

/**
 * Pure verdict of the VPN/proxy classification: OK (no interception verdict), UNREACHABLE, or VPN_BLOCKED.
 * Kept separate from `WarningSeverity` — this is a wire-behavior classification that
 * feeds `proxyIntercepted`, not a UI badge on its own.
 */
enum class VpnVerdict { OK, UNREACHABLE, VPN_BLOCKED }

/**
 * Pure behavioral classifier for local VPN / proxy LAN interception from the measured
 * HTTP-probe pattern of a TCP port sweep (audit M-14, revised in R3-M13).
 *
 * Wire rationale for the thresholds (kept deliberately conservative and honest):
 *  - A local VPN/firewall interceptor ACCEPTS every TCP connect (its local proxy socket
 *    takes the SYN) and then kills or stalls the actual LAN request. Its signature is
 *    open-but-HTTP-dead ports, including at least one TCP RST, with a BROAD open-port
 *    footprint — the interceptor answers SYN on everything.
 *  - R3-M13: the round-2 lowering to a flat "6 dead ports" fired on daemon-rich TVs
 *    whose non-HTTP daemons (554, 5000, 7236, 7678, 9000, ...) legitimately RST a plain
 *    `GET /` — six RSTs discarded the whole probe result as "VPN blocked". The all-dead
 *    + reset pattern must now ALSO show either the interceptor's broad footprint
 *    ([BROAD_FOOTPRINT_OPEN_PORTS]+ total open ports) or the legacy large sample
 *    ([LEGACY_LARGE_SAMPLE]+ probed). A narrow all-dead pattern stays ambiguous (no
 *    verdict) — the honest trade-off is that a narrow SELECTIVE interceptor is no
 *    longer flagged by the behavioral signal alone.
 *  - ALL probed ports must be dead: a LAN where any TV HTTP daemon still answers
 *    through the VPN is not fully intercepted.
 *  - At least one RESET is required: an interceptor actively kills connections, while a
 *    silent firewall drop or a sleeping daemon just times out — that stays ambiguous
 *    (no verdict) rather than a false VPN accusation.
 *  - R3-M13b: a phone-side RFC 6598 CGNAT link address (100.64.0.0/10, e.g. a
 *    Tailscale/overlay renumbering) is a SUFFICIENT signal on its own — that is the
 *    documented "CGNAT check on the phone's own link" and applies ONLY to the phone's
 *    IP ([phoneIp]), never to a TV's IP found in log text.
 */
object VpnHeuristics {

    /** Minimum HTTP-probed open ports before an all-dead pattern counts as interception evidence. */
    const val MIN_INTERCEPT_SAMPLE = 6

    /**
     * Broad open-port footprint that distinguishes a SYN-accepting interceptor from a
     * daemon-rich TV: interceptors answer on (nearly) every port, TVs open a handful.
     */
    const val BROAD_FOOTPRINT_OPEN_PORTS = 10

    /** The legacy large-sample bar: at this sample size, all-dead + reset is evidence on its own. */
    const val LEGACY_LARGE_SAMPLE = 15

    /**
     * @param openPortCount total TCP-open ports found by the sweep (0 -> UNREACHABLE)
     * @param httpProbedCount open ports that were actually probed with a plain HTTP GET
     * @param httpDeadCount HTTP probes that produced no usable HTTP reply (reset OR read timeout)
     * @param httpResetCount subset of the dead probes that were terminated by a TCP reset
     * @param phoneIp the PHONE's own link address ("" when unknown) — never a TV's IP
     */
    fun classify(
        openPortCount: Int,
        httpProbedCount: Int,
        httpDeadCount: Int,
        httpResetCount: Int,
        phoneIp: String = ""
    ): VpnVerdict {
        if (openPortCount <= 0) return VpnVerdict.UNREACHABLE
        if (phoneIp.isNotBlank() && LanPrefix.isCgnat(phoneIp)) return VpnVerdict.VPN_BLOCKED
        val allDeadPattern = httpProbedCount >= MIN_INTERCEPT_SAMPLE &&
            httpDeadCount >= httpProbedCount &&
            httpResetCount > 0
        val broadEnough = openPortCount >= BROAD_FOOTPRINT_OPEN_PORTS || httpProbedCount >= LEGACY_LARGE_SAMPLE
        return if (allDeadPattern && broadEnough) VpnVerdict.VPN_BLOCKED else VpnVerdict.OK
    }
}
