package com.entropic.cast.stream

import java.util.Base64
import java.util.Locale

/**
 * Pure-Kotlin RFC 6184 (RTP Payload Format for H.264), RFC 3550 (RTP/RTCP Sender Reports),
 * RFC 4566 (SDP), and RFC 2326 (RTSP Transport / TCP Interleaved framing) wire helper.
 * Zero Android dependencies so every packet header, FU-A fragment, and SR byte is JVM-testable.
 */
object RtpH264Packetizer {
    const val PAYLOAD_TYPE_H264: Int = 96
    const val DEFAULT_MAX_PAYLOAD: Int = 1400
    const val NTP_EPOCH_OFFSET_SEC: Long = 2_208_988_800L

    data class ParsedTransport(
        val isTcpInterleaved: Boolean,
        val interleavedRtpChannel: Int = 0,
        val interleavedRtcpChannel: Int = 1,
        val clientRtpPort: Int = 0,
        val clientRtcpPort: Int = 0
    )

    /** Extracts raw H.264 NAL units from an Annex-B byte buffer (3-byte or 4-byte start codes). */
    fun extractAnnexBNalus(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<ByteArray> {
        val end = (offset + length).coerceAtMost(data.size)
        if (offset < 0 || end <= offset) return emptyList()

        val starts = ArrayList<Int>(4)
        val scLens = ArrayList<Int>(4)
        var i = offset
        while (i < end - 2) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts += i
                    scLens += 3
                    i += 3
                    continue
                } else if (i + 3 < end && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts += i
                    scLens += 4
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) {
            // Raw single NAL without start code
            return listOf(data.copyOfRange(offset, end))
        }
        val out = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val nalStart = starts[idx] + scLens[idx]
            val nalEnd = if (idx + 1 < starts.size) starts[idx + 1] else end
            if (nalEnd > nalStart) {
                out += data.copyOfRange(nalStart, nalEnd)
            }
        }
        return out
    }

    /** Formats RFC 4566 + RFC 6184 SDP using real hardware encoder SPS/PPS bytes. */
    fun buildSdp(
        serverIp: String,
        sps: ByteArray,
        pps: ByteArray,
        width: Int,
        height: Int,
        fps: Int
    ): String {
        val profileLevelId = if (sps.size >= 4) {
            "%02X%02X%02X".format(
                Locale.US,
                sps[1].toInt() and 0xFF,
                sps[2].toInt() and 0xFF,
                sps[3].toInt() and 0xFF
            )
        } else {
            "42E01F"
        }
        val b64 = Base64.getEncoder()
        val spsB64 = b64.encodeToString(sps)
        val ppsB64 = b64.encodeToString(pps)
        val ip = serverIp.ifBlank { "127.0.0.1" }
        return buildString {
            append("v=0\r\n")
            append("o=- 1 1 IN IP4 $ip\r\n")
            append("s=EntropicCast Live\r\n")
            append("c=IN IP4 0.0.0.0\r\n")
            append("t=0 0\r\n")
            append("a=control:*\r\n")
            append("a=range:npt=now-\r\n")
            append("m=video 0 RTP/AVP $PAYLOAD_TYPE_H264\r\n")
            append("a=rtpmap:$PAYLOAD_TYPE_H264 H264/90000\r\n")
            append("a=fmtp:$PAYLOAD_TYPE_H264 packetization-mode=1;profile-level-id=$profileLevelId;sprop-parameter-sets=$spsB64,$ppsB64\r\n")
            append("a=framerate:$fps\r\n")
            append("a=framesize:$PAYLOAD_TYPE_H264 $width-$height\r\n")
            append("a=control:trackID=0\r\n")
        }
    }

    /**
     * Packetizes one H.264 access unit into RFC 6184 RTP packets (Single NAL Unit or FU-A).
     * Prepends [sps]/[pps] before IDR keyframes when absent so late-joining decoders lock instantly.
     * Sets the RTP Marker bit (M=1) strictly on the final packet of the access unit.
     */
    fun packetizeAccessUnit(
        nalus: List<ByteArray>,
        sps: ByteArray?,
        pps: ByteArray?,
        isKeyframe: Boolean,
        rtpTimestamp90k: Long,
        ssrc: Int,
        seqStart: Int,
        maxPayload: Int = DEFAULT_MAX_PAYLOAD
    ): Pair<List<ByteArray>, Int> {
        val filtered = ArrayList<ByteArray>(nalus.size + 2)
        val hasSps = nalus.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
        val hasPps = nalus.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
        if (isKeyframe) {
            if (!hasSps && sps != null && sps.isNotEmpty()) filtered += sps
            if (!hasPps && pps != null && pps.isNotEmpty()) filtered += pps
        }
        for (nal in nalus) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            if (nalType == 9) continue // Skip AUD
            filtered += nal
        }
        if (filtered.isEmpty()) return emptyList<ByteArray>() to (seqStart and 0xFFFF)

        val packets = ArrayList<ByteArray>(filtered.size + 4)
        var seq = seqStart and 0xFFFF
        val mtu = maxPayload.coerceAtLeast(256)

        for ((nalIdx, nal) in filtered.withIndex()) {
            val isLastNal = nalIdx == filtered.lastIndex
            if (nal.size <= mtu) {
                val pkt = ByteArray(12 + nal.size)
                writeRtpHeader(pkt, marker = isLastNal, seq = seq, ts90k = rtpTimestamp90k, ssrc = ssrc)
                System.arraycopy(nal, 0, pkt, 12, nal.size)
                packets += pkt
                seq = (seq + 1) and 0xFFFF
            } else {
                // RFC 6184 §5.8 FU-A Fragmentation
                val nalHdr = nal[0].toInt() and 0xFF
                val fuIndicator = ((nalHdr and 0xE0) or 28).toByte()
                val nalType = nalHdr and 0x1F
                val maxFragPayload = mtu - 2
                var off = 1
                val totalRemaining = nal.size - 1
                var isFirst = true
                while (off < nal.size) {
                    val chunkLen = minOf(maxFragPayload, nal.size - off)
                    val isLastFrag = (off + chunkLen) >= nal.size
                    val fuHeader = ((if (isFirst) 0x80 else 0) or (if (isLastFrag) 0x40 else 0) or nalType).toByte()
                    val pkt = ByteArray(12 + 2 + chunkLen)
                    writeRtpHeader(
                        pkt,
                        marker = isLastNal && isLastFrag,
                        seq = seq,
                        ts90k = rtpTimestamp90k,
                        ssrc = ssrc
                    )
                    pkt[12] = fuIndicator
                    pkt[13] = fuHeader
                    System.arraycopy(nal, off, pkt, 14, chunkLen)
                    packets += pkt
                    seq = (seq + 1) and 0xFFFF
                    off += chunkLen
                    isFirst = false
                    if (totalRemaining <= 0) break
                }
            }
        }
        return packets to seq
    }

    /** Builds a 28-byte RFC 3550 §6.4.1 RTCP Sender Report (PT=200) mapping NTP wallclock to 90 kHz RTP clock. */
    fun buildRtcpSenderReport(
        ssrc: Int,
        ntpSec: Long,
        ntpFrac: Long,
        rtpTimestamp90k: Long,
        packetCount: Long,
        octetCount: Long
    ): ByteArray {
        val sr = ByteArray(28)
        sr[0] = 0x80.toByte() // V=2, P=0, RC=0
        sr[1] = 200.toByte()  // PT=200 (SR)
        sr[2] = 0x00
        sr[3] = 0x06          // length = 6 (7 * 4 = 28 bytes)
        putBe32(sr, 4, ssrc.toLong())
        putBe32(sr, 8, ntpSec)
        putBe32(sr, 12, ntpFrac)
        putBe32(sr, 16, rtpTimestamp90k)
        putBe32(sr, 20, packetCount)
        putBe32(sr, 24, octetCount)
        return sr
    }

    /** Converts Unix epoch milliseconds to RFC 5905 64-bit NTP timestamp `(seconds, fraction)`. */
    fun unixMsToNtp(epochMs: Long): Pair<Long, Long> {
        val secs = (epochMs / 1000L) + NTP_EPOCH_OFFSET_SEC
        val remMs = epochMs % 1000L
        val frac = (remMs * 0x100000000L) / 1000L
        return secs to frac
    }

    /** Frames an RTP or RTCP packet with RFC 2326 §10.12 TCP interleaved `$` framing. */
    fun frameInterleaved(channel: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(4 + payload.size)
        out[0] = '$'.code.toByte()
        out[1] = (channel and 0xFF).toByte()
        out[2] = ((payload.size ushr 8) and 0xFF).toByte()
        out[3] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    /** Parses an RTSP `SETUP` `Transport:` header supporting both UDP `client_port` and TCP `interleaved`. */
    fun parseRtspTransport(transportHeader: String): ParsedTransport {
        val lower = transportHeader.lowercase(Locale.US)
        if ("tcp" in lower || "interleaved=" in lower) {
            val m = INTERLEAVED_RX.find(transportHeader)
            val ch0 = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val ch1 = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: (ch0 + 1)
            return ParsedTransport(
                isTcpInterleaved = true,
                interleavedRtpChannel = ch0,
                interleavedRtcpChannel = ch1
            )
        }
        val m = CLIENT_PORT_RX.find(transportHeader)
        val p0 = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val p1 = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: if (p0 > 0) p0 + 1 else 0
        return ParsedTransport(
            isTcpInterleaved = false,
            clientRtpPort = p0,
            clientRtcpPort = p1
        )
    }

    private fun writeRtpHeader(dst: ByteArray, marker: Boolean, seq: Int, ts90k: Long, ssrc: Int) {
        dst[0] = 0x80.toByte() // V=2, P=0, X=0, CC=0
        dst[1] = ((if (marker) 0x80 else 0) or (PAYLOAD_TYPE_H264 and 0x7F)).toByte()
        dst[2] = ((seq ushr 8) and 0xFF).toByte()
        dst[3] = (seq and 0xFF).toByte()
        putBe32(dst, 4, ts90k)
        putBe32(dst, 8, ssrc.toLong())
    }

    private fun putBe32(dst: ByteArray, off: Int, v: Long) {
        dst[off] = ((v ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 3] = (v and 0xFF).toByte()
    }

    private val INTERLEAVED_RX = Regex("""interleaved\s*=\s*(\d+)(?:\s*-\s*(\d+))?""", RegexOption.IGNORE_CASE)
    private val CLIENT_PORT_RX = Regex("""client_port\s*=\s*(\d+)(?:\s*-\s*(\d+))?""", RegexOption.IGNORE_CASE)
}
