package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentSwitchTimingTest {

    @Test
    fun joinedUsRemovesPausedSpan() {
        assertEquals(3_000_000L, SegmentSwitchTiming.joinedUs(5_000_000L, 2_000L))
        assertEquals(5_000_000L, SegmentSwitchTiming.joinedUs(5_000_000L, 0L))
    }

    @Test
    fun unknownInstantStaysUnknown() {
        assertEquals(-1L, SegmentSwitchTiming.joinedUs(-1L, 0L))
        assertEquals(
            -1L,
            SegmentSwitchTiming.boundaryGapUs(-1L, 0L, 10_000_000L, 0L),
        )
        assertEquals(
            -1L,
            SegmentSwitchTiming.boundaryGapUs(10_000_000L, 0L, -1L, 0L),
        )
    }

    @Test
    fun gapIsNextFirstFrameMinusPrevLastFrame() {
        // No pauses: the gap is the plain difference of the mono instants.
        assertEquals(
            200_000L,
            SegmentSwitchTiming.boundaryGapUs(
                prevLastFrameMonoUs = 10_000_000L,
                prevPauseOffsetMs = 0L,
                nextFirstFrameMonoUs = 10_200_000L,
                nextPauseOffsetMs = 0L,
            ),
        )
    }

    @Test
    fun differingPauseOffsetsCancelOutOfTheGap() {
        // A 20 s pause sits between the segments in wall-clock mono time;
        // the joined timeline removes it, so only the active-time gap
        // between the frames remains (10.2 s - 10.0 s of active time).
        assertEquals(
            200_000L,
            SegmentSwitchTiming.boundaryGapUs(
                prevLastFrameMonoUs = 10_000_000L,
                prevPauseOffsetMs = 0L,
                nextFirstFrameMonoUs = 30_200_000L,
                nextPauseOffsetMs = 20_000L,
            ),
        )
    }

    @Test
    fun overlappedSwitchGapStaysWithinBudget() {
        // The overlapped switch: the previous frame is at most one static
        // repeat (250 ms) stale at the boundary and the next segment's
        // first frame lands shortly after the surface swap.
        val gapUs = SegmentSwitchTiming.boundaryGapUs(
            prevLastFrameMonoUs = 9_750_000L,
            prevPauseOffsetMs = 0L,
            nextFirstFrameMonoUs = 10_120_000L,
            nextPauseOffsetMs = 0L,
        )
        assertEquals(370_000L, gapUs)
        assertTrue(gapUs < SegmentSwitchTiming.BOUNDARY_GAP_BUDGET_US)
    }

    @Test
    fun sequentialSwitchDeadTimeExceedsBudget() {
        // The old sequential order (await drains, then create/configure the
        // next encoder, then bind) left ~0.95 s between the frames on the
        // emulator — beyond the verifier's 0.5 s continuity bound. This
        // pins the budget the join warns against, not a loosened threshold.
        val gapUs = SegmentSwitchTiming.boundaryGapUs(
            prevLastFrameMonoUs = 19_604_311L,
            prevPauseOffsetMs = 0L,
            nextFirstFrameMonoUs = 20_558_256L,
            nextPauseOffsetMs = 0L,
        )
        assertEquals(953_945L, gapUs)
        assertTrue(gapUs > SegmentSwitchTiming.BOUNDARY_GAP_BUDGET_US)
        assertEquals(500_000L, SegmentSwitchTiming.BOUNDARY_GAP_BUDGET_US)
    }

    @Test
    fun overlappingFramesYieldNegativeGapNotZero() {
        // If the next segment's first frame is timestamped before the
        // previous segment's last (encoder clocks disagreeing across a
        // switch), the arithmetic reports it as-is instead of clamping —
        // the join's monotonicity guard owns that repair, and hiding it
        // here would mask a real clock problem in the boundary log.
        assertEquals(
            -50_000L,
            SegmentSwitchTiming.boundaryGapUs(
                prevLastFrameMonoUs = 10_050_000L,
                prevPauseOffsetMs = 0L,
                nextFirstFrameMonoUs = 10_000_000L,
                nextPauseOffsetMs = 0L,
            ),
        )
    }
}
