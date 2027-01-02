package com.entropic.cast.conduit

import com.entropic.cast.model.PortProbeResult
import com.entropic.cast.probe.DisplayWarning
import com.entropic.cast.probe.VidaaMqttState
import com.entropic.cast.probe.WireMicroKernels
import com.entropic.cast.stream.CastV2Protocol
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * Reductionist 8-slot hardware/wire dependency order (topological DAG), modeled directly
 * after EntropicLinux's 9-slot GPU Conduit Cube (`CtorSlot`).
 *
 * Slots 0..3 establish the network link, auth/encryption gate, control protocol, and physical
 * RenderSurface grant. Slots 4..6 are 100% brand-blind media pipeline constructors matched
 * strictly by RenderSurface & wire constraint tokens. Slot 7 binds keepalive + graceful teardown.
 */
enum class CastSlot(val index: Int, val shortTag: String, val label: String) {
    LINK(0, "LINK", "Network Link"),
    TRUST(1, "AUTH", "Auth & Encryption Gate"),
    TALK(2, "CTRL", "Control Protocol"),
    SURFACE(3, "SURF", "Render Surface"),
    VIDEO(4, "ENC", "Capture & Encoder"),
    PACK(5, "CONT", "Container & Framing"),
    SEND(6, "TX", "Transport & Pacing"),
    SUSTAIN(7, "LIFE", "Keepalive & Teardown");

    companion object {
        val ordered: List<CastSlot> = entries.sortedBy { it.index }
        fun fromName(name: String): CastSlot? = entries.firstOrNull { it.name == name }
    }
}

/**
 * Live per-slot verification kernels executed by [CastCubeCompiler] during bottom-up solve
 * (analogous to EntropicLinux's `ProbeKernelId K1..K5`).
 * Build-time kernels (W0..W3) are strictly silent/non-intrusive (zero TV popup spam).
 */
enum class CastProbeKernelId {
    NONE,
    W0_LINK_REACH,
    W1_PROTOCOL_FEATURE,
    W2_ENCODER_CAP,
    W3_ENGINE_BIND
}

/**
 * Pure orthogonal capability & wire-constraint tokens threaded through Slots 0..7.
 * Media slots (VIDEO/PACK/SEND) depend ONLY on SURFACE_* + CONSTR_* tokens — zero brand coupling.
 */
enum class CastCapToken {
    // Slot 0: LINK
    LINK_READY,
    LINK_SOFTAP_UNVALIDATED,
    LINK_LAN_5G,
    LINK_LAN_24G,
    LINK_MANUAL,

    // Slot 1: AUTH / TRUST
    AUTH_OPEN,
    AUTH_CAST_TLS,
    AUTH_AIRPLAY_CLEAR,
    AUTH_AIRPLAY_OPEN_CRYPTO,
    AUTH_TIZEN_REMOTE,
    AUTH_WEBOS_SSAP,
    AUTH_VIDAA_OPEN_MQTT,
    // Declarative marker emitted by TRUST_REFUSE_DRM_WALL (intercepted before entering activeCaps).
    AUTH_BLOCKED_DRM,

    // Slot 2: CONTROL PROTOCOL
    CTRL_CAST_STREAMING,
    CTRL_CAST_MEDIA,
    CTRL_CAST_CUSTOM_WEB,
    CTRL_AIRPLAY_CLASSIC,
    CTRL_AIRPLAY_DYNAMIC,
    CTRL_TIZEN_BROWSER,
    CTRL_WEBOS_BROWSER,
    CTRL_VIDAA_BROWSER,
    CTRL_UPNP_AVT,
    CTRL_ROKU_ECP,
    CTRL_UNIVERSAL_QR,
    CTRL_MIRACAST_OS,

    // Slot 3: THE 5 UNIVERSAL RENDER SURFACES
    SURFACE_CAST_RTP,
    SURFACE_AIRPLAY_AVCC,
    SURFACE_BROWSER_DOM,
    SURFACE_MEDIA_URL_PULL,
    SURFACE_OS_MIRACAST,

