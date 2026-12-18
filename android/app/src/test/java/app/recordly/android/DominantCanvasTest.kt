package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Orientation-aware capture: segments carry their own size + active
 * duration, the joined canvas is the dominant orientation by that
 * duration, and cursor samples remap from segment-local frames onto it.
 */
class DominantCanvasTest {

    private val eps = 1e-9

    private fun segment(width: Int, height: Int, durationMs: Long) =
        CaptureGeometry.SegmentCanvas(width, height, durationMs)

    @Test
    fun portraitStartThenLongLandscapeChoosesLandscapeCanvas() {
        // Portrait lead-in, then 30 s of landscape gameplay.
        val canvas = CaptureGeometry.dominantCanvas(
            listOf(
                segment(864, 1920, 2_000),
                segment(1920, 864, 30_000),
            ),
        )
        assertEquals(1920 to 864, canvas)
    }

    @Test
    fun mostlyPortraitKeepsPortraitCanvas() {
        // The verify-rotation shape: a brief landscape detour between two
        // longer portrait stretches (its letterboxed expectations hold).
        val canvas = CaptureGeometry.dominantCanvas(
            listOf(
                segment(864, 1920, 5_000),
                segment(1920, 864, 4_000),
                segment(864, 1920, 4_000),
            ),
        )
        assertEquals(864 to 1920, canvas)
    }

    @Test
    fun durationsAccumulateAcrossSegmentsOfTheSameCanvas() {
        val canvas = CaptureGeometry.dominantCanvas(
            listOf(
                segment(864, 1920, 3_000),
                segment(1920, 864, 5_000),
                segment(1920, 864, 5_000),
                segment(864, 1920, 3_000),
            ),
        )
        assertEquals(1920 to 864, canvas)
    }

    @Test
    fun tieKeepsEarliestCanvas() {
        assertEquals(
            864 to 1920,
            CaptureGeometry.dominantCanvas(
                listOf(segment(864, 1920, 5_000), segment(1920, 864, 5_000)),
            ),
        )
        assertEquals(
            1920 to 864,
            CaptureGeometry.dominantCanvas(
                listOf(segment(1920, 864, 5_000), segment(864, 1920, 5_000)),
            ),
        )
    }

    @Test
    fun singleOrientationTakeKeepsItsCanvas() {
        assertEquals(
            864 to 1920,
            CaptureGeometry.dominantCanvas(listOf(segment(864, 1920, 8_000))),
        )
    }

    @Test
    fun noUsableSegmentsHasNoCanvas() {
        assertNull(CaptureGeometry.dominantCanvas(emptyList()))
        assertNull(CaptureGeometry.dominantCanvas(listOf(segment(0, 0, 5_000))))
    }

    @Test
    fun landscapeSegmentRemapsIntoPortraitCanvasLetterboxBand() {
        // Segment-local landscape tap (full 1:1 frame) fitted into the
        // portrait canvas: width identity, height band 0.39875..0.60125.
        val mapped = CaptureGeometry.remapNormalized(
            cx = 0.9, cy = 0.8, targetWidth = 0.2, targetHeight = 0.25,
            sourceWidth = 1920, sourceHeight = 864,
            canvasWidth = 864, canvasHeight = 1920,
        )
        assertEquals(0.9, mapped.cx, eps)
        assertEquals(0.39875 + 0.8 * 0.2025, mapped.cy, eps)
        assertEquals(0.2, mapped.targetWidth, eps)
        assertEquals(0.25 * 0.2025, mapped.targetHeight, eps)
    }

    @Test
    fun portraitSegmentRemapsIntoLandscapeCanvasPillarboxBand() {
        // Portrait lead-in tap inside a landscape gameplay take: height
        // identity, width band 0.39875..0.60125 (pillarboxed intro).
        val mapped = CaptureGeometry.remapNormalized(
            cx = 0.25, cy = 0.75, targetWidth = 0.2, targetHeight = 0.25,
            sourceWidth = 864, sourceHeight = 1920,
            canvasWidth = 1920, canvasHeight = 864,
        )
        assertEquals(0.39875 + 0.25 * 0.2025, mapped.cx, eps)
        assertEquals(0.75, mapped.cy, eps)
        assertEquals(0.2 * 0.2025, mapped.targetWidth, eps)
        assertEquals(0.25, mapped.targetHeight, eps)
    }

