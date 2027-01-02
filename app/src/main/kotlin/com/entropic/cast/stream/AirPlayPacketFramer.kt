package com.entropic.cast.stream

import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/**
 * Stateless AirPlay mirroring packet framing and H.264 NAL/avcC helpers
 * extracted from [AirPlayUdpStreamer] (Spec v7 Phase 3D, D14).
 *
 * Every packet = 128-byte header (little-endian fields) + payload:
 *   - 0..3:  payload size
 *   - 4..5:  payload type (0 = video AVCC, 1 = avcC codec data, 2 = heartbeat)
 *   - 6..7:  option (0x1e for heartbeat, 6 otherwise)
 *   - 8..15: 64-bit LE timestamp (microseconds or NTP Q32.32)
 *
 * This classic 128-byte TCP header layout and the selective per-type-0x00-only
 * payload encryption (SPS/PPS type-0x01 travels unencrypted) were verified
 * byte-for-byte against UxPlay's reference receiver (lib/raop_rtp_mirror.c),
 * which parses exactly this layout - do NOT "fix" this into the modern 12-byte
 * UDP mirroring packet format.
 */
internal object AirPlayPacketFramer {
    const val HEADER_SIZE = 128
    const val MAX_DATAGRAM_BYTES = 65507

    const val PAYLOAD_TYPE_VIDEO = 0
    const val PAYLOAD_TYPE_CODEC_DATA = 1
    const val PAYLOAD_TYPE_HEARTBEAT = 2

