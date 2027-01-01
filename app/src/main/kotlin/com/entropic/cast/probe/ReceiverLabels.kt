package com.entropic.cast.probe

/**
 * Canonical receiver service labels emitted by the LAN discovery layer (mDNS + NSD +
 * SSDP classification) and consumed by the early-warning open-lane check (audit M-18).
 *
 * Keeping the emitters and the open-lane classifier on ONE shared registry guarantees
 * the allowlist can never drift from the labels the scanner actually emits: the old
 * hardcoded list in `classifyEarlyMdnsWarning` omitted DIAL, MS-MICE, AndroidTV,
 * Vizio and VIDAA, so e.g. a FairPlay-only AirPlay device that also advertised
 * Miracast + DIAL still got a premature `⚠ Encrypted / DRM` BLOCKED badge despite two
 * open lanes. R3-M14/R5-12: `RAOP` is deliberately NOT an open lane (see [OPEN_LANES])
 * — it is audio-only and commonly FairPlay-gated itself, so an AirPlay speaker
 * advertising `_raop._tcp` alongside FairPlay `_airplay._tcp` has no open VIDEO lane.
 */
object ReceiverLabels {
    const val CAST = "Cast"
    const val AIRPLAY = "AirPlay"
    const val RAOP = "RAOP"
    const val MS_MICE = "MS-MICE"
    const val ANDROID_TV = "AndroidTV"
    const val VIZIO = "Vizio"
    const val ENTROPIC_SINK = "EntropicSink"
    const val DLNA = "DLNA"
    const val DIAL = "DIAL"
    const val ROKU = "Roku"
    const val WEBOS = "webOS"
    const val TIZEN = "Tizen"
    const val VIDAA = "VIDAA"
    const val UPNP = "UPnP"

    /** Every label the LAN scanner can attach to a receiver row (mDNS/NSD + SSDP classification). */
    val ALL: Set<String> = setOf(
        CAST, AIRPLAY, RAOP, MS_MICE, ANDROID_TV, VIZIO, ENTROPIC_SINK,
        DLNA, DIAL, ROKU, WEBOS, TIZEN, VIDAA, UPNP
    )

    /**
     * Labels that carry at least one open (unencrypted, launchable) casting lane, so a
     * FairPlay-only AirPlay advertisement next to any of them is a CAUTION, not a
     * BLOCKED. `AirPlay` itself is deliberately absent: a FairPlay-only AirPlay
     * advertisement with no other service is exactly the case the early
     * `⚠ Encrypted / DRM` badge exists to flag (the deep probe corrects both verdicts).
     * R3-M14: `RAOP` is absent too — it is an AUDIO-only stream (it cannot carry this
     * app's video mirror) and itself commonly requires FairPlay, so an AirPlay speaker
     * advertising `_raop._tcp` + FairPlay `_airplay._tcp` has NO open video lane and
     * must stay BLOCKED, not "other open services are present".
     */
    val OPEN_LANES: Set<String> = ALL - AIRPLAY - RAOP

    /** mDNS/NSD service-type string -> canonical label (unknown types pass through verbatim). */
    fun mdnsServiceLabel(type: String): String = when (type) {
        "_googlecast._tcp" -> CAST
        "_airplay._tcp" -> AIRPLAY
        "_raop._tcp" -> RAOP
        "_display._tcp" -> MS_MICE
        "_androidtvremote2._tcp" -> ANDROID_TV
        "_viziocast._tcp" -> VIZIO
        "_entropicsink._tcp" -> ENTROPIC_SINK
        else -> type
    }

    /**
     * SSDP ST/SERVER sniff -> canonical label; "" when the advertisement carries no known
     * TV/media-stack signal (the caller then falls back to generic `UPnP` for empty rows).
     */
    fun ssdpServiceLabel(st: String, server: String): String = when {
        st.contains("AVTransport", true) || st.contains("MediaRenderer", true) -> DLNA
        st.contains("dial-multiscreen", true) -> DIAL
        st.contains("roku:ecp", true) -> ROKU
        st.contains("webos-second-screen", true) -> WEBOS
        st.contains("samsung.com", true) -> TIZEN
        server.contains("VIDAA", true) || st.contains("hisense", true) -> VIDAA
        else -> ""
    }
}
