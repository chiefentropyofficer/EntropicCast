package com.entropic.cast.conduit.packs

import com.entropic.cast.conduit.CastCapToken
import com.entropic.cast.conduit.CastRecipe
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.LatencyClass
import com.entropic.cast.conduit.ReceiverPack
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.stream.AirPlayVideoProfile

/**
 * Branch 1: Dynamic-port AirPlay mirroring pack with lawful open cryptography.
 *
 * Targets AirPlay receivers advertising dynamic mDNS ports without static port 7100
 * (e.g. Android TV Kindlink/CVTE on :40955, UxPlay, RPiPlay, AirPlay 2 HAP receivers):
 *  - Negotiates our own ephemeral Ed25519 / Curve25519 pairing or HAP Transient PIN 3939.
 *  - Allocates dynamic video dataPort via RTSP SETUP (type=110) bplist.
 *  - Supports both et=0 unencrypted and AES-128-CTR Curve25519/HAP-keyed video streaming.
 */
object AirPlayDynamicPack : ReceiverPack {
    override val packId = "airplay_dynamic"
    override val label = "AirPlay Dynamic (Open-Crypto)"

    override fun matches(vec: SinkVector): Boolean = vec.hasDynamicAirPlayPort

    override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> {
        val etTokens = vec.mdnsTxt["et"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val advertisesEt0 = "0" in etTokens || etTokens.isEmpty()
        val featuresRaw = vec.airPlayFeaturesHex.ifBlank { vec.mdnsTxt["features"] ?: vec.mdnsTxt["ft"] ?: "" }
        val srcVers = vec.mdnsTxt["srcvers"] ?: vec.mdnsTxt["vs"] ?: vec.airPlayServerHeader.substringAfter('/', "")
        val prefersHap = supportsHapTransient(featuresRaw, srcVers)

        return when (slot) {
            CastSlot.TRUST -> listOf(
                CastRecipe(
                    id = "TRUST_AIRPLAY_OPEN_CRYPTO",
                    slot = CastSlot.TRUST,
                    packId = packId,
                    title = if (prefersHap) "AirPlay HAP Transient (PIN 3939)" else "Open Curve25519 / Ed25519 Pairing",
                    description = "Generates ephemeral Ed25519/Curve25519 or HAP SRP-6a (3939) keys lawfully without FairPlay DRM.",
                    priority = 98,
                    requires = { v, caps -> CastCapToken.LINK_READY in caps && v.hasDynamicAirPlayPort },
                    provides = setOf(CastCapToken.TRUST_OPEN, CastCapToken.TRUST_AIRPLAY_OPEN_CRYPTO),
                    params = mapOf(
                        "authMode" to if (prefersHap) "airplay_hap_3939" else "airplay_curve25519",
                        "preferHap" to prefersHap.toString()
                    ),
                    weightPoints = 10,
                    realizationRatio = 0.95
                )
            )

            CastSlot.TALK -> listOf(
                CastRecipe(
                    id = "TALK_AIRPLAY_DYNAMIC_RTSP",
                    slot = CastSlot.TALK,
                    packId = packId,
                    title = "Dynamic AirPlay RTSP :${vec.effectiveAirPlayRtspPort} -> dataPort",
                    description = "GET /info + open pair-setup/pair-verify + SETUP type=110 dynamic TCP video dataPort.",
                    priority = 98,
                    requires = { v, caps ->
                        CastCapToken.TRUST_AIRPLAY_OPEN_CRYPTO in caps && v.hasDynamicAirPlayPort
                    },
                    provides = setOf(CastCapToken.AIRPLAY_DYNAMIC_READY),
                    params = mapOf(
                        "lane" to "airplay_dynamic",
                        "rtspPort" to vec.effectiveAirPlayRtspPort.toString(),
                        "mirrorPort" to "0",
                        "preferHap" to prefersHap.toString()
                    ),
                    latencyClass = LatencyClass.REALTIME_MIRROR,
                    weightPoints = 20,
                    realizationRatio = 0.95
                )
            )

            CastSlot.VIDEO -> listOf(
                CastRecipe(
                    id = "VIDEO_AIRPLAY_DYN_1080P30_6M",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = AirPlayVideoProfile.DEFAULT_1080P.label,
                    description = "1920x1080@30, 6 Mbps VBR, zero B-frames for modern dynamic AirPlay sinks.",
                    priority = 98,
                    requires = { v, caps ->
                        CastCapToken.AIRPLAY_DYNAMIC_READY in caps &&
                            v.hasHwAvcEncoder &&
                            v.encoderMaxWidth >= 1920 &&
                            v.encoderMaxHeight >= 1080
                    },
                    provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_1080P),
                    params = mapOf("videoProfile" to AirPlayVideoProfile.DEFAULT_1080P.id),
                    videoProfile = AirPlayVideoProfile.DEFAULT_1080P,
                    weightPoints = 20,
                    realizationRatio = 0.98
                ),
                CastRecipe(
                    id = "VIDEO_AIRPLAY_DYN_720P30_4M",
                    slot = CastSlot.VIDEO,
                    packId = packId,
                    title = AirPlayVideoProfile.DEFAULT_720P.label,
                    description = "1280x720@30, 4 Mbps VBR fallback for dynamic AirPlay sinks.",
                    priority = 90,
                    requires = { v, caps -> CastCapToken.AIRPLAY_DYNAMIC_READY in caps && v.hasHwAvcEncoder },
                    provides = setOf(CastCapToken.ENC_VBR_READY, CastCapToken.ENC_720P),
                    params = mapOf("videoProfile" to AirPlayVideoProfile.DEFAULT_720P.id),
                    videoProfile = AirPlayVideoProfile.DEFAULT_720P,
                    weightPoints = 20,
                    realizationRatio = 0.92
                )
            )

            CastSlot.PACK -> listOf(
                CastRecipe(
                    id = "PACK_AIRPLAY_DYN_CLEAR",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "AirPlay 128B AVCC (Open Pair · et=0)",
                    description = "128-byte LE header + clear AVCC over dynamic dataPort after open Curve25519/Ed25519 pairing.",
                    priority = if (advertisesEt0 && !prefersHap) 98 else 88,
                    requires = { _, caps -> CastCapToken.AIRPLAY_DYNAMIC_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_AVCC_READY),
                    params = mapOf(
                        "tsMode" to "bootUs",
                        "framing" to "airplay_128_avcc",
                        "encryptVideo" to "false"
                    ),
                    useQ3232Timestamps = false,
                    weightPoints = 15,
                    realizationRatio = 0.96
                ),
                CastRecipe(
                    id = "PACK_AIRPLAY_DYN_AES_CTR",
                    slot = CastSlot.PACK,
                    packId = packId,
                    title = "AirPlay 128B AVCC (AES-128-CTR)",
                    description = "128-byte LE header + AES-128-CTR encrypted AVCC keyed from our ephemeral Curve25519/HAP secret.",
                    priority = if (prefersHap || !advertisesEt0) 99 else 90,
                    requires = { _, caps -> CastCapToken.AIRPLAY_DYNAMIC_READY in caps && CastCapToken.ENC_VBR_READY in caps },
                    provides = setOf(CastCapToken.PACK_AVCC_READY),
                    params = mapOf(
                        "tsMode" to "bootUs",
                        "framing" to "airplay_128_avcc",
                        "encryptVideo" to "true"
                    ),
                    useQ3232Timestamps = false,
                    weightPoints = 15,
                    realizationRatio = 0.95
                )
            )

            CastSlot.SEND -> listOf(
                CastRecipe(
                    id = "SEND_AIRPLAY_DYNAMIC_TCP",
                    slot = CastSlot.SEND,
                    packId = packId,
                    title = "Dynamic TCP dataPort (Drop-to-IDR)",
                    description = "Dedicated TX thread with 2-frame drop-to-IDR queue and sequential in-flight AES-CTR.",
                    priority = 98,
                    requires = { _, caps -> CastCapToken.AIRPLAY_DYNAMIC_READY in caps && CastCapToken.PACK_AVCC_READY in caps },
                    provides = setOf(CastCapToken.SEND_LIVE_MIRROR),
                    params = mapOf("queueDepth" to "2", "poolEnabled" to "true"),
                    latencyClass = LatencyClass.REALTIME_MIRROR,
                    weightPoints = 15,
                    realizationRatio = 0.98
                )
            )

            CastSlot.SUSTAIN -> listOf(
                CastRecipe(
                    id = "SUSTAIN_AIRPLAY_DYN_FEEDBACK",
                    slot = CastSlot.SUSTAIN,
                    packId = packId,
                    title = "HB 1s + /feedback 2s + TEARDOWN",
                    description = "1 Hz mirror heartbeat, 2 s RTSP /feedback keepalive, ordered socket close + TEARDOWN.",
                    priority = 98,
                    requires = { _, caps -> CastCapToken.AIRPLAY_DYNAMIC_READY in caps && CastCapToken.SEND_LIVE_MIRROR in caps },
                    provides = setOf(CastCapToken.SUSTAIN_ACTIVE),
                    params = mapOf("hbMs" to "1000", "keepAliveMs" to "2000", "teardownAfter7100" to "true"),
                    weightPoints = 10,
                    realizationRatio = 0.98
                )
            )

            else -> emptyList()
        }
    }

    /**
     * Returns true only when the receiver advertises AirPlay 2 HAP Transient Pairing
     * (feature bit 48 = 0x10000 in upper 32-bit mask) or AirPlay 2 srcvers >= 366.
     * AirTunes 320.20 receivers (e.g. Kindlink / UxPlay with features=0x527FFFF7,0x1E and vv=2)
     * use legacy 32-byte Ed25519/Curve25519 pairing, not HAP TLV8.
     */
    internal fun supportsHapTransient(featuresHex: String, srcVers: String): Boolean {
        val clean = featuresHex.trim()
        if (clean.isNotEmpty()) {
            val parts = clean.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val high32 = if (parts.size >= 2) {
                parseHexLong(parts[1])
            } else {
                parseHexLong(parts[0]) ushr 32
            }
            if ((high32 and 0x10000L) != 0L) return true
        }
        val major = srcVers.trim().substringBefore('.').toIntOrNull() ?: 0
        return major >= 366
    }

    private fun parseHexLong(token: String): Long {
        val stripped = token.removePrefix("0x").removePrefix("0X").trim()
        return runCatching { java.lang.Long.parseUnsignedLong(stripped, 16) }.getOrDefault(0L)
    }
}