    @Test
    fun dominantSegmentRemapIsIdentity() {
        val mapped = CaptureGeometry.remapNormalized(
            cx = 0.31, cy = 0.62, targetWidth = 0.1, targetHeight = 0.2,
            sourceWidth = 1920, sourceHeight = 864,
            canvasWidth = 1920, canvasHeight = 864,
        )
        assertEquals(0.31, mapped.cx, eps)
        assertEquals(0.62, mapped.cy, eps)
        assertEquals(0.1, mapped.targetWidth, eps)
        assertEquals(0.2, mapped.targetHeight, eps)
    }

    private fun cameraPart(width: Int, height: Int, hint: Int, durationMs: Long) =
        CaptureGeometry.CameraSegmentCanvas(width, height, hint, durationMs)

    @Test
    fun dominantCameraCanvasFollowsLongestDurationNotFirstPart() {
        // Portrait-hint lead-in, then a long landscape stretch: the joined
        // webcam track takes the landscape canvas + its hint, and the
        // minority part is fitted onto it at join time.
        val dominant = CaptureGeometry.dominantCameraCanvas(
            listOf(
                cameraPart(1280, 720, 90, 2_000),
                cameraPart(1280, 720, 0, 30_000),
            ),
        )
        assertEquals(CaptureGeometry.DominantCameraCanvas(1280, 720, 0), dominant)
    }

    @Test
    fun dominantCameraCanvasGroupsBySizeAndHintTogether() {
        // Same raw size, different hints are different canvases: the hint
        // carried by the longer total duration wins.
        val dominant = CaptureGeometry.dominantCameraCanvas(
            listOf(
                cameraPart(1280, 720, 90, 5_000),
                cameraPart(1280, 720, 0, 4_000),
                cameraPart(1280, 720, 90, 4_000),
            ),
        )
        assertEquals(90, dominant?.orientationHintDegrees)
    }

    @Test
    fun dominantCameraCanvasTieKeepsEarliestAndEmptyIsNull() {
        val dominant = CaptureGeometry.dominantCameraCanvas(
            listOf(
                cameraPart(1280, 720, 90, 5_000),
                cameraPart(720, 1280, 0, 5_000),
            ),
        )
        assertEquals(CaptureGeometry.DominantCameraCanvas(1280, 720, 90), dominant)
        assertEquals(null, CaptureGeometry.dominantCameraCanvas(emptyList()))
        assertEquals(
            null,
            CaptureGeometry.dominantCameraCanvas(listOf(cameraPart(0, 0, 0, 5_000))),
        )
    }

    @Test
    fun segmentIndexForTimeAssignsSamplesToTheirSegment() {
        val starts = listOf(0L, 5_000L, 12_000L)
        val ends = listOf(4_800L, 11_000L, 15_000L)
        assertEquals(0, CaptureGeometry.segmentIndexForTime(-100, starts, ends))
        assertEquals(0, CaptureGeometry.segmentIndexForTime(0, starts, ends))
        assertEquals(0, CaptureGeometry.segmentIndexForTime(4_799, starts, ends))
        // Inside the rotation-transition gap: the following segment's frame.
        assertEquals(1, CaptureGeometry.segmentIndexForTime(4_900, starts, ends))
        assertEquals(1, CaptureGeometry.segmentIndexForTime(5_000, starts, ends))
        assertEquals(2, CaptureGeometry.segmentIndexForTime(14_999, starts, ends))
        assertEquals(2, CaptureGeometry.segmentIndexForTime(99_999, starts, ends))
        assertEquals(-1, CaptureGeometry.segmentIndexForTime(0, emptyList(), emptyList()))
    }
}
