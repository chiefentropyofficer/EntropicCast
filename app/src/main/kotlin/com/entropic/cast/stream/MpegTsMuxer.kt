package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Pure Kotlin, zero-dependency MPEG-2 Transport Stream (MPEG-TS) packager.
 *
 * Packs raw H.264 / AVC Annex-B NAL units (SPS, PPS, IDR, non-IDR) into standard
 * 188-byte MPEG-TS packets (PID 0x100 for Video, PID 0x00 for PAT, PID 0x1000 for PMT).
 *
 * This format is universally accepted by DLNA MediaRenderers (including Intel MicroStack /
 * Actions Micro chips) as video/mp2t over HTTP chunked/infinite streaming.
 */
class MpegTsMuxer(private val outputStream: OutputStream) {

    private var continuityCounterPat = 0
    private var continuityCounterPmt = 0
    private var continuityCounterVideo = 0
    private var ptsTick = 0L // 90 kHz clock

    companion object {
        const val TS_PACKET_SIZE = 188
        const val PID_PAT = 0x0000
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x0100
        const val STREAM_TYPE_H264 = 0x1B
    }

    fun writePatAndPmt() {
        writePat()
        writePmt()
    }

    private fun writePat() {
        val payload = ByteArrayOutputStream()
        payload.write(0x00) // Pointer field
        // Table ID: 0x00 (PAT)
        // section_syntax_indicator=1, '0', reserved=11, section_length=13 (0x00D)
        payload.write(0x00)
        payload.write(0xB0)
        payload.write(0x0D)
        // transport_stream_id = 1
        payload.write(0x00); payload.write(0x01)
        // version=0, current_next_indicator=1
        payload.write(0xC1)
        // section_number = 0, last_section_number = 0
        payload.write(0x00); payload.write(0x00)
        // program 1 -> PMT PID 0x1000
        payload.write(0x00); payload.write(0x01)
        payload.write(0xE0 or (PID_PMT shr 8))
        payload.write(PID_PMT and 0xFF)
        // CRC32
        val bytes = payload.toByteArray()
        val crc = crc32Mpeg2(bytes, 1, bytes.size - 1)
        payload.write((crc shr 24).toInt())
        payload.write((crc shr 16).toInt())
        payload.write((crc shr 8).toInt())
        payload.write(crc.toInt())

        writeTsPacket(PID_PAT, isPayloadUnitStart = true, payload = payload.toByteArray(), cc = continuityCounterPat)
        continuityCounterPat = (continuityCounterPat + 1) and 0x0F
    }

    private fun writePmt() {
        val payload = ByteArrayOutputStream()
        payload.write(0x00) // Pointer field
        // Table ID: 0x02 (PMT)
        // section_syntax_indicator=1, section_length=17 (0x011)
        payload.write(0x02)
        payload.write(0xB0)
        payload.write(0x12)
        // program_number = 1
        payload.write(0x00); payload.write(0x01)
        // version=0, current_next=1
        payload.write(0xC1)
        // section_number=0, last_section_number=0
        payload.write(0x00); payload.write(0x00)
        // PCR PID = Video PID
        payload.write(0xE0 or (PID_VIDEO shr 8))
        payload.write(PID_VIDEO and 0xFF)
        // program_info_length = 0
        payload.write(0xF0); payload.write(0x00)
        // Stream 1: H.264
        payload.write(STREAM_TYPE_H264)
        payload.write(0xE0 or (PID_VIDEO shr 8))
        payload.write(PID_VIDEO and 0xFF)
        // ES info length = 0
        payload.write(0xF0); payload.write(0x00)
        // CRC32
        val bytes = payload.toByteArray()
        val crc = crc32Mpeg2(bytes, 1, bytes.size - 1)
        payload.write((crc shr 24).toInt())
        payload.write((crc shr 16).toInt())
        payload.write((crc shr 8).toInt())
        payload.write(crc.toInt())

        writeTsPacket(PID_PMT, isPayloadUnitStart = true, payload = payload.toByteArray(), cc = continuityCounterPmt)
        continuityCounterPmt = (continuityCounterPmt + 1) and 0x0F
    }

    /**
     * Packs an H.264 Access Unit (one or more NALs with Annex B 0x00000001 prefixes)
     * into PES and chunks it into TS packets.
     */
    fun writeAccessUnit(nalData: ByteArray, isKeyframe: Boolean, fps: Int = 30) {
        val ptsIncrement = 90000L / fps
        val pts = ptsTick
        ptsTick += ptsIncrement

        // PES packet building
        val pesHeader = ByteArrayOutputStream()
        // start code: 0x000001
        pesHeader.write(0x00); pesHeader.write(0x00); pesHeader.write(0x01)
        // stream id: 0xE0 (video stream 0)
        pesHeader.write(0xE0)
        // PES packet length: 0 = unbounded video
        pesHeader.write(0x00); pesHeader.write(0x00)
        // Flags: '10', PES_scrambling_control=00, priority=0, data_alignment_indicator=1, copyright=0, original_or_copy=1
        pesHeader.write(0x84)
        // PTS_DTS_flags: '10' (PTS only), ESCR=0, ES_rate=0, DSM_trick_mode=0, add_copy_info=0, PES_CRC=0, extension=0
        pesHeader.write(0x80)
        // PES header data length = 5
        pesHeader.write(0x05)
        // 5-byte encoded PTS
        writePts(pesHeader, 0x02, pts)

        val pesBytes = ByteArrayOutputStream()
        pesBytes.write(pesHeader.toByteArray())
        pesBytes.write(nalData)
        val fullPes = pesBytes.toByteArray()

        var offset = 0
        var first = true
        while (offset < fullPes.size) {
            val remaining = fullPes.size - offset
            val maxPayload = if (first && isKeyframe) TS_PACKET_SIZE - 4 - 8 else TS_PACKET_SIZE - 4
            val chunkSize = minOf(remaining, maxPayload)
            val chunk = ByteArray(chunkSize)
            System.arraycopy(fullPes, offset, chunk, 0, chunkSize)
            offset += chunkSize

            writeTsPacketVideo(
                isPayloadUnitStart = first,
                payload = chunk,
                includePcr = first && isKeyframe,
                pcrValue = pts,
                isKeyframe = isKeyframe
            )
            first = false
        }
    }

