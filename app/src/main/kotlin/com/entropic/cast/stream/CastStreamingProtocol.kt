package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin OpenScreen / Google Cast Streaming (`0F5096E8`) wire protocol codec.
 * Zero Android or third-party dependencies — every cryptographic nonce, RTP header bit,
 * RTCP `CAST` ACK/NACK/PLI feedback packet, and `ANSWER` JSON parser is unit-testable on the plain JVM.
 *
 * Implements the open Chromium OpenScreen Cast Streaming wire specification:
 *  - `cast/streaming/frame_crypto.cc` (per-frame AES-128-CTR nonce = `iv_mask XOR be32(frameId)@8..11`)
 *  - `cast/streaming/rtp_packetizer.cc` (12B RTP + 7B Cast header + optional 4B Adaptive Latency ext)
 *  - `cast/streaming/rtcp_common.cc` (RFC 3550 SR PT=200, PSFB PT=206 FMT=15 `"CAST"` & FMT=1 PLI)
 */
object CastStreamingCrypto {

    /**
     * Derives the 16-byte AES-128-CTR counter IV for [frameId] per OpenScreen `GetAesNonce`:
     *   `nonce = aesIvMask XOR [0,0,0,0, 0,0,0,0, be32(frameId), 0,0,0,0]`
     */
    fun buildFrameNonce(frameId: Int, aesIvMask: ByteArray): ByteArray {
        require(aesIvMask.size == 16) { "aesIvMask must be 16 bytes (got ${aesIvMask.size})" }
        val nonce = aesIvMask.copyOf()
        nonce[8] = (nonce[8].toInt() xor ((frameId ushr 24) and 0xFF)).toByte()
        nonce[9] = (nonce[9].toInt() xor ((frameId ushr 16) and 0xFF)).toByte()
        nonce[10] = (nonce[10].toInt() xor ((frameId ushr 8) and 0xFF)).toByte()
        nonce[11] = (nonce[11].toInt() xor (frameId and 0xFF)).toByte()
        return nonce
    }

    /** Encrypts an entire H.264 Annex-B access unit in one AES-128-CTR pass BEFORE RTP packet slicing. */
    fun encryptFrame(plaintext: ByteArray, aesKey: ByteArray, aesIvMask: ByteArray, frameId: Int): ByteArray {
        require(aesKey.size == 16) { "aesKey must be 16 bytes (got ${aesKey.size})" }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(buildFrameNonce(frameId, aesIvMask)))
        return cipher.doFinal(plaintext)
    }

    /** Symmetric AES-128-CTR decryption (for round-trip verification & tests). */
    fun decryptFrame(ciphertext: ByteArray, aesKey: ByteArray, aesIvMask: ByteArray, frameId: Int): ByteArray {
        require(aesKey.size == 16) { "aesKey must be 16 bytes (got ${aesKey.size})" }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(buildFrameNonce(frameId, aesIvMask)))
        return cipher.doFinal(ciphertext)
    }

    fun toLowerHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02x".format(Locale.US, b.toInt() and 0xFF))
        return sb.toString()
    }

    fun toUpperHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02X".format(Locale.US, b.toInt() and 0xFF))
        return sb.toString()
    }
}

data class ParsedCastRtpPacket(
    val version: Int,
    val marker: Boolean,
    val payloadType: Int,
    val sequenceNumber: Int,
    val rtpTimestamp: Long,
    val ssrc: Int,
    val isKeyFrame: Boolean,
    val hasReferenceFrameId: Boolean,
    val extensionCount: Int,
    val frameIdLow8: Int,
    val packetId: Int,
    val maxPacketId: Int,
    val referenceFrameIdLow8: Int,
    val adaptiveLatencyMs: Int?,
    val payload: ByteArray
)

object CastStreamingPacketizer {
    const val RTP_PAYLOAD_TYPE_H264: Int = 96
    const val RTP_HEADER_BYTES: Int = 12
    const val CAST_HEADER_BYTES: Int = 7
    const val ADAPTIVE_LATENCY_EXT_BYTES: Int = 4
    const val DEFAULT_MAX_PAYLOAD_BYTES: Int = 1380