    /** Builds one 128-byte-header AirPlay mirroring packet. */
    fun buildPacket(payload: ByteArray, type: Int, tsUs: Long): ByteArray {
        val pkt = ByteArray(HEADER_SIZE + payload.size)
        writeHeader(pkt, payload.size, type, tsUs)
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, pkt, HEADER_SIZE, payload.size)
        return pkt
    }

    /** Writes the 128-byte AirPlay mirroring header into [dst] starting at index 0. */
    fun writeHeader(dst: ByteArray, payloadLen: Int, type: Int, tsUs: Long) {
        writeLeInt(dst, 0, payloadLen)                                        // bytes 0-3: payload size
        writeLeShort(dst, 4, type)                                            // bytes 4-5: payload type
        writeLeShort(dst, 6, if (type == PAYLOAD_TYPE_HEARTBEAT) 0x1e else 6) // bytes 6-7: option
        for (i in 0 until 8) dst[8 + i] = ((tsUs shr (8 * i)) and 0xFF).toByte() // bytes 8-15: 64-bit LE timestamp
        for (i in 16 until HEADER_SIZE) dst[i] = 0
    }

    /** Upper bound on packet bytes (128B header + AVCC length-prefixed payload) for an Annex-B buffer. */
    fun maxAvccPacketBytes(annexBLen: Int): Int =
        HEADER_SIZE + annexBLen + (annexBLen / 3) + 16

    /**
     * Converts Annex-B bytes in `src` (0 until `srcLen`) directly into AVCC 4-byte
     * length-prefixed NALs into `dst` starting at `dstOffset`, with zero heap allocations.
     * Returns payload bytes written, or `-1` if [dst] is too small.
     */
    fun writeLengthPrefixedAnnexB(src: ByteArray, srcLen: Int, dst: ByteArray, dstOffset: Int): Int {
        var i = 0
        var start = -1
        var outPos = dstOffset
        while (i < srcLen - 2) {
            val b0 = src[i]
            val b1 = src[i + 1]
            val b2 = src[i + 2]
            val is4 = i + 3 < srcLen && b0 == 0.toByte() && b1 == 0.toByte() && b2 == 0.toByte() && src[i + 3] == 1.toByte()
            val is3 = b0 == 0.toByte() && b1 == 0.toByte() && b2 == 1.toByte()
            if (is4 || is3) {
                if (start != -1) {
                    val nalLen = i - start
                    if (nalLen > 0) {
                        if (outPos + 4 + nalLen > dst.size) return -1
                        writeBeInt(dst, outPos, nalLen)
                        System.arraycopy(src, start, dst, outPos + 4, nalLen)
                        outPos += 4 + nalLen
                    }
                }
                start = if (is4) i + 4 else i + 3
                i = start
            } else {
                i++
            }
        }
        if (start != -1 && start < srcLen) {
            val nalLen = srcLen - start
            if (nalLen > 0) {
                if (outPos + 4 + nalLen > dst.size) return -1
                writeBeInt(dst, outPos, nalLen)
                System.arraycopy(src, start, dst, outPos + 4, nalLen)
                outPos += 4 + nalLen
            }
        }
        return outPos - dstOffset
    }

    /** Converts microseconds since boot into NTP 32.32 fixed-point format for D1 isolated testing. */
    fun toNtpQ3232(bootUs: Long): Long {
        val sec = bootUs / 1_000_000L
        val remUs = bootUs % 1_000_000L
        val frac = (remUs shl 32) / 1_000_000L
        return (sec shl 32) or (frac and 0xFFFFFFFFL)
    }

    private fun writeBeInt(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v shr 24) and 0xFF).toByte()
        b[off + 1] = ((v shr 16) and 0xFF).toByte()
        b[off + 2] = ((v shr 8) and 0xFF).toByte()
        b[off + 3] = (v and 0xFF).toByte()
    }

    private fun writeLeInt(b: ByteArray, off: Int, v: Int) {
        for (i in 0 until 4) b[off + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    private fun writeLeShort(b: ByteArray, off: Int, v: Int) {
        for (i in 0 until 2) b[off + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    /** Extracts a single raw NAL unit from a MediaFormat csd buffer (strips Annex-B start code). */
    fun extractNalFromCsd(format: MediaFormat, key: String): ByteArray? {
        if (!format.containsKey(key)) return null
        val buf = format.getByteBuffer(key) ?: return null
        val dup = buf.duplicate()
        val raw = ByteArray(dup.remaining())
        dup.get(raw)
        if (raw.isEmpty()) return null
        val nals = splitAnnexBNals(raw)
        return nals.firstOrNull { it.isNotEmpty() } ?: raw
    }

    /**
     * Converts an Annex-B access unit into length-prefixed (AVCC) NAL form:
     * each NAL preceded by its 4-byte big-endian size, as AirPlay expects.
     */
    fun lengthPrefixNals(nals: List<ByteArray>): ByteArray {
        if (nals.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            if (nal.isEmpty()) continue
            out.write((nal.size shr 24) and 0xFF)
            out.write((nal.size shr 16) and 0xFF)
            out.write((nal.size shr 8) and 0xFF)
            out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    /** Builds the avcC (NALUnitLength-size-4) record from raw SPS and PPS NALs. */
    fun buildAvcC(sps: ByteArray, pps: ByteArray): ByteArray {
        if (sps.size < 4 || pps.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        out.write(1)                               // version
        out.write(sps[1].toInt() and 0xFF)         // profile
        out.write(sps[2].toInt() and 0xFF)         // compatibility
        out.write(sps[3].toInt() and 0xFF)         // level
        out.write(0xFF)                            // 6 reserved bits + NAL length size - 1 (=3)
        out.write(0xE1)                            // 3 reserved bits + SPS count (=1)
        out.write((sps.size shr 8) and 0xFF); out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(0x01)                            // PPS count
        out.write((pps.size shr 8) and 0xFF); out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }

    /** Splits an Annex-B byte stream into individual raw NAL units (without start code). */
    fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val nals = mutableListOf<ByteArray>()
        var i = 0
        var start = -1
        while (i < data.size - 2) {
            val is4 = i + 3 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            val is3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            if (is4 || is3) {
                if (start != -1) {
                    val nal = ByteArray(i - start)
                    System.arraycopy(data, start, nal, 0, nal.size)
                    nals.add(nal)
                }
                start = if (is4) i + 4 else i + 3
                i = start
            } else {
                i++
            }
        }
        if (start != -1 && start < data.size) {
            val nal = ByteArray(data.size - start)
            System.arraycopy(data, start, nal, 0, nal.size)
            nals.add(nal)
        }
        return nals
    }
}
