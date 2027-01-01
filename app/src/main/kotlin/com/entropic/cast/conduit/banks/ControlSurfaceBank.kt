package com.entropic.cast.conduit.banks

import com.entropic.cast.conduit.AutomationTier
import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastProbeKernelId
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.FeatureConstructorBank
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.conduit.TalkProtocol
import com.entropic.cast.stream.CastV2Protocol

/**
 * Bank 2 (Slots 1:AUTH, 2:CONTROL, 3:SURFACE, 7:LIFECYCLE) — Thin protocol-feature constructors.
 *
 * ZERO video, container, or media transport logic lives here!
 * Every protocol atom simply:
 *  1. Matches its exact probed wire features in [SinkVector] (verified by W1 micro-kernels).
 *  2. Grants one of the 5 universal RenderSurfaces (`SURFACE_*`) + typed wire constraints (`CONSTR_*`).
 *  3. Binds its matching graceful teardown constructor in Slot 7 (`SUSTAIN`).
 *
 * Brand-blind [MediaPipelineBank] then automatically threads Slots 4..6 onto any granted surface.
 */
object ControlSurfaceBank : FeatureConstructorBank {
    override val bankId = "bank_control_surface"
    override val label = "Protocol Control & RenderSurface Constructors"

    override fun matches(vec: SinkVector): Boolean = vec.targetHost.isNotBlank() && !vec.proxyIntercepted

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
        CastSlot.TRUST -> authRecipes(vec)
        CastSlot.TALK -> controlRecipes(vec)
        CastSlot.SURFACE -> surfaceRecipes(vec)
        CastSlot.SUSTAIN -> lifecycleRecipes()
        else -> emptyList()
    }

    private fun authRecipes(vec: SinkVector): List<CastRecipe> {
        val out = ArrayList<CastRecipe>(10)
        if (vec.hasGoogleCast) {
            out += CastRecipe(
                id = "AUTH_CAST_V2_TLS",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "Google Cast v2 TLS (:8009)",
                shortLabelTag = "Cast TLS",
                description = "Standard Cast v2 TLS + device-auth channel (zero receiver APK).",
                orderHint = 100,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasGoogleCast },
                provides = setOf(CastCapToken.AUTH_CAST_TLS),
                params = mapOf("authMode" to "cast_v2_tls"),
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasAirPlayPorts) {
            out += CastRecipe(
                id = "AUTH_AIRPLAY_CLEAR",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "AirPlay Unencrypted Clear (7000+7100)",
                shortLabelTag = "AirPlay Clear",
                description = "Confirmed unencrypted /stream.xml 200 OK + RTSP 7000 open.",
                orderHint = 100,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasAirPlayPorts },
                provides = setOf(CastCapToken.AUTH_AIRPLAY_CLEAR),
                params = mapOf("authMode" to "airplay_clear"),
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasDynamicAirPlayPort) {
            out += CastRecipe(
                id = "AUTH_AIRPLAY_OPEN_CRYPTO",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "AirPlay Open Pairing (et=0 / HAP)",
                shortLabelTag = "AirPlay Open",
                description = "Lawful open pairing (Curve25519 / HAP Transient 3939) on dynamic AirPlay port.",
                orderHint = 95,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasDynamicAirPlayPort },
                provides = setOf(CastCapToken.AUTH_AIRPLAY_OPEN_CRYPTO),
                params = mapOf("authMode" to "airplay_open_crypto"),
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasTizenRemote) {
            out += CastRecipe(
                id = "AUTH_TIZEN_REMOTE",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "Tizen LAN Remote (Pair once)",
                shortLabelTag = "Tizen Auth",
                description = "Samsung TV remote WebSocket (:8002 WSS / :8001 WS) with cached token.",
                orderHint = 92,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasTizenRemote },
                provides = setOf(CastCapToken.AUTH_TIZEN_REMOTE),
                params = mapOf("authMode" to "tizen_remote_allow"),
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasWebOsSsap) {
            out += CastRecipe(
                id = "AUTH_WEBOS_SSAP",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "LG webOS SSAP Pair (Accept once)",
                shortLabelTag = "webOS Pair",
                description = "LG Connect Apps LAN WebSocket (:3001/:3000) with cached client-key.",
                orderHint = 90,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasWebOsSsap },
                provides = setOf(CastCapToken.AUTH_WEBOS_SSAP),
                params = mapOf("authMode" to "webos_ssap"),
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasVidaaOpenMqtt) {
            out += CastRecipe(
                id = "AUTH_VIDAA_OPEN_MQTT",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "VIDAA Open Local MQTT (:36669)",
                shortLabelTag = "VIDAA MQTT",
                description = "W1-verified open local RemoteNow MQTT broker (no mTLS cert wall).",
                orderHint = 88,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasVidaaOpenMqtt },
                provides = setOf(CastCapToken.AUTH_VIDAA_OPEN_MQTT),
                params = mapOf("authMode" to "vidaa_mqtt_open"),
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasDlnaPort || vec.verifiedRokuChannelId.isNotBlank() || !vec.drmWallDetected) {
            out += CastRecipe(
                id = "AUTH_OPEN_LAN",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "Open LAN Endpoint",
                shortLabelTag = "Open LAN",
                description = "Unauthenticated local LAN protocol (UPnP / Roku ECP / Browser QR / WFD).",
                orderHint = 70,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && !v.drmWallDetected },
                provides = setOf(CastCapToken.AUTH_OPEN),
                params = mapOf("authMode" to "open_lan"),
                probeKernel = CastProbeKernelId.NONE
            )
        }
        if (vec.drmWallDetected) {
            out += CastRecipe(
                id = "TRUST_REFUSE_DRM_WALL",
                slot = CastSlot.TRUST,
                bankId = bankId,
                title = "Blocked: FairPlay / Closed DRM",
                shortLabelTag = "DRM Blocked",
                description = "Receiver requires FairPlay/closed DRM with no open casting lane.",
                orderHint = 10,
                requires = { v, caps -> CastCapToken.LINK_READY in caps && v.drmWallDetected },
                provides = setOf(CastCapToken.AUTH_BLOCKED_DRM),
                params = mapOf("authMode" to "blocked_drm"),
                latencyClass = LatencyClass.BLOCKED
            )
        }
        return out
    }

    private fun controlRecipes(vec: SinkVector): List<CastRecipe> {
        val out = ArrayList<CastRecipe>(12)
        if (vec.hasCastStreaming0F5096E8) {
            out += CastRecipe(
                id = "CTRL_CAST_STREAMING_0F5096E8",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "Google Cast Mirroring (0F5096E8)",
                shortLabelTag = "Google Cast (0F5096E8)",
                description = "Stock OpenScreen Cast Streaming OFFER/ANSWER over :8009 -> UDP encrypted H.264 RTP.",
                orderHint = 100,
                requires = { v, caps -> CastCapToken.AUTH_CAST_TLS in caps && v.hasCastStreaming0F5096E8 },
                provides = setOf(CastCapToken.CTRL_CAST_STREAMING),
                params = mapOf("castAppId" to CastV2Protocol.APP_CHROME_MIRRORING),
                talkProtocol = TalkProtocol.GOOGLE_CAST_STREAMING,
                automationTier = AutomationTier.ZERO_TOUCH,
                latencyClass = LatencyClass.REALTIME_MIRROR,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasAirPlayPorts) {
            out += CastRecipe(
                id = "CTRL_AIRPLAY_CLASSIC_7000",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "AirPlay Classic Control (7000->7100)",
                shortLabelTag = "AirPlay Mirror",
                description = "Classic unencrypted AirPlay RTSP + TCP :7100 bplist00 mirror link.",
                orderHint = 100,
                requires = { v, caps -> CastCapToken.AUTH_AIRPLAY_CLEAR in caps && v.hasAirPlayPorts },
                provides = setOf(CastCapToken.CTRL_AIRPLAY_CLASSIC),
                params = mapOf("rtspPort" to vec.effectiveAirPlayRtspPort.toString(), "mirrorPort" to "7100"),
                talkProtocol = TalkProtocol.AIRPLAY_CLASSIC,
                automationTier = AutomationTier.ZERO_TOUCH,
                latencyClass = LatencyClass.REALTIME_MIRROR,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasDynamicAirPlayPort) {
            val preferHap = vec.airPlayHapPairable && supportsHapTransient(
                featuresHex = vec.airPlayFeaturesHex.ifBlank { vec.mdnsTxt["features"].orEmpty() },
                srcVers = vec.mdnsTxt["srcvers"].orEmpty().ifBlank { vec.airPlayServerHeader }
            )
            out += CastRecipe(
                id = "CTRL_AIRPLAY_DYNAMIC_RTSP",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "AirPlay Dynamic RTSP (:${vec.airPlayPort})",
                shortLabelTag = "AirPlay Dynamic",
                description = "Dynamic-port AirPlay RTSP negotiation (Curve25519 / HAP Transient -> dataPort).",
                orderHint = 96,
                requires = { v, caps -> CastCapToken.AUTH_AIRPLAY_OPEN_CRYPTO in caps && v.hasDynamicAirPlayPort },
                provides = setOf(CastCapToken.CTRL_AIRPLAY_DYNAMIC),
                params = mapOf("rtspPort" to vec.airPlayPort.toString(), "preferHap" to preferHap.toString()),
                talkProtocol = TalkProtocol.AIRPLAY_DYNAMIC,
                automationTier = AutomationTier.ZERO_TOUCH,
                latencyClass = LatencyClass.REALTIME_MIRROR,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasTizenRemote) {
            out += CastRecipe(
                id = "CTRL_TIZEN_BROWSER_WS",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "Samsung Tizen Browser Launch",
                shortLabelTag = "Samsung Tizen",
                description = "Opens org.tizen.browser directly to our local LAN mirror page.",
                orderHint = 94,
                requires = { v, caps -> CastCapToken.AUTH_TIZEN_REMOTE in caps && v.hasTizenRemote },
                provides = setOf(CastCapToken.CTRL_TIZEN_BROWSER),
                talkProtocol = TalkProtocol.TIZEN_BROWSER_MSE,
                automationTier = AutomationTier.ONE_TIME_PAIR,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasWebOsSsap) {
            out += CastRecipe(
                id = "CTRL_WEBOS_SSAP_BROWSER",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "LG webOS Browser Launch",
                shortLabelTag = "LG webOS",
                description = "Calls ssap://system.launcher/open into LG webOS native browser.",
                orderHint = 92,
                requires = { v, caps -> CastCapToken.AUTH_WEBOS_SSAP in caps && v.hasWebOsSsap },
                provides = setOf(CastCapToken.CTRL_WEBOS_BROWSER),
                talkProtocol = TalkProtocol.LG_WEBOS_SSAP,
                automationTier = AutomationTier.ONE_TIME_PAIR,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasVidaaOpenMqtt) {
            out += CastRecipe(
                id = "CTRL_VIDAA_MQTT_BROWSER",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "Hisense VIDAA Browser Launch",
                shortLabelTag = "Hisense VIDAA",
                description = "Publishes RemoteNow MQTT launchapp(Browser) on verified open :36669.",
                orderHint = 90,
                requires = { v, caps -> CastCapToken.AUTH_VIDAA_OPEN_MQTT in caps && v.hasVidaaOpenMqtt },
                provides = setOf(CastCapToken.CTRL_VIDAA_BROWSER),
                talkProtocol = TalkProtocol.HISENSE_VIDAA_MQTT,
                automationTier = AutomationTier.ZERO_TOUCH,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasCastWebReceiverOption) {
            val effectiveAppId = vec.customCastAppId.trim().ifBlank { CastV2Protocol.APP_DASHCAST }
            val isCustom = vec.hasCustomCastWebApp
            out += CastRecipe(
                id = "CTRL_CAST_WEB_RECEIVER",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = if (isCustom) "Google Cast Web Receiver ($effectiveAppId)" else "Google Cast Web Receiver (DashCast)",
                shortLabelTag = if (isCustom) "Cast Web ($effectiveAppId)" else "Cast Web",
                description = "Launches Cast Web Receiver ($effectiveAppId) into browser DOM.",
                orderHint = 86,
                requires = { v, caps -> CastCapToken.AUTH_CAST_TLS in caps && v.hasCastWebReceiverOption },
                provides = setOf(CastCapToken.CTRL_CAST_CUSTOM_WEB),
                params = mapOf("castAppId" to effectiveAppId),
                talkProtocol = TalkProtocol.GOOGLE_CAST_V2,
                automationTier = AutomationTier.ZERO_TOUCH,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasCastMediaCC1AD845) {
            out += CastRecipe(
                id = "CTRL_CAST_MEDIA_CC1AD845",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "Google Cast Media Receiver (CC1AD845)",
                shortLabelTag = "Google Cast (CC1AD845)",
                description = "Launches Google's stock zero-registration CC1AD845 receiver (HTTP/1.1 CORS HLS & fMP4).",
                orderHint = 84,
                requires = { v, caps -> CastCapToken.AUTH_CAST_TLS in caps && v.hasCastMediaCC1AD845 },
                provides = setOf(CastCapToken.CTRL_CAST_MEDIA),
                params = mapOf("castAppId" to CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER),
                talkProtocol = TalkProtocol.GOOGLE_CAST_V2,
                automationTier = AutomationTier.ZERO_TOUCH,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.hasDlnaPort) {
            out += CastRecipe(
                id = "CTRL_UPNP_AVTRANSPORT",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "UPnP AVTransport (DLNA)",
                shortLabelTag = "DLNA",
                description = "SOAP Stop -> SetAVTransportURI -> Play on discovered UPnP MediaRenderer.",
                orderHint = 80,
                requires = { v, caps -> CastCapToken.AUTH_OPEN in caps && v.hasDlnaPort },
                provides = setOf(CastCapToken.CTRL_UPNP_AVT),
                params = mapOf(
                    "controlUrl" to vec.avTransportControlUrl,
                    "stopFirst" to (!vec.hasLegacyMicroStack).toString()
                ),
                talkProtocol = TalkProtocol.UPNP_AVTRANSPORT,
                automationTier = AutomationTier.ZERO_TOUCH,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        if (vec.verifiedRokuChannelId.isNotBlank()) {
            out += CastRecipe(
                id = "CTRL_ROKU_ECP",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "Roku ECP Channel (${vec.verifiedRokuChannelId})",
                shortLabelTag = "Roku ECP",
                description = "Deep-links live HLS into W1-verified installed Roku channel ${vec.verifiedRokuChannelId}.",
                orderHint = 78,
                requires = { v, caps -> CastCapToken.AUTH_OPEN in caps && v.verifiedRokuChannelId.isNotBlank() },
                provides = setOf(CastCapToken.CTRL_ROKU_ECP),
                params = mapOf("rokuChannel" to vec.verifiedRokuChannelId),
                talkProtocol = TalkProtocol.ROKU_ECP,
                automationTier = AutomationTier.ZERO_TOUCH,
                probeKernel = CastProbeKernelId.W1_PROTOCOL_FEATURE
            )
        }
        // Universal Browser (QR) is only viable on a shared WLAN (never on a direct SoftAP HDMI dongle with no browser)
        // R6-H2: the SoftAP test uses the internet CLAIM, not validation — a captive-portal
        // or ISP-outage WLAN still legitimately offers the LAN-local QR lane (it needs no
        // internet), so validation loss must not delete it.
        val isDirectSoftAp = vec.wifiConnected && !vec.internetClaimedOrValidated
        if (!vec.drmWallDetected && !isDirectSoftAp) {
            out += CastRecipe(
                id = "CTRL_UNIVERSAL_BROWSER_QR",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "Universal Browser (LAN URL)",
                shortLabelTag = "Universal Browser (LAN URL)",
                description = "Displays a short local LAN URL to open in any TV, Fire TV Silk, console, or PC browser.",
                orderHint = 45,
                requires = { v, caps ->
                    CastCapToken.AUTH_OPEN in caps &&
                        CastCapToken.LINK_SOFTAP_UNVALIDATED !in caps &&
                        !v.drmWallDetected &&
                        !(v.wifiConnected && !v.internetClaimedOrValidated)
                },
                provides = setOf(CastCapToken.CTRL_UNIVERSAL_QR),
                talkProtocol = TalkProtocol.UNIVERSAL_BROWSER_QR,
                automationTier = AutomationTier.MANUAL_ACTION,
                probeKernel = CastProbeKernelId.NONE
            )
        }
        if (vec.wfdMiracastPeerFound || vec.msMice7250Open || (vec.hasRokuEcp && vec.verifiedRokuChannelId.isBlank()) || vec.hostUnreachable) {
            out += CastRecipe(
                id = "CTRL_MIRACAST_OS_HANDOFF",
                slot = CastSlot.TALK,
                bankId = bankId,
                title = "Android Wireless Display (Miracast)",
                shortLabelTag = "Miracast (OS)",
                description = "Hands off directly to Android OS Wireless Display / Wi-Fi Direct screen cast.",
                orderHint = 35,
                requires = { v, caps ->
                    CastCapToken.AUTH_OPEN in caps &&
                        (v.wfdMiracastPeerFound || v.msMice7250Open || (v.hasRokuEcp && v.verifiedRokuChannelId.isBlank()) || v.hostUnreachable)
                },
                provides = setOf(CastCapToken.CTRL_MIRACAST_OS),
                talkProtocol = TalkProtocol.MIRACAST_OS_HANDOFF,
                automationTier = AutomationTier.MANUAL_ACTION,
                probeKernel = CastProbeKernelId.NONE
            )
        }
        return out
    }

    /**
     * Slot 3 (`SURFACE`) — Translates any Control Protocol into one of the 5 universal
     * RenderSurface capabilities + exact wire constraint tokens consumed by [MediaPipelineBank].
     */
    private fun surfaceRecipes(vec: SinkVector): List<CastRecipe> {
        val upnpConstraints = LinkedHashSet<CastCapToken>().apply {
            add(CastCapToken.SURFACE_MEDIA_URL_PULL)
            add(CastCapToken.CONSTR_SUPPORTS_HLS)
            add(CastCapToken.CONSTR_SUPPORTS_TS_SIZED)
            if (vec.hasLegacyMicroStack) {
                add(CastCapToken.CONSTR_LEGACY_SINGLE_STREAM)
            } else {
                add(CastCapToken.CONSTR_SUPPORTS_TS_LIVE)
            }
            if (vec.dlnaAdvertisesRtsp) add(CastCapToken.CONSTR_SUPPORTS_RTSP)
            // Note: Do NOT add CONSTR_SUPPORTS_FMP4_HTTP to UPnP DLNA pull — Android Stagefright MPEG4Extractor
            // stalls in TRANSITIONING on endless chunked fMP4 without Content-Length (keep fMP4 for Cast CC1AD845 MSE).
        }

        return listOf(
            // Surface S1: Native Google Cast Streaming Hardware RTP Surface
            CastRecipe(
                id = "SURF_CAST_RTP_NATIVE",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Native Cast Streaming H.264 RTP Surface",
                shortLabelTag = "Cast RTP",
                description = "Hardware H.264 decoder via OpenScreen UDP AES-128-CTR RTP.",
                orderHint = 100,
                requires = { _, caps -> CastCapToken.CTRL_CAST_STREAMING in caps },
                provides = setOf(CastCapToken.SURFACE_CAST_RTP)
            ),
            // Surface S2a: Native AirPlay Classic 7100 Clear Surface
            CastRecipe(
                id = "SURF_AIRPLAY_7100_CLEAR",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Native AirPlay 7100 AVCC Surface",
                shortLabelTag = "AirPlay 7100",
                description = "Hardware H.264 AVCC decoder on TCP :7100.",
                orderHint = 100,
                requires = { _, caps -> CastCapToken.CTRL_AIRPLAY_CLASSIC in caps },
                provides = setOf(CastCapToken.SURFACE_AIRPLAY_AVCC, CastCapToken.CONSTR_CLASSIC_7100)
            ),
            // Surface S2b: Native AirPlay Dynamic Clear Surface (et=0)
            CastRecipe(
                id = "SURF_AIRPLAY_DYN_CLEAR",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Native AirPlay Dynamic Surface (et=0 Clear)",
                shortLabelTag = "Open Pairing",
                description = "Dynamic dataPort AVCC decoder with open pairing.",
                orderHint = 96,
                requires = { _, caps -> CastCapToken.CTRL_AIRPLAY_DYNAMIC in caps },
                provides = setOf(CastCapToken.SURFACE_AIRPLAY_AVCC)
            ),
            // Surface S2c: Native AirPlay Dynamic Encrypted Surface (AES-128-CTR)
            CastRecipe(
                id = "SURF_AIRPLAY_DYN_AES",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Native AirPlay Dynamic Surface (AES-CTR)",
                shortLabelTag = "Open-Crypto AES",
                description = "Dynamic dataPort AVCC decoder with negotiated AES-128-CTR stream key.",
                orderHint = 90,
                requires = { _, caps -> CastCapToken.CTRL_AIRPLAY_DYNAMIC in caps },
                provides = setOf(CastCapToken.SURFACE_AIRPLAY_AVCC, CastCapToken.CONSTR_AIRPLAY_ENCRYPT_VIDEO),
                params = mapOf("encryptVideo" to "true")
            ),
            // Surface S3: Universal Browser DOM Surface — shared across Tizen, webOS, VIDAA, Cast Web, AND Universal QR!
            CastRecipe(
                id = "SURF_BROWSER_DOM",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Browser DOM Surface (Canvas / MSE / MJPEG)",
                shortLabelTag = "Browser DOM",
                description = "Any stock TV/desktop browser exposing <canvas>, W3C MSE <video>, and <img>.",
                orderHint = 94,
                requires = { _, caps ->
                    CastCapToken.CTRL_TIZEN_BROWSER in caps ||
                        CastCapToken.CTRL_WEBOS_BROWSER in caps ||
                        CastCapToken.CTRL_VIDAA_BROWSER in caps ||
                        CastCapToken.CTRL_CAST_CUSTOM_WEB in caps ||
                        CastCapToken.CTRL_UNIVERSAL_QR in caps
                },
                provides = setOf(CastCapToken.SURFACE_BROWSER_DOM, CastCapToken.CONSTR_REQUIRES_CORS)
            ),
            // Surface S4a: Google Cast CC1AD845 Media Pull Surface (STRICTLY CORS HLS + fMP4; FORBIDS video/mp2t!)
            CastRecipe(
                id = "SURF_CAST_MEDIA_PULL",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Cast CC1AD845 Media Surface (CORS HLS / fMP4)",
                shortLabelTag = "Cast Media",
                description = "HTTP/1.1 CORS HLS + video-only fMP4; enforces CC1AD845 no-video/mp2t constraint.",
                orderHint = 86,
                requires = { _, caps -> CastCapToken.CTRL_CAST_MEDIA in caps },
                provides = setOf(
                    CastCapToken.SURFACE_MEDIA_URL_PULL,
                    CastCapToken.CONSTR_SUPPORTS_HLS,
                    CastCapToken.CONSTR_SUPPORTS_FMP4_HTTP,
                    CastCapToken.CONSTR_REQUIRES_CORS
                )
            ),
            // Surface S4b: UPnP AVTransport Media Pull Surface (wire-constrained by GetProtocolInfo schemes & MicroStack!)
            CastRecipe(
                id = "SURF_UPNP_MEDIA_PULL",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "UPnP MediaRenderer Pull Surface",
                shortLabelTag = "UPnP Media",
                description = "Constrained strictly by GetProtocolInfo schemes (${vec.dlnaSinkSchemes.joinToString(",").ifBlank { "http-get" }}).",
                orderHint = 82,
                requires = { _, caps -> CastCapToken.CTRL_UPNP_AVT in caps },
                provides = upnpConstraints
            ),
            // Surface S4c: Roku ECP Media Pull Surface (HLS only)
            CastRecipe(
                id = "SURF_ROKU_MEDIA_PULL",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Roku ECP HLS Pull Surface",
                shortLabelTag = "Roku HLS",
                description = "Roku verified channel HLS pull surface.",
                orderHint = 78,
                requires = { _, caps -> CastCapToken.CTRL_ROKU_ECP in caps },
                provides = setOf(CastCapToken.SURFACE_MEDIA_URL_PULL, CastCapToken.CONSTR_SUPPORTS_HLS)
            ),
            // Surface S5: OS Wireless Display / Miracast Sink
            CastRecipe(
                id = "SURF_OS_MIRACAST",
                slot = CastSlot.SURFACE,
                bankId = bankId,
                title = "Android OS Wireless Display Sink",
                shortLabelTag = "WFD Sink",
                description = "System Wi-Fi Direct Miracast display output.",
                orderHint = 35,
                requires = { _, caps -> CastCapToken.CTRL_MIRACAST_OS in caps },
                provides = setOf(CastCapToken.SURFACE_OS_MIRACAST)
            )
        )
    }

    private fun lifecycleRecipes(): List<CastRecipe> = listOf(
        CastRecipe(
            id = "LIFE_CAST_V2_PING_STOP",
            slot = CastSlot.SUSTAIN,
            bankId = bankId,
            title = "Cast v2 4.5s PING/PONG + Clean STOP",
            shortLabelTag = "Cast Keepalive",
            description = "Maintains Cast TLS heartbeat and sends receiver STOP before closing media socket.",
            orderHint = 100,
            requires = { _, caps ->
                (CastCapToken.CTRL_CAST_STREAMING in caps && CastCapToken.TX_CAST_UDP_RTCP in caps) ||
                    (CastCapToken.CTRL_CAST_MEDIA in caps && CastCapToken.TX_HTTP_PULL in caps) ||
                    (CastCapToken.CTRL_CAST_CUSTOM_WEB in caps && (CastCapToken.TX_WS_PUSH in caps || CastCapToken.TX_HTTP_PULL in caps))
            },
            provides = setOf(CastCapToken.LIFE_ACTIVE),
            params = mapOf("hbMs" to "4500")
        ),
        CastRecipe(
            id = "LIFE_AIRPLAY_KA_TEARDOWN",
            slot = CastSlot.SUSTAIN,
            bankId = bankId,
            title = "AirPlay RTSP KeepAlive + TEARDOWN",
            shortLabelTag = "AirPlay KA",
            description = "1s NTP/mirror heartbeat + RTSP TEARDOWN abort fail-safe.",
            orderHint = 100,
            requires = { _, caps ->
                (CastCapToken.CTRL_AIRPLAY_CLASSIC in caps || CastCapToken.CTRL_AIRPLAY_DYNAMIC in caps) &&
                    CastCapToken.TX_AIRPLAY_TCP in caps
            },
            provides = setOf(CastCapToken.LIFE_ACTIVE),
            params = mapOf("hbMs" to "1000", "keepAliveMs" to "3000")
        ),
        CastRecipe(
            id = "LIFE_BROWSER_REMOTE_CLOSE",
            slot = CastSlot.SUSTAIN,
            bankId = bankId,
            title = "WS Ping + Graceful Remote Browser Close",
            shortLabelTag = "Browser Close",
            description = "2s WebSocket heartbeat + clean remote browser close before local HTTP stop.",
            orderHint = 94,
            requires = { _, caps ->
                CastCapToken.SURFACE_BROWSER_DOM in caps &&
                    CastCapToken.CTRL_CAST_CUSTOM_WEB !in caps &&
                    (CastCapToken.TX_WS_PUSH in caps || CastCapToken.TX_HTTP_PULL in caps)
            },
            provides = setOf(CastCapToken.LIFE_ACTIVE),
            params = mapOf("hbMs" to "2000")
        ),
        CastRecipe(
            id = "LIFE_UPNP_POLL_STOP",
            slot = CastSlot.SUSTAIN,
            bankId = bankId,
            title = "UPnP Transport Poll + Stop-First Abort",
            shortLabelTag = "UPnP Stop",
            description = "Polls GetTransportInfo and sends AVTransport#Stop before tearing down stream socket.",
            orderHint = 82,
            requires = { _, caps ->
                CastCapToken.CTRL_UPNP_AVT in caps &&
                    (CastCapToken.TX_HTTP_PULL in caps || CastCapToken.TX_RTSP_SERVER in caps)
            },
            provides = setOf(CastCapToken.LIFE_ACTIVE),
            params = mapOf("pollMs" to "1000", "useGena" to "false")
        ),
        CastRecipe(
            id = "LIFE_ROKU_HOME_EXIT",
            slot = CastSlot.SUSTAIN,
            bankId = bankId,
            title = "Roku ECP Poll + Home Exit",
            shortLabelTag = "Roku Exit",
            description = "Returns Roku cleanly to Home screen on Stop before closing HLS server.",
            orderHint = 78,
            requires = { _, caps -> CastCapToken.CTRL_ROKU_ECP in caps && CastCapToken.TX_HTTP_PULL in caps },
            provides = setOf(CastCapToken.LIFE_ACTIVE),
            params = mapOf("pollMs" to "2000")
        ),
        CastRecipe(
            id = "LIFE_MIRACAST_OS",
            slot = CastSlot.SUSTAIN,
            bankId = bankId,
            title = "OS Managed Wireless Display",
            shortLabelTag = "OS Lifecycle",
            description = "Lifecycle owned by Android OS Wireless Display manager.",
            orderHint = 35,
            requires = { _, caps -> CastCapToken.CTRL_MIRACAST_OS in caps && CastCapToken.TX_OS_HANDOFF in caps },
            provides = setOf(CastCapToken.LIFE_ACTIVE)
        )
    )

    /**
     * Distinguishes true AirPlay 2 HAP Transient receivers (feature bit 48 = `0x10000` in upper 32-bit word
     * or `srcvers >= 366`) from legacy AirTunes 320.20 (Kindlink / UxPlay legacy Curve25519).
     *
     * Handles all three wire encodings of `features`:
     *  - mDNS split pair `"0xLO,0xHI"`
     *  - bplist `GET /info` 64-bit hex `"0x100005a7ffff7"`
     *  - XML `/server-info` base-10 `<integer>...</integer>`
     */
    fun supportsHapTransient(featuresHex: String, srcVers: String): Boolean {
        val raw = featuresHex.trim()
        if (raw.isNotEmpty()) {
            if (',' in raw) {
                val parts = raw.split(',').map { it.trim().removePrefix("0x").removePrefix("0X") }
                val hi = parts.getOrNull(1)?.let { runCatching { java.lang.Long.parseUnsignedLong(it, 16) }.getOrNull() } ?: 0L
                if ((hi and (1L shl 16)) != 0L) return true
            } else {
                val full64 = if (raw.startsWith("0x", ignoreCase = true)) {
                    runCatching { java.lang.Long.parseUnsignedLong(raw.substring(2), 16) }.getOrNull()
                } else if (raw.all { it.isDigit() }) {
                    runCatching { java.lang.Long.parseUnsignedLong(raw, 10) }.getOrNull()
                } else {
                    runCatching { java.lang.Long.parseUnsignedLong(raw, 16) }.getOrNull()
                }
                if (full64 != null && ((full64 ushr 48) and 1L) != 0L) return true
            }
        }
        val major = Regex("""(\d+)""").find(srcVers)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        return major >= 366
    }
}