    /**
     * Slices one already-encrypted H.264 access unit into OpenScreen Cast RTP packets.
     *
     * Rules enforced per OpenScreen `rtp_packetizer.cc`:
     *  - RTP Marker (`M=1`) is set strictly on the final packet (`packetId == maxPacketId`).
     *  - Cast header carries `isKeyFrame` (`0x80`), `hasRefFrameId` (`0x40`), `frameIdLow8`,
     *    `packetId`, `maxPacketId`, and `refFrameIdLow8` (`frameId` for keyframe, `frameId - 1` for delta).
     *  - When `adaptiveLatencyMs > 0`, packet 0 of the frame (key OR delta) includes the 4-byte
     *    Adaptive Latency extension (`0x04, 0x02, hi(delayMs), lo(delayMs)`), matching OpenScreen.
     *    Key-frame-only gating is supplied by the caller (pass `adaptiveLatencyMs = 0` for
     *    delta frames).
     */
    fun packetizeFrame(
        encryptedAccessUnit: ByteArray,
        frameId: Int,
        referenceFrameId: Int,
        isKeyFrame: Boolean,
        rtpTimestamp90k: Long,
        ssrc: Int,
        startSeqNum: Int,
        payloadType: Int = RTP_PAYLOAD_TYPE_H264,
        maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
        adaptiveLatencyMs: Int = 0
    ): Pair<List<ByteArray>, Int> {
        val safeMax = maxPayloadBytes.coerceIn(256, 1440)
        val totalLen = encryptedAccessUnit.size
        val numPackets = if (totalLen == 0) 1 else ((totalLen + safeMax - 1) / safeMax)
        val maxPacketId = numPackets - 1
        val out = ArrayList<ByteArray>(numPackets)
        var seq = startSeqNum and 0xFFFF

        for (pktId in 0 until numPackets) {
            val offset = pktId * safeMax
            val chunkLen = (totalLen - offset).coerceIn(0, safeMax)
            val isLast = pktId == maxPacketId
            val includeLatencyExt = pktId == 0 && adaptiveLatencyMs > 0
            val extCount = if (includeLatencyExt) 1 else 0
            val extLen = if (includeLatencyExt) ADAPTIVE_LATENCY_EXT_BYTES else 0
            val pkt = ByteArray(RTP_HEADER_BYTES + CAST_HEADER_BYTES + extLen + chunkLen)

            // 12-byte RFC 3550 RTP Header
            pkt[0] = 0x80.toByte()
            pkt[1] = ((if (isLast) 0x80 else 0x00) or (payloadType and 0x7F)).toByte()
            pkt[2] = ((seq ushr 8) and 0xFF).toByte()
            pkt[3] = (seq and 0xFF).toByte()
            pkt[4] = ((rtpTimestamp90k ushr 24) and 0xFF).toByte()
            pkt[5] = ((rtpTimestamp90k ushr 16) and 0xFF).toByte()
            pkt[6] = ((rtpTimestamp90k ushr 8) and 0xFF).toByte()
            pkt[7] = (rtpTimestamp90k and 0xFF).toByte()
            pkt[8] = ((ssrc ushr 24) and 0xFF).toByte()
            pkt[9] = ((ssrc ushr 16) and 0xFF).toByte()
            pkt[10] = ((ssrc ushr 8) and 0xFF).toByte()
            pkt[11] = (ssrc and 0xFF).toByte()

            // 7-byte Cast Header
            pkt[12] = ((if (isKeyFrame) 0x80 else 0x00) or 0x40 or (extCount and 0x3F)).toByte()
            pkt[13] = (frameId and 0xFF).toByte()
            pkt[14] = ((pktId ushr 8) and 0xFF).toByte()
            pkt[15] = (pktId and 0xFF).toByte()
            pkt[16] = ((maxPacketId ushr 8) and 0xFF).toByte()
            pkt[17] = (maxPacketId and 0xFF).toByte()
            pkt[18] = (referenceFrameId and 0xFF).toByte()

            var payloadOff = RTP_HEADER_BYTES + CAST_HEADER_BYTES
            if (includeLatencyExt) {
                // Extension type 1 (Adaptive Latency) << 2 | high 2 bits of 10-bit length (2 bytes)
                pkt[19] = 0x04
                pkt[20] = 0x02
                val clampedDelay = adaptiveLatencyMs.coerceIn(1, 5000)
                pkt[21] = ((clampedDelay ushr 8) and 0xFF).toByte()
                pkt[22] = (clampedDelay and 0xFF).toByte()
                payloadOff += ADAPTIVE_LATENCY_EXT_BYTES
            }

            if (chunkLen > 0) {
                System.arraycopy(encryptedAccessUnit, offset, pkt, payloadOff, chunkLen)
            }
            out += pkt
            seq = (seq + 1) and 0xFFFF
        }
        return out to seq
    }

