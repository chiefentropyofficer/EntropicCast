package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure-Kotlin ISO/IEC 14496-12 + 14496-15 fragmented MP4 (fMP4) muxer for low-latency
 * HTML5 Media Source Extensions (MSE) streaming over WebSocket.
 *
 * Emits:
 *  - Initialization segment: `ftyp` + `moov` (`mvhd`, `trak` [`tkhd`, `mdia`/`avc1`/`avcC`], `mvex`/`trex`)
 *  - Single-frame media fragments: `moof` (`mfhd`, `traf` [`tfhd`, `tfdt` v1, `trun`]) + `mdat`
 *
 * Verified against Chromium MP4StreamParser (including Tizen 4.0 Chromium M56+), Safari, and Firefox.
 */
object Fmp4Muxer {

    const val TIMESCALE = 90_000

    /**
     * Enforces ISO BMFF / W3C MSE timeline conservation across single-frame fragments:
     * `tfdt[k+1] == tfdt[k] + dur[k]` with `dur[k] >= 1` for EVERY input PTS sequence
     * (including jitter, duplicate/regressing timestamps, GC pauses, and static screens).
     */
    class ContiguousTimeline(
        fps: Int,
        private val maxDurationTicks: Int = TIMESCALE / 2
    ) {
        val defaultFrameTicks: Int = (TIMESCALE / fps.coerceIn(1, 120)).coerceAtLeast(1)
        private val minDurationTicks: Int = (defaultFrameTicks / 2).coerceAtLeast(1)
        private val clampedMaxTicks: Int = maxDurationTicks.coerceAtLeast(defaultFrameTicks)

        private var cursorTicks: Long = 0L
        private var firstPtsUs: Long = -1L
        private var lastRealTicks: Long = 0L
        private var emittedCount: Long = 0L

        data class SampleTiming(val decodeTimeTicks: Long, val durationTicks: Int)

        fun next(presentationTimeUs: Long, useWallPts: Boolean): SampleTiming {
            val tfdt = cursorTicks
            val dur = if (!useWallPts) {
                defaultFrameTicks
            } else if (emittedCount == 0L) {
                firstPtsUs = presentationTimeUs
                lastRealTicks = 0L
                defaultFrameTicks
            } else {
                val relUs = (presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                val realTicks = (relUs * TIMESCALE.toLong()) / 1_000_000L
                val deltaTicks = (realTicks - lastRealTicks).coerceAtLeast(0L)
                if (realTicks > lastRealTicks) lastRealTicks = realTicks
                deltaTicks.coerceIn(minDurationTicks.toLong(), clampedMaxTicks.toLong()).toInt()
            }
            cursorTicks = tfdt + dur.toLong()
            emittedCount++
            return SampleTiming(decodeTimeTicks = tfdt, durationTicks = dur)
        }
    }

    /** Computes RFC 6381 MSE codec string from raw SPS NAL bytes (e.g. "avc1.640028"). */
    fun codecStringFromSps(sps: ByteArray): String {
        if (sps.size < 4) return "avc1.640028"
        val profile = sps[1].toInt() and 0xFF
        val compat = sps[2].toInt() and 0xFF
        val level = sps[3].toInt() and 0xFF
        return "avc1.%02X%02X%02X".format(Locale.US, profile, compat, level)
    }

    /**
     * Extracts raw SPS (NAL type 7) and PPS (NAL type 8) from an Annex-B buffer (CSD or IDR).
     */
    fun extractSpsPps(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in AirPlayPacketFramer.splitAnnexBNals(annexB)) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                7 -> sps = nal
                8 -> pps = nal
            }
        }
        return sps to pps
    }

    /**
     * Converts an Annex-B H.264 access unit into 4-byte length-prefixed AVCC sample bytes
     * suitable for an `avc1` `mdat` sample (strips SPS=7, PPS=8, AUD=9 which live in `avcC`).
     */
    fun annexBToAvccSample(annexB: ByteArray): ByteArray {
        val nals = AirPlayPacketFramer.splitAnnexBNals(annexB)
        if (nals.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream(annexB.size + 16)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            // Strict avc1 MSE parsers expect SPS/PPS only in avcC (not in-band inside mdat)
            if (nalType == 7 || nalType == 8 || nalType == 9) continue
            writeU32(out, nal.size)
            out.write(nal)
        }
        return out.toByteArray()
    }

    /**
     * Builds the ISO BMFF initialization segment (`ftyp` + `moov`) for an H.264 track.
     */
    fun buildInitSegment(
        width: Int,
        height: Int,
        sps: ByteArray,
        pps: ByteArray,
        timescale: Int = TIMESCALE,
        defaultFps: Int = 30
    ): ByteArray {
        val ftyp = buildFtyp()
        val mvhd = buildMvhd(timescale)
        val trak = buildTrak(width, height, sps, pps, timescale)
        val mvex = buildMvex((timescale / defaultFps.coerceIn(1, 120)).coerceAtLeast(1))
        val moov = box("moov", concat(mvhd, trak, mvex))
        return concat(ftyp, moov)
    }

    /**
     * Builds one self-contained low-latency single-frame fMP4 media fragment (`moof` + `mdat`).
     */
    fun buildMediaFragment(
        seqNumber: Int,
        decodeTimeTicks: Long,
        sampleDurationTicks: Int,
        avccSampleBytes: ByteArray,
        isKeyframe: Boolean
    ): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0, u32Bytes(seqNumber))
        // 0x020000 = default-base-is-moof (mandatory for MSE fragments)
        val tfhd = fullBox("tfhd", 0, 0x020000, u32Bytes(1))
        // tfdt version 1 (64-bit baseMediaDecodeTime)
        val tfdt = fullBox("tfdt", 1, 0, u64Bytes(decodeTimeTicks.coerceAtLeast(0L)))

        // trun flags: 0x000001 (data-offset) | 0x000100 (sample-duration) | 0x000200 (sample-size) | 0x000400 (sample-flags)
        val trunSize = 12 + 4 + 4 + 4 + 4 + 4 // 32 bytes
        val trafSize = 8 + tfhd.size + tfdt.size + trunSize
        val moofSize = 8 + mfhd.size + trafSize
        val dataOffset = moofSize + 8 // start of payload bytes inside mdat

        val sampleFlags = if (isKeyframe) 0x02000000 else 0x01010000
        val trunBody = ByteArrayOutputStream(20).apply {
            writeU32(this, 1)                                     // sample_count = 1
            writeU32(this, dataOffset)                            // data_offset from moof start
            writeU32(this, sampleDurationTicks.coerceAtLeast(1))  // sample_duration
            writeU32(this, avccSampleBytes.size)                  // sample_size
            writeU32(this, sampleFlags)                           // sample_flags
        }.toByteArray()
        val trun = fullBox("trun", 0, 0x000701, trunBody)
        val traf = box("traf", concat(tfhd, tfdt, trun))
        val moof = box("moof", concat(mfhd, traf))
        val mdat = box("mdat", avccSampleBytes)
        return concat(moof, mdat)
    }

    private fun buildFtyp(): ByteArray {
        val body = ByteArrayOutputStream(24).apply {
            writeAscii(this, "isom")
            writeU32(this, 0x00000200)
            writeAscii(this, "isom")
            writeAscii(this, "iso6")
            writeAscii(this, "avc1")
            writeAscii(this, "mp41")
        }.toByteArray()
        return box("ftyp", body)
    }

    private fun buildMvhd(timescale: Int): ByteArray {
        val body = ByteArrayOutputStream(96).apply {
            writeU32(this, 0)          // creation_time
            writeU32(this, 0)          // modification_time
            writeU32(this, timescale)  // timescale
            writeU32(this, 0)          // duration (0 = live fragmented)
            writeU32(this, 0x00010000) // rate = 1.0
            writeU16(this, 0x0100)     // volume = 1.0
            writeZeros(this, 10)       // reserved
            writeIdentityMatrix(this)  // 36 bytes
            writeZeros(this, 24)       // pre_defined
            writeU32(this, 2)          // next_track_ID
        }.toByteArray()
        return fullBox("mvhd", 0, 0, body)
    }

    private fun buildTrak(
        width: Int,
        height: Int,
        sps: ByteArray,
        pps: ByteArray,
        timescale: Int
    ): ByteArray {
        val tkhdBody = ByteArrayOutputStream(80).apply {
            writeU32(this, 0)             // creation_time
            writeU32(this, 0)             // modification_time
            writeU32(this, 1)             // track_ID
            writeU32(this, 0)             // reserved
            writeU32(this, 0)             // duration
            writeZeros(this, 8)           // reserved
            writeU16(this, 0)             // layer
            writeU16(this, 0)             // alternate_group
            writeU16(this, 0)             // volume (video = 0)
            writeU16(this, 0)             // reserved
            writeIdentityMatrix(this)     // 36 bytes
            writeU32(this, width shl 16)  // 16.16 fixed-point width
            writeU32(this, height shl 16) // 16.16 fixed-point height
        }.toByteArray()
        val tkhd = fullBox("tkhd", 0, 0x000003, tkhdBody)

        val mdhdBody = ByteArrayOutputStream(20).apply {
            writeU32(this, 0)         // creation_time
            writeU32(this, 0)         // modification_time
            writeU32(this, timescale) // timescale
            writeU32(this, 0)         // duration
            writeU16(this, 0x55C4)    // language = "und"
            writeU16(this, 0)         // pre_defined
        }.toByteArray()
        val mdhd = fullBox("mdhd", 0, 0, mdhdBody)

        val hdlrBody = ByteArrayOutputStream(36).apply {
            writeU32(this, 0)
            writeAscii(this, "vide")
            writeZeros(this, 12)
            write("VideoHandler\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val hdlr = fullBox("hdlr", 0, 0, hdlrBody)

        val vmhd = fullBox("vmhd", 0, 1, ByteArray(8))
        val urlBox = fullBox("url ", 0, 1, ByteArray(0))
        val dref = fullBox("dref", 0, 0, concat(u32Bytes(1), urlBox))
        val dinf = box("dinf", dref)

        val avcC = box("avcC", buildAvcCPayload(sps, pps))
        val avc1Body = ByteArrayOutputStream(78 + avcC.size).apply {
            writeZeros(this, 6)        // reserved
            writeU16(this, 1)          // data_reference_index
            writeZeros(this, 16)       // pre_defined + reserved
            writeU16(this, width)      // width
            writeU16(this, height)     // height
            writeU32(this, 0x00480000) // horizresolution = 72 dpi
            writeU32(this, 0x00480000) // vertresolution = 72 dpi
            writeU32(this, 0)          // reserved
            writeU16(this, 1)          // frame_count
            writeZeros(this, 32)       // compressorname
            writeU16(this, 0x0018)     // depth = 24
            writeU16(this, 0xFFFF)     // pre_defined = -1
            write(avcC)
        }.toByteArray()
        val avc1 = box("avc1", avc1Body)
        val stsd = fullBox("stsd", 0, 0, concat(u32Bytes(1), avc1))
        val stts = fullBox("stts", 0, 0, u32Bytes(0))
        val stsc = fullBox("stsc", 0, 0, u32Bytes(0))
        val stsz = fullBox("stsz", 0, 0, ByteArray(8))
        val stco = fullBox("stco", 0, 0, u32Bytes(0))
        val stbl = box("stbl", concat(stsd, stts, stsc, stsz, stco))
        val minf = box("minf", concat(vmhd, dinf, stbl))
        val mdia = box("mdia", concat(mdhd, hdlr, minf))
        return box("trak", concat(tkhd, mdia))
    }

    private fun buildMvex(defaultSampleDuration: Int): ByteArray {
        val trexBody = ByteArrayOutputStream(20).apply {
            writeU32(this, 1)                     // track_ID
            writeU32(this, 1)                     // default_sample_description_index
            writeU32(this, defaultSampleDuration) // default_sample_duration
            writeU32(this, 0)                     // default_sample_size
            writeU32(this, 0x01010000)            // default_sample_flags (non-sync)
        }.toByteArray()
        val trex = fullBox("trex", 0, 0, trexBody)
        return box("mvex", trex)
    }

    private fun buildAvcCPayload(sps: ByteArray, pps: ByteArray): ByteArray {
        val base = AirPlayPacketFramer.buildAvcC(sps, pps)
        if (base.isEmpty() || sps.size < 4) return base
        val profile = sps[1].toInt() and 0xFF
        // ISO/IEC 14496-15 §5.3.3.1.2 High Profile chroma/bit-depth extension (4:2:0 8-bit)
        if (profile == 100 || profile == 110 || profile == 122 || profile == 144) {
            // R7-H1: the extension tail is chroma_format (0xFD = 4:2:0),
            // bit_depth_luma_minus8 (0xF8 = 0), bit_depth_chroma_minus8 (0xF8 = 0),
            // then numOfSequenceParameterSetExt as a PLAIN FULL BYTE COUNT — 0x00,
            // byte-identical to ffmpeg's muxer for High/yuv420p (verified against a
            // libx264 reference). R6's LM-2 misread the final byte as carrying 5
            // reserved bits and wrote 0xE0, declaring 224 phantom ext-SPS entries
            // that a strict spec-conformant parser walks past the end of the record.
            // (Reference muxers extend the same tail for a wider High-family profile
            // list — 244/44/83/86/118/128/… — Android encoders emit profile 100 for
            // High, which this gate covers.)
            val ext = byteArrayOf(0xFD.toByte(), 0xF8.toByte(), 0xF8.toByte(), 0x00)
            return concat(base, ext)
        }
        return base
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArray(total)
        putU32(out, 0, total)
        for (i in 0 until 4) out[4 + i] = type[i].code.toByte()
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
        val total = 12 + payload.size
        val out = ByteArray(total)
        putU32(out, 0, total)
        for (i in 0 until 4) out[4 + i] = type[i].code.toByte()
        out[8] = (version and 0xFF).toByte()
        out[9] = ((flags shr 16) and 0xFF).toByte()
        out[10] = ((flags shr 8) and 0xFF).toByte()
        out[11] = (flags and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 12, payload.size)
        return out
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun u32Bytes(v: Int): ByteArray = ByteArray(4).also { putU32(it, 0, v) }

    private fun u64Bytes(v: Long): ByteArray = byteArrayOf(
        ((v ushr 56) and 0xFF).toByte(),
        ((v ushr 48) and 0xFF).toByte(),
        ((v ushr 40) and 0xFF).toByte(),
        ((v ushr 32) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    private fun putU32(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 3] = (v and 0xFF).toByte()
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeAscii(out: ByteArrayOutputStream, s: String) {
        for (i in 0 until s.length) out.write(s[i].code and 0xFF)
    }

    private fun writeZeros(out: ByteArrayOutputStream, count: Int) {
        repeat(count) { out.write(0) }
    }

    private fun writeIdentityMatrix(out: ByteArrayOutputStream) {
        writeU32(out, 0x00010000); writeU32(out, 0); writeU32(out, 0)
        writeU32(out, 0); writeU32(out, 0x00010000); writeU32(out, 0)
        writeU32(out, 0); writeU32(out, 0); writeU32(out, 0x40000000)
    }
}
