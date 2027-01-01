package com.entropic.cast.probe

/**
 * Pure router-gateway exclusion policy for the known-LAN-display store (audit M-12).
 *
 * The "never pre-fill the WLAN gateway as a display" guard used to be keyed on internet
 * validation (`if (link.hasInternet) link.gatewayIp else ""`), so an ISP outage on an
 * infrastructure LAN (hasInternet=false) re-enabled the exact router-IP poisoning a
 * prior commit fixed: a router answering SSDP with IGD/DIAL/MediaRenderer-ish STs got
 * remembered as a "Recent on this Wi-Fi" display row.
 *
 * The decision is now keyed on the LINK KIND, determined by
 * `WifiTargetManager.isCurrentLinkSoftAp()` from the network's capabilities:
 *  - Infrastructure WLAN (the connected network still CLAIMS `NET_CAPABILITY_INTERNET`,
 *    regardless of whether validation currently succeeds — an ISP outage only clears
 *    VALIDATED): the gateway is ALWAYS excluded.
 *  - Direct SoftAP dongle link (the connected network does not claim internet at all):
 *    the gateway is KEPT — the gateway IS the dongle this app must target.
 */
object RouterGuardPolicy {

    /**
     * @param isSoftAp true when the current Wi-Fi link is a direct SoftAP dongle link
     * @param gatewayIp the link's gateway IP (null/blank when unknown)
     * @return the IP that must be excluded from remembered/recent displays;
     *         "" excludes nothing (SoftAP keeps the dongle gateway as a candidate)
     */
    fun excludeGatewayIp(isSoftAp: Boolean, gatewayIp: String?): String {
        val gw = gatewayIp.orEmpty().trim()
        if (gw.isEmpty()) return ""
        return if (isSoftAp) "" else gw
    }
}