    /** Parses a Cast RTP packet back into structured fields (used by JVM verification tests). */
    fun parsePacket(pkt: ByteArray, length: Int = pkt.size): ParsedCastRtpPacket? {
        if (length < RTP_HEADER_BYTES + CAST_HEADER_BYTES) return null
        val version = (pkt[0].toInt() ushr 6) and 0x03
        if (version != 2) return null
        val marker = (pkt[1].toInt() and 0x80) != 0
        val pt = pkt[1].toInt() and 0x7F
        val seq = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        val ts = ((pkt[4].toLong() and 0xFF) shl 24) or
            ((pkt[5].toLong() and 0xFF) shl 16) or
            ((pkt[6].toLong() and 0xFF) shl 8) or
            (pkt[7].toLong() and 0xFF)
        val ssrc = ((pkt[8].toInt() and 0xFF) shl 24) or
            ((pkt[9].toInt() and 0xFF) shl 16) or
            ((pkt[10].toInt() and 0xFF) shl 8) or
            (pkt[11].toInt() and 0xFF)

        val b0 = pkt[12].toInt() and 0xFF
        val isKey = (b0 and 0x80) != 0
        val hasRef = (b0 and 0x40) != 0
        val extCount = b0 and 0x3F
        val frameIdLow8 = pkt[13].toInt() and 0xFF
        val packetId = ((pkt[14].toInt() and 0xFF) shl 8) or (pkt[15].toInt() and 0xFF)
        val maxPacketId = ((pkt[16].toInt() and 0xFF) shl 8) or (pkt[17].toInt() and 0xFF)
        var pos = 18
        val refId = if (hasRef) {
            if (pos >= length) return null
            pkt[pos++].toInt() and 0xFF
        } else {
            frameIdLow8
        }

        var adaptiveLatency: Int? = null
        repeat(extCount) {
            if (pos + 2 > length) return null
            val hdr = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
            pos += 2
            val extType = (hdr ushr 10) and 0x3F
            val extLen = hdr and 0x03FF
            if (pos + extLen > length) return null
            if (extType == 1 && extLen == 2) {
                adaptiveLatency = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
            }
            pos += extLen
        }

        val payload = pkt.copyOfRange(pos, length)
        return ParsedCastRtpPacket(
            version = version,
            marker = marker,
            payloadType = pt,
            sequenceNumber = seq,
            rtpTimestamp = ts,
            ssrc = ssrc,
            isKeyFrame = isKey,
            hasReferenceFrameId = hasRef,
            extensionCount = extCount,
            frameIdLow8 = frameIdLow8,
            packetId = packetId,
            maxPacketId = maxPacketId,
            referenceFrameIdLow8 = refId,
            adaptiveLatencyMs = adaptiveLatency,
            payload = payload
        )
    }
}

data class CastNackTuple(
    val frameIdLow8: Int,
    val packetId: Int,
    val bitmask: Int
) {
    // R8-L11: this 0xFFFF "whole frame lost" convention is a DEFENSIVE extension, not
    // receiver-observed wire behavior — real Cast NACKs carry packetId bounded by the
    // frame's packet count, so this branch fires only on garbage. It is retained because
    // CastStreamingProtocolTest pins the whole-frame recovery it enables (a malformed
    // tuple degrades to a full-frame retransmit instead of a no-op), but it is not part
    // of the OpenScreen/Chromium NACK wire contract.
    val isWholeFrameLost: Boolean get() = packetId == 0xFFFF
}

