package com.entropic.cast.conduit

import com.entropic.cast.model.PortProbeResult
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * 7-slot topological DAG for wireless casting adapters.
 * Mirrors EntropicLinux's CtorSlot order with wireless display concerns.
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
    TRUST_BLOCKED_DRM,
    RTSP_7000_READY,
    CLASSIC_7100_OPEN,
    UPNP_AVTRANSPORT_READY,
    ENC_VBR_READY,
    ENC_CBR_READY,
    ENC_720P,
    ENC_1080P,
    ENC_BASELINE,
    PACK_AVCC_READY,
    PACK_TS_SIZED_READY,
    PACK_HLS_READY,
    SEND_LIVE_MIRROR,
    SEND_HTTP_PULL,
    SUSTAIN_ACTIVE
}

enum class LatencyClass(val rank: Int, val label: String) {
    REALTIME_MIRROR(0, "Realtime mirror"),
    LOW_LATENCY(1, "Low latency"),
    VIEWING_FLOOR(2, "Viewing floor (~14-15s)"),
    BLOCKED(3, "Blocked (DRM / auth)")
}

/**
 * Raw wire facts emitted by CastProbeEngine without breaking ReceiverVector.
 */
data class SinkProbeSnapshot(
    val targetHost: String = "",
    val openPorts: List<Int> = emptyList(),
    val portResults: Map<Int, PortProbeResult> = emptyMap(),
    val ssdpLocations: List<String> = emptyList(),
    val mdnsReplies: List<String> = emptyList(),
    val upnpUdn: String = "",
    val upnpFriendlyName: String = "",
    val upnpModelName: String = "",
    val upnpServices: List<String> = emptyList(),
    val avTransportControlUrl: String = "",
    val airPlayServerHeader: String = "",
    val airPlayStreamWidth: Int = 0,
    val airPlayStreamHeight: Int = 0,
    val airPlayRefreshRate: Double = 0.0,
    val airPlayFeaturesHex: String = "",
    val airPlayRequiresFairPlay: Boolean = false,
    val port7100DirectXmlOk: Boolean = false,
    val castTls8009Open: Boolean = false,
    val probedAtMs: Long = System.currentTimeMillis()
)

