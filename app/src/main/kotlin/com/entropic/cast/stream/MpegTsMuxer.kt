package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Pure Kotlin MPEG-2 Transport Stream (MPEG-TS) packager with H.264 Video AND AAC Audio.
 *
 * Grounded in receiver specs (Intel MicroStack UPnP / Actions Micro):
 *  - PID 0x0000: PAT (Program Association Table)
 *  - PID 0x1000: PMT (Program Map Table) specifying H.264 (0x1B) + AAC Audio (0x0F)
 *  - PID 0x0100: Video Stream (H.264 / AVC Annex-B NAL units)
 *  - PID 0x0101: Audio Stream (ADTS-framed AAC-LC silent frames)
 *
 * Providing a dual-track (Video + Audio) container satisfies the receiver's demuxer,
 * allowing it to lock PTS/DTS timestamps and transition from BUFFERING to PLAYING.
 */
class MpegTsMuxer(private val outputStream: OutputStream) {

    private var continuityCounterPat = 0
    private var continuityCounterPmt = 0
    private var continuityCounterVideo = 0
    private var continuityCounterAudio = 0
    private var ptsTickVideo = 0L // 90 kHz clock for video
    private var ptsTickAudio = 0L // 90 kHz clock for audio

    companion object {
        const val TS_PACKET_SIZE = 188
        const val PID_PAT = 0x0000
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x0100
        const val PID_AUDIO = 0x0101
        const val STREAM_TYPE_H264 = 0x1B
        const val STREAM_TYPE_AAC = 0x0F

        // Minimal silent ADTS AAC-LC frame (44.1kHz, stereo, silent payload - 7 byte ADTS header + 3 byte payload)
        val SILENT_AAC_ADTS_FRAME = byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(), 0x50.toByte(), 0x80.toByte(),
            0x01.toByte(), 0x3F.toByte(), 0xFC.toByte(), 0x21.toByte(),
            0x10.toByte(), 0x05.toByte()
        )
    }

    fun writePatAndPmt() {
        writePat()
        writePmt()
    }

    private fun writePat() {
        val payload = ByteArrayOutputStream()
        payload.write(0x00) // Pointer field
        // Table ID: 0x00 (PAT)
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
        // section_length = 22 (0x016) -> includes H.264 video + AAC audio ES descriptors
        payload.write(0x02)
        payload.write(0xB0)
        payload.write(0x17)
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

        // Stream 1: H.264 Video (PID 0x0100)
        payload.write(STREAM_TYPE_H264)
        payload.write(0xE0 or (PID_VIDEO shr 8))
        payload.write(PID_VIDEO and 0xFF)
        payload.write(0xF0); payload.write(0x00) // ES info length = 0

        // Stream 2: AAC ADTS Audio (PID 0x0101)
        payload.write(STREAM_TYPE_AAC)
        payload.write(0xE0 or (PID_AUDIO shr 8))
        payload.write(PID_AUDIO and 0xFF)
        payload.write(0xF0); payload.write(0x00) // ES info length = 0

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
     * Packs an H.264 Access Unit (NAL units) into PES and chunks into TS packets.
     * Also interleaves a silent AAC audio PES packet to satisfy dual-track demuxing.
     */
    fun writeAccessUnit(nalData: ByteArray, isKeyframe: Boolean, fps: Int = 30) {
        val ptsIncrement = 90000L / fps
        val pts = ptsTickVideo
        ptsTickVideo += ptsIncrement

        // Build PES for Video
        val pesHeader = ByteArrayOutputStream()
        pesHeader.write(0x00); pesHeader.write(0x00); pesHeader.write(0x01)
        pesHeader.write(0xE0) // Video Stream 0
        pesHeader.write(0x00); pesHeader.write(0x00) // Unbounded length
        pesHeader.write(0x84)
        pesHeader.write(0x80) // PTS only
        pesHeader.write(0x05)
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

        // Interleave silent AAC Audio PES frame to keep demuxer audio buffer filled
        writeSilentAudioFrame(pts)
    }

    private fun writeSilentAudioFrame(pts: Long) {
        val audioPayload = SILENT_AAC_ADTS_FRAME
        val pesHeader = ByteArrayOutputStream()
        pesHeader.write(0x00); pesHeader.write(0x00); pesHeader.write(0x01)
        pesHeader.write(0xC0) // Audio Stream 0
        val pesLen = 3 + 5 + audioPayload.size
        pesHeader.write((pesLen shr 8) and 0xFF)
        pesHeader.write(pesLen and 0xFF)
        pesHeader.write(0x80)
        pesHeader.write(0x80) // PTS only
        pesHeader.write(0x05)
        writePts(pesHeader, 0x02, pts)

        val pesBytes = ByteArrayOutputStream()
        pesBytes.write(pesHeader.toByteArray())
        pesBytes.write(audioPayload)
        val fullPes = pesBytes.toByteArray()

        writeTsPacketAudio(isPayloadUnitStart = true, payload = fullPes)
    }

    private fun writeTsPacketVideo(
        isPayloadUnitStart: Boolean,
        payload: ByteArray,
        includePcr: Boolean,
        pcrValue: Long,
        isKeyframe: Boolean
    ) {
        val pcrLen = if (includePcr) 8 else 0
        val padLen = (TS_PACKET_SIZE - 4 - pcrLen - payload.size).coerceAtLeast(0)
        val hasAdaptation = (pcrLen > 0) || (padLen > 0)

        val pkt = ByteArray(TS_PACKET_SIZE)
        pkt[0] = 0x47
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
                if (includePcr) flags = flags or 0x10
                if (isKeyframe) flags = flags or 0x40
                pkt[idx++] = flags.toByte()

                if (includePcr) {
                    val pcrBase = pcrValue
                    pkt[idx++] = ((pcrBase shr 25) and 0xFF).toByte()
                    pkt[idx++] = ((pcrBase shr 17) and 0xFF).toByte()
                    pkt[idx++] = ((pcrBase shr 9) and 0xFF).toByte()
                    pkt[idx++] = ((pcrBase shr 1) and 0xFF).toByte()
                    pkt[idx++] = (((pcrBase and 1) shl 7) or 0x7E).toByte()
                    pkt[idx++] = 0.toByte()
                }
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

    private fun writeTsPacketAudio(isPayloadUnitStart: Boolean, payload: ByteArray) {
        val padLen = (TS_PACKET_SIZE - 4 - payload.size).coerceAtLeast(0)
        val hasAdaptation = padLen > 0

        val pkt = ByteArray(TS_PACKET_SIZE)
        pkt[0] = 0x47
        var b1 = (PID_AUDIO shr 8) and 0x1F
        if (isPayloadUnitStart) b1 = b1 or 0x40
        pkt[1] = b1.toByte()
        pkt[2] = (PID_AUDIO and 0xFF).toByte()

        val adaptationControl = if (hasAdaptation) 0x30 else 0x10
        pkt[3] = (adaptationControl or (continuityCounterAudio and 0x0F)).toByte()
        continuityCounterAudio = (continuityCounterAudio + 1) and 0x0F

        var idx = 4
        if (hasAdaptation) {
            val adaptLen = padLen - 1
            pkt[idx++] = adaptLen.toByte()
            if (adaptLen > 0) {
                pkt[idx++] = 0x00
                for (s in 0 until (adaptLen - 1)) {
                    pkt[idx++] = 0xFF.toByte()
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
                pkt[idx++] = 0x00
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
