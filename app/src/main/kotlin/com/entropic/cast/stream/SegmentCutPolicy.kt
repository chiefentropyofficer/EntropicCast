package com.entropic.cast.stream

/**
 * Pure keyframe-anchored segment cut policy for the live HLS segmenter (M-2 / M-3).
 *
 * Both the live-screen capture path and the test-pattern path step this state machine
 * once per MUXED access unit — never per draw iteration — so every segment is cut at a
 * keyframe-anchored boundary, mirroring the capture path's rules:
 *  - the cut window opens slightly BEFORE the segment target (`segTargetMs - 100 ms`,
 *    minimum 300 ms); the first IDR in it finalizes the current segment and anchors the
 *    next one;
 *  - a P-frame arriving [OVERTIME_GRACE_MS] past the target engages a bounded hold: that
 *    AU and its successors are held (up to [holdBoundFrames]) while waiting for the
 *    anchoring IDR the encoder was asked for;
 *  - when the IDR arrives, the overtime segment finalizes WITHOUT the held frames and
 *    the held frames are DROPPED, then this IDR anchors the new segment (R3-M2: the held
 *    P-frames reference the OLD segment's GOP — muxing them into the new segment, in any
 *    position, produces undecodable AUs and (ahead of the anchor) starts the segment with
 *    non-key AUs. Dropping ≤ [holdBoundFrames] of mirror frames at a forced-cut boundary
 *    is the standard live-encoder behavior. R4-15/R5-6/R5-7 honest contract: a forced-cut
 *    segment's VIDEO span can reach target + OVERTIME_GRACE_MS + one frame — on this rare
 *    encoder-starved path that can exceed the playlist's declared EXTINF/TARGETDURATION by
 *    up to the grace; the normal in-window IDR cut keeps segments inside the window. The
 *    segmenter's silent-audio appender is bounded independently of the hold (writes stop
 *    at the segment target, skips advance the accumulator), so audio never inflates the
 *    span — not even during an encoder zero-output stall, where `holding` never engages);
 *  - if no IDR arrives within the bound, the held mid-GOP frames are dropped, the segment
 *    finalizes, and the hold persists so the next segment stays empty until a keyframe
 *    starts it (a segment must never begin with a non-key AU).
 *
 * Pure JVM: wall-clock time is injected by the caller, no Android imports, so the cut
 * semantics are unit-testable.
 */
class SegmentCutPolicy(
    private val segTargetMs: Long,
    private val holdBoundFrames: Int
) {

    /** What the segmenter must do with the access unit it just drained from the encoder. */
    enum class Plan {
        /** Mux the AU into the current segment. */
        MUX,

        /** Hold the AU (overtime; waiting for the IDR that anchors the next segment). */
        HOLD,

        /** Finalize the current segment, then mux this keyframe AU as the new segment's anchor. */
        CUT_THEN_MUX,

        /**
         * Finalize the current segment WITHOUT the held frames, DROP the held frames (they
         * reference the old segment's GOP and are undecodable in the new one), then mux
         * this keyframe AU as the new segment's anchor (R3-M2).
         */
        CUT_DROP_HELD_THEN_MUX,

        /** Current segment already empty (earlier forced cut): drop the orphaned held frames, mux this keyframe. */
        DROP_HELD_THEN_MUX,

        /**
         * Hold bound hit without an IDR: drop the held mid-GOP frames, finalize, and KEEP
         * holding so the next segment stays empty until a keyframe starts it.
         */
        CUT_DROP_HELD_KEEP_HOLDING,

        /** Hold bound hit with an already-empty segment: drop the held frames, keep holding. */
        DROP_HELD_KEEP_HOLDING
    }

    private var holding = false
    private var heldCount = 0

    /** True while overtime frames are being held awaiting the anchoring IDR. */
    val isHolding: Boolean
        get() = holding

    /**
     * Decides what to do with one freshly drained access unit. [elapsedSegMs] is the
     * wall-clock time since the current segment's first frame; [framesInCurrentSegment]
     * is the number of AUs already muxed into the current segment. Pure — no clocks or
     * I/O inside.
     */
    fun decide(isKeyframe: Boolean, elapsedSegMs: Long, framesInCurrentSegment: Int): Plan {
        if (holding) {
            if (isKeyframe) {
                holding = false
                heldCount = 0
                return if (framesInCurrentSegment > 0) Plan.CUT_DROP_HELD_THEN_MUX else Plan.DROP_HELD_THEN_MUX
            }
            if (heldCount < holdBoundFrames) {
                heldCount++
                return Plan.HOLD
            }
            heldCount = 0
            return if (framesInCurrentSegment > 0) Plan.CUT_DROP_HELD_KEEP_HOLDING else Plan.DROP_HELD_KEEP_HOLDING
        }
        if (framesInCurrentSegment > 0 && !isKeyframe && elapsedSegMs >= segTargetMs + OVERTIME_GRACE_MS) {
            holding = true
            heldCount = 1
            return Plan.HOLD
        }
        if (framesInCurrentSegment > 0 && isKeyframe && elapsedSegMs >= cutWindowOpenMs()) {
            return Plan.CUT_THEN_MUX
        }
        return Plan.MUX
    }

    private fun cutWindowOpenMs(): Long = (segTargetMs - CUT_WINDOW_LEAD_MS).coerceAtLeast(MIN_CUT_WINDOW_MS)

    companion object {
        /** Overtime grace before the forced-cut hold engages (matches the capture path). */
        const val OVERTIME_GRACE_MS = 1_200L

        private const val CUT_WINDOW_LEAD_MS = 100L
        private const val MIN_CUT_WINDOW_MS = 300L
    }
}
