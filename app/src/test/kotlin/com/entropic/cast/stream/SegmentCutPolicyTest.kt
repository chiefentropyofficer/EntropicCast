package com.entropic.cast.stream

/**
 * G0 gate for the extracted [SegmentCutPolicy] (M-2 / M-3, R4-15 honest contract):
 *  - target reached + keyframe -> cut (keyframe-anchored cut window incl. its 300 ms floor);
 *  - the overtime hold engages past target + 1.2 s and is bounded;
 *  - held frames are DROPPED at the forced cut (R3-M2: they reference the old segment's
 *    GOP) — the overtime segment finalizes WITHOUT them and the anchoring IDR starts the
 *    new segment alone. The forced-cut segment's VIDEO span is bounded by
 *    target + OVERTIME_GRACE_MS + one frame; on this rare encoder-starved path that can
 *    exceed the declared EXTINF by up to the grace (the normal in-window cut stays inside
 *    the window; the segmenter's R5-6 in-window audio gate keeps the audio span at the
 *    target regardless of stalls, and R5-7 skip-advances keep A/V locked through holds);
 *  - the no-IDR bound path drops held mid-GOP frames, cuts, and keeps the next segment
 *    empty until a keyframe starts it.
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var cutFailures = 0

private fun assertC(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { cutFailures++; println("FAIL  $name  $detail") }
}

/** Mirrors the HlsStreamProducer bookkeeping driven by the policy plans. */
private class SegmentSim(val policy: SegmentCutPolicy) {
    val finalized = ArrayList<List<Int>>()
    var current = ArrayList<Int>()
    var held = ArrayList<Int>()

    fun feed(frame: Int, isKeyframe: Boolean, elapsedMs: Long) {
        when (policy.decide(isKeyframe, elapsedMs, current.size)) {
            SegmentCutPolicy.Plan.MUX -> current.add(frame)
            SegmentCutPolicy.Plan.HOLD -> held.add(frame)
            SegmentCutPolicy.Plan.CUT_THEN_MUX -> {
                finalized.add(current)
                current = arrayListOf(frame)
            }
            SegmentCutPolicy.Plan.CUT_DROP_HELD_THEN_MUX -> {
                // R3-M2: held old-GOP P-frames are DROPPED at the forced cut; the
                // anchoring IDR starts the new segment alone.
                finalized.add(current)
                current = arrayListOf(frame)
                held.clear()
            }
            SegmentCutPolicy.Plan.DROP_HELD_THEN_MUX -> {
                held.clear()
                current.add(frame)
            }
            SegmentCutPolicy.Plan.CUT_DROP_HELD_KEEP_HOLDING -> {
                held.clear()
                finalized.add(current)
                current = ArrayList()
            }
            SegmentCutPolicy.Plan.DROP_HELD_KEEP_HOLDING -> held.clear()
        }
    }
}

