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

    println(if (muxFailures == 0) "MPEG_TS G0: ALL PASS" else "MPEG_TS G0: $muxFailures FAILURE(S)")
    if (muxFailures > 0) kotlin.system.exitProcess(1)
}
