package com.entropic.cast.conduit

import com.entropic.cast.model.PortProbeResult
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * 7-slot topological DAG for wireless casting adapters.
 * Every slot compiles into a concrete section of [CastPipelineIR].
 */
enum class CastSlot(val index: Int, val shortTag: String, val label: String) {
    LINK(0, "LINK", "Network Link"),
    TRUST(1, "TRST", "Auth & Trust Gate"),
    TALK(2, "TALK", "Handshake & Control"),
    VIDEO(3, "VID", "H.264 Encoder Profile"),
    PACK(4, "PACK", "Framing / Container"),
    SEND(5, "SEND", "Transport & Pacing"),
    SUSTAIN(6, "SUST", "Keepalive & Abort");

    companion object {
        val ordered: List<CastSlot> = entries.sortedBy { it.index }
        fun fromName(name: String): CastSlot? = entries.firstOrNull { it.name == name }
    }
}

enum class CastCapToken {
    LINK_READY,
    LINK_SOFTAP_UNVALIDATED,
    LINK_LAN_5G,
    LINK_LAN_24G,
    LINK_MANUAL,
    TRUST_OPEN,
    TRUST_AIRPLAY_CLEAR,
    TRUST_AIRPLAY_OPEN_CRYPTO,
    TRUST_DLNA_OPEN,
    TRUST_TIZEN_REMOTE,
    TRUST_CAST_OPEN,
    TRUST_WEBOS_REMOTE,
    TRUST_VIDAA_REMOTE,
    TRUST_ROKU_ECP,
    TRUST_UNIVERSAL_BROWSER,
    TRUST_BLOCKED_DRM,
    RTSP_7000_READY,
    CLASSIC_7100_OPEN,
    AIRPLAY_DYNAMIC_READY,
    UPNP_AVTRANSPORT_READY,
    TIZEN_BROWSER_READY,
    CAST_V2_DASHCAST_READY,
    CAST_V2_MEDIA_READY,
    LG_WEBOS_READY,
    HISENSE_VIDAA_READY,
    ROKU_ECP_READY,
    UNIVERSAL_BROWSER_READY,
    ENC_VBR_READY,
    ENC_CBR_READY,
    ENC_HLS_CBR_READY,
    ENC_720P,
    ENC_1080P,
    ENC_540P,
    ENC_BASELINE,
    PACK_AVCC_READY,
    PACK_FMP4_MSE_READY,
    PACK_DIRECT_FRAME_READY,
    PACK_MJPEG_READY,
    PACK_RTSP_H264_READY,
    PACK_TS_SIZED_READY,
    PACK_TS_LIVE_READY,
    PACK_HLS_READY,
    SEND_LIVE_MIRROR,
    SEND_WS_LOW_LAT,
    SEND_RTSP_RTP,
    SEND_HTTP_PULL,
    SEND_HTTP_LIVE,
    SUSTAIN_ACTIVE
}

enum class LatencyClass(val rank: Int, val label: String) {
    REALTIME_MIRROR(0, "Realtime mirror (~150ms)"),
    LOW_LATENCY(1, "Low latency (~2-5s)"),
    VIEWING_FLOOR(2, "Viewing floor (~6-15s)"),
    BLOCKED(3, "Blocked (DRM / auth)")
}

/**
 * Raw wire facts emitted by Stack Probe v2 without breaking ReceiverVector.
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
    val dlnaSinkMimes: List<String> = emptyList(),
    val dialApplicationUrl: String = "",
    val airPlayPort: Int = 0,
    val airPlayServerHeader: String = "",
    val airPlayStreamWidth: Int = 0,
    val airPlayStreamHeight: Int = 0,
    val airPlayRefreshRate: Double = 0.0,
    val airPlayFeaturesHex: String = "",
    val airPlayRequiresFairPlay: Boolean = false,
    val airPlayHapPairable: Boolean = false,
    val airPlayRtspResponded: Boolean = false,
    val port7100DirectXmlOk: Boolean = false,
    val castTls8009Open: Boolean = false,
    val tizenOs: String = "",
    val tizenModel: String = "",
    val tizenTokenAuth: Boolean = false,
    val webOsDetected: Boolean = false,
    val vidaaDetected: Boolean = false,
    val rokuModel: String = "",
    val rokuMediaChannels: List<String> = emptyList(),
    val androidTvCertCn: String = "",
    val msMice7250Open: Boolean = false,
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
 * Pure measured wire + link + phone-encoder facts (zero retail brand switches).
 */
