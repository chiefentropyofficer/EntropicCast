package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector

/**
 * Always-active pack covering the LINK slot and the honest DRM/auth wall gate.
 */
object UniversalLinkPack : ReceiverPack {
    override val packId = "universal_link"
    override val label = "Universal Link & Trust Gate"

    override fun matches(vec: SinkVector): Boolean = true

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.LINK -> listOf(
            CastRecipe(
                id = "LINK_SOFTAP_BOUND",
                slot = CastSlot.LINK,
                packId = packId,
                title = "SoftAP Direct Link",
                description = "No-internet receiver hotspot bound directly to gateway IP.",
                priority = 100,
                requires = { v, _ -> v.wifiConnected && !v.hasInternet && v.targetHost.isNotBlank() && v.targetHost == v.gatewayIp },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_SOFTAP_UNVALIDATED),
                params = mapOf("linkType" to "softap"),
                weightPoints = 10,
                realizationRatio = 0.95
            ),
            CastRecipe(
                id = "LINK_LAN_5G",
                slot = CastSlot.LINK,
                packId = packId,
                title = "Home WLAN (5/6 GHz)",
                description = "Shared 5 GHz or 6 GHz Wi-Fi LAN link.",
                priority = 95,
                requires = { v, _ -> v.wifiConnected && (v.frequencyMhz in 4900..5900 || v.frequencyMhz >= 5925) && v.targetHost.isNotBlank() },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_LAN_5G),
                params = mapOf("linkType" to "lan_5g"),
                weightPoints = 10,
                realizationRatio = 1.0
            ),
            CastRecipe(
                id = "LINK_LAN_24G",
                slot = CastSlot.LINK,
                packId = packId,
                title = "Home WLAN (2.4 GHz)",
                description = "Shared 2.4 GHz Wi-Fi LAN link.",
                priority = 85,
                requires = { v, _ -> v.wifiConnected && v.frequencyMhz in 2400..2500 && v.targetHost.isNotBlank() },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_LAN_24G),
                params = mapOf("linkType" to "lan_24g"),
                weightPoints = 10,
                realizationRatio = 0.85
            ),
            CastRecipe(
                id = "LINK_MANUAL_DIRECT",
                slot = CastSlot.LINK,
                packId = packId,
                title = "Manual Target IP",
                description = "Explicitly entered IP (used when radio metadata is hidden).",
                priority = 50,
                requires = { v, _ -> v.targetHost.isNotBlank() },
                provides = setOf(CastCapToken.LINK_READY, CastCapToken.LINK_MANUAL),
                params = mapOf("linkType" to "manual"),
                weightPoints = 10,
                realizationRatio = 0.80
            )
        )

        CastSlot.TRUST -> listOf(
            CastRecipe(
                id = "TRUST_REFUSE_DRM_WALL",
                slot = CastSlot.TRUST,
                packId = packId,
                title = "Closed Auth / DRM Wall",
                description = "Receiver requires FairPlay/HAP or Cast TLS — refused honestly.",
                priority = 10,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.drmWallDetected },
                provides = setOf(CastCapToken.TRUST_BLOCKED_DRM),
                latencyClass = LatencyClass.BLOCKED,
                weightPoints = 10,
                realizationRatio = 0.0
            )
        )

        else -> emptyList()
    }
}