data class CastRtcpFeedback(
    val hasCastFeedback: Boolean = false,
    val hasReceiverReport: Boolean = false,
    val requestPli: Boolean = false,
    val mediaSsrc: Int = 0,
    val ackFrameIdLow8: Int = -1,
    val targetDelayMs: Int = 0,
    val nacks: List<CastNackTuple> = emptyList()
)

object CastRtcpCodec {
    private const val NTP_UNIX_EPOCH_DELTA_SEC = 2_208_988_800L

    /** Builds a 28-byte RFC 3550 RTCP Sender Report (`PT=200`). */
    fun buildSenderReport(
        senderSsrc: Int,
        unixTimeMs: Long,
        rtpTimestamp90k: Long,
        packetCount: Long,
        octetCount: Long
    ): ByteArray {
        val ntpSec = (unixTimeMs / 1000L) + NTP_UNIX_EPOCH_DELTA_SEC
        val ntpFrac = ((unixTimeMs % 1000L) * 0x1_0000_0000L) / 1000L
        val out = ByteArray(28)
        out[0] = 0x80.toByte() // V=2, P=0, RC=0
        out[1] = 200.toByte()  // PT=SR
        out[2] = 0x00
        out[3] = 0x06          // length = 6 (32-bit words - 1 -> 28 bytes)
        putBe32(out, 4, senderSsrc)
        putBe32(out, 8, ntpSec.toInt())
        putBe32(out, 12, ntpFrac.toInt())
        putBe32(out, 16, rtpTimestamp90k.toInt())
        putBe32(out, 20, packetCount.toInt())
        putBe32(out, 24, octetCount.toInt())
        return out
    }

    /**
     * Parses a compound RTCP datagram from a Cast Streaming receiver (`CAST` PSFB, `PLI`, and `RR`).
     * When [expectedMediaSsrc] != 0, filters each RTCP sub-packet individually so an unrelated audio
     * PSFB/RR in the same compound packet never drops or overwrites video feedback.
     */
    fun parseFeedbackCompound(
        data: ByteArray,
        length: Int = data.size,
        expectedMediaSsrc: Int = 0
    ): CastRtcpFeedback {
        var pos = 0
        var hasCast = false
        var hasRr = false
        var pli = false
        var mediaSsrc = 0
        var ackFrame = -1
        var targetDelay = 0
        val nacks = ArrayList<CastNackTuple>()

        while (pos + 4 <= length) {
            val v = (data[pos].toInt() ushr 6) and 0x03
            if (v != 2) break
            val fmt = data[pos].toInt() and 0x1F
            val pt = data[pos + 1].toInt() and 0xFF
            val wordsMinus1 = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            val pktBytes = (wordsMinus1 + 1) * 4
            if (pktBytes <= 0 || pos + pktBytes > length) break

            when (pt) {
                201 -> { // Receiver Report: header 8B (V/P/RC, PT, len, sender_ssrc) + RC * 24B report blocks
                    val rc = fmt
                    if (expectedMediaSsrc == 0 || rc == 0) {
                        hasRr = true
                    } else {
                        var rbPos = pos + 8
                        val pktEnd = pos + pktBytes
                        for (i in 0 until rc) {
                            if (rbPos + 24 > pktEnd) break
                            val reportedSsrc = readBe32(data, rbPos)
                            if (reportedSsrc == expectedMediaSsrc) {
                                hasRr = true
                                mediaSsrc = reportedSsrc
                                break
                            }
                            rbPos += 24
                        }
                    }
                }
                206 -> { // PSFB (Payload-Specific Feedback): bytes 4..7 = sender/rx SSRC, 8..11 = media source SSRC
                    if (pktBytes >= 12) {
                        val subMediaSsrc = readBe32(data, pos + 8)
                        val matches = expectedMediaSsrc == 0 || subMediaSsrc == expectedMediaSsrc
                        if (matches) {
                            mediaSsrc = subMediaSsrc
                            if (fmt == 1) {
                                pli = true
                            } else if (fmt == 15 && pktBytes >= 20) {
                                // FCI starts at pos + 12; verify ASCII "CAST"
                                if (data[pos + 12] == 'C'.code.toByte() &&
                                    data[pos + 13] == 'A'.code.toByte() &&
                                    data[pos + 14] == 'S'.code.toByte() &&
                                    data[pos + 15] == 'T'.code.toByte()
                                ) {
                                    hasCast = true
                                    ackFrame = data[pos + 16].toInt() and 0xFF
                                    val lossCount = data[pos + 17].toInt() and 0xFF
                                    targetDelay = ((data[pos + 18].toInt() and 0xFF) shl 8) or (data[pos + 19].toInt() and 0xFF)
                                    var fciPos = pos + 20
                                    val pktEnd = pos + pktBytes
                                    for (i in 0 until lossCount) {
                                        if (fciPos + 4 > pktEnd) break
                                        val fid = data[fciPos].toInt() and 0xFF
                                        val pid = ((data[fciPos + 1].toInt() and 0xFF) shl 8) or (data[fciPos + 2].toInt() and 0xFF)
                                        val mask = data[fciPos + 3].toInt() and 0xFF
                                        nacks += CastNackTuple(fid, pid, mask)
                                        fciPos += 4
                                    }
                                }
                            }
                        }
                    }
                }
            }
            pos += pktBytes
        }
        return CastRtcpFeedback(
            hasCastFeedback = hasCast,
            hasReceiverReport = hasRr,
            requestPli = pli,
            mediaSsrc = mediaSsrc,
            ackFrameIdLow8 = ackFrame,
            targetDelayMs = targetDelay,
            nacks = nacks
        )
    }