data class SinkVector(
    val fingerprint: String,
    val displayLabel: String,
    val targetHost: String,
    val stackArchetype: String = "",
    // Link facts
    val wifiConnected: Boolean = false,
    val hasInternet: Boolean = false,
    val phoneIp: String = "",
    val gatewayIp: String = "",
    val frequencyMhz: Int = 0,
    val rssiDbm: Int = 0,
    val linkSpeedMbps: Int = 0,
    val proxyIntercepted: Boolean = false,
    // Probed receiver wire facts
    val openPorts: List<Int> = emptyList(),
    val ssdpLocations: List<String> = emptyList(),
    val ssdpServerHeader: String = "",
    val upnpUdn: String = "",
    val upnpManufacturer: String = "",
    val upnpServices: List<String> = emptyList(),
    val avTransportControlUrl: String = "",
    val avTransportEventSubUrl: String = "",
    val connectionManagerControlUrl: String = "",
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
    val tizenOs: String = "",
    val tizenModel: String = "",
    val tizenTokenAuth: Boolean = false,
    val webOsDetected: Boolean = false,
    val vidaaDetected: Boolean = false,
    val rokuModel: String = "",
    val rokuMediaChannels: List<String> = emptyList(),
    val androidTvCertCn: String = "",
    val msMice7250Open: Boolean = false,
    val rtsp7000HardRefused: Boolean = false,
    val hostUnreachable: Boolean = false,
    // Local encoder facts
    val hasHwAvcEncoder: Boolean = true,
    val encoderName: String = "",
    val encoderMaxWidth: Int = 1280,
    val encoderMaxHeight: Int = 720,
    val encoderMaxBitrateBps: Int = 8_000_000
) {
    val hasUpnpAvTransport: Boolean
        get() = upnpServices.any { it.contains("AVTransport", ignoreCase = true) } || avTransportControlUrl.isNotBlank()

    val hasAirPlayPorts: Boolean
        get() = (7000 in openPorts && 7100 in openPorts) ||
            (airPlayPort > 0 && airPlayRtspResponded && !airPlayRequiresFairPlay && 7100 in openPorts)

    /** Dynamic-port AirPlay receiver (mDNS port e.g. 40955, UxPlay, Kindlink, HAP) without static port 7100. */
    val hasDynamicAirPlayPort: Boolean
        get() = airPlayPort > 0 &&
            !(7000 in openPorts && 7100 in openPorts) &&
            (airPlayPort in openPorts || airPlayRtspResponded) &&
            (airPlayHapPairable || airPlayRtspResponded || !airPlayRequiresFairPlay)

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

    /** Samsung Tizen TVs exposing remote control REST (:8001) + WSS (:8002) can launch org.tizen.browser for low-latency mirroring. */
    val hasTizenRemote: Boolean
        get() = tizenOs.contains("Tizen", ignoreCase = true) ||
            (8001 in openPorts && 8002 in openPorts)

    /** Google Cast v2 (:8009 TLS + Protobuf) covering Chromecast, Mi TV Stick/Box, Shield, Android TV, Google TV. */
    val hasGoogleCast: Boolean
        get() = castTls8009Open || 8009 in openPorts

    /** LG webOS Smart TVs exposing SSAP remote WebSocket (:3001 WSS / :3000 WS). */
    val hasWebOsSsap: Boolean
        get() = webOsDetected || 3000 in openPorts || 3001 in openPorts

    /** Hisense VIDAA Smart TVs exposing local MQTT RemoteNow service (:36669). */
    val hasHisenseVidaa: Boolean
        get() = vidaaDetected || 36669 in openPorts

    /** Roku TVs and streaming players exposing External Control Protocol (:8060). */
    val hasRokuEcp: Boolean
        get() = 8060 in openPorts || rokuModel.isNotBlank()

    val drmWallDetected: Boolean
        get() = !proxyIntercepted &&
            (!hasAirPlayPorts || airPlayRequiresFairPlay) &&
            !hasDynamicAirPlayPort &&
            !hasGoogleCast &&
            !hasDlnaPort &&
            !hasTizenRemote &&
            !hasWebOsSsap &&
            !hasHisenseVidaa &&
            !hasRokuEcp &&
            airPlayRequiresFairPlay

    fun compactSummary(): String = buildString {
        append("fp=$fingerprint")
        if (stackArchetype.isNotBlank()) append(" stack=[$stackArchetype]")
        append(" ports=$openPorts")
        append(" airplayClear=${hasAirPlayPorts && !airPlayRequiresFairPlay}")
        if (hasDynamicAirPlayPort) append(" airplayDyn=:$airPlayPort")
        if (airPlayPort > 0) append(" apPort=$airPlayPort")
        append(" upnpAvt=$hasUpnpAvTransport")
        if (dlnaSinkMimes.isNotEmpty()) append(" mimes=${dlnaSinkMimes.size}")
        if (hasGoogleCast) append(" cast8009=true")
        if (msMice7250Open) append(" mice7250=true")
        if (tizenOs.isNotBlank()) append(" tizen=$tizenOs")
        if (hasTizenRemote) append(" tizenRemote=true")
        if (hasWebOsSsap) append(" webos=true")
        if (hasHisenseVidaa) append(" vidaa=true")
        if (hasRokuEcp) append(" roku=true")
        if (airPlayRequiresFairPlay) append(" fairplay=true")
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
        put("tizen_os", tizenOs)
        put("tizen_model", tizenModel)
        put("tizen_token_auth", tizenTokenAuth)
        put("webos_detected", webOsDetected)
        put("vidaa_detected", vidaaDetected)
        put("roku_model", rokuModel)
        put("roku_media_channels", JSONArray(rokuMediaChannels))
        put("atv_cert_cn", androidTvCertCn)
        put("ms_mice_7250_open", msMice7250Open)
        put("rtsp_7000_hard_refused", rtsp7000HardRefused)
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
            return SinkVector(
                fingerprint = o.optString("fingerprint", ""),
                displayLabel = o.optString("display_label", ""),
                targetHost = o.optString("target_host", ""),
                stackArchetype = o.optString("stack_archetype", ""),
                wifiConnected = o.optBoolean("wifi_connected", false),
                hasInternet = o.optBoolean("has_internet", false),
                phoneIp = o.optString("phone_ip", ""),
                gatewayIp = o.optString("gateway_ip", ""),
                frequencyMhz = o.optInt("frequency_mhz", 0),
                rssiDbm = o.optInt("rssi_dbm", 0),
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
                tizenOs = o.optString("tizen_os", ""),
                tizenModel = o.optString("tizen_model", ""),
                tizenTokenAuth = o.optBoolean("tizen_token_auth", false),
                webOsDetected = o.optBoolean("webos_detected", false),
                vidaaDetected = o.optBoolean("vidaa_detected", false),
                rokuModel = o.optString("roku_model", ""),
                rokuMediaChannels = strList("roku_media_channels"),
                androidTvCertCn = o.optString("atv_cert_cn", ""),
                msMice7250Open = o.optBoolean("ms_mice_7250_open", false),
                rtsp7000HardRefused = o.optBoolean("rtsp_7000_hard_refused", false),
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