    private fun writeTsPacketVideo(
        isPayloadUnitStart: Boolean,
        payload: ByteArray,
        includePcr: Boolean,
        pcrValue: Long,
        isKeyframe: Boolean
    ) {
        val pcrLen = if (includePcr) 8 else 0 // 1 len byte + 1 flag byte + 6 pcr bytes
        val padLen = (TS_PACKET_SIZE - 4 - pcrLen - payload.size).coerceAtLeast(0)
        val hasAdaptation = (pcrLen > 0) || (padLen > 0)

        val pkt = ByteArray(TS_PACKET_SIZE)
        pkt[0] = 0x47 // Sync byte
        var b1 = (PID_VIDEO shr 8) and 0x1F
        if (isPayloadUnitStart) b1 = b1 or 0x40
        pkt[1] = b1.toByte()
        pkt[2] = (PID_VIDEO and 0xFF).toByte()

        val adaptationControl = if (hasAdaptation) 0x30 else 0x10
        pkt[3] = (adaptationControl or (continuityCounterVideo and 0x0F)).toByte()
        continuityCounterVideo = (continuityCounterVideo + 1) and 0x0F

        var idx = 4
        if (hasAdaptation) {
            val adaptLen = pcrLen + padLen - 1
            pkt[idx++] = adaptLen.toByte()
            if (adaptLen > 0) {
                var flags = 0
                if (includePcr) flags = flags or 0x10 // PCR flag
                if (isKeyframe) flags = flags or 0x40 // random_access_indicator
                pkt[idx++] = flags.toByte()

                if (includePcr) {
                    val pcrBase = pcrValue
                    pkt[idx++] = ((pcrBase shr 25) and 0xFF).toByte()
                    pkt[idx++] = ((pcrBase shr 17) and 0xFF).toByte()
                    pkt[idx++] = ((pcrBase shr 9) and 0xFF).toByte()
                    pkt[idx++] = ((pcrBase shr 1) and 0xFF).toByte()
                    pkt[idx++] = (((pcrBase and 1) shl 7) or 0x7E).toByte()
                    pkt[idx++] = 0.toByte() // PCR extension
                }
                // Stuffing bytes (0xFF)
                val stuffCount = padLen
                for (s in 0 until stuffCount) {
                    if (idx < TS_PACKET_SIZE - payload.size) {
                        pkt[idx++] = 0xFF.toByte()
                    }
                }
            }
        }

        System.arraycopy(payload, 0, pkt, TS_PACKET_SIZE - payload.size, payload.size)
        outputStream.write(pkt)
    }

    private fun writeTsPacket(pid: Int, isPayloadUnitStart: Boolean, payload: ByteArray, cc: Int) {
        val pkt = ByteArray(TS_PACKET_SIZE)
        pkt[0] = 0x47
        var b1 = (pid shr 8) and 0x1F
        if (isPayloadUnitStart) b1 = b1 or 0x40
        pkt[1] = b1.toByte()
        pkt[2] = (pid and 0xFF).toByte()

        val padLen = (TS_PACKET_SIZE - 4 - payload.size).coerceAtLeast(0)
        val hasAdaptation = padLen > 0
        val adaptationControl = if (hasAdaptation) 0x30 else 0x10
        pkt[3] = (adaptationControl or (cc and 0x0F)).toByte()

        var idx = 4
        if (hasAdaptation) {
            val adaptLen = padLen - 1
            pkt[idx++] = adaptLen.toByte()
            if (adaptLen > 0) {
                pkt[idx++] = 0x00 // No special flags
                for (s in 0 until (adaptLen - 1)) {
                    pkt[idx++] = 0xFF.toByte()
                }
            }
        }
        System.arraycopy(payload, 0, pkt, TS_PACKET_SIZE - payload.size, payload.size)
        outputStream.write(pkt)
    }

    private fun writePts(out: OutputStream, prefix: Int, pts: Long) {
        val p = pts and 0x1FFFFFFFFL
        val b0 = (prefix shl 4) or (((p shr 30) and 0x07).toInt() shl 1) or 1
        val b1 = ((p shr 22) and 0xFF).toInt()
        val b2 = (((p shr 15) and 0x7F).toInt() shl 1) or 1
        val b3 = ((p shr 7) and 0xFF).toInt()
        val b4 = ((p and 0x7F).toInt() shl 1) or 1
        out.write(b0); out.write(b1); out.write(b2); out.write(b3); out.write(b4)
    }

    private fun crc32Mpeg2(data: ByteArray, offset: Int, length: Int): Long {
        var crc = 0xFFFFFFFFL
        for (i in offset until (offset + length)) {
            val byte = data[i].toInt() and 0xFF
            for (j in 7 downTo 0) {
                val bit = ((byte shr j) and 1) == 1
                val c31 = ((crc shr 31) and 1L) == 1L
                crc = (crc shl 1) and 0xFFFFFFFFL
                if (c31 xor bit) {
                    crc = (crc xor 0x04C11DB7L) and 0xFFFFFFFFL
                }
            }
        }
        return crc
    }
}
