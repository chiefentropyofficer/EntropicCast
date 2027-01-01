package com.entropic.cast.stream

import java.io.ByteArrayOutputStream

/**
 * G0 gate for the finalized MPEG-TS profile (1-hour declared length,
 * PID 0x1FFF null-packet CBR padding, matching DIDL and HTTP OP flags).
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var muxFailures = 0

private fun assertCheck(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { muxFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    val profile = MuxProfile.MPEG_TS
    val len = profile.declaredContentLengthBytes ?: -1L

    assertCheck("MPEG-TS declares Content-Length", profile.declareLength && len > 0L, "len=$len")
    assertCheck("MPEG-TS Content-Length is 1 hour @ 4 Mbps (1,799,999,984 B)", len == 1_799_999_984L, "len=$len")
    assertCheck("MPEG-TS Content-Length < 2^31", len < (1L shl 31), "len=$len")
    assertCheck("MPEG-TS Content-Length is multiple of 188", len % 188L == 0L, "rem=${len % 188L}")
    assertCheck("MPEG-TS serves at /stream.ts", profile.streamPath == "/stream.ts", profile.streamPath)

    val didlAttrs = profile.didlResSizeAndDurationAttrs()
    assertCheck(
        "MPEG-TS DIDL has size= and duration=1:00:00.000",
        didlAttrs.contains("size=\"$len\"") && didlAttrs.contains("duration=\"1:00:00.000\""),
        didlAttrs
    )
    assertCheck(
        "MPEG-TS DIDL and HTTP DLNA.ORG_OP match",
        profile.didlProtocolInfo().contains("DLNA.ORG_OP=${profile.dlnaOrgOp}")
    )

    // Null packet stuffing (PID 0x1FFF)
    val nullOut = ByteArrayOutputStream()
    val nullMuxer = MpegTsMuxer(nullOut, profile = profile)
    nullMuxer.writeNullPacket()
    val nullBytes = nullOut.toByteArray()
    assertCheck("Null packet is 188 bytes", nullBytes.size == 188, "got ${nullBytes.size}")
    assertCheck(
        "Null packet sync=0x47 PID=0x1FFF",
        nullBytes[0] == 0x47.toByte() && nullBytes[1] == 0x1F.toByte() && nullBytes[2] == 0xFF.toByte()
    )
    assertCheck("Null packet counter incremented", nullMuxer.nullPacketsSent == 1L)

    // CBR target bytes helper never exceeds declared length
    assertCheck(
        "targetBytesForElapsedMs is capped at declared length and multiple of 188",
        profile.targetBytesForElapsedMs(10_000_000L) == len && profile.targetBytesForElapsedMs(1_500L) % 188L == 0L
    )

    // Synthetic tail Range 206 duration probe: Andowl exact offset (1799811044, 188-aligned)
    val andowlStart = 1_799_811_044L
    val andowlOut = ByteArrayOutputStream()
    val andowlWritten = MpegTsMuxer.writeSyntheticTailRange(andowlOut, andowlStart, len - 1L)
    val andowlBytes = andowlOut.toByteArray()
    assertCheck(
        "Andowl tail 206 exact byte count (188,940 B)",
        andowlWritten == 188_940L && andowlBytes.size == 188_940,
        "written=$andowlWritten size=${andowlBytes.size}"
    )
    assertCheck(
        "Andowl tail 206 starts with 0x47 null packet and ends with PAT/PMT/Video trailer",
        andowlBytes[0] == 0x47.toByte() &&
            andowlBytes[andowlBytes.size - 188 * 3] == 0x47.toByte() &&
            andowlBytes[andowlBytes.size - 188 * 2] == 0x47.toByte() &&
            andowlBytes[andowlBytes.size - 188] == 0x47.toByte()
    )

    // Synthetic tail Range 206 duration probe: TV-KD2 exact offset (1799487840, non-188-aligned: leadPad=32)
    val jvcStart = 1_799_487_840L
    val jvcOut = ByteArrayOutputStream()
    val jvcWritten = MpegTsMuxer.writeSyntheticTailRange(jvcOut, jvcStart, len - 1L)
    val jvcBytes = jvcOut.toByteArray()
    val expectedLeadPad = ((188L - (jvcStart % 188L)) % 188L).toInt()
    assertCheck(
        "TV-KD2 tail 206 exact byte count (512,144 B) and 32B alignment pad",
        jvcWritten == 512_144L && jvcBytes.size == 512_144 && expectedLeadPad == 32,
        "written=$jvcWritten size=${jvcBytes.size} pad=$expectedLeadPad"
    )
    assertCheck(
        "TV-KD2 tail 206 has 0x47 sync byte at exact aligned offset 32 and final 3 trailer packets",
        jvcBytes[expectedLeadPad] == 0x47.toByte() &&
            jvcBytes[expectedLeadPad + 188] == 0x47.toByte() &&
            jvcBytes[jvcBytes.size - 188 * 3] == 0x47.toByte() &&
            ((jvcBytes[jvcBytes.size - 188 + 1].toInt() and 0x1F) shl 8 or (jvcBytes[jvcBytes.size - 188 + 2].toInt() and 0xFF)) == MpegTsMuxer.PID_VIDEO
    )

    // R7-H1/R7-L3: pin the avcC record byte-exactly, High-Profile extension included.
    // Reference: ffmpeg 7.x libx264 -profile:v high -pix_fmt yuv420p writes the
    // extension tail `FD F8 F8 00` (chroma 4:2:0, bit depths 0, numOfExtSPS = 0 —
    // a PLAIN FULL BYTE, no reserved bits). R6's LM-2 regression (0xE0 last byte =
    // 224 phantom ext-SPS entries) shipped green precisely because nothing pinned
    // these bytes; this block is the gap-filler.
    fun avccPayloadOf(profileIdc: Int): ByteArray? {
        val sps = byteArrayOf(0x67, profileIdc.toByte(), 0x00, 0x0D, 0x2A, 0x9E.toByte(), 0x1C) // synthetic; only [1] matters
        val pps = byteArrayOf(0x68.toByte(), 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte(), 0x22.toByte(), 0xC0.toByte())
        val init = Fmp4Muxer.buildInitSegment(width = 320, height = 240, sps = sps, pps = pps)
        val marker = "avcC".toByteArray(Charsets.US_ASCII)
        val at = init.indices.firstOrNull { i -> i + 4 <= init.size && init.copyOfRange(i, i + 4).contentEquals(marker) }
            ?: return null
        val boxSize = ((init[at - 4].toInt() and 0xFF) shl 24) or ((init[at - 3].toInt() and 0xFF) shl 16) or
            ((init[at - 2].toInt() and 0xFF) shl 8) or (init[at - 1].toInt() and 0xFF)
        return init.copyOfRange(at + 4, at - 4 + boxSize)
    }
    fun bytesMatch(hay: ByteArray, needle: ByteArray): Boolean =
        hay.indices.any { i -> i + needle.size <= hay.size && hay.copyOfRange(i, i + needle.size).contentEquals(needle) }

    val highAvcc = avccPayloadOf(100)
    assertCheck("fMP4 avcC record present for High profile", highAvcc != null)
    if (highAvcc != null) {
        val expectedHead = byteArrayOf(0x01, 100.toByte(), 0x00, 0x0D, 0xFF.toByte(), 0xE1.toByte())
        assertCheck(
            "fMP4 avcC head = 01 64 00 0D FF E1 (lengthSizeMinusOne=3, 3 reserved bits set, 1 SPS)",
            highAvcc.size >= expectedHead.size && highAvcc.copyOfRange(0, expectedHead.size).contentEquals(expectedHead),
            "head=${highAvcc.copyOfRange(0, minOf(6, highAvcc.size)).joinToString(" ") { "%02X".format(it) }}"
        )
        val ffmpegExtTail = byteArrayOf(0xFD.toByte(), 0xF8.toByte(), 0xF8.toByte(), 0x00)
        assertCheck(
            "R7-H1: High-profile avcC extension tail is FD F8 F8 00 (ffmpeg reference; numOfExtSPS is a plain byte)",
            highAvcc.size >= 4 && highAvcc.copyOfRange(highAvcc.size - 4, highAvcc.size).contentEquals(ffmpegExtTail),
            "tail=${highAvcc.copyOfRange(maxOf(0, highAvcc.size - 4), highAvcc.size).joinToString(" ") { "%02X".format(it) }}"
        )
        assertCheck(
            "R7-H1: no phantom ext-SPS count (0xE0 last byte regressed by R6-LM2 is gone)",
            highAvcc.last() == 0x00.toByte(),
            "last=%02X".format(highAvcc.last())
        )
    }
    val baseAvcc = avccPayloadOf(66) // Baseline: no chroma/bit-depth extension
    assertCheck("fMP4 avcC record present for Baseline profile", baseAvcc != null)
    if (baseAvcc != null) {
        val extTail = byteArrayOf(0xFD.toByte(), 0xF8.toByte(), 0xF8.toByte())
        assertCheck(
            "fMP4 Baseline avcC carries NO High-profile extension tail",
            !bytesMatch(baseAvcc, extTail) && baseAvcc.size == 11 + 7 + 6, // 6 fixed + 2+sps + 1 + 2+pps
            "size=${baseAvcc.size}"
        )
    }

    println(if (muxFailures == 0) "MPEG_TS G0: ALL PASS" else "MPEG_TS G0: $muxFailures FAILURE(S)")
    if (muxFailures > 0) kotlin.system.exitProcess(1)
}