    /** Helper for tests: constructs a valid OpenScreen RTCP `CAST` feedback packet (`PT=206, FMT=15`). */
    fun buildCastFeedbackForTest(
        receiverSsrc: Int,
        senderSsrc: Int,
        ackFrameIdLow8: Int,
        targetDelayMs: Int,
        nacks: List<CastNackTuple> = emptyList()
    ): ByteArray {
        val body = ByteArrayOutputStream(20 + nacks.size * 4)
        val totalBytes = 20 + nacks.size * 4
        val wordsMinus1 = (totalBytes / 4) - 1
        body.write(0x80 or 15) // V=2, FMT=15
        body.write(206)        // PT=PSFB
        body.write((wordsMinus1 ushr 8) and 0xFF)
        body.write(wordsMinus1 and 0xFF)
        val ssrcs = ByteArray(8)
        putBe32(ssrcs, 0, receiverSsrc)
        putBe32(ssrcs, 4, senderSsrc)
        body.write(ssrcs)
        body.write('C'.code); body.write('A'.code); body.write('S'.code); body.write('T'.code)
        body.write(ackFrameIdLow8 and 0xFF)
        body.write(nacks.size and 0xFF)
        body.write((targetDelayMs ushr 8) and 0xFF)
        body.write(targetDelayMs and 0xFF)
        for (n in nacks) {
            body.write(n.frameIdLow8 and 0xFF)
            body.write((n.packetId ushr 8) and 0xFF)
            body.write(n.packetId and 0xFF)
            body.write(n.bitmask and 0xFF)
        }
        return body.toByteArray()
    }

    /** Helper for tests: constructs an RFC 4585 PLI feedback packet (`PT=206, FMT=1`). */
    fun buildPliForTest(receiverSsrc: Int, senderSsrc: Int): ByteArray {
        val out = ByteArray(12)
        out[0] = (0x80 or 1).toByte()
        out[1] = 206.toByte()
        out[2] = 0x00
        out[3] = 0x02 // 12 bytes
        putBe32(out, 4, receiverSsrc)
        putBe32(out, 8, senderSsrc)
        return out
    }

    private fun readBe32(src: ByteArray, off: Int): Int =
        ((src[off].toInt() and 0xFF) shl 24) or
            ((src[off + 1].toInt() and 0xFF) shl 16) or
            ((src[off + 2].toInt() and 0xFF) shl 8) or
            (src[off + 3].toInt() and 0xFF)

    private fun putBe32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 3] = (v and 0xFF).toByte()
    }
}

/**
 * Bounded circular retransmission buffer for Cast Streaming UDP NACK recovery.
 * Strictly capped at [capacityFrames] so memory never grows over multi-hour sessions.
 */
class CastRetransmitRing(private val capacityFrames: Int = 64) {
    private data class Slot(val frameId: Int, val packets: List<ByteArray>)