    // Slot 3: TYPED WIRE CONSTRAINTS (emitted by Surface constructors, consumed by Media constructors)
    CONSTR_SUPPORTS_RTSP,
    CONSTR_SUPPORTS_HLS,
    CONSTR_SUPPORTS_FMP4_HTTP,
    CONSTR_SUPPORTS_TS_LIVE,
    CONSTR_SUPPORTS_TS_SIZED,
    CONSTR_REQUIRES_CORS,
    CONSTR_LEGACY_SINGLE_STREAM,
    CONSTR_AIRPLAY_ENCRYPT_VIDEO,
    CONSTR_CLASSIC_7100,

    // Slot 4: ENCODER / CAPTURE (brand-blind)
    ENC_H264_ANNEXB,
    ENC_H264_AVCC,
    ENC_H264_CBR_TS,
    ENC_H264_HLS,
    ENC_DIRECT_BITMAP,
    ENC_MJPEG_BITMAP,
    ENC_PASSTHROUGH_OS,
    ENC_1080P,
    ENC_720P,
    ENC_BASELINE,

    // Slot 5: CONTAINER / FRAMING (brand-blind)
    CONT_CAST_RTP_AES,
    CONT_AIRPLAY_128B,
    CONT_DIRECT_WS,
    CONT_FMP4_WS_MSE,
    CONT_MJPEG_HTTP,
    CONT_RTSP_RTP,
    CONT_FMP4_HTTP,
    CONT_HLS_LIVE,
    CONT_TS_LIVE,
    CONT_TS_SIZED_1H,
    CONT_OS_WFD,

    // Slot 6: TRANSPORT & PACING (brand-blind)
    TX_CAST_UDP_RTCP,
    TX_AIRPLAY_TCP,
    TX_WS_PUSH,
    TX_RTSP_SERVER,
    TX_HTTP_PULL,
    TX_OS_HANDOFF,

    // Slot 7: LIFECYCLE
    LIFE_ACTIVE
}

/** Honest physical interaction tier (replaces fabricated latency lies). */
enum class AutomationTier(val rank: Int, val label: String) {
    ZERO_TOUCH(0, "Zero-touch"),
    ONE_TIME_PAIR(1, "Pair once"),
    MANUAL_ACTION(2, "Manual QR / OS")
}

/**
 * Physical delivery tier combining real latency physics with automation — ordered lexicographically
 * with ZERO arbitrary numeric scores.
 */
enum class DeliveryTier(val rank: Int, val label: String) {
    T0_AUTO_HW_REALTIME(0, "Realtime HW (~100-150ms)"),
    T1_AUTO_SW_REALTIME(1, "Realtime mirror (~80-150ms)"),
    T2_AUTO_LOW_LATENCY(2, "Low latency (~1-4s)"),
    T3_MANUAL_REALTIME(3, "Manual QR realtime (~80-150ms)"),
    T4_COMPAT_FLOOR(4, "Compat floor (~4-12s)"),
    T5_BLOCKED(5, "Blocked (DRM / auth)")
}

enum class LatencyClass(val rank: Int, val label: String) {
    REALTIME_MIRROR(0, "Realtime mirror (~100-150ms)"),
    LOW_LATENCY(1, "Low latency (~1-4s)"),
    VIEWING_FLOOR(2, "Viewing floor (~5-12s)"),
    BLOCKED(3, "Blocked (DRM / auth)")
}

/**
 * Raw wire facts emitted by Stack Probe v3 + W0/W1 WireMicroKernels.
 */
