package com.entropic.cast.model

/**
 * The seven ConduitCube-inspired slots for wireless casting adapters.
 */
enum class CastSlot(val index: Int, val label: String) {
    LINK(1, "Link"),
    TRUST(2, "Trust"),
    TALK(3, "Talk"),
    VIDEO(4, "Video"),
    PACK(5, "Pack"),
    SEND(6, "Send"),
    SUSTAIN(7, "Sustain")
}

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

enum class SeesawPhase(val label: String) {
    CLIMBING("CLIMBING"),
    BALANCED("BALANCED"),
    THROTTLING("THROTTLING"),
    BREAK_RECOVERY("BREAK RECOVERY"),
    FLOOR_GUARD("FLOOR GUARD")
}

data class SeesawSnapshot(
    val targetBitrateBps: Int,
    val targetFps: Int,
    val bitsPerFrame: Int,
    val upperCeilingBps: Int,
    val usabilityFloorBps: Int,
    val measuredLatencyMs: Float,
    val linkSpeedMbps: Int,
    val rssiDbm: Int,
    val activityScore: Float,
    val phase: SeesawPhase,
    val reason: String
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

enum class FrameSourceMode(val label: String) {
    SANDBOX_TEST("Sandbox Test"),
    VIEWPORT_MIRROR("1:1 Viewport")
}

/**
 * Measured receiver capability snapshot (analogous to EntropicLinux SiliconVector).
 */
data class ReceiverVector(
    val targetHost: String = "",
    val linkBoundWithoutInternet: Boolean = false,
    val wfdDialIn7236: PortVerdict = PortVerdict.UNKNOWN,
    val airPlay7000: PortVerdict = PortVerdict.UNKNOWN,
    val airPlay7100: PortVerdict = PortVerdict.UNKNOWN,
    val dlna60099: PortVerdict = PortVerdict.UNKNOWN,
    val lastReason: String = "Idle"
)
