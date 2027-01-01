package com.entropic.cast.conduit

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.stream.AirPlayPacketFramer
import com.entropic.cast.stream.MuxProfile
import java.io.ByteArrayOutputStream

/**
 * G0 regression gate for the 2027-01 full-repo audit fixes ("post-audit" batch).
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 *
 *  - R1..R3: tail-Range seek storm must be a real LOOP — the sized-TS baseline's single
 *            legal tail probe (EOF-188KB) may never trigger TAIL_RANGE_SEEK_STORM or the
 *            permanent CONT_MPEGTS_SIZED_1H quarantine ("preserve verified baselines" wall).
 *  - R4:    CONT_HLS_CUSHION_2S honours CONSTR_LEGACY_SINGLE_STREAM (MicroStack HLS freeze fix).
 *  - R5:    sized-TS video pacing is exact-rational (no 33 ms integer-division clock skew).
 *  - R6:    VPN intercept detection is structured (100.64.0.0/10 CGNAT), never raw substrings.
 *  - R7:    dynamic/classic mirroring 128-byte header layout pinned against the UxPlay
 *            reference receiver parser (lib/raop_rtp_mirror.c) so nobody "modernises" it.
 */
private var failures = 0

private fun assertFix(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

private fun andowlVec(): SinkVector = SinkVector(
    fingerprint = "sink_andowl_postaudit",
    displayLabel = "Andowl Q-713",
    targetHost = "192.0.2.1",
    wifiConnected = true,
    hasInternet = false,
    phoneIp = "192.0.2.2",
    gatewayIp = "192.0.2.1",
    openPorts = listOf(7000, 7100, 60099),
    ssdpServerHeader = "Android/4.4 UPnP/1.0 MicroStack/1.0",
    upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
    avTransportControlUrl = "http://192.0.2.1:60099/AVTransport/control",
    airPlayPort = 7000,
    airPlayRtspResponded = true,
    port7100DirectXmlOk = true,
    encoderMaxWidth = 1920,
    encoderMaxHeight = 1080
)

private fun sizedTsIr(vec: SinkVector): Pair<CompiledCastAdapter, CastPipelineIR> {
    val cand = CastCubeCompiler.compile(CompileRequest(vec)).candidates
        .first { it.recipes[CastSlot.PACK]?.id == "CONT_MPEGTS_SIZED_1H" }
    return cand to CastPipelineIrCompiler.compileIr(cand, vec, SinkGlovebox(vec.fingerprint))
}

private fun httpReq(detail: String) =
    SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.STATE, "HTTP_REQ", detail)

private const val ANDOWL_TAIL_PROBE = "GET /stream.ts HTTP/1.1 range: bytes=1799811044-"
private const val FAR_SEEK = "GET /stream.ts HTTP/1.1 range: bytes=500000-"