object SinkFingerprint {
    fun compute(snap: SinkProbeSnapshot): String {
        val udn = snap.upnpUdn
            .removePrefix("uuid:")
            .substringBefore("::")
            .trim()
            .lowercase(Locale.ROOT)
        val mdnsDeviceId = extractMdnsDeviceId(snap.mdnsReplies)
        val keyMaterial = when {
            udn.isNotEmpty() -> "udn:$udn"
            mdnsDeviceId.isNotEmpty() -> "mdns:$mdnsDeviceId"
            else -> {
                val ports = snap.openPorts.sorted().joinToString(",")
                val banners = snap.airPlayServerHeader.trim().lowercase(Locale.ROOT)
                "host:${snap.targetHost.trim()}|ports:$ports|srv:$banners"
            }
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
 * Pure measured wire + link + phone-encoder facts (zero model-name switches).
 */
data class SinkVector(
    val fingerprint: String,
    val displayLabel: String,
    val targetHost: String,
    // Link facts
    val wifiConnected: Boolean = false,
    val hasInternet: Boolean = false,
    val phoneIp: String = "",
    val gatewayIp: String = "",
    val frequencyMhz: Int = 0,
    val rssiDbm: Int = 0,
    val linkSpeedMbps: Int = 0,
    // Probed receiver wire facts
    val openPorts: List<Int> = emptyList(),
    val upnpUdn: String = "",
    val upnpServices: List<String> = emptyList(),
    val avTransportControlUrl: String = "",
    val mdnsReplies: List<String> = emptyList(),
    val airPlayServerHeader: String = "",
    val airPlayStreamWidth: Int = 0,
    val airPlayStreamHeight: Int = 0,
    val airPlayFeaturesHex: String = "",
    val airPlayRequiresFairPlay: Boolean = false,
    val port7100DirectXmlOk: Boolean = false,
    val castTls8009Open: Boolean = false,
    val rtsp7000HardRefused: Boolean = false,
    // Local encoder facts
    val hasHwAvcEncoder: Boolean = true,
    val encoderName: String = "",
    val encoderMaxWidth: Int = 1280,
    val encoderMaxHeight: Int = 720,
    val encoderMaxBitrateBps: Int = 8_000_000
) {
    val hasUpnpAvTransport: Boolean
        get() = upnpServices.any { it.contains("AVTransport", ignoreCase = true) }

    val hasAirPlayPorts: Boolean
        get() = 7000 in openPorts && 7100 in openPorts

    val hasDlnaPort: Boolean
        get() = hasUpnpAvTransport || 60099 in openPorts

    val drmWallDetected: Boolean
        get() = (!hasAirPlayPorts || airPlayRequiresFairPlay) &&
            !hasDlnaPort &&
            (airPlayRequiresFairPlay || castTls8009Open)

    fun compactSummary(): String = buildString {
        append("fp=$fingerprint ports=$openPorts")
        append(" airplayClear=${hasAirPlayPorts && !airPlayRequiresFairPlay}")
        append(" upnpAvt=$hasUpnpAvTransport")
        if (castTls8009Open) append(" cast8009=true")
        if (airPlayRequiresFairPlay) append(" fairplay=true")
        append(" enc=${encoderName.ifBlank { "none" }}")
        append(" band=${frequencyMhz}MHz")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("fingerprint", fingerprint)
        put("display_label", displayLabel)
        put("target_host", targetHost)
        put("wifi_connected", wifiConnected)
        put("has_internet", hasInternet)
        put("phone_ip", phoneIp)
        put("gateway_ip", gatewayIp)
        put("frequency_mhz", frequencyMhz)
        put("rssi_dbm", rssiDbm)
        put("link_speed_mbps", linkSpeedMbps)
        put("open_ports", JSONArray(openPorts))
        put("upnp_udn", upnpUdn)
        put("upnp_services", JSONArray(upnpServices))
        put("av_transport_control_url", avTransportControlUrl)
        put("mdns_replies", JSONArray(mdnsReplies))
        put("airplay_server_header", airPlayServerHeader)
        put("airplay_stream_w", airPlayStreamWidth)
        put("airplay_stream_h", airPlayStreamHeight)
        put("airplay_features_hex", airPlayFeaturesHex)
        put("airplay_requires_fairplay", airPlayRequiresFairPlay)
        put("port_7100_direct_xml_ok", port7100DirectXmlOk)
        put("cast_tls_8009_open", castTls8009Open)
        put("rtsp_7000_hard_refused", rtsp7000HardRefused)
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
            return SinkVector(
                fingerprint = o.optString("fingerprint", ""),
                displayLabel = o.optString("display_label", ""),
                targetHost = o.optString("target_host", ""),
                wifiConnected = o.optBoolean("wifi_connected", false),
                hasInternet = o.optBoolean("has_internet", false),
                phoneIp = o.optString("phone_ip", ""),
                gatewayIp = o.optString("gateway_ip", ""),
                frequencyMhz = o.optInt("frequency_mhz", 0),
                rssiDbm = o.optInt("rssi_dbm", 0),
                linkSpeedMbps = o.optInt("link_speed_mbps", 0),
                openPorts = intList("open_ports"),
                upnpUdn = o.optString("upnp_udn", ""),
                upnpServices = strList("upnp_services"),
                avTransportControlUrl = o.optString("av_transport_control_url", ""),
                mdnsReplies = strList("mdns_replies"),
                airPlayServerHeader = o.optString("airplay_server_header", ""),
                airPlayStreamWidth = o.optInt("airplay_stream_w", 0),
                airPlayStreamHeight = o.optInt("airplay_stream_h", 0),
                airPlayFeaturesHex = o.optString("airplay_features_hex", ""),
                airPlayRequiresFairPlay = o.optBoolean("airplay_requires_fairplay", false),
                port7100DirectXmlOk = o.optBoolean("port_7100_direct_xml_ok", false),
                castTls8009Open = o.optBoolean("cast_tls_8009_open", false),
                rtsp7000HardRefused = o.optBoolean("rtsp_7000_hard_refused", false),
                hasHwAvcEncoder = o.optBoolean("has_hw_avc_encoder", true),
                encoderName = o.optString("encoder_name", ""),
                encoderMaxWidth = o.optInt("encoder_max_w", 1280),
                encoderMaxHeight = o.optInt("encoder_max_h", 720),
                encoderMaxBitrateBps = o.optInt("encoder_max_bps", 8_000_000)
            )
        }
    }
}
