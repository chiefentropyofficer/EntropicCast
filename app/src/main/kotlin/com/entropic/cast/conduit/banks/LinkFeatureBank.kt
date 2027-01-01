package com.entropic.cast.conduit.banks

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastProbeKernelId
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.FeatureConstructorBank
import com.entropic.cast.conduit.SinkVector

/**
 * Bank 1 (Slot 0: LINK) — Physical IP & RF envelope constructors.
 * Measures link topology and enforces bitrate ceiling physics; never touches media or TV brands.
 */
object LinkFeatureBank : FeatureConstructorBank {
    override val bankId = "bank_link_physical"
    override val label = "Physical Link Constructors"

    override fun matches(vec: SinkVector): Boolean = vec.targetHost.isNotBlank() && !vec.proxyIntercepted

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> {
        if (slot != CastSlot.LINK) return emptyList()
        return listOf(
            CastRecipe(
                id = "LINK_WIFI_SOFTAP",
                slot = CastSlot.LINK,
                bankId = bankId,
                title = "Direct Wi-Fi SoftAP (No Internet)",
                shortLabelTag = "SoftAP",
                description = "Direct point-to-point dongle/display AP bound to wlan0 without internet validation.",
                orderHint = 100,
                // R6-H2: keyed on the internet CLAIM, not validation — an infrastructure
                // WLAN during an ISP outage / captive portal / validation lag still claims
                // INTERNET and must keep its LAN recipes; only a true SoftAP dongle (no
                // claim at all) solves to the SoftAP envelope.
                requires = { v, _ -> v.wifiConnected && !v.internetClaimedOrValidated && v.targetHost.isNotBlank() },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_SOFTAP_UNVALIDATED),
                params = mapOf("linkType" to "softap"),
                probeKernel = CastProbeKernelId.W0_LINK_REACH
            ),
            CastRecipe(
                id = "LINK_WIFI_LAN_5G",
                slot = CastSlot.LINK,
                bankId = bankId,
                title = "5 GHz Home WLAN",
                shortLabelTag = "5GHz WLAN",
                description = "High-throughput 5 GHz LAN link (12 Mbps encoder ceiling).",
                orderHint = 90,
                requires = { v, _ -> v.wifiConnected && v.internetClaimedOrValidated && v.frequencyMhz >= 4900 && v.targetHost.isNotBlank() },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_LAN_5G),
                params = mapOf("linkType" to "lan_5g"),
                probeKernel = CastProbeKernelId.W0_LINK_REACH
            ),
            CastRecipe(
                id = "LINK_WIFI_LAN_24G",
                slot = CastSlot.LINK,
                bankId = bankId,
                title = "2.4 GHz Home WLAN",
                shortLabelTag = "2.4GHz WLAN",
                description = "2.4 GHz LAN link with RSSI-adaptive bitrate ceiling.",
                orderHint = 80,
                requires = { v, _ -> v.wifiConnected && v.internetClaimedOrValidated && v.frequencyMhz in 1..4899 && v.targetHost.isNotBlank() },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_LAN_24G),
                params = mapOf("linkType" to "lan_24g"),
                probeKernel = CastProbeKernelId.W0_LINK_REACH
            ),
            CastRecipe(
                id = "LINK_MANUAL_DIRECT",
                slot = CastSlot.LINK,
                bankId = bankId,
                title = "Direct LAN Target IP",
                shortLabelTag = "Direct LAN",
                description = "Direct target host without Wi-Fi band metadata.",
                orderHint = 60,
                requires = { v, _ -> v.targetHost.isNotBlank() },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_MANUAL),
                params = mapOf("linkType" to "manual"),
                probeKernel = CastProbeKernelId.W0_LINK_REACH
            )
        )
    }
}
