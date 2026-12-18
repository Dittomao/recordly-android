package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Join hold-fill for a fresh encoder whose first frames landed far apart
 * (the take-start shape): fills step at the encoder's 250 ms static-repeat
 * cadence and are emitted only when the immediately preceding frame is a
 * keyframe, so the held picture is never stale relative to newer frames.
 * Rotation boundaries are deliberately not filled here — their continuity
 * comes from the capture-side switch, not from replaying held pictures.
 */
class VideoHoldFillTest {

    private val repeatUs = 250_000L

    private fun fills(lastUs: Long, nextUs: Long, lastWasKeyframe: Boolean) =
        VideoHoldFill.fillTimestampsUs(
            lastVideoPtsUs = lastUs,
            nextVideoPtsUs = nextUs,
            repeatUs = repeatUs,
            lastWasKeyframe = lastWasKeyframe,
        )

    @Test
    fun noFillWhenGapWithinOneRepeatInterval() {
        assertTrue(fills(0L, 250_000L, lastWasKeyframe = true).isEmpty())
        assertTrue(fills(0L, 16_667L, lastWasKeyframe = true).isEmpty())
        assertTrue(fills(1_000_000L, 1_100_000L, lastWasKeyframe = true).isEmpty())
    }

    @Test
    fun takeStartHoleFillsAfterKeyframeBeforePFrame() {
        // The observed first-frame shape: IDR at 0, next (P) frame 631 ms
        // later because the fresh encoder's first frames landed far apart.
        assertEquals(
            listOf(250_000L, 500_000L),
            fills(0L, 631_000L, lastWasKeyframe = true),
        )
    }

    @Test
    fun boundaryHoleAfterPFrameIsNotFilled() {
        // A rotation boundary whose previous segment ended on a P-frame:
        // replaying any held (older or delta) picture would jump back in
        // time or corrupt references, so the join leaves the hole to the
        // capture-side switch instead of masking it.
        assertTrue(fills(10_000_000L, 10_950_000L, lastWasKeyframe = false).isEmpty())
        assertTrue(fills(0L, 900_000L, lastWasKeyframe = false).isEmpty())
    }

    @Test
    fun unknownLastTimestampNeverFills() {
        assertTrue(fills(-1L, 900_000L, lastWasKeyframe = true).isEmpty())
    }

    @Test
    fun fillsStayStrictlyBetweenTheTwoSamples() {
        val result = fills(1_000_000L, 2_020_300L, lastWasKeyframe = true)
        assertEquals(
            listOf(1_250_000L, 1_500_000L, 1_750_000L, 2_000_000L),
            result,
        )
        assertTrue(result.all { it > 1_000_000L && it < 2_020_300L })
    }
}
