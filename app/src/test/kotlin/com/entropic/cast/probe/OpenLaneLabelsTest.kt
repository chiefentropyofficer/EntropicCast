package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit M-18 (revised in R3-M14): the early-warning open-lane
 * allowlist covers every label the LAN scanner can emit minus the two that carry no
 * open VIDEO lane — AirPlay itself (FairPlay-only is the BLOCKED case) and RAOP
 * (audio-only, commonly FairPlay itself) — and the registry must classify exactly
 * like the scanner's old inline emitters.
 */
private var laneFailures = 0

private fun assertLane(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { laneFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // The allowlist is exactly "everything the scanner can emit, minus AirPlay and RAOP"
    // (AirPlay-only FairPlay is the case the BLOCKED badge exists for; R3-M14: an AirPlay
    // speaker advertising RAOP has no open VIDEO lane either).
    assertLane(
        "Open-lane set == all scanner labels minus AirPlay and RAOP (set equality)",
        ReceiverLabels.OPEN_LANES == ReceiverLabels.ALL - "AirPlay" - "RAOP",
        "open=${ReceiverLabels.OPEN_LANES}"
    )
    assertLane(
        "M-18 additions all count as open lanes",
        listOf("DIAL", "MS-MICE", "AndroidTV", "Vizio", "VIDAA").all { it in ReceiverLabels.OPEN_LANES }
    )
    assertLane(
        "Original open lanes are all still present",
        listOf("Cast", "DLNA", "Tizen", "webOS", "Roku", "UPnP", "EntropicSink").all { it in ReceiverLabels.OPEN_LANES }
    )
    assertLane(
        "AirPlay itself is NOT an open lane (FairPlay-only advertisement stays flaggable)",
        "AirPlay" !in ReceiverLabels.OPEN_LANES
    )
    assertLane(
        "R3-M14: RAOP is NOT an open lane (audio-only; an AirPlay speaker stays BLOCKED)",
        "RAOP" !in ReceiverLabels.OPEN_LANES
    )

    // mDNS/NSD type -> label mapping matches the scanner's emitters exactly.
    assertLane(
        "mDNS service labels match the scanner's emitted set",
        ReceiverLabels.mdnsServiceLabel("_googlecast._tcp") == "Cast" &&
            ReceiverLabels.mdnsServiceLabel("_airplay._tcp") == "AirPlay" &&
            ReceiverLabels.mdnsServiceLabel("_raop._tcp") == "RAOP" &&
            ReceiverLabels.mdnsServiceLabel("_display._tcp") == "MS-MICE" &&
            ReceiverLabels.mdnsServiceLabel("_androidtvremote2._tcp") == "AndroidTV" &&
            ReceiverLabels.mdnsServiceLabel("_viziocast._tcp") == "Vizio" &&
            ReceiverLabels.mdnsServiceLabel("_entropicsink._tcp") == "EntropicSink"
    )
    assertLane(
        "Unknown mDNS types pass through verbatim",
        ReceiverLabels.mdnsServiceLabel("_foo._tcp") == "_foo._tcp"
    )

    // SSDP ST/SERVER sniffing matches the scanner's old inline classification.
    assertLane(
        "SSDP AVTransport / MediaRenderer -> DLNA",
        ReceiverLabels.ssdpServiceLabel("urn:schemas-upnp-org:service:AVTransport:1", "") == "DLNA" &&
            ReceiverLabels.ssdpServiceLabel("urn:schemas-upnp-org:device:MediaRenderer:1", "") == "DLNA"
    )
    assertLane(
        "SSDP dial-multiscreen -> DIAL, roku:ecp -> Roku, webos-second-screen -> webOS",
        ReceiverLabels.ssdpServiceLabel("urn:dial-multiscreen-org:service:dial:1", "") == "DIAL" &&
            ReceiverLabels.ssdpServiceLabel("roku:ecp", "") == "Roku" &&
            ReceiverLabels.ssdpServiceLabel("urn:lge-com:webos-second-screen:1", "") == "webOS"
    )
    assertLane(
        "SSDP samsung.com -> Tizen; VIDAA server / hisense ST -> VIDAA",
        ReceiverLabels.ssdpServiceLabel("urn:samsung.com:device:MainTVServer2:1", "") == "Tizen" &&
            ReceiverLabels.ssdpServiceLabel("upnp:rootdevice", "Linux UPnP/1.0 VIDAA") == "VIDAA" &&
            ReceiverLabels.ssdpServiceLabel("urn:hisense-com:service:domain:1", "") == "VIDAA"
    )
    assertLane(
        "SSDP advertisement with no known signal -> blank (caller falls back to UPnP)",
        ReceiverLabels.ssdpServiceLabel("urn:schemas-wifialliance-org:service:WFAWLANConfig:1", "Linux/2.0").isEmpty()
    )

    // End-to-end early-warning behavior with the widened allowlist.
    val fairPlayDial = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay", "DIAL"),
        txt = mapOf("et" to "1")
    )
    assertLane(
        "FairPlay-only AirPlay + DIAL is now CAUTION 'AirPlay encrypted' (was BLOCKED before M-18)",
        fairPlayDial.severity == WarningSeverity.CAUTION && fairPlayDial.badge == "⚠ AirPlay encrypted",
        "$fairPlayDial"
    )
    val fairPlayMice = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay", "MS-MICE"),
        txt = mapOf("et" to "4,5")
    )
    assertLane(
        "FairPlay-only AirPlay + MS-MICE is CAUTION",
        fairPlayMice.severity == WarningSeverity.CAUTION && !fairPlayMice.detail.isBlank(),
        "$fairPlayMice"
    )
    val fairPlaySpeaker = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay", "RAOP"),
        txt = mapOf("et" to "1,3")
    )
    assertLane(
        "R3-M14: FairPlay AirPlay + RAOP (audio speaker) stays BLOCKED — no open video lane",
        fairPlaySpeaker.severity == WarningSeverity.BLOCKED,
        "$fairPlaySpeaker"
    )
    val fairPlayVizioVidaa = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay", "Vizio", "VIDAA", "AndroidTV"),
        txt = mapOf("et" to "3")
    )
    assertLane(
        "Vizio/VIDAA/AndroidTV count as open lanes (CAUTION, not BLOCKED)",
        fairPlayVizioVidaa.severity == WarningSeverity.CAUTION,
        "$fairPlayVizioVidaa"
    )
    val fairPlayOnly = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay"),
        txt = mapOf("et" to "1")
    )
    assertLane(
        "FairPlay-only AirPlay advertisement stays BLOCKED 'Encrypted / DRM'",
        fairPlayOnly.severity == WarningSeverity.BLOCKED && fairPlayOnly.badge == "⚠ Encrypted / DRM",
        "$fairPlayOnly"
    )
    val clearAirPlay = WireMicroKernels.classifyEarlyMdnsWarning(
        services = setOf("AirPlay"),
        txt = mapOf("et" to "0,1")
    )
    assertLane(
        "AirPlay advertising a clear et=0 lane raises no warning",
        !clearAirPlay.hasWarning,
        "$clearAirPlay"
    )

    println(if (laneFailures == 0) "OPEN_LANE_LABELS G0: ALL PASS" else "OPEN_LANE_LABELS G0: $laneFailures FAILURE(S)")
    if (laneFailures > 0) kotlin.system.exitProcess(1)
}
