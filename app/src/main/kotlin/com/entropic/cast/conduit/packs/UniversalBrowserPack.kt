package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector

/**
 * Universal zero-install Browser / QR Mirror pack (ALWAYS available on any LAN display!).
 *
 * Runs EntropicDirect v2 (`/direct`) + zero-codec MJPEG (`/live.mjpeg`) on the phone's LAN HTTP server
 * and displays the short LAN URL + scannable QR code so ANY TV/box/PC with a web browser (Fire TV Silk,
 * Skyworth/JVC browser, Hisense, Apple/Windows/Linux desktop, hotel TV) gets instant zero-lag HD mirroring
 * even when every vendor remote-launch port is locked or absent.
 *
 * Ranked cleanly as `LOW_LATENCY` (priority 48) when a direct zero-touch auto-launcher (AirPlay, Tizen,
 * Cast v2, webOS, VIDAA) is present so automated drivers always take #1, while guaranteeing ConduitCube
 * NEVER dead-ends with 0 adapters on any unknown display!
 */
object UniversalBrowserPack : ReceiverPack {
    override val packId = "universal_browser_direct"
    override val label = "Universal EntropicDirect (Any Browser / QR)"

    override fun matches(vec: SinkVector): Boolean =
        vec.targetHost.isNotBlank() && !vec.proxyIntercepted && !vec.drmWallDetected

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> {
        val hasAutoZeroLag = vec.hasAirPlayPorts || vec.hasDynamicAirPlayPort || vec.hasTizenRemote || vec.hasWebOsSsap || vec.hasHisenseVidaa || vec.hasGoogleCast
        // Keep below automatic zero-touch launchers, but above viewing-floor fallbacks when no auto launcher exists
        val basePrio = if (hasAutoZeroLag) 42 else 68
        val laneClass = if (hasAutoZeroLag) LatencyClass.VIEWING_FLOOR else LatencyClass.LOW_LATENCY

        return when (slot) {
            CastSlot.TRUST -> listOf(
                CastRecipe(
                    id = "TRUST_UNIVERSAL_BROWSER",
                    slot = CastSlot.TRUST,
                    packId = packId,
                    title = "Universal LAN Browser (QR / URL)",
                    description = "Open LAN HTTP/WebSocket server — works on any TV, Fire Stick Silk, Android TV browser, or desktop.",
                    priority = basePrio,
                    requires = { v, caps -> CastCapToken.LINK_READY in caps && v.targetHost.isNotBlank() },
                    provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_UNIVERSAL_BROWSER),
                    params = mapOf("authMode" to "universal_browser"),
                    weightPoints = 10,
                    realizationRatio = 0.88
                )
            )

            CastSlot.TALK -> listOf(
                CastRecipe(
                    id = "TALK_UNIVERSAL_DIRECT_QR",
                    slot = CastSlot.TALK,
                    packId = packId,
                    title = "Open URL / QR -> EntropicDirect (/direct)",
                    description = "Starts local EntropicDirect v2 server and displays scannable QR + LAN URL for any browser.",
                    priority = basePrio,
                    requires = { _, caps -> CastCapToken.TRUST_UNIVERSAL_BROWSER in caps },
                    provides = setOf(CastCapToken.UNIVERSAL_BROWSER_READY),
                    params = mapOf("lane" to "universal_direct"),
                    latencyClass = laneClass,
                    weightPoints = 20,
                    realizationRatio = 0.90
                )
            )

            CastSlot.VIDEO -> listOf(
                CastRecipe(
                    id = "VIDEO_UNIVERSAL_DIRECT_HD",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = "HD Direct Push + Crisp Settle (WebP/JPEG)",
                    description = "Zero-buffer 1.28M px motion + 140ms q=94 crisp settle frame (auto WebP/JPEG).",
                    priority = basePrio,
                    requires = { _, caps -> CastCapToken.UNIVERSAL_BROWSER_READY in caps },
                    provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                    params = mapOf("lane" to "universal_direct", "width" to "1504", "height" to "848", "fps" to "30"),
                    weightPoints = 20,
                    realizationRatio = 0.92
                )
            )

            CastSlot.PACK -> listOf(
                CastRecipe(
                    id = "PACK_UNIVERSAL_DIRECT_WS",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "EntropicDirect v2 Canvas Push (/direct)",
                    description = "Zero-buffer WebP/JPEG Canvas push (~60–120 ms) + /live.mjpeg fallback.",
                    priority = basePrio,
                    requires = { _, caps -> CastCapToken.UNIVERSAL_BROWSER_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_DIRECT_FRAME_READY),
                    params = mapOf("lane" to "universal_direct", "path" to "/direct"),
                    latencyClass = laneClass,
                    weightPoints = 15,
                    realizationRatio = 0.92
                )
            )

            CastSlot.SEND -> listOf(
                CastRecipe(
                    id = "SEND_UNIVERSAL_WS_PUSH",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "LAN WebSocket Paint-ACK Push",
                    description = "1-2 frame Paint-ACK flow control with zero media prebuffer.",
                    priority = basePrio,
                    requires = { _, caps -> CastCapToken.UNIVERSAL_BROWSER_READY in caps && CastCapToken.PACK_DIRECT_FRAME_READY in caps },
                    provides = setOf(CastCapToken.SEND_WS_LOW_LAT),
                    params = mapOf("queueDepth" to "2"),
                    latencyClass = laneClass,
                    weightPoints = 15,
                    realizationRatio = 0.92
                )
            )

            CastSlot.SUSTAIN -> listOf(
                CastRecipe(
                    id = "SUSTAIN_UNIVERSAL_WS_PING",
                    slot = CastSlot.SUSTAIN,
                    packId = packId,
                    title = "WS Ping/Pong Keepalive",
                    description = "Keeps browser mirror alive on static screens and closes cleanly on Stop.",
                    priority = basePrio,
                    requires = { _, caps -> CastCapToken.UNIVERSAL_BROWSER_READY in caps && CastCapToken.SEND_WS_LOW_LAT in caps },
                    provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                    params = mapOf("hbMs" to "2500"),
                    weightPoints = 10,
                    realizationRatio = 0.90
                )
            )

            else -> emptyList()
        }
    }
}