data class SinkProbeSnapshot(
    val targetHost: String = "",
    val openPorts: List<Int> = emptyList(),
    val portResults: Map<Int, PortProbeResult> = emptyMap(),
    val ssdpLocations: List<String> = emptyList(),
    val ssdpServerHeader: String = "",
    val mdnsReplies: List<String> = emptyList(),
    val mdnsTxt: Map<String, String> = emptyMap(),
    val upnpUdn: String = "",
    val upnpFriendlyName: String = "",
    val upnpModelName: String = "",
    val upnpManufacturer: String = "",
    val upnpServices: List<String> = emptyList(),
    val avTransportControlUrl: String = "",
    val avTransportEventSubUrl: String = "",
    val connectionManagerControlUrl: String = "",
    val dlnaSinkSchemes: List<String> = emptyList(),
    val dlnaSinkMimes: List<String> = emptyList(),
    val dialApplicationUrl: String = "",
    val airPlayPort: Int = 0,
    val airPlayServerHeader: String = "",
    val airPlayStreamWidth: Int = 0,
    val airPlayStreamHeight: Int = 0,
    val airPlayFeaturesHex: String = "",
    val airPlayRequiresFairPlay: Boolean = false,
    val airPlayHapPairable: Boolean = false,
    val airPlayRtspResponded: Boolean = false,
    val port7100DirectXmlOk: Boolean = false,
    val castTls8009Open: Boolean = false,
    val castAvailableApps: Map<String, Boolean> = emptyMap(),
    val tizenOs: String = "",
    val tizenModel: String = "",
    val tizenTokenAuth: Boolean = false,
    val webOsDetected: Boolean = false,
    val vidaaDetected: Boolean = false,
    val vidaaMqttState: String = VidaaMqttState.UNKNOWN.wireName,
    val rokuModel: String = "",
    val rokuMediaChannels: List<String> = emptyList(),
    val androidTvCertCn: String = "",
    val msMice7250Open: Boolean = false,
    val wfdMiracastPeerFound: Boolean = false,
    val proxyIntercepted: Boolean = false,
    val hostUnreachable: Boolean = false,
    val stackArchetype: String = "",
    val probedAtMs: Long = System.currentTimeMillis()
)

