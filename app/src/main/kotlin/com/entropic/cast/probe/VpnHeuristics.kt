package com.entropic.cast.probe

/**
 * Pure verdict of the VPN/proxy classification: OK (no interception verdict), UNREACHABLE, or VPN_BLOCKED.
 * Kept separate from `WarningSeverity` — this is a wire-behavior classification that
 * feeds `proxyIntercepted`, not a UI badge on its own.
 */
enum class VpnVerdict { OK, UNREACHABLE, VPN_BLOCKED }

/**
 * Pure behavioral classifier for local VPN / proxy LAN interception from the measured
 * HTTP-probe pattern of a TCP port sweep (audit M-14).
 *
 * Wire rationale for the thresholds (kept deliberately conservative and honest):
 *  - A local VPN/firewall interceptor ACCEPTS every TCP connect (its local proxy socket
 *    takes the SYN) and then kills or stalls the actual LAN request. Its signature is
 *    open-but-HTTP-dead ports, including at least one TCP RST.
 *  - The legacy heuristic (>= 15 HTTP-probed open ports, all dead, >= 1 reset) missed
 *    selective interceptors that only hijack a handful of ports: those devices fell
 *    through to `⚠ Unreachable` instead of `⚠ VPN blocked`. The minimum sample is
 *    lowered to [MIN_INTERCEPT_SAMPLE] = 6.
 *  - ALL probed ports must be dead: a LAN where any TV HTTP daemon still answers
 *    through the VPN is not fully intercepted, and a few dead ports alone can equally
 *    be honest silent daemons on a real TV.
 *  - At least one RESET is required: an interceptor actively kills connections, while a
 *    silent firewall drop or a sleeping daemon just times out — that stays ambiguous
 *    (no verdict) rather than a false VPN accusation.
 *
 * The RFC 6598 100.64.0.0/10 CGNAT check is deliberately NOT part of this classifier:
 * it applies only to the PHONE's own link addresses
 * (`WifiTargetManager.isPhoneIpInCgnatRange`), never to a TV's IP found in log text.
 */
object VpnHeuristics {

    /** Minimum HTTP-probed open ports before an all-dead pattern counts as interception evidence. */
    const val MIN_INTERCEPT_SAMPLE = 6

    /**
     * @param openPortCount total TCP-open ports found by the sweep (0 -> UNREACHABLE)
     * @param httpProbedCount open ports that were actually probed with a plain HTTP GET
     * @param httpDeadCount HTTP probes that produced no usable HTTP reply (reset OR read timeout)
     * @param httpResetCount subset of the dead probes that were terminated by a TCP reset
     */
    fun classify(
        openPortCount: Int,
        httpProbedCount: Int,
        httpDeadCount: Int,
        httpResetCount: Int
    ): VpnVerdict = when {
        openPortCount <= 0 -> VpnVerdict.UNREACHABLE
        httpProbedCount >= MIN_INTERCEPT_SAMPLE &&
            httpDeadCount >= httpProbedCount &&
            httpResetCount > 0 -> VpnVerdict.VPN_BLOCKED
        else -> VpnVerdict.OK
    }
}
