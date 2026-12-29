package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLogEntry

/**
 * G0 gate for DLNA audio pacing - pure arithmetic, no sockets, no Android.
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 *
 * Conservation ledger (44.1 kHz, 1024-sample AAC-LC frames):
 *  - Required emission rate: 44100/1024 = 43.0664 frames/s (23.220 ms per frame)
 *  - Exact 90 kHz PTS step: 1024*90000/44100 = 2089.796 ticks (accumulator keeps
 *    it exact; the old integer 2090 step advanced only 69.7% of wall rate)
 *  - Spec 6.3: a 10 s fake-clock run emits 430-431 frames and
 *    PTS(k) == floor(k * 92160000 / 44100) exactly.
 */

private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

fun main() {
    // ------------------------------------------ 1. Exact PTS sequence, k = 0..430
    val sink = java.io.ByteArrayOutputStream()
    val muxer = MpegTsMuxer(sink)
    var ptsExact = true
    for (k in 0..430) {
        val expected = k * MpegTsMuxer.AUDIO_PTS_STEP_F / MpegTsMuxer.AUDIO_PTS_DEN
        if (muxer.currentAudioPts != expected) { ptsExact = false; break }
        muxer.writeSilentAudioFrame()
    }
    check("PTS(k) = floor(k*92160000/44100) exactly for k=0..430", ptsExact)
    check("431 audio frames written", muxer.audioFramesSent == 431L, "got ${muxer.audioFramesSent}")
    check("Exact accumulator after 431 frames",
        muxer.currentAudioPtsF == 431L * MpegTsMuxer.AUDIO_PTS_STEP_F)
    check("Each audio frame packs into exactly one 188B TS packet",
        sink.size() == 431 * 188, "got ${sink.size()}")

    // Leading steps sanity: 0, 2089, 4179, 6269, 8359 (2089.796 per frame, floored)
    val m = MpegTsMuxer(java.io.ByteArrayOutputStream())
    val lead = ArrayList<Long>()
    repeat(5) { lead.add(m.currentAudioPts); m.writeSilentAudioFrame() }
    check("First PTS values 0/2089/4179/6269/8359",
        lead == listOf(0L, 2089L, 4179L, 6269L, 8359L), "got $lead")

    // ------------------------------------------ 2. 10 s fake clock at 1 ms resolution
    // Production rule: emit every frame whose absolute due time has passed.
    var n = 0L
    for (now in 0 until 10_000) {
        while (MpegTsMuxer.audioFrameDueMs(0L, n) <= now) n++
    }
    check("10 s window schedules 430-431 audio frames", n in 430..431, "got $n")

    // 2 s segment window (HLS): 86-87 frames instead of the old fixed 60
    var n2 = 0L
    for (now in 0 until 2_000) {
        while (MpegTsMuxer.audioFrameDueMs(0L, n2) <= now) n2++
    }
    check("2 s segment window schedules 86-87 audio frames", n2 in 86..87, "got $n2")

    // ------------------------------------------ 3. Rate conservation over 10 minutes
    // 600 s -> 600*44100/1024 = 25,839.8 frames due; PTS span stays within one frame
    // of the 90 kHz wall timeline (floor truncation only, no drift term).
    val tenMinFrames = 600L * MpegTsMuxer.AUDIO_PTS_DEN / MpegTsMuxer.AUDIO_SAMPLES_PER_FRAME
    val ptsSpan = tenMinFrames * MpegTsMuxer.AUDIO_PTS_STEP_F / MpegTsMuxer.AUDIO_PTS_DEN
    val wallTicks = 600L * 90000L
    check("10 min PTS span within one frame period (23.22 ms) of wall clock",
        wallTicks - ptsSpan < MpegTsMuxer.AUDIO_PTS_STEP_F / MpegTsMuxer.AUDIO_PTS_DEN,
        "span=$ptsSpan wall=$wallTicks")

    // ------------------------------------------ 4. Cross-segment carry, sub-tick exact
    val a = MpegTsMuxer(java.io.ByteArrayOutputStream())
    repeat(60) { a.writeSilentAudioFrame() } // ~1.39 s of AAC frames (44.1 kHz)
    val b = MpegTsMuxer(java.io.ByteArrayOutputStream(), initialAudioPtsF = a.currentAudioPtsF)
    b.writeSilentAudioFrame() // first frame of the next segment
    val expected61 = 61L * MpegTsMuxer.AUDIO_PTS_STEP_F / MpegTsMuxer.AUDIO_PTS_DEN
    check("Segment-boundary carry keeps PTS(61) exact (no drift at the cut)",
        b.currentAudioPts == expected61, "got ${b.currentAudioPts} want $expected61")

    // ------------------------------------------ 5. Due times strictly increasing
    var dueMono = true
    var prevDue = -1L
    for (k in 0 until 90_000) { // ~35 minutes of frames
        val d = MpegTsMuxer.audioFrameDueMs(1_000_000L, k.toLong())
        if (d <= prevDue) { dueMono = false; break }
        prevDue = d
    }
    check("Due times strictly increasing over a 35-minute horizon", dueMono)

    // ------------------------------------------ 6. Regression guard vs the old defect
    // Old code: 30 frames/s x 2090 ticks = 62,700 ticks/s (69.7% of wall rate).
    // New rate must be 90,000 ticks/s to within one frame per second.
    val oneSecFrames = MpegTsMuxer.AUDIO_PTS_DEN / MpegTsMuxer.AUDIO_SAMPLES_PER_FRAME // 43
    val oneSecTicks = oneSecFrames * MpegTsMuxer.AUDIO_PTS_STEP_F / MpegTsMuxer.AUDIO_PTS_DEN
    check("Audio timeline advances at ~90,000 ticks per wall second (not 62,700)",
        oneSecTicks in 89_790..90_000, "got $oneSecTicks")

    println(if (failures == 0) "PACING G0: ALL PASS" else "PACING G0: $failures FAILURE(S)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
