package app.recordly.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentCompatibilityTest {

    @Test
    fun exactMatchAccepted() {
        assertTrue(SegmentCompatibility.dimensionsMatch(864, 1920, 864, 1920))
    }

    @Test
    fun swappedDimensionsRejected() {
        // A rotated encode size must never join a track declared portrait.
        assertFalse(SegmentCompatibility.dimensionsMatch(1920, 864, 864, 1920))
    }

    @Test
    fun anyMismatchRejected() {
        assertFalse(SegmentCompatibility.dimensionsMatch(1280, 720, 864, 1920))
        assertFalse(SegmentCompatibility.dimensionsMatch(864, 1280, 864, 1920))
    }

    @Test
    fun unknownExpectedSizeAccepted() {
        assertTrue(SegmentCompatibility.dimensionsMatch(864, 1920, 0, 0))
        assertTrue(SegmentCompatibility.dimensionsMatch(864, 1920, 0, 1920))
    }
}
