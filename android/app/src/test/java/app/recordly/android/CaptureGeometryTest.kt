package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rotation behaviour of tap normalization against a locked capture frame.
 * Locked take: 1080x2400 portrait (aspect 0.45). Rotating the device swaps
 * the *current* display size to 2400x1080; 180° keeps the portrait size.
 */
class CaptureGeometryTest {

    private val eps = 1e-9

    @Test
    fun rotation0_identityFit() {
        val fit = CaptureGeometry.fit(1080, 2400, 1080, 2400)
        assertEquals(0.0, fit.offsetX, eps)
        assertEquals(0.0, fit.offsetY, eps)
        assertEquals(1.0, fit.scaleX, eps)
        assertEquals(1.0, fit.scaleY, eps)

        val mapped = CaptureGeometry.mapPoint(270.0, 600.0, 200, 100, 1080, 2400, 1080, 2400)
        assertEquals(0.25, mapped.cx, eps)
        assertEquals(0.25, mapped.cy, eps)
        assertEquals(200.0 / 1080, mapped.targetWidth, eps)
        assertEquals(100.0 / 2400, mapped.targetHeight, eps)
    }

    @Test
    fun rotation180_identityFit_sameDimensions() {
        // 180° keeps the portrait dimensions, and both accessibility bounds
        // and the mirrored video live in the current logical space, so the
        // fit against the locked frame is still the identity.
        val fit = CaptureGeometry.fit(1080, 2400, 1080, 2400)
        assertEquals(1.0, fit.scaleX, eps)
        assertEquals(1.0, fit.scaleY, eps)

        val mapped = CaptureGeometry.mapPoint(810.0, 1800.0, 108, 240, 1080, 2400, 1080, 2400)
        assertEquals(0.75, mapped.cx, eps)
        assertEquals(0.75, mapped.cy, eps)
    }

    @Test
    fun rotation90_landscapeLetterboxedIntoPortraitTake() {
        // Current 2400x1080 (aspect 2.222) fitted into locked 1080x2400
        // (aspect 0.45): fills the width, occupies 0.45/2.222 = 0.2025 of
        // the height, centred -> top offset (1 - 0.2025) / 2 = 0.39875.
        val fit = CaptureGeometry.fit(2400, 1080, 1080, 2400)
        assertEquals(0.0, fit.offsetX, eps)
        assertEquals(0.39875, fit.offsetY, eps)
        assertEquals(1.0, fit.scaleX, eps)
        assertEquals(0.2025, fit.scaleY, eps)

        // Screen centre maps to frame centre in every orientation.
        val centre = CaptureGeometry.mapPoint(1200.0, 540.0, 480, 270, 2400, 1080, 1080, 2400)
        assertEquals(0.5, centre.cx, eps)
        assertEquals(0.5, centre.cy, eps)
        assertEquals(0.2, centre.targetWidth, eps)
        assertEquals(0.25 * 0.2025, centre.targetHeight, eps)

        // Corners land on the letterbox edges, inside [0, 1] — never clamped
        // to the frame edge the way renormalizing against 1080x2400 did.
        val topRight = CaptureGeometry.mapPoint(2400.0, 0.0, 0, 0, 2400, 1080, 1080, 2400)
        assertEquals(1.0, topRight.cx, eps)
        assertEquals(0.39875, topRight.cy, eps)

        val bottomLeft = CaptureGeometry.mapPoint(0.0, 1080.0, 0, 0, 2400, 1080, 1080, 2400)
        assertEquals(0.0, bottomLeft.cx, eps)
        assertEquals(0.60125, bottomLeft.cy, eps)
    }

    @Test
    fun rotation270_sameFitAsRotation90() {
        // 270° swaps the dimensions exactly like 90°; the aspect fit (which
        // is what the mirror transform does) is identical.
        val at90 = CaptureGeometry.fit(2400, 1080, 1080, 2400)
        val at270 = CaptureGeometry.fit(2400, 1080, 1080, 2400)
        assertEquals(at90, at270)
    }