fun main() {
    val vec = andowlVec()
    val (cand, ir) = sizedTsIr(vec)

    // ---------------- R1: the baseline's single legal tail probe is not a storm
    val tailProbeAnalysis = LogCausalAnalyzer.analyze(
        listOf(httpReq(ANDOWL_TAIL_PROBE)), ir, VisualFeedback.ERROR, vec
    )
    assertFix(
        "R1: single legal tail Range probe does NOT raise TAIL_RANGE_SEEK_STORM",
        WireSymptom.TAIL_RANGE_SEEK_STORM !in tailProbeAnalysis.symptoms,
        "symptoms=${tailProbeAnalysis.symptoms}"
    )
    val tailHeal = MasterLogSelfHealer.heal(
        vec = vec,
        chamber = CastEliminationChamberState.empty(vec.fingerprint),
        glovebox = SinkGlovebox(vec.fingerprint),
        attempts = listOf(AttemptRecord(cand, ir, 0L, 1L, VisualFeedback.ERROR, tailProbeAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(ir.irHash)
    )
    assertFix(
        "R1b: legal tail probe never quarantines CONT_MPEGTS_SIZED_1H",
        !tailHeal.updatedChamber.isQuarantined(CastSlot.PACK, "CONT_MPEGTS_SIZED_1H"),
        "q=${tailHeal.updatedChamber.quarantined.keys}"
    )

    // ---------------- R2: three far-from-EOF seeks ARE a storm and do quarantine
    val stormAnalysis = LogCausalAnalyzer.analyze(
        listOf(httpReq(FAR_SEEK), httpReq(FAR_SEEK), httpReq(FAR_SEEK)), ir, VisualFeedback.ERROR, vec
    )
    assertFix(
        "R2: three far-from-EOF Range seeks raise TAIL_RANGE_SEEK_STORM",
        WireSymptom.TAIL_RANGE_SEEK_STORM in stormAnalysis.symptoms,
        "symptoms=${stormAnalysis.symptoms}"
    )
    val stormHeal = MasterLogSelfHealer.heal(
        vec = vec,
        chamber = CastEliminationChamberState.empty(vec.fingerprint),
        glovebox = SinkGlovebox(vec.fingerprint),
        attempts = listOf(AttemptRecord(cand, ir, 0L, 1L, VisualFeedback.ERROR, stormAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(ir.irHash)
    )
    assertFix(
        "R2b: real seek storm still quarantines CONT_MPEGTS_SIZED_1H",
        stormHeal.updatedChamber.isQuarantined(CastSlot.PACK, "CONT_MPEGTS_SIZED_1H"),
        "q=${stormHeal.updatedChamber.quarantined.keys}"
    )

    // ---------------- R3: one far seek is still not a storm
    val singleFarAnalysis = LogCausalAnalyzer.analyze(
        listOf(httpReq(FAR_SEEK)), ir, VisualFeedback.ERROR, vec
    )
    assertFix(
        "R3: a single far-from-EOF seek does NOT raise TAIL_RANGE_SEEK_STORM",
        WireSymptom.TAIL_RANGE_SEEK_STORM !in singleFarAnalysis.symptoms,
        "symptoms=${singleFarAnalysis.symptoms}"
    )

    // ---------------- R4: cushioned HLS honours the legacy-single-stream elimination
    val andowlRes = CastCubeCompiler.compile(CompileRequest(vec))
    assertFix(
        "R4: MicroStack vec never proposes CONT_HLS_CUSHION_2S (legacy single-stream guard)",
        andowlRes.candidates.none { it.recipes[CastSlot.PACK]?.id == "CONT_HLS_CUSHION_2S" },
        "packs=${andowlRes.candidates.mapNotNull { it.recipes[CastSlot.PACK]?.id }.distinct()}"
    )
    assertFix(
        "R4b: MicroStack vec still never proposes CONT_HLS_FAST_1S",
        andowlRes.candidates.none { it.recipes[CastSlot.PACK]?.id == "CONT_HLS_FAST_1S" }
    )
    assertFix(
        "R4c: sized 1h TS remains reachable for MicroStack (baseline preserved)",
        andowlRes.candidates.any { it.recipes[CastSlot.PACK]?.id == "CONT_MPEGTS_SIZED_1H" }
    )

    // ---------------- R5: exact-rational video pacing (no 33 ms integer-division skew)
    val sized = MuxProfile.MPEG_TS
    assertFix(
        "R5: sized-TS videoFrameDueMs(30fps) frame 30 lands exactly at +1000 ms",
        sized.videoFrameDueMs(10_000L, 30L, 30) == 11_000L,
        "got ${sized.videoFrameDueMs(10_000L, 30L, 30)}"
    )
    assertFix(
        "R5b: frame 91 lands at +3033 ms (1000*91/30), not the 33 ms-step value 3003",
        sized.videoFrameDueMs(10_000L, 91L, 30) == 13_033L,
        "got ${sized.videoFrameDueMs(10_000L, 91L, 30)}"
    )
    assertFix(
        "R5c: sized profile pace stays wall-exact at 60 fps too",
        sized.videoFrameDueMs(0L, 180L, 60) == 3_000L,
        "got ${sized.videoFrameDueMs(0L, 180L, 60)}"
    )

    // ---------------- R6: structured VPN/CGNAT detection (no raw substring trips)
    fun vpnSymptoms(detail: String) = LogCausalAnalyzer.analyze(
        listOf(httpReq(detail)), ir, VisualFeedback.ERROR, vec
    ).symptoms
    assertFix(
        "R6: a receiver/SSID name containing 'rethink' is NOT a VPN intercept",
        WireSymptom.VPN_INTERCEPT !in vpnSymptoms("Receiver 'rethink lounge tv' answered"),
        "symptoms=${vpnSymptoms("Receiver 'rethink lounge tv' answered")}"
    )
    assertFix(
        "R6b: log-text IPs are never VPN intercepts (M-14: CGNAT check moved to the phone's own link; a TV IP in a log line must not poison the healer)",
        WireSymptom.VPN_INTERCEPT !in vpnSymptoms("route via 100.100.1.1 (tailscale0)"),
        "symptoms=${vpnSymptoms("route via 100.100.1.1 (tailscale0)")}"
    )
    assertFix(
        "R6c: a CGNAT-range TV IP in a log line is NOT a VPN intercept (M-14: classification is the probe layer's structured verdict, not log text)",
        WireSymptom.VPN_INTERCEPT !in vpnSymptoms("peer 100.64.0.5:41641 answered"),
        "symptoms=${vpnSymptoms("peer 100.64.0.5:41641 answered")}"
    )
    assertFix(
        "R6d: a version string like 4.100.100.5 is NOT a VPN intercept",
        WireSymptom.VPN_INTERCEPT !in vpnSymptoms("server fw 4.100.100.5 build"),
        "symptoms=${vpnSymptoms("server fw 4.100.100.5 build")}"
    )

    // ---------------- R7: 128-byte mirroring header pinned against UxPlay's parser
    val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
    val pkt = AirPlayPacketFramer.buildPacket(payload, AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO, 0x0102030405L)
    fun leInt(b: ByteArray, off: Int) = (b[off].toLong() and 0xFF) or ((b[off + 1].toLong() and 0xFF) shl 8) or
        ((b[off + 2].toLong() and 0xFF) shl 16) or ((b[off + 3].toLong() and 0xFF) shl 24)
    fun leShort(b: ByteArray, off: Int) = (b[off].toLong() and 0xFF) or ((b[off + 1].toLong() and 0xFF) shl 8)
    fun leLong(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((b[off + i].toLong() and 0xFF) shl (8 * i))
        return v
    }
    assertFix("R7: header is exactly 128 bytes + payload", pkt.size == 128 + payload.size, "size=${pkt.size}")
    assertFix("R7b: bytes 0-3 LE payload size (UxPlay byteutils_get_int(packet,0))", leInt(pkt, 0) == payload.size.toLong(), "got ${leInt(pkt, 0)}")
    assertFix("R7c: bytes 4-5 LE payload type 0x00 video", leShort(pkt, 4) == 0L, "got ${leShort(pkt, 4)}")
    assertFix("R7d: bytes 6-7 option = 6 for video", leShort(pkt, 6) == 6L, "got ${leShort(pkt, 6)}")
    assertFix("R7e: bytes 8-15 LE 64-bit timestamp", leLong(pkt, 8) == 0x0102030405L, "got ${leLong(pkt, 8)}")
    assertFix(
        "R7f: bytes 16-127 zero padding",
        pkt.sliceArray(16 until 128).all { it == 0.toByte() }
    )
    val hb = AirPlayPacketFramer.buildPacket(ByteArray(0), AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT, 42L)
    assertFix("R7g: heartbeat carries option 0x1e and no payload", leShort(hb, 6) == 0x1eL && hb.size == 128, "opt=${leShort(hb, 6)} size=${hb.size}")
    val codec = AirPlayPacketFramer.buildPacket(payload, AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA, 42L)
    assertFix("R7h: avcC codec-data packets are type 0x01 (decrypted-only-if-type-0x00 invariant)", leShort(codec, 4) == 1L, "got ${leShort(codec, 4)}")

    println("----")
    println(if (failures == 0) "ALL POST-AUDIT REGRESSION CHECKS PASSED" else "$failures POST-AUDIT REGRESSION FAILURES")
    if (failures > 0) kotlin.system.exitProcess(1)
}