    // Low-2: NACK lookups match ring slots by the LOW 8 BITS of the frame id
    // (packetsForNack), and storeFrame indexes by `frameId % slots.size`. That pair only
    // aliases cleanly when the capacity is a power of two: with a non-power-of-two size
    // (e.g. 100), two live frame ids inside one 256-frame wrap can share a slot index, so
    // a stale frame's packets could be retransmitted for a NACK aimed at a newer frame.
    // Round DOWN to the nearest power of two inside the existing 8..256 clamp.
    private val slots = arrayOfNulls<Slot>(powTwoCapacity(capacityFrames))
    private val lock = Any()

    fun storeFrame(frameId: Int, packets: List<ByteArray>) = synchronized(lock) {
        val idx = (frameId and 0x7FFFFFFF) % slots.size
        slots[idx] = Slot(frameId, packets)
    }

    fun packetsForNack(nack: CastNackTuple): List<ByteArray> = synchronized(lock) {
        val slot = slots.firstOrNull { it != null && (it.frameId and 0xFF) == (nack.frameIdLow8 and 0xFF) }
            ?: return emptyList()
        if (nack.isWholeFrameLost) return slot.packets
        val out = ArrayList<ByteArray>(4)
        if (nack.packetId in slot.packets.indices) {
            out += slot.packets[nack.packetId]
        }
        for (bit in 0 until 8) {
            if ((nack.bitmask and (1 shl bit)) != 0) {
                val pIdx = nack.packetId + 1 + bit
                if (pIdx in slot.packets.indices) {
                    out += slot.packets[pIdx]
                }
            }
        }
        out
    }

    fun clear() = synchronized(lock) {
        slots.fill(null)
    }

    private fun powTwoCapacity(requested: Int): Int {
        val clamped = requested.coerceIn(8, 256)
        var v = 256
        while (v > clamped) v = v shr 1
        return v
    }
}

data class CastStreamingAnswer(
    val ok: Boolean,
    val udpPort: Int = 0,
    val sendIndexes: List<Int> = emptyList(),
    val receiverSsrcs: List<Int> = emptyList(),
    val errorDetail: String = ""
)

/**
 * Pure-JVM parser for Cast Streaming `ANSWER` JSON returned on `urn:x-cast:com.google.cast.webrtc`.
 */
object CastStreamingSignaling {
    private val RESULT_RX = Regex(""""result"\s*:\s*"([^"]+)"""")
    private val UDP_PORT_RX = Regex(""""udpPort"\s*:\s*(\d+)""")
    private val SEND_INDEXES_RX = Regex(""""sendIndexes"\s*:\s*\[([0-9,\s]*)\]""")
    private val SSRCS_RX = Regex(""""ssrcs"\s*:\s*\[([0-9,\s]*)\]""")
    private val ERROR_DESC_RX = Regex(""""description"\s*:\s*"([^"]+)"""")

    fun parseAnswerJson(json: String): CastStreamingAnswer {
        val result = RESULT_RX.find(json)?.groupValues?.getOrNull(1).orEmpty()
        if (!result.equals("ok", ignoreCase = true)) {
            val desc = ERROR_DESC_RX.find(json)?.groupValues?.getOrNull(1)
                ?: "Cast ANSWER result=${result.ifBlank { "missing" }}"
            return CastStreamingAnswer(ok = false, errorDetail = desc)
        }
        val udpPort = UDP_PORT_RX.find(json)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        if (udpPort !in 1..65535) {
            return CastStreamingAnswer(ok = false, errorDetail = "Cast ANSWER missing valid udpPort")
        }
        val sendIndexes = SEND_INDEXES_RX.find(json)?.groupValues?.getOrNull(1)
            ?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
        if (sendIndexes.isEmpty()) {
            return CastStreamingAnswer(ok = false, errorDetail = "Cast ANSWER accepted 0 streams (sendIndexes=[])")
        }
        val ssrcs = SSRCS_RX.find(json)?.groupValues?.getOrNull(1)
            ?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
        return CastStreamingAnswer(
            ok = true,
            udpPort = udpPort,
            sendIndexes = sendIndexes,
            receiverSsrcs = ssrcs
        )
    }
}
