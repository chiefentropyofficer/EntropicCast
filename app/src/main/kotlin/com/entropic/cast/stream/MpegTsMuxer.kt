package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Pure Kotlin, zero-dependency MPEG-2 Transport Stream (MPEG-TS) packager.
 *
 * Grounded in DLNA & TV hardware requirements:
 * 1. Both Video (PID 0x100, H.264) and Audio (PID 0x101, AAC ADTS) in PMT for A/V clock sync.
 * 2. Every video access unit begins with an Access Unit Delimiter (AUD: 0x00000001 0x09 0xF0)
 *    so hardware demuxers know frame boundaries and don't stall in buffer mode.
 * 3. Interleaved silent AAC audio frames to satisfy DLNA renderer PTS clock requirements.
 *    The audio PTS advances on an exact rational accumulator - 1024 samples per frame
 *    at 44.1 kHz is 92,160,000 accumulator units per frame (PTS = accumulator / 44,100),
 *    so the 90 kHz timeline runs at precisely 100 percent of wall rate, not 69.7 percent.
 * 4. Full telemetry tracking: bytes, TS packets, video frames, audio frames, and keyframes.
 */
class MpegTsMuxer(
    private val outputStream: OutputStream,
    initialVideoPts: Long = 0L,
    /** Exact audio PTS accumulator in 90 kHz ticks x 44100; carry [currentAudioPtsF] across segments. */
    initialAudioPtsF: Long = 0L,
    initialCcVideo: Int = 0,
    initialCcAudio: Int = 0,
    val profile: MuxProfile = MuxProfile.MPEG_TS
) {

    private var continuityCounterPat = 0
    private var continuityCounterPmt = 0
    private var continuityCounterVideo = initialCcVideo
    private var continuityCounterAudio = initialCcAudio

    private var videoPtsTick = initialVideoPts + profile.ptsLeadsPcrTicks // 90 kHz clock

    /** Exact rational accumulator: += [AUDIO_PTS_STEP_F] per frame; ticks = F / 44100. */
    private var audioPtsF = initialAudioPtsF + profile.ptsLeadsPcrTicks * AUDIO_PTS_DEN

    val currentVideoPts: Long get() = videoPtsTick
    val currentAudioPts: Long get() = audioPtsF / AUDIO_PTS_DEN
    /** Exact accumulator (sub-tick), for carrying across segments without boundary drift. */
    val currentAudioPtsF: Long get() = audioPtsF
    val currentCcVideo: Int get() = continuityCounterVideo
    val currentCcAudio: Int get() = continuityCounterAudio

    var lastPcrTick: Long = initialVideoPts
        private set
    var lastVideoPtsTick: Long = videoPtsTick
        private set
    var lastAudioPtsTick: Long = audioPtsF / AUDIO_PTS_DEN
        private set

    var totalPacketsSent: Long = 0
        private set
    var nullPacketsSent: Long = 0
        private set
    var totalBytesSent: Long = 0
        private set
    var videoFramesSent: Long = 0
        private set
    var audioFramesSent: Long = 0
        private set
    var keyframesSent: Long = 0
        private set

    companion object {
        const val TS_PACKET_SIZE = 188
        const val PID_PAT = 0x0000
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x0100
        const val PID_AUDIO = 0x0101
        const val PID_NULL = 0x1FFF

        const val STREAM_TYPE_H264 = 0x1B
        const val STREAM_TYPE_AAC = 0x0F // ISO/IEC 13818-7 AAC Audio with ADTS

        // Access Unit Delimiter (AUD) NAL unit: type 9, primary_pic_type = 7 (any slice)
        val NAL_AUD = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())

        // 13-byte silent stereo 44.1kHz AAC-LC ADTS frame
        val SILENT_AAC_ADTS = byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(), 0x50.toByte(), 0x80.toByte(),
            0x01.toByte(), 0xBF.toByte(), 0xFC.toByte(),
            0x21.toByte(), 0x10.toByte(), 0x04.toByte(), 0x60.toByte(), 0x8C.toByte(), 0x1C.toByte()
        )

        // Audio pacing arithmetic (44.1 kHz, 1024-sample AAC-LC frames):
        const val AUDIO_SAMPLES_PER_FRAME = 1024L
        private const val AUDIO_RATE_HZ = 44100L

        /** Exact per-frame 90 kHz PTS increment, scaled by the sample rate: 1024 * 90000. */
        const val AUDIO_PTS_STEP_F = AUDIO_SAMPLES_PER_FRAME * 90000L

        /** Divider turning the exact accumulator into 90 kHz ticks: the sample rate. */
        const val AUDIO_PTS_DEN = AUDIO_RATE_HZ

        /**
         * Absolute wall-clock due time (ms) of audio frame [frameIndex], anchored at
         * the session start [t0Ms]: frame period is 1024/44.1 ms = 23.220 ms, i.e.
         * 43.0664 frames per second - decoupled from the 30 fps video frame count.
         */
        fun audioFrameDueMs(t0Ms: Long, frameIndex: Long): Long =
            t0Ms + (frameIndex * AUDIO_SAMPLES_PER_FRAME * 1000L) / AUDIO_RATE_HZ

        /**
         * Synthesizes a valid, byte-offset-aligned MPEG-TS tail slice for HTTP 206 duration probes
         * (e.g. Android Stagefright / NuPlayer seeking to EOF-188KB or EOF-512KB on /stream.ts).
         *
         * Emits leading 0xFF alignment pad to reach the next 188-byte TS packet boundary, then
         * PID 0x1FFF null packets, ending with PAT + PMT + a video PES/PCR packet stamped at
         * [durationSeconds] (default 3600s = 1:00:00) so demuxers compute duration in <10ms
         * without touching the live hardware encoder.
         *
         * Returns the exact number of bytes written (guaranteed == endByte - rangeStart + 1).
         */
        fun writeSyntheticTailRange(
            out: OutputStream,
            rangeStart: Long,
            endByteInclusive: Long,
            durationSeconds: Long = 3600L
        ): Long {
            if (rangeStart < 0L || endByteInclusive < rangeStart) return 0L
            val totalToWrite = endByteInclusive - rangeStart + 1L
            val leadPad = ((TS_PACKET_SIZE.toLong() - (rangeStart % TS_PACKET_SIZE.toLong())) % TS_PACKET_SIZE.toLong())
                .coerceAtMost(totalToWrite).toInt()
            var written = 0L
            if (leadPad > 0) {
                val pad = ByteArray(leadPad) { 0xFF.toByte() }
                out.write(pad)
                written += leadPad
            }
            val remaining = totalToWrite - written
            val fullPackets = (remaining / TS_PACKET_SIZE.toLong()).toInt()
            val tailRem = (remaining % TS_PACKET_SIZE.toLong()).toInt()

            val trailerBuf = ByteArrayOutputStream(TS_PACKET_SIZE * 4)
            val trailerMux = MpegTsMuxer(trailerBuf, profile = MuxProfile.MPEG_TS)
            trailerMux.writePatAndPmt()
            val finalPts = durationSeconds * 90_000L + MuxProfile.MPEG_TS.ptsLeadsPcrTicks
            // Duration-probe trailer AU, not a decodable IDR: the NAL byte 0x0C is type 12
            // (filler data) — it exists only to carry the final PCR & PTS at durationSeconds.
            trailerMux.writeAccessUnit(
                nalData = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x0C, 0xFF.toByte(), 0x80.toByte()),
                isKeyframe = true,
                fps = 30,
                explicitPtsTick = finalPts
            )
            val trailerBytes = trailerBuf.toByteArray()
            val trailerPkts = trailerBytes.size / TS_PACKET_SIZE

            val nullPkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }.apply {
                this[0] = 0x47
                this[1] = 0x1F
                this[2] = 0xFF.toByte()
                this[3] = 0x10
            }
            // Batch 32 null packets (6,016 B) per write syscall for fast <5 ms flush
            val nullChunkPkts = 32
            val nullChunk = ByteArray(TS_PACKET_SIZE * nullChunkPkts)
            for (i in 0 until nullChunkPkts) {
                System.arraycopy(nullPkt, 0, nullChunk, i * TS_PACKET_SIZE, TS_PACKET_SIZE)
            }

            if (fullPackets >= trailerPkts && trailerPkts > 0) {
                var nullsLeft = fullPackets - trailerPkts
                while (nullsLeft >= nullChunkPkts) {
                    out.write(nullChunk)
                    written += nullChunk.size
                    nullsLeft -= nullChunkPkts
                }
                while (nullsLeft > 0) {
                    out.write(nullPkt)
                    written += TS_PACKET_SIZE
                    nullsLeft--
                }
                out.write(trailerBytes)
                written += trailerBytes.size
            } else {
                var nullsLeft = fullPackets
                while (nullsLeft > 0) {
                    out.write(nullPkt)
                    written += TS_PACKET_SIZE
                    nullsLeft--
                }
            }
            if (tailRem > 0) {
                out.write(ByteArray(tailRem) { 0xFF.toByte() })
                written += tailRem
            }
            out.flush()
            return written
        }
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
        // section_syntax_indicator=1, '0', reserved=11, section_length=23 (0x017)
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

        // Stream 2: AAC Audio (PID 0x0101)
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
     * Packs an H.264 Access Unit into PES and chunks it into TS packets.
     * Always prepends Access Unit Delimiter (AUD) so decoders cleanly recognize frame boundaries.
     */
    fun writeAccessUnit(
        nalData: ByteArray,
        isKeyframe: Boolean,
        fps: Int = 30,
        explicitPtsTick: Long? = null
    ) {
        val ptsIncrement = 90000L / fps.coerceAtLeast(1)
        val pts = if (explicitPtsTick != null) {
            val monotonic = maxOf(explicitPtsTick, if (videoFramesSent > 0L) lastVideoPtsTick + 1L else explicitPtsTick)
            videoPtsTick = monotonic + ptsIncrement
            monotonic
        } else {
            val cur = videoPtsTick
            videoPtsTick += ptsIncrement
            cur
        }
        val pcrValue = (pts - profile.ptsLeadsPcrTicks).coerceAtLeast(0L)
        // ISO/IEC 13818-1 §2.4.3.4 requires a PCR at least every 100 ms (9,000 ticks @ 90 kHz);
        // this muxer deliberately re-stamps PCR every 40 ms (3,600 ticks) — stricter than spec —
        // to prevent Android 4.1 NuPlayer from seeing vMinusPcr drift on Sized MPEG-TS.
        val pcrDue = (videoFramesSent == 0L) || (pcrValue - lastPcrTick >= 3_600L)
        val includePcrOnFirst = isKeyframe || profile.pcrOnEveryFrame || pcrDue
        lastVideoPtsTick = pts
        if (includePcrOnFirst) lastPcrTick = pcrValue

        val rawAu = ByteArrayOutputStream()
        rawAu.write(NAL_AUD)
        rawAu.write(nalData)
        val auBytes = rawAu.toByteArray()

        val pesHeader = ByteArrayOutputStream()
        pesHeader.write(0x00); pesHeader.write(0x00); pesHeader.write(0x01)
        pesHeader.write(0xE0) // stream id: video 0
        pesHeader.write(0x00); pesHeader.write(0x00) // length 0 = unbounded
        pesHeader.write(0x84) // data alignment indicator
        pesHeader.write(0x80) // PTS only
        pesHeader.write(0x05) // PES header data length = 5
        writePts(pesHeader, 0x02, pts)

        val fullPes = ByteArrayOutputStream()
        fullPes.write(pesHeader.toByteArray())
        fullPes.write(auBytes)
        val pesData = fullPes.toByteArray()

        var offset = 0
        var first = true
        while (offset < pesData.size) {
            val remaining = pesData.size - offset
            val maxPayload = if (first && includePcrOnFirst) TS_PACKET_SIZE - 4 - 8 else TS_PACKET_SIZE - 4
            val chunkSize = minOf(remaining, maxPayload)
            val chunk = ByteArray(chunkSize)
            System.arraycopy(pesData, offset, chunk, 0, chunkSize)
            offset += chunkSize

            writeTsPacketVideo(
                isPayloadUnitStart = first,
                payload = chunk,
                includePcr = first && includePcrOnFirst,
                pcrValue = pcrValue,
                isKeyframe = isKeyframe
            )
            first = false
        }

        videoFramesSent++
        if (isKeyframe) keyframesSent++
    }

    /**
     * R5-7: advances the exact audio PTS accumulator by one frame WITHOUT writing
     * bytes. The capture-path segmenter uses this to cross the PTS gap a held/dropped
     * video batch leaves at a forced cut — capture video PTS is wall-anchored, so an
     * audio timeline frozen for the hold duration fell permanently behind video (the
     * R4-15 freeze regression, cumulative per hold episode). Skipping keeps A/V locked
     * while adding nothing to the published segment's span. Mirrors
     * [writeSilentAudioFrame]'s accumulator step exactly; does not touch
     * [lastAudioPtsTick] (that reflects the last frame actually WRITTEN) or the
     * audio frame counter.
     */
    fun skipSilentAudioFrame() {
        audioPtsF += AUDIO_PTS_STEP_F
    }

    /**
     * Writes a silent AAC audio frame into MPEG-TS (PID 0x0101) with synchronized PTS.
     */
    fun writeSilentAudioFrame() {
        val adts = SILENT_AAC_ADTS
        val pts = audioPtsF / AUDIO_PTS_DEN
        audioPtsF += AUDIO_PTS_STEP_F // 1024 samples * 90000 ticks/s - exact rational step
        lastAudioPtsTick = pts

        val pesHeader = ByteArrayOutputStream()
        pesHeader.write(0x00); pesHeader.write(0x00); pesHeader.write(0x01)
        pesHeader.write(0xC0) // stream id: audio 0
        val pesLen = 3 + 5 + adts.size
        pesHeader.write((pesLen shr 8) and 0xFF)
        pesHeader.write(pesLen and 0xFF)
        pesHeader.write(0x80)
        pesHeader.write(0x80) // PTS only
        pesHeader.write(0x05)
        writePts(pesHeader, 0x02, pts)

        val fullPes = ByteArrayOutputStream()
        fullPes.write(pesHeader.toByteArray())
        fullPes.write(adts)
        val pesData = fullPes.toByteArray()

        writeTsPacket(
            pid = PID_AUDIO,
            isPayloadUnitStart = true,
            payload = pesData,
            cc = continuityCounterAudio
        )
        continuityCounterAudio = (continuityCounterAudio + 1) and 0x0F
        audioFramesSent++
    }

    /** Writes one 188-byte MPEG-TS null stuffing packet (PID 0x1FFF). */
    fun writeNullPacket() {
        val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = 0x1F
        pkt[2] = 0xFF.toByte()
        pkt[3] = 0x10 // payload only, continuity counter 0
        outputStream.write(pkt)
        totalPacketsSent++
        nullPacketsSent++
        totalBytesSent += TS_PACKET_SIZE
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
                if (includePcr) flags = flags or 0x10
                if (isPayloadUnitStart && isKeyframe) flags = flags or 0x40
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
        totalPacketsSent++
        totalBytesSent += TS_PACKET_SIZE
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
        totalPacketsSent++
        totalBytesSent += TS_PACKET_SIZE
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