    @Test
    fun portraitDisplayDuringLandscapeTake_pillarboxed() {
        // Reverse lock: take started landscape 2400x1080, display is portrait.
        val fit = CaptureGeometry.fit(1080, 2400, 2400, 1080)
        assertEquals(0.39875, fit.offsetX, eps)
        assertEquals(0.0, fit.offsetY, eps)
        assertEquals(0.2025, fit.scaleX, eps)
        assertEquals(1.0, fit.scaleY, eps)

        val centre = CaptureGeometry.mapPoint(540.0, 1200.0, 216, 480, 1080, 2400, 2400, 1080)
        assertEquals(0.5, centre.cx, eps)
        assertEquals(0.5, centre.cy, eps)
        assertEquals(0.2 * 0.2025, centre.targetWidth, eps)
        assertEquals(0.2, centre.targetHeight, eps)
    }

    @Test
    fun encodedLockedSize_sameAspectSameFit() {
        // Only aspects matter: scaling the locked frame (1080x2400 raw ->
        // 864x1920 encoded) must not change the normalized mapping.
        val raw = CaptureGeometry.fit(2400, 1080, 1080, 2400)
        val encoded = CaptureGeometry.fit(2400, 1080, 864, 1920)
        assertEquals(raw, encoded)
    }

    @Test
    fun unsetLock_fallsBackToCurrentSize() {
        val fit = CaptureGeometry.fit(2400, 1080, 1, 1)
        assertEquals(0.0, fit.offsetX, eps)
        assertEquals(0.0, fit.offsetY, eps)
        assertEquals(1.0, fit.scaleX, eps)
        assertEquals(1.0, fit.scaleY, eps)

        val mapped = CaptureGeometry.mapPoint(1200.0, 270.0, 0, 0, 2400, 1080, 1, 1)
        assertEquals(0.5, mapped.cx, eps)
        assertEquals(0.25, mapped.cy, eps)
    }

    @Test
    fun invalidCurrentDimensions_fallBackToLocked() {
        val mapped = CaptureGeometry.mapPoint(540.0, 1200.0, 0, 0, 0, 0, 1080, 2400)
        assertEquals(0.5, mapped.cx, eps)
        assertEquals(0.5, mapped.cy, eps)
    }

    @Test
    fun outOfRangePoints_clampedToFrame() {
        // cx = 3000/2400 = 1.25 -> clamped to 1.0;
        // cy = 0.39875 + (-100/1080) * 0.2025 = 0.38 (inside, unclamped).
        val mapped = CaptureGeometry.mapPoint(3000.0, -100.0, 0, 0, 2400, 1080, 1080, 2400)
        assertEquals(1.0, mapped.cx, eps)
        assertEquals(0.38, mapped.cy, eps)

        val farOutside = CaptureGeometry.mapPoint(3000.0, -100_000.0, 0, 0, 2400, 1080, 1080, 2400)
        assertEquals(1.0, farOutside.cx, eps)
        assertEquals(0.0, farOutside.cy, eps)
    }

    @Test
    fun dimensionsSwapped_detectsQuarterTurns() {
        assertTrue(CaptureGeometry.dimensionsSwapped(1080, 2400, 2400, 1080))
        assertTrue(CaptureGeometry.dimensionsSwapped(2400, 1080, 1080, 2400))
        assertFalse(CaptureGeometry.dimensionsSwapped(1080, 2400, 1080, 2400))
        assertFalse(CaptureGeometry.dimensionsSwapped(1000, 1000, 1000, 1000))
        assertFalse(CaptureGeometry.dimensionsSwapped(1080, 2400, 2400, 2400))
        assertFalse(CaptureGeometry.dimensionsSwapped(0, 0, 2400, 1080))
    }

    @Test
    fun normalizeDegrees_wraps() {
        assertEquals(0, CaptureGeometry.normalizeDegrees(360))
        assertEquals(90, CaptureGeometry.normalizeDegrees(450))
        assertEquals(270, CaptureGeometry.normalizeDegrees(-90))
    }
}
