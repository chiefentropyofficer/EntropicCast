package com.entropic.cast.stream

import java.io.ByteArrayOutputStream

/**
 * Plain-JVM G0 verification gate for OpenScreen / Google Cast Streaming (`0F5096E8`):
 *  1. AES-128-CTR frame nonce (`iv_mask XOR be32(frameId) @ bytes 8..11`) & full-AU crypto round-trip.
 *  2. Cast RTP packetization (12B RTP + 7B Cast + 4B Adaptive Latency ext) & Marker bit strictly on last packet.
 *  3. Full packet-slice -> depacketize -> reassemble -> decrypt round-trip matches original Annex-B H.264 bytes!
 *  4. RTCP Sender Report (`PT=200`), `CAST` PSFB (`PT=206, FMT=15` ACK/NACK), and RFC 4585 PLI (`FMT=1`) parsing.
 *  5. Bounded `CastRetransmitRing` NACK bitmask & whole-frame (`0xFFFF`) recovery + circular eviction.
 *  6. `CastStreamingSignaling.parseAnswerJson` on `ok` and `error` answers.
 */
private var csFailures = 0

private fun assertCs(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { csFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    val key = ByteArray(16) { (0xA0 + it).toByte() }
    val ivMask = ByteArray(16) { (0x10 + it).toByte() }

    // 1. OpenScreen AES-128-CTR nonce byte-exact XOR at offset 8..11
    val nonce0 = CastStreamingCrypto.buildFrameNonce(0, ivMask)
    assertCs("Frame 0 nonce equals ivMask unchanged", nonce0.contentEquals(ivMask))

    val frameId = 0x12345678
    val nonceN = CastStreamingCrypto.buildFrameNonce(frameId, ivMask)
    assertCs(
        "Frame 0x12345678 nonce XORs BE32 strictly into bytes 8..11",
        nonceN[0] == ivMask[0] &&
            nonceN[7] == ivMask[7] &&
            nonceN[8] == (ivMask[8].toInt() xor 0x12).toByte() &&
            nonceN[9] == (ivMask[9].toInt() xor 0x34).toByte() &&
            nonceN[10] == (ivMask[10].toInt() xor 0x56).toByte() &&
            nonceN[11] == (ivMask[11].toInt() xor 0x78).toByte() &&
            nonceN[12] == ivMask[12] &&
            nonceN[15] == ivMask[15]
    )

    // 2. Full Annex-B AU encrypt -> multi-packet Cast RTP slice -> depacketize -> reassemble -> decrypt
    val fakeAnnexB = ByteArray(3200) { ((it * 31) and 0xFF).toByte() }
    fakeAnnexB[0] = 0; fakeAnnexB[1] = 0; fakeAnnexB[2] = 0; fakeAnnexB[3] = 1; fakeAnnexB[4] = 0x65 // IDR NAL
    val encrypted = CastStreamingCrypto.encryptFrame(fakeAnnexB, key, ivMask, frameId = 42)
    assertCs("Encrypted AU differs from plaintext & preserves exact length", encrypted.size == fakeAnnexB.size && !encrypted.contentEquals(fakeAnnexB))

    val (packets, nextSeq) = CastStreamingPacketizer.packetizeFrame(
        encryptedAccessUnit = encrypted,
        frameId = 42,
        referenceFrameId = 42,
        isKeyFrame = true,
        rtpTimestamp90k = 900_000L,
        ssrc = 550_123,
        startSeqNum = 1000,
        maxPayloadBytes = 1380,
        adaptiveLatencyMs = 150
    )
    assertCs("3200B AU slices into exactly 3 Cast RTP packets", packets.size == 3 && nextSeq == 1003, "pkts=${packets.size} nextSeq=$nextSeq")

    val parsed = packets.map { CastStreamingPacketizer.parsePacket(it) }
    assertCs("All 3 Cast RTP packets parse cleanly", parsed.all { it != null })
    val p0 = parsed[0]!!; val p1 = parsed[1]!!; val p2 = parsed[2]!!
    assertCs("Marker bit set strictly on final packet (M=0,0,1)", !p0.marker && !p1.marker && p2.marker)
    assertCs("Sequence numbers increment 1000, 1001, 1002", p0.sequenceNumber == 1000 && p1.sequenceNumber == 1001 && p2.sequenceNumber == 1002)
    assertCs("Packet 0 carries keyFrame=true, frameId=42, ref=42, adaptiveLatency=150ms", p0.isKeyFrame && p0.frameIdLow8 == 42 && p0.referenceFrameIdLow8 == 42 && p0.adaptiveLatencyMs == 150, "$p0")
    assertCs("Packet 1 has no adaptive latency extension & packetId=1/max=2", p1.adaptiveLatencyMs == null && p1.packetId == 1 && p1.maxPacketId == 2)
    assertCs("Packet 2 has packetId=2/max=2 & PT=96 & SSRC=550123", p2.packetId == 2 && p2.maxPacketId == 2 && p2.payloadType == 96 && p2.ssrc == 550_123)

    val reassembled = ByteArrayOutputStream()
    for (p in parsed) reassembled.write(p!!.payload)
    val decrypted = CastStreamingCrypto.decryptFrame(reassembled.toByteArray(), key, ivMask, frameId = 42)
    assertCs("Reassembled multi-packet Cast RTP decrypts byte-for-byte to original H.264 AU", decrypted.contentEquals(fakeAnnexB))

    // 3. Delta frame referenceFrameId == frameId - 1
    val (deltaPkts, _) = CastStreamingPacketizer.packetizeFrame(
        encryptedAccessUnit = ByteArray(200) { 0x55 },
        frameId = 43,
        referenceFrameId = 42,
        isKeyFrame = false,
        rtpTimestamp90k = 903_000L,
        ssrc = 550_123,
        startSeqNum = nextSeq
    )
    val dp0 = CastStreamingPacketizer.parsePacket(deltaPkts[0])!!
    assertCs("Delta single-packet sets isKey=false, M=1, ref=42", !dp0.isKeyFrame && dp0.marker && dp0.frameIdLow8 == 43 && dp0.referenceFrameIdLow8 == 42)

    // 4. RTCP Sender Report + Compound CAST Feedback + PLI parsing
    val sr = CastRtcpCodec.buildSenderReport(550_123, 1_700_000_000_500L, 900_000L, 120L, 150_000L)
    assertCs("RTCP SR is 28 bytes, V=2, PT=200", sr.size == 28 && ((sr[0].toInt() ushr 6) and 3) == 2 && (sr[1].toInt() and 0xFF) == 200)

    val castFbBytes = CastRtcpCodec.buildCastFeedbackForTest(
        receiverSsrc = 999,
        senderSsrc = 550_123,
        ackFrameIdLow8 = 41,
        targetDelayMs = 180,
        nacks = listOf(
            CastNackTuple(frameIdLow8 = 42, packetId = 0, bitmask = 0b0000_0010), // packets 0 and 2 lost!
            CastNackTuple(frameIdLow8 = 43, packetId = 0xFFFF, bitmask = 0)        // whole frame 43 lost!
        )
    )
    val pliBytes = CastRtcpCodec.buildPliForTest(receiverSsrc = 999, senderSsrc = 550_123)
    val compound = ByteArrayOutputStream().apply { write(castFbBytes); write(pliBytes) }.toByteArray()
    val fb = CastRtcpCodec.parseFeedbackCompound(compound)
    assertCs(
        "Compound RTCP decodes CAST ACK=41, delay=180ms, 2 NACKs, mediaSsrc=550123, and PLI=true",
        fb.hasCastFeedback && fb.ackFrameIdLow8 == 41 && fb.targetDelayMs == 180 && fb.nacks.size == 2 && fb.requestPli && fb.mediaSsrc == 550_123,
        "$fb"
    )
    assertCs(
        "toUpperHex encodes uppercase hex string",
        CastStreamingCrypto.toUpperHex(byteArrayOf(0x0A, 0xFE.toByte(), 0x10)) == "0AFE10"
    )

    // 5. CastRetransmitRing NACK bitmask + whole-frame recovery + bounded eviction
    val ring = CastRetransmitRing(capacityFrames = 16)
    ring.storeFrame(42, packets)
    ring.storeFrame(43, deltaPkts)
    val resendBitmask = ring.packetsForNack(fb.nacks[0])
    assertCs("NACK (pkt=0, mask=0b10) retrieves exact packets 0 and 2", resendBitmask.size == 2 && resendBitmask[0].contentEquals(packets[0]) && resendBitmask[1].contentEquals(packets[2]))
    val resendWhole = ring.packetsForNack(fb.nacks[1])
    assertCs("NACK (pkt=0xFFFF) retrieves whole frame 43", resendWhole.size == 1 && resendWhole[0].contentEquals(deltaPkts[0]))

    // Eviction proof: storing 32 newer frames must overwrite older ring slots cleanly
    for (f in 100 until 132) ring.storeFrame(f, listOf(byteArrayOf(f.toByte())))
    assertCs("Ring evicted stale frame 42 after circular wrap", ring.packetsForNack(CastNackTuple(42, 0, 0)).isEmpty())
    assertCs("Ring retained newest frame 131", ring.packetsForNack(CastNackTuple(131, 0, 0)).size == 1)

    // 6. ANSWER JSON parsing (including empty sendIndexes rejection — Defect #2)
    val ansOk = CastStreamingSignaling.parseAnswerJson(
        """{"type":"ANSWER","seqNum":1,"result":"ok","answer":{"udpPort":2344,"sendIndexes":[0],"ssrcs":[888001]}}"""
    )
    assertCs(
        "ANSWER ok parses udpPort=2344, sendIndexes=[0], rxSsrc=888001",
        ansOk.ok && ansOk.udpPort == 2344 && ansOk.sendIndexes == listOf(0) && ansOk.receiverSsrcs == listOf(888001),
        "$ansOk"
    )
    val ansEmptyStreams = CastStreamingSignaling.parseAnswerJson(
        """{"type":"ANSWER","seqNum":1,"result":"ok","answer":{"udpPort":2344,"sendIndexes":[],"ssrcs":[]}}"""
    )
    assertCs("ANSWER with empty sendIndexes=[] is rejected (ok=false)", !ansEmptyStreams.ok && ansEmptyStreams.errorDetail.isNotBlank(), "$ansEmptyStreams")
    val ansErr = CastStreamingSignaling.parseAnswerJson(
        """{"type":"ANSWER","seqNum":1,"result":"error","error":{"code":500,"description":"Unsupported codec"}}"""
    )
    assertCs("ANSWER error reports ok=false with description", !ansErr.ok && ansErr.errorDetail.contains("Unsupported codec"), "$ansErr")

    println(if (csFailures == 0) "CAST_STREAMING_PROTOCOL G0: ALL PASS" else "CAST_STREAMING_PROTOCOL G0: $csFailures FAILURE(S)")
    if (csFailures > 0) kotlin.system.exitProcess(1)
}
