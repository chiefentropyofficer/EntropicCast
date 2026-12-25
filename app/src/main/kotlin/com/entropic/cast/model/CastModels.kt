package com.entropic.cast.model

enum class ProbeLevel {
    INFO,
    STEP,
    OK,
    WARN,
    FAIL
}

data class ProbeLogEntry(
    val timestampMs: Long,
    val level: ProbeLevel,
    val tag: String,
    val message: String
)

enum class PortVerdict {
    UNKNOWN,
    OPEN_SERVICE,
    TCP_ONLY_SILENT,
    CLOSED_OR_REFUSED,
    TIMEOUT,
    LISTENING
}

data class PortProbeResult(
    val port: Int,
    val label: String,
    val verdict: PortVerdict,
    val summary: String,
    val latencyMs: Long = -1L
)

data class ActiveWifiLink(
    val connected: Boolean,
    val ssid: String,
    val phoneIp: String,
    val gatewayIp: String,
    val dhcpServerIp: String,
    val linkSpeedMbps: Int,
    val rssiDbm: Int,
    val frequencyMhz: Int,
    val hasInternet: Boolean
)

data class WifiTarget(
    val ssid: String,
    val bssid: String,
    val rssiDbm: Int,
    val frequencyMhz: Int,
    val requiresPassword: Boolean,
    val securityLabel: String,
    val hasSavedPassword: Boolean = false,
    val isConnected: Boolean = false
) {
    val bandLabel: String
        get() = when {
            frequencyMhz in 2400..2500 -> "2.4 GHz"
            frequencyMhz in 4900..5900 -> "5 GHz"
            frequencyMhz >= 5925 -> "6 GHz"
            else -> "${frequencyMhz} MHz"
        }

    val signalBars: Int
        get() = when {
            rssiDbm >= -55 -> 4
            rssiDbm >= -65 -> 3
            rssiDbm >= -75 -> 2
            rssiDbm >= -85 -> 1
            else -> 0
        }
}

data class SsdpDevice(
    val location: String,
    val server: String,
    val st: String,
    val usn: String,
    val sourceIp: String
)

data class EncoderCandidate(
    val name: String,
    val mime: String,
    val isHardware: Boolean,
    val isVendor: Boolean,
    val isLowLatency: Boolean,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxBitrateBps: Int,
    val score: Int
)

data class ReceiverVector(
    val targetHost: String = "",
    val openPorts: List<Int> = emptyList(),
    val ssdpLocations: List<String> = emptyList(),
    val mdnsReplies: List<String> = emptyList(),
    val wfdDialIn7236: PortVerdict = PortVerdict.UNKNOWN,
    val lastReason: String = "Idle"
)