object SinkFingerprint {
    fun compute(snap: SinkProbeSnapshot): String {
        val udn = snap.upnpUdn
            .removePrefix("uuid:")
            .substringBefore("::")
            .trim()
            .lowercase(Locale.ROOT)
        val mdnsDeviceId = snap.mdnsTxt["deviceid"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
            .ifBlank { extractMdnsDeviceId(snap.mdnsReplies) }
        val keyMaterial = when {
            udn.isNotEmpty() -> "udn:$udn"
            mdnsDeviceId.isNotEmpty() -> "mdns:$mdnsDeviceId"
            snap.androidTvCertCn.isNotBlank() -> "atv:${snap.androidTvCertCn.lowercase(Locale.ROOT)}"
            else -> "host:${snap.targetHost.trim().lowercase(Locale.ROOT)}"
        }
        return "sink_${sha256Hex(keyMaterial).take(16)}"
    }

    /**
     * True when [compute] would fall back to host-IP key material — i.e. this probe lost the
     * device's stable identity (SSDP/UDN and mDNS both failed to answer). Used by the
     * coordinator to reconcile against a persisted stronger identity for the same host so a
     * single flaky probe cannot orphan the sealed Primary, chamber, and glovebox.
     */
    fun isHostFallback(snap: SinkProbeSnapshot): Boolean {
        val udn = snap.upnpUdn.removePrefix("uuid:").substringBefore("::").trim()
        if (udn.isNotEmpty()) return false
        val mdnsDeviceId = snap.mdnsTxt["deviceid"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
            .ifBlank { extractMdnsDeviceId(snap.mdnsReplies) }
        if (mdnsDeviceId.isNotEmpty()) return false
        return snap.androidTvCertCn.isBlank()
    }

    /**
     * Pure stack-feature signature (independent of device IP or UDN) used for Master Receiver
     * Blueprint cloning across identical TV models/firmware (mirrors EntropicLinux hardwareSignature).
     */
    fun computeStackBlueprintKey(vec: SinkVector): String {
        val parts = listOf(
            "apC=${vec.hasAirPlayPorts}",
            "apD=${vec.hasDynamicAirPlayPort}",
            "apFp=${vec.airPlayRequiresFairPlay}",
            "cast=${vec.hasGoogleCast}",
            "castMir=${vec.hasCastStreaming0F5096E8}",
            "castMed=${vec.hasCastMediaCC1AD845}",
            "tizen=${vec.hasTizenRemote}",
            "webos=${vec.hasWebOsSsap}",
            "vidaa=${vec.hasVidaaOpenMqtt}",
            "roku=${vec.verifiedRokuChannelId.isNotBlank()}",
            "dlna=${vec.hasDlnaPort}",
            "dlnaMp4=${vec.dlnaAdvertisesMp4}",
            "castDash=${vec.hasCastDashcastConfirmed}",
            "mice=${vec.msMice7250Open}",
            "micro=${vec.hasLegacyMicroStack}",
            "rtsp=${vec.dlnaAdvertisesRtsp}",
            "wfd=${vec.wfdMiracastPeerFound}"
        ).joinToString("|")
        return "bp_${sha256Hex(parts).take(16)}"
    }

    private fun extractMdnsDeviceId(replies: List<String>): String {
        val rx = Regex("deviceid=([0-9a-fA-F:]+)", RegexOption.IGNORE_CASE)
        for (line in replies) {
            val m = rx.find(line)?.groupValues?.getOrNull(1)
            if (!m.isNullOrBlank()) return m.lowercase(Locale.ROOT)
        }
        return ""
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append("%02x".format(Locale.ROOT, b.toInt() and 0xFF))
        return sb.toString()
    }
}

/**
 * Pure measured wire + link + phone-encoder feature vector (DisplayFeatureVector).
 * Zero retail brand switch logic; every constructor matches strictly on these measured features.
 */
data class SinkVector(
    val fingerprint: String,
    val displayLabel: String,
    val targetHost: String,
    val stackArchetype: String = "",
    // Tier P1: Host Link & Encoder facts
    val wifiConnected: Boolean = false,
    val hasInternet: Boolean = false,
    /**
     * R6-H2: the network CLAIMED NET_CAPABILITY_INTERNET (infrastructure WLAN) vs not
     * (direct SoftAP dongle). Null = legacy vector/persisted JSON predating the field —
     * falls back to [hasInternet] semantics via [internetClaimedOrValidated] so existing
     * fixtures and stored blueprints keep their historical classification.
     */
    val internetClaimed: Boolean? = null,
    val phoneIp: String = "",
    val gatewayIp: String = "",
    val frequencyMhz: Int = 0,
    // R7-M2: the "no measurement" sentinel — matches WifiTargetManager's
    // `info?.rssi ?: -127`. A 0 default deserialized to +0 dBm (physically absurd,
    // a fully saturated signal) and flowed into the lan_24g bitrate tier as
    // "measured excellent". Unknown must not mean excellent.
    val rssiDbm: Int = -127,
    val linkSpeedMbps: Int = 0,
    val proxyIntercepted: Boolean = false,
    // Tier P2 & P3: Probed receiver wire feature facts
    val openPorts: List<Int> = emptyList(),
    val ssdpLocations: List<String> = emptyList(),
    val ssdpServerHeader: String = "",
    val upnpUdn: String = "",
    val upnpManufacturer: String = "",
    val upnpServices: List<String> = emptyList(),
    val avTransportControlUrl: String = "",
    val avTransportEventSubUrl: String = "",
    val connectionManagerControlUrl: String = "",
    val dlnaSinkSchemes: List<String> = emptyList(),
    val dlnaSinkMimes: List<String> = emptyList(),
    val dialApplicationUrl: String = "",
    val mdnsReplies: List<String> = emptyList(),
    val mdnsTxt: Map<String, String> = emptyMap(),
    val airPlayPort: Int = 0,
    val airPlayServerHeader: String = "",
    val airPlayStreamWidth: Int = 0,
    val airPlayStreamHeight: Int = 0,
    val airPlayFeaturesHex: String = "",
    val airPlayRequiresFairPlay: Boolean = false,
    val airPlayHapPairable: Boolean = false,
    val airPlayRtspResponded: Boolean = false,
    val port7100DirectXmlOk: Boolean = false,
    val castTls8009Open: Boolean = false,
    val castAvailableApps: Map<String, Boolean> = emptyMap(),
    val customCastAppId: String = "",
    val tizenOs: String = "",
    val tizenModel: String = "",
    val tizenTokenAuth: Boolean = false,
    val webOsDetected: Boolean = false,
    val vidaaDetected: Boolean = false,
    val vidaaMqttState: String = VidaaMqttState.UNKNOWN.wireName,
    val rokuModel: String = "",
    val rokuMediaChannels: List<String> = emptyList(),
    val androidTvCertCn: String = "",
    val msMice7250Open: Boolean = false,
    val wfdMiracastPeerFound: Boolean = false,
    val hostUnreachable: Boolean = false,
    // Local hardware encoder facts
    val hasHwAvcEncoder: Boolean = true,
    val encoderName: String = "",
    val encoderMaxWidth: Int = 1280,
    val encoderMaxHeight: Int = 720,
    val encoderMaxBitrateBps: Int = 8_000_000
) {
    /**
     * R6-H2: link-kind classification basis — the internet CLAIM when the probe measured
     * it, hasInternet (validation) as the legacy fallback. An infrastructure WLAN that
     * lost validation (ISP outage / captive portal / join lag) keeps its LAN identity;
     * only a true SoftAP dongle (no claim at all) classifies as direct.
     */
    val internetClaimedOrValidated: Boolean
        get() = internetClaimed ?: hasInternet

    val hasUpnpAvTransport: Boolean
        get() = upnpServices.any { it.contains("AVTransport", ignoreCase = true) } || avTransportControlUrl.isNotBlank()

    val hasAirPlayPorts: Boolean
        get() = (7000 in openPorts && 7100 in openPorts && !airPlayRequiresFairPlay) ||
            (airPlayPort > 0 && airPlayRtspResponded && !airPlayRequiresFairPlay && 7100 in openPorts)

    /** Dynamic-port AirPlay receiver (mDNS port e.g. 40955, UxPlay, open HAP) without static port 7100. */
    val hasDynamicAirPlayPort: Boolean
        get() = airPlayPort > 0 &&
            !(7000 in openPorts && 7100 in openPorts) &&
            (airPlayPort in openPorts || airPlayRtspResponded) &&
            (airPlayHapPairable || airPlayRtspResponded) &&
            !airPlayRequiresFairPlay

    val effectiveAirPlayRtspPort: Int
        get() = when {
            7000 in openPorts -> 7000
            airPlayPort > 0 -> airPlayPort
            else -> 7000
        }

    val hasDlnaPort: Boolean
        get() = hasUpnpAvTransport || 60099 in openPorts

    val hasLegacyMicroStack: Boolean
        get() = ssdpServerHeader.contains("MicroStack", ignoreCase = true) ||
            ssdpServerHeader.contains("Android/4.", ignoreCase = true) ||
            (60099 in openPorts && avTransportControlUrl.contains(":60099"))

    /** Modern UPnP stacks (Cling, Samsung_UPnP_SDK, Linux/5+) prefer endless live MPEG-TS over 1h sized TS. */
    val prefersEndlessLiveTs: Boolean
        get() = hasDlnaPort && !hasLegacyMicroStack

    /** True strictly when UPnP ConnectionManager#GetProtocolInfo explicitly advertised an `rtsp*` transport scheme. */
    val dlnaAdvertisesRtsp: Boolean
        get() = hasDlnaPort && !hasLegacyMicroStack &&
            dlnaSinkSchemes.any { it.contains("rtsp", ignoreCase = true) }

    val dlnaAdvertisesMp4: Boolean
        get() = hasDlnaPort && (dlnaSinkMimes.isEmpty() || dlnaSinkMimes.any { it == "video/mp4" || it == "*/*" || it == "video/*" })

    val hasTizenRemote: Boolean
        get() = tizenOs.contains("Tizen", ignoreCase = true) ||
            (8001 in openPorts && 8002 in openPorts)

    val hasGoogleCast: Boolean
        get() = castTls8009Open || 8009 in openPorts

    /** True when `:8009` is open and W1 did not explicitly report `0F5096E8` as `APP_UNAVAILABLE`. */
    val hasCastStreaming0F5096E8: Boolean
        get() = hasGoogleCast && (castAvailableApps[CastV2Protocol.APP_CHROME_MIRRORING] != false)

    /** True when `:8009` is open and W1 did not explicitly report `CC1AD845` as `APP_UNAVAILABLE`. */
    val hasCastMediaCC1AD845: Boolean
        get() = hasGoogleCast && (castAvailableApps[CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER] != false)

    /** True when `:8009` is open and W1 explicitly confirmed DashCast (`84912283`) is available. */
    val hasCastDashcastConfirmed: Boolean
        get() = hasGoogleCast && (castAvailableApps[CastV2Protocol.APP_DASHCAST] == true)

    /** True when `:8009` is open and the user supplied a custom Cast Web Receiver App ID in Settings. */
    val hasCustomCastWebApp: Boolean
        get() = hasGoogleCast && customCastAppId.trim().isNotBlank()

    /** True when either stock DashCast (`84912283`) is W1-confirmed OR the user configured a custom Cast Web Receiver ID. */
    val hasCastWebReceiverOption: Boolean
        get() = hasCastDashcastConfirmed || hasCustomCastWebApp

    val hasWebOsSsap: Boolean
        get() = webOsDetected || 3000 in openPorts || 3001 in openPorts

    val parsedVidaaMqttState: VidaaMqttState
        get() = VidaaMqttState.fromWire(vidaaMqttState)

    /** True strictly when W1 verified `:36669` MQTT CONNACK succeeded (OPEN_TLS or OPEN_PLAIN; eliminates VIDAA U4+ mTLS wall at build time!). */
    val hasVidaaOpenMqtt: Boolean
        get() = (vidaaDetected || 36669 in openPorts) && parsedVidaaMqttState.isLaunchableWithoutCert

    val hasRokuEcp: Boolean
        get() = 8060 in openPorts || rokuModel.isNotBlank()

    /** Confirmed installed Roku media-casting channel (`782875` Media Assistant, `883989` Mass TV, or `15985`). */
    val verifiedRokuChannelId: String
        get() = when {
            "782875" in rokuMediaChannels -> "782875"
            "883989" in rokuMediaChannels -> "883989"
            "15985" in rokuMediaChannels -> "15985"
            else -> ""
        }

    val hasAnyAutomatedOpenLane: Boolean
        get() = hasAirPlayPorts || hasDynamicAirPlayPort || hasGoogleCast || hasTizenRemote ||
            hasWebOsSsap || hasVidaaOpenMqtt || hasDlnaPort || verifiedRokuChannelId.isNotBlank()

    val drmWallDetected: Boolean
        get() = !proxyIntercepted &&
            airPlayRequiresFairPlay &&
            !hasAnyAutomatedOpenLane

    /** Honest encryption/DRM/mTLS/VPN warning badge displayed directly on the device in UI. */
    val displayWarning: DisplayWarning
        get() = WireMicroKernels.classifyDisplayWarning(
            proxyIntercepted = proxyIntercepted,
            hostUnreachable = hostUnreachable,
            drmWallDetected = drmWallDetected,
            airPlayRequiresFairPlay = airPlayRequiresFairPlay,
            hasAlternativeOpenLane = hasAnyAutomatedOpenLane,
            vidaaMqttState = parsedVidaaMqttState,
            hasRokuPort = hasRokuEcp,
            rokuHasMediaChannel = verifiedRokuChannelId.isNotBlank()
        )

    val stackBlueprintKey: String
        get() = SinkFingerprint.computeStackBlueprintKey(this)

    fun compactSummary(): String = buildString {
        append("fp=$fingerprint")
        if (stackArchetype.isNotBlank()) append(" stack=[$stackArchetype]")
        if (displayWarning.hasWarning) append(" warn=[${displayWarning.badge}]")
        append(" ports=$openPorts")
        append(" airplayClear=${hasAirPlayPorts}")
        if (hasDynamicAirPlayPort) append(" airplayDyn=:$airPlayPort")
        if (airPlayPort > 0) append(" apPort=$airPlayPort")
        append(" upnpAvt=$hasUpnpAvTransport")
        if (dlnaSinkSchemes.isNotEmpty()) append(" schemes=${dlnaSinkSchemes.joinToString(",")}")
        if (dlnaSinkMimes.isNotEmpty()) append(" mimes=${dlnaSinkMimes.size}")
        if (hasGoogleCast) {
            val mir = if (hasCastStreaming0F5096E8) "0F5096E8" else "noMir"
            val med = if (hasCastMediaCC1AD845) "CC1AD845" else "noMed"
            append(" cast8009=[$mir,$med]")
        }
        if (msMice7250Open) append(" mice7250=true")
        if (tizenOs.isNotBlank()) append(" tizen=$tizenOs")
        if (hasTizenRemote) append(" tizenRemote=true")
        if (hasWebOsSsap) append(" webos=true")
        if (vidaaDetected || 36669 in openPorts) append(" vidaaMqtt=${parsedVidaaMqttState.wireName}")
        if (hasRokuEcp) append(" rokuCh=${verifiedRokuChannelId.ifBlank { "none" }}")
        if (airPlayRequiresFairPlay) append(" fairplay=true")
        if (wfdMiracastPeerFound) append(" wfdPeer=true")
        if (hostUnreachable) append(" unreachable=true")
        if (proxyIntercepted) append(" vpnIntercept=true")
        append(" enc=${encoderName.ifBlank { "none" }}")
        append(" band=${frequencyMhz}MHz")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("fingerprint", fingerprint)
        put("display_label", displayLabel)
        put("target_host", targetHost)
        put("stack_archetype", stackArchetype)
        put("wifi_connected", wifiConnected)
        put("has_internet", hasInternet)
        // R6-H2: tri-state — only serialized when the probe actually measured the claim,
        // so legacy JSON (no key) parses back to the null legacy fallback.
        internetClaimed?.let { put("internet_claimed", it) }
        put("phone_ip", phoneIp)
        put("gateway_ip", gatewayIp)
        put("frequency_mhz", frequencyMhz)
        put("rssi_dbm", rssiDbm)
        put("link_speed_mbps", linkSpeedMbps)
        put("proxy_intercepted", proxyIntercepted)
        put("open_ports", JSONArray(openPorts))
        put("ssdp_locations", JSONArray(ssdpLocations))
        put("ssdp_server_header", ssdpServerHeader)
        put("upnp_udn", upnpUdn)
        put("upnp_manufacturer", upnpManufacturer)
        put("upnp_services", JSONArray(upnpServices))
        put("av_transport_control_url", avTransportControlUrl)
        put("av_transport_event_url", avTransportEventSubUrl)
        put("conn_mgr_control_url", connectionManagerControlUrl)
        put("dlna_sink_schemes", JSONArray(dlnaSinkSchemes))
        put("dlna_sink_mimes", JSONArray(dlnaSinkMimes))
        put("dial_app_url", dialApplicationUrl)
        put("mdns_replies", JSONArray(mdnsReplies))
        put("mdns_txt", JSONObject().apply { mdnsTxt.forEach { (k, v) -> put(k, v) } })
        put("airplay_port", airPlayPort)
        put("airplay_server_header", airPlayServerHeader)
        put("airplay_stream_w", airPlayStreamWidth)
        put("airplay_stream_h", airPlayStreamHeight)
        put("airplay_features_hex", airPlayFeaturesHex)
        put("airplay_requires_fairplay", airPlayRequiresFairPlay)
        put("airplay_hap_pairable", airPlayHapPairable)
        put("airplay_rtsp_responded", airPlayRtspResponded)
        put("port_7100_direct_xml_ok", port7100DirectXmlOk)
        put("cast_tls_8009_open", castTls8009Open)
        put("cast_available_apps", JSONObject().apply { castAvailableApps.forEach { (k, v) -> put(k, v) } })
        put("custom_cast_app_id", customCastAppId)
        put("tizen_os", tizenOs)
        put("tizen_model", tizenModel)
        put("tizen_token_auth", tizenTokenAuth)
        put("webos_detected", webOsDetected)
        put("vidaa_detected", vidaaDetected)
        put("vidaa_mqtt_state", vidaaMqttState)
        put("roku_model", rokuModel)
        put("roku_media_channels", JSONArray(rokuMediaChannels))
        put("atv_cert_cn", androidTvCertCn)
        put("ms_mice_7250_open", msMice7250Open)
        put("wfd_miracast_peer", wfdMiracastPeerFound)
        put("host_unreachable", hostUnreachable)
        put("has_hw_avc_encoder", hasHwAvcEncoder)
        put("encoder_name", encoderName)
        put("encoder_max_w", encoderMaxWidth)
        put("encoder_max_h", encoderMaxHeight)
        put("encoder_max_bps", encoderMaxBitrateBps)
    }

    companion object {
        fun fromJson(o: JSONObject): SinkVector {
            fun intList(key: String): List<Int> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).map { arr.optInt(it) }
            }
            fun strList(key: String): List<String> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            val txtMap = LinkedHashMap<String, String>()
            o.optJSONObject("mdns_txt")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    txtMap[k] = obj.optString(k, "")
                }
            }
            val castApps = LinkedHashMap<String, Boolean>()
            o.optJSONObject("cast_available_apps")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    castApps[k] = obj.optBoolean(k, false)
                }
            }
            return SinkVector(
                fingerprint = o.optString("fingerprint", ""),
                displayLabel = o.optString("display_label", ""),
                targetHost = o.optString("target_host", ""),
                stackArchetype = o.optString("stack_archetype", ""),
                wifiConnected = o.optBoolean("wifi_connected", false),
                hasInternet = o.optBoolean("has_internet", false),
                internetClaimed = if (o.has("internet_claimed")) o.optBoolean("internet_claimed") else null,
                phoneIp = o.optString("phone_ip", ""),
                gatewayIp = o.optString("gateway_ip", ""),
                frequencyMhz = o.optInt("frequency_mhz", 0),
                // R7-M2: absent rssi_dbm (legacy persisted vector) is the -127 no-
                // measurement sentinel, never a phantom +0 dBm "excellent" reading.
                rssiDbm = o.optInt("rssi_dbm", -127),
                linkSpeedMbps = o.optInt("link_speed_mbps", 0),
                proxyIntercepted = o.optBoolean("proxy_intercepted", false),
                openPorts = intList("open_ports"),
                ssdpLocations = strList("ssdp_locations"),
                ssdpServerHeader = o.optString("ssdp_server_header", ""),
                upnpUdn = o.optString("upnp_udn", ""),
                upnpManufacturer = o.optString("upnp_manufacturer", ""),
                upnpServices = strList("upnp_services"),
                avTransportControlUrl = o.optString("av_transport_control_url", ""),
                avTransportEventSubUrl = o.optString("av_transport_event_url", ""),
                connectionManagerControlUrl = o.optString("conn_mgr_control_url", ""),
                dlnaSinkSchemes = strList("dlna_sink_schemes"),
                dlnaSinkMimes = strList("dlna_sink_mimes"),
                dialApplicationUrl = o.optString("dial_app_url", ""),
                mdnsReplies = strList("mdns_replies"),
                mdnsTxt = txtMap,
                airPlayPort = o.optInt("airplay_port", 0),
                airPlayServerHeader = o.optString("airplay_server_header", ""),
                airPlayStreamWidth = o.optInt("airplay_stream_w", 0),
                airPlayStreamHeight = o.optInt("airplay_stream_h", 0),
                airPlayFeaturesHex = o.optString("airplay_features_hex", ""),
                airPlayRequiresFairPlay = o.optBoolean("airplay_requires_fairplay", false),
                airPlayHapPairable = o.optBoolean("airplay_hap_pairable", false),
                airPlayRtspResponded = o.optBoolean("airplay_rtsp_responded", false),
                port7100DirectXmlOk = o.optBoolean("port_7100_direct_xml_ok", false),
                castTls8009Open = o.optBoolean("cast_tls_8009_open", false),
                castAvailableApps = castApps,
                customCastAppId = o.optString("custom_cast_app_id", ""),
                tizenOs = o.optString("tizen_os", ""),
                tizenModel = o.optString("tizen_model", ""),
                tizenTokenAuth = o.optBoolean("tizen_token_auth", false),
                webOsDetected = o.optBoolean("webos_detected", false),
                vidaaDetected = o.optBoolean("vidaa_detected", false),
                vidaaMqttState = o.optString("vidaa_mqtt_state", VidaaMqttState.UNKNOWN.wireName),
                rokuModel = o.optString("roku_model", ""),
                rokuMediaChannels = strList("roku_media_channels"),
                androidTvCertCn = o.optString("atv_cert_cn", ""),
                msMice7250Open = o.optBoolean("ms_mice_7250_open", false),
                wfdMiracastPeerFound = o.optBoolean("wfd_miracast_peer", false),
                hostUnreachable = o.optBoolean("host_unreachable", false),
                hasHwAvcEncoder = o.optBoolean("has_hw_avc_encoder", true),
                encoderName = o.optString("encoder_name", ""),
                encoderMaxWidth = o.optInt("encoder_max_w", 1280),
                encoderMaxHeight = o.optInt("encoder_max_h", 720),
                encoderMaxBitrateBps = o.optInt("encoder_max_bps", 8_000_000)
            )
        }
    }
}