fun main() {
    val fps = 30
    val segTargetMs = 2_000L

    // ---- M-2: target reached + keyframe -> cut (per MUXED AU, not draw count) ----
    val p = SegmentCutPolicy(segTargetMs, holdBoundFrames = fps * 2)
    assertC("first AU of a segment always muxes (no empty cut)", p.decide(isKeyframe = true, elapsedSegMs = 0, framesInCurrentSegment = 0) == SegmentCutPolicy.Plan.MUX)
    assertC("keyframe before the cut window does not cut", p.decide(isKeyframe = true, elapsedSegMs = 1_899, framesInCurrentSegment = 60) == SegmentCutPolicy.Plan.MUX)
    assertC("keyframe in the cut window (target-100ms) cuts and anchors the new segment", p.decide(isKeyframe = true, elapsedSegMs = 1_950, framesInCurrentSegment = 60) == SegmentCutPolicy.Plan.CUT_THEN_MUX)
    assertC("P-frame in the cut window does NOT cut (segments cut on IDR only)", p.decide(isKeyframe = false, elapsedSegMs = 1_950, framesInCurrentSegment = 60) == SegmentCutPolicy.Plan.MUX)
    assertC("P-frame inside the overtime grace still muxes", p.decide(isKeyframe = false, elapsedSegMs = 3_199, framesInCurrentSegment = 90) == SegmentCutPolicy.Plan.MUX)

    // Cut-window floor: for tiny targets the window opens at 300 ms, not target-100.
    val tiny = SegmentCutPolicy(200L, holdBoundFrames = 4)
    assertC("cut window floor: 299 ms with a 200 ms target does not cut", tiny.decide(true, 299, 5) == SegmentCutPolicy.Plan.MUX)
    assertC("cut window floor: 300 ms with a 200 ms target cuts", tiny.decide(true, 300, 5) == SegmentCutPolicy.Plan.CUT_THEN_MUX)

    // ---- overtime hold bounded, no IDR within the bound ----
    val bounded = SegmentCutPolicy(segTargetMs, holdBoundFrames = 3)
    assertC("P-frame at target+1200ms engages the hold", bounded.decide(false, segTargetMs + 1_200, 60) == SegmentCutPolicy.Plan.HOLD)
    assertC("hold state is observable (sync-frame request gate)", bounded.isHolding)
    assertC("second overtime P-frame held", bounded.decide(false, segTargetMs + 1_233, 60) == SegmentCutPolicy.Plan.HOLD)
    assertC("third overtime P-frame held", bounded.decide(false, segTargetMs + 1_266, 60) == SegmentCutPolicy.Plan.HOLD)
    assertC(
        "hold bound hit without IDR: forced cut, held frames dropped, hold persists",
        bounded.decide(false, segTargetMs + 1_300, 60) == SegmentCutPolicy.Plan.CUT_DROP_HELD_KEEP_HOLDING
    )
    assertC("hold persists after the forced cut (next segment stays empty)", bounded.isHolding)
    assertC("post-forced-cut P-frames are held, not muxed into the empty segment", bounded.decide(false, segTargetMs + 1_333, 0) == SegmentCutPolicy.Plan.HOLD)
    assertC(
        "IDR after the forced cut drops orphaned held frames and anchors the empty segment",
        bounded.decide(true, segTargetMs + 1_366, 0) == SegmentCutPolicy.Plan.DROP_HELD_THEN_MUX
    )
    assertC("hold released after the anchoring IDR", !bounded.isHolding)

    // ---- R3-M2: IDR within the bound -> held frames are DROPPED at the cut ----
    val flush = SegmentCutPolicy(segTargetMs, holdBoundFrames = fps * 2)
    assertC("overtime P-frame engages the hold (IDR-in-bound scenario)", flush.decide(false, segTargetMs + 1_200, 60) == SegmentCutPolicy.Plan.HOLD)
    assertC("further overtime P-frames held", flush.decide(false, segTargetMs + 1_233, 60) == SegmentCutPolicy.Plan.HOLD)
    assertC(
        "anchoring IDR finalizes the overtime segment, drops held, and muxes as the new anchor",
        flush.decide(true, segTargetMs + 1_266, 60) == SegmentCutPolicy.Plan.CUT_DROP_HELD_THEN_MUX
    )

    // Full bookkeeping simulation: 33 ms frame cadence, IDR arrives ~1.27 s into the hold.
    val sim = SegmentSim(SegmentCutPolicy(2_000L, holdBoundFrames = 60))
    for (f in 0..100) {
        val isKey = f == 0 || f == 100
        sim.feed(f, isKey, f * 33L)
    }
    val overtimeSegment = sim.finalized.first()
    assertC(
        "R3-M2: the overtime segment finalizes WITHOUT the held frames (video span bounded at target+grace; audio bounded at target by the R5-6 in-window gate)",
        overtimeSegment == (0..96).toList(),
        "overtimeSegment=$overtimeSegment"
    )
    assertC(
        "R3-M2: the new segment starts with the anchoring IDR alone — never a non-key AU",
        sim.current == listOf(100),
        "newSegment=${sim.current}"
    )
    assertC("R3-M2: held old-GOP frames (97..99) are dropped, not flushed", sim.held.isEmpty())

    // Bound-hit bookkeeping: held frames dropped, next segment starts at a keyframe only.
    val sim2 = SegmentSim(SegmentCutPolicy(2_000L, holdBoundFrames = 2))
    for (f in 0..101) {
        val isKey = f == 0 || f == 101
        sim2.feed(f, isKey, f * 33L)
    }
    assertC(
        "bound-hit: the forced-cut segment contains only pre-hold frames",
        sim2.finalized.first() == (0..96).toList(),
        "forcedSegment=${sim2.finalized.first()}"
    )
    assertC(
        "bound-hit: mid-GOP held frames (97..100) are dropped and the new segment starts at the IDR",
        sim2.current == listOf(101),
        "newSegment=${sim2.current}"
    )

    println(if (cutFailures == 0) "SEGMENT_CUT_POLICY G0: ALL PASS" else "SEGMENT_CUT_POLICY G0: $cutFailures FAILURE(S)")
    if (cutFailures > 0) kotlin.system.exitProcess(1)
}
