package com.entropic.cast.stream

import java.io.ByteArrayOutputStream

/**
 * G0 gate for dual MPEG-TS profiles (EntropicCast Spec v5 Section 9).
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var muxFailures = 0

private fun assertCheck(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { muxFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // ------------------------------------------ 1. TS-SIZED declared length
    val sized = MuxProfile.TS_SIZED
    val sizedLen = sized.declaredContentLengthBytes ?: -1L
    assertCheck("TS-SIZED declares Content-Length", sized.declareLength && sizedLen > 0L, "len=$sizedLen")
    assertCheck("TS-SIZED Content-Length < 2^31", sizedLen < (1L shl 31), "len=$sizedLen")
    assertCheck("TS-SIZED Content-Length is multiple of 188", sizedLen % 188L == 0L, "rem=${sizedLen % 188L}")
    val didlAttrs = sized.didlResSizeAndDurationAttrs()
    assertCheck("TS-SIZED DIDL has size= and duration=", didlAttrs.contains("size=\"$sizedLen\"") && didlAttrs.contains("duration=\"0:01:00.000\""), didlAttrs)
    assertCheck("TS-SIZED DIDL and HTTP DLNA.ORG_OP match", sized.didlProtocolInfo().contains("DLNA.ORG_OP=${sized.dlnaOrgOp}"))

    // ------------------------------------------ 2. TS-TIMED stream timing
    val timed = MuxProfile.TS_TIMED
    assertCheck("TS-TIMED omits Content-Length", !timed.declareLength && timed.declaredContentLengthBytes == null)
    assertCheck("TS-TIMED DIDL has no size/duration", timed.didlResSizeAndDurationAttrs().isEmpty())
    assertCheck("TS-TIMED DIDL and HTTP DLNA.ORG_OP match", timed.didlProtocolInfo().contains("DLNA.ORG_OP=${timed.dlnaOrgOp}"))
    assertCheck("TS-TIMED filters codec config", timed.filterCodecConfig)
    assertCheck("TS-TIMED emits PCR on every frame", timed.pcrOnEveryFrame)
    assertCheck("TS-TIMED PTS leads PCR by 700 ms (63000 ticks)", timed.ptsLeadsPcrTicks == 63_000L)

    // Exact rational pacing: 30 frames = 1000 ms (not 990 ms)
    val due30 = timed.videoFrameDueMs(0L, 30L, 30)
    assertCheck("TS-TIMED exact rational pacing: frame 30 due at 1000 ms", due30 == 1000L, "got $due30")
    val oldDue30 = sized.videoFrameDueMs(0L, 30L, 30)
    assertCheck("TS-SIZED preserves legacy pacing: frame 30 due at 990 ms", oldDue30 == 990L, "got $oldDue30")

    // ------------------------------------------ 3. MpegTsMuxer TS-TIMED PTS/PCR
    val timedOut = ByteArrayOutputStream()
    val timedMuxer = MpegTsMuxer(timedOut, profile = timed)
    val dummyNal = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x00, 0x00)
    timedMuxer.writeAccessUnit(dummyNal, isKeyframe = false, fps = 30) // non-keyframe must still carry PCR!
    assertCheck("TS-TIMED non-keyframe video PTS starts at 63000", timedMuxer.lastVideoPtsTick == 63_000L, "got ${timedMuxer.lastVideoPtsTick}")
    assertCheck("TS-TIMED non-keyframe PCR equals 0 (PTS leads by 700 ms)", timedMuxer.lastPcrTick == 0L, "got ${timedMuxer.lastPcrTick}")
    timedMuxer.writeSilentAudioFrame()
    assertCheck("TS-TIMED audio PTS starts at 63000", timedMuxer.lastAudioPtsTick == 63_000L, "got ${timedMuxer.lastAudioPtsTick}")

    // ------------------------------------------ 4. Null packet stuffing (PID 0x1FFF)
    val nullOut = ByteArrayOutputStream()
    val nullMuxer = MpegTsMuxer(nullOut, profile = sized)
    nullMuxer.writeNullPacket()
    val nullBytes = nullOut.toByteArray()
    assertCheck("Null packet is 188 bytes", nullBytes.size == 188, "got ${nullBytes.size}")
    assertCheck("Null packet sync=0x47 PID=0x1FFF", nullBytes[0] == 0x47.toByte() && nullBytes[1] == 0x1F.toByte() && nullBytes[2] == 0xFF.toByte())
    assertCheck("Null packet counter incremented", nullMuxer.nullPacketsSent == 1L)

    // ------------------------------------------ 5. Request routing
    assertCheck("Routes /stream-sized.ts to TS-SIZED", MuxProfile.fromRequestLine("GET /stream-sized.ts HTTP/1.1").id == "TS-SIZED")
    assertCheck("Routes /stream-timed.ts to TS-TIMED", MuxProfile.fromRequestLine("GET /stream-timed.ts HTTP/1.1").id == "TS-TIMED")
    assertCheck("Routes legacy /stream.ts to TS-TIMED", MuxProfile.fromRequestLine("GET /stream.ts HTTP/1.1").id == "TS-TIMED")

    println(if (muxFailures == 0) "MUX_PROFILE G0: ALL PASS" else "MUX_PROFILE G0: $muxFailures FAILURE(S)")
    if (muxFailures > 0) kotlin.system.exitProcess(1)
}
