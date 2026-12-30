package com.entropic.cast.stream

/**
 * Plain-JVM verification gate for pure-Kotlin RTSP 1.0 + RFC 6184 RTP/H.264 + RFC 3550 RTCP SR:
 *  - Annex-B 3-byte & 4-byte NAL extraction
 *  - SDP profile-level-id + Base64 sprop-parameter-sets generation
 *  - Single-NAL + FU-A fragmentation (S/E bits, M=1 strictly on last packet of AU, SPS/PPS before IDR)
 *  - Sequence number 16-bit wraparound
 *  - 28-byte RFC 3550 PT=200 RTCP Sender Report
 *  - RFC 2326 TCP `$` interleaved framing & Transport header parsing (UDP & TCP)
 */
private var rtspFailures = 0

private fun assertRtsp(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { rtspFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // 1. Annex-B NAL extractor (mixed 4-byte and 3-byte start codes)
    val sps = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0xAC.toByte(), 0xD9.toByte())
    val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
    val idr = ByteArray(2800) { i -> if (i == 0) 0x65 else ((i * 7) and 0xFF).toByte() }
    val annexB = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 1) + pps + byteArrayOf(0, 0, 0, 1) + idr

    val nals = RtpH264Packetizer.extractAnnexBNalus(annexB)
    assertRtsp("Extracts 3 Annex-B NALs (SPS, PPS, IDR)", nals.size == 3, "got=${nals.size}")
    assertRtsp("NAL #0 is SPS (type 7)", nals.getOrNull(0)?.contentEquals(sps) == true)
    assertRtsp("NAL #1 is PPS (type 8)", nals.getOrNull(1)?.contentEquals(pps) == true)
    assertRtsp("NAL #2 is IDR (type 5, 2800B)", nals.getOrNull(2)?.size == 2800 && (nals[2][0].toInt() and 0x1F) == 5)

    // 2. SDP generation with profile-level-id and sprop-parameter-sets
    val sdp = RtpH264Packetizer.buildSdp("192.0.2.10", sps, pps, 1280, 720, 30)
    assertRtsp("SDP contains H264/90000 rtpmap", sdp.contains("a=rtpmap:96 H264/90000"), sdp)
    assertRtsp("SDP contains profile-level-id=640028", sdp.contains("profile-level-id=640028"), sdp)
    assertRtsp("SDP contains sprop-parameter-sets", sdp.contains("sprop-parameter-sets=") && sdp.contains(","), sdp)
    assertRtsp("SDP contains track control=trackID=0", sdp.contains("a=control:trackID=0"), sdp)

    // 3. Single-NAL + FU-A fragmentation + SPS/PPS prepend on IDR + M=1 marker strictly on last packet
    val (pkts, nextSeq) = RtpH264Packetizer.packetizeAccessUnit(
        nalus = listOf(idr),
        sps = sps,
        pps = pps,
        isKeyframe = true,
        rtpTimestamp90k = 90_000L,
        ssrc = 0x11223344,
        seqStart = 65534,
        maxPayload = 1200
    )
    // Expect: 1 SPS (single) + 1 PPS (single) + 3 FU-A fragments for 2800B IDR = 5 packets
    assertRtsp("IDR AU produces 5 RTP packets (SPS + PPS + 3 FU-A)", pkts.size == 5, "count=${pkts.size}")
    assertRtsp("Sequence wraps cleanly across 65535 -> 0", nextSeq == ((65534 + 5) and 0xFFFF), "nextSeq=$nextSeq")

    // Check marker bit: M=0 on packets 0..3, M=1 ONLY on packet 4
    val markers = pkts.map { (it[1].toInt() and 0x80) != 0 }
    assertRtsp("RTP Marker M=1 strictly on last packet of AU", markers == listOf(false, false, false, false, true), "$markers")

    // Check FU-A indicator (type=28) and Start/End bits on fragments 2, 3, 4
    val fu0Ind = pkts[2][12].toInt() and 0x1F
    val fu0Hdr = pkts[2][13].toInt() and 0xFF
    val fu1Hdr = pkts[3][13].toInt() and 0xFF
    val fu2Hdr = pkts[4][13].toInt() and 0xFF
    assertRtsp("FU-A indicator type is 28", fu0Ind == 28, "ind=$fu0Ind")
    assertRtsp("FU-A first fragment has S=1 E=0 type=5", (fu0Hdr and 0x80) != 0 && (fu0Hdr and 0x40) == 0 && (fu0Hdr and 0x1F) == 5)
    assertRtsp("FU-A middle fragment has S=0 E=0 type=5", (fu1Hdr and 0xC0) == 0 && (fu1Hdr and 0x1F) == 5)
    assertRtsp("FU-A last fragment has S=0 E=1 type=5", (fu2Hdr and 0x80) == 0 && (fu2Hdr and 0x40) != 0 && (fu2Hdr and 0x1F) == 5)

    // Reassemble FU-A fragments back to exact original IDR NAL bytes!
    val reassembled = java.io.ByteArrayOutputStream()
    reassembled.write((pkts[2][12].toInt() and 0xE0) or (fu0Hdr and 0x1F))
    for (idx in 2..4) {
        reassembled.write(pkts[idx], 14, pkts[idx].size - 14)
    }
    assertRtsp("FU-A reassembly recovers byte-identical 2800B IDR NAL", reassembled.toByteArray().contentEquals(idr))

    // 4. 28-byte RFC 3550 RTCP Sender Report
    val (ntpSec, ntpFrac) = RtpH264Packetizer.unixMsToNtp(1_767_000_000_000L)
    val sr = RtpH264Packetizer.buildRtcpSenderReport(
        ssrc = 0x11223344,
        ntpSec = ntpSec,
        ntpFrac = ntpFrac,
        rtpTimestamp90k = 90_000L,
        packetCount = 42,
        octetCount = 50_000
    )
    assertRtsp("RTCP SR length is 28 bytes & PT=200", sr.size == 28 && (sr[0].toInt() and 0xFF) == 0x80 && (sr[1].toInt() and 0xFF) == 200)

    // 5. TCP interleaved `$` framing
    val inter = RtpH264Packetizer.frameInterleaved(channel = 0, payload = pkts[0])
    val interLen = ((inter[2].toInt() and 0xFF) shl 8) or (inter[3].toInt() and 0xFF)
    assertRtsp("TCP interleaved starts with '$', ch=0, exact 16-bit length", inter[0] == 0x24.toByte() && inter[1] == 0.toByte() && interLen == pkts[0].size)

    // 6. Transport header parser (UDP & TCP)
    val udpT = RtpH264Packetizer.parseRtspTransport("RTP/AVP;unicast;client_port=51200-51201")
    assertRtsp("Parses UDP Transport client_port=51200-51201", !udpT.isTcpInterleaved && udpT.clientRtpPort == 51200 && udpT.clientRtcpPort == 51201)

    val tcpT = RtpH264Packetizer.parseRtspTransport("RTP/AVP/TCP;unicast;interleaved=2-3")
    assertRtsp("Parses TCP Interleaved Transport interleaved=2-3", tcpT.isTcpInterleaved && tcpT.interleavedRtpChannel == 2 && tcpT.interleavedRtcpChannel == 3)

    println(if (rtspFailures == 0) "RTP_H264_PACKETIZER G0: ALL PASS" else "RTP_H264_PACKETIZER G0: $rtspFailures FAILURE(S)")
    if (rtspFailures > 0) kotlin.system.exitProcess(1)
}
