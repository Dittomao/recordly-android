package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tier 4.1: the camera bubble and the in-take HUD pill must stay inside the
 * safe area (status bar / cutout / navigation bar) in either orientation.
 * All expectations are exact pixel math against [OverlayBounds].
 */
class OverlayInsetClampingTest {

    // Portrait phone: 1080x2400, 80px status bar/cutout top, 60px nav bottom.
    private val portraitInsets = OverlayInsets(top = 80, bottom = 60)
    // The same phone rotated: bars move to the sides (48px nav on the right,
    // 80px cutout now in the left inset).
    private val landscapeInsets = OverlayInsets(left = 80, right = 48)

    private fun assertInsideSafeArea(
        pos: Pair<Int, Int>,
        overlayWidth: Int,
        overlayHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        insets: OverlayInsets,
        marginPx: Int,
    ) {
        assertTrue("x ${pos.first} left of safe area", pos.first >= insets.left + marginPx)
        assertTrue("y ${pos.second} above safe area", pos.second >= insets.top + marginPx)
        assertTrue(
            "right edge ${pos.first + overlayWidth} past safe area",
            pos.first + overlayWidth <= displayWidth - insets.right - marginPx,
        )
        assertTrue(
            "bottom edge ${pos.second + overlayHeight} past safe area",
            pos.second + overlayHeight <= displayHeight - insets.bottom - marginPx,
        )
    }

    // --- inset subtraction ------------------------------------------------- //

    @Test
    fun safeSizeSubtractsInsetsOnBothAxes() {
        assertEquals(1080, OverlayBounds.safeWidth(1080, portraitInsets))
        assertEquals(2400 - 80 - 60, OverlayBounds.safeHeight(2400, portraitInsets))
        assertEquals(2400 - 80 - 48, OverlayBounds.safeWidth(2400, landscapeInsets))
        assertEquals(1080, OverlayBounds.safeHeight(1080, landscapeInsets))
    }

    @Test
    fun safeSizeIsNeverNegative_andNegativeInsetsCountAsZero() {
        assertEquals(0, OverlayBounds.safeWidth(100, OverlayInsets(left = 60, right = 60)))
        assertEquals(0, OverlayBounds.safeHeight(100, OverlayInsets(top = 200)))
        assertEquals(500, OverlayBounds.safeWidth(500, OverlayInsets(left = -10, right = -10)))
        assertEquals(500, OverlayBounds.safeHeight(500, OverlayInsets(top = -10, bottom = -10)))
    }

    // --- edge clamping ------------------------------------------------------- //

    @Test
    fun clampPositionPinsToSafeAreaCorners() {
        // Overlay dragged past every edge lands flush inside the safe area.
        assertEquals(
            0 to 80,
            OverlayBounds.clampPosition(-500, -500, 1080, 2400, portraitInsets, 360, 360),
        )
        assertEquals(
            (1080 - 360) to (2400 - 60 - 360),
            OverlayBounds.clampPosition(5000, 5000, 1080, 2400, portraitInsets, 360, 360),
        )
    }

    @Test
    fun clampPositionHonoursMargin() {
        val margin = 24
        assertEquals(
            24 to (80 + 24),
            OverlayBounds.clampPosition(-1, -1, 1080, 2400, portraitInsets, 360, 360, margin),
        )
        val bottomRight = OverlayBounds.clampPosition(
            5000, 5000, 1080, 2400, portraitInsets, 360, 360, margin,
        )
        assertEquals((1080 - 360 - margin) to (2400 - 60 - 360 - margin), bottomRight)
    }

    @Test
    fun clampPositionWithoutInsetsIsPlainDisplayClamp() {
        assertEquals(
            0 to 0,
            OverlayBounds.clampPosition(-5, -5, 800, 600, OverlayInsets(), 100, 100),
        )
        assertEquals(
            700 to 500,
            OverlayBounds.clampPosition(9999, 9999, 800, 600, OverlayInsets(), 100, 100),
        )
        // Already inside: untouched.
        assertEquals(
            300 to 200,
            OverlayBounds.clampPosition(300, 200, 800, 600, OverlayInsets(), 100, 100),
        )
    }

    @Test
    fun clampPositionOversizedOverlayPinsToSafeOrigin() {
        // Wider than the safe width: the start edge stays reachable at the
        // safe-left inset instead of being stranded outside the display.
        val pos = OverlayBounds.clampPosition(
            400, 400, 1080, 2400, portraitInsets, 2000, 3000,
        )
        assertEquals(0 to 80, pos)
    }

    @Test
    fun clampPositionInvalidDisplayStaysAtOrigin() {
        assertEquals(
            0 to 0,
            OverlayBounds.clampPosition(10, 10, 0, 0, portraitInsets, 100, 100),
        )
        assertEquals(
            0 to 0,
            OverlayBounds.clampPosition(10, 10, -1, 2400, portraitInsets, 100, 100),
        )
    }

    @Test
    fun clampCenterKeepsPillInsideSafeArea() {
        val halfW = 180
        val halfH = 180
        // Centre dragged to the physical corners.
        val topLeft = OverlayBounds.clampCenter(
            -100f, -100f, 1080, 2400, portraitInsets, halfW, halfH, marginPx = 24,
        )
        assertEquals(0f + 24f + halfW, topLeft.first, 0.001f)
        assertEquals(80f + 24f + halfH, topLeft.second, 0.001f)
        val bottomRight = OverlayBounds.clampCenter(
            5000f, 5000f, 1080, 2400, portraitInsets, halfW, halfH, marginPx = 24,
        )
        assertEquals(1080f - 24f - halfW, bottomRight.first, 0.001f)
        assertEquals(2400f - 60f - 24f - halfH, bottomRight.second, 0.001f)
    }

    @Test
    fun clampCenterInvertedRangePinsToSafeCentre() {
        // Pill wider than the safe area: centre on the safe area's middle.
        val center = OverlayBounds.clampCenterX(
            0f, 1080, portraitInsets, halfWidth = 900, marginPx = 0,
        )
        assertEquals(540f, center, 0.001f)
        assertEquals(
            540f,
            OverlayBounds.clampCenterX(Float.NaN, 1080, portraitInsets, 100),
            0.001f,
        )
    }

    // --- centre fractions ---------------------------------------------------- //

    @Test
    fun positionForCenterFractionsRespectsSafeAreaAndMargin() {
        // The bubble's default restore spot (0.83 / 0.80) on a 1080x2400 phone.
        val pos = OverlayBounds.positionForCenterFractions(
            0.83f, 0.80f, 1080, 2400, portraitInsets, 360, 360, marginPx = 24,
        )
        assertInsideSafeArea(pos, 360, 360, 1080, 2400, portraitInsets, marginPx = 24)
        // Centre x = 0.83*1080 = 896 would put the right edge at 1076, past
        // the margined safe edge (1080-24), so x clamps to 1080-24-360 = 696.
        assertEquals(696, pos.first)
        assertEquals(((0.80f * 2400) - 180).toInt(), pos.second)
    }

    @Test
    fun positionForCenterFractionsClampsOutOfRangeFractions() {
        val atTopLeft = OverlayBounds.positionForCenterFractions(
            -0.5f, -0.5f, 1080, 2400, portraitInsets, 360, 360, marginPx = 24,
        )
        assertEquals(24 to (80 + 24), atTopLeft)
        val atBottomRight = OverlayBounds.positionForCenterFractions(
            1.5f, 1.5f, 1080, 2400, portraitInsets, 360, 360, marginPx = 24,
        )
        assertEquals((1080 - 360 - 24) to (2400 - 60 - 360 - 24), atBottomRight)
    }

    @Test
    fun positionForCenterFractionsNaNFallsBackToCentre() {
        val pos = OverlayBounds.positionForCenterFractions(
            Float.NaN, Float.POSITIVE_INFINITY,
            1080, 2400, portraitInsets, 360, 360, marginPx = 24,
        )
        assertInsideSafeArea(pos, 360, 360, 1080, 2400, portraitInsets, marginPx = 24)
        assertEquals(1080 / 2 - 180, pos.first)
        assertEquals(2400 / 2 - 180, pos.second)
    }

    @Test
    fun centerFractionsRoundTrip() {
        val pos = OverlayBounds.positionForCenterFractions(
            0.35f, 0.42f, 1080, 2400, portraitInsets, 360, 360, marginPx = 0,
        )
        val fractions = OverlayBounds.centerFractions(pos.first, pos.second, 360, 360, 1080, 2400)
        assertEquals(0.35f, fractions.first, 0.001f)
        assertEquals(0.42f, fractions.second, 0.001f)
        // Invalid display degrades to the centre rather than dividing by zero.
        assertEquals(
            0.5f to 0.5f,
            OverlayBounds.centerFractions(0, 0, 100, 100, 0, 0),
        )
    }

    // --- rotation swaps -------------------------------------------------------- //

    @Test
    fun reclampAfterRotationKeepsBubbleVisibleAtBottomRight() {
        // Bubble size is orientation-independent (dp-sized square-ish window).
        val overlayW = 360
        val overlayH = 360

        // Resting at the portrait bottom-right default (0.83 / 0.80).
        val portraitPos = OverlayBounds.positionForCenterFractions(
            0.83f, 0.80f, 1080, 2400, portraitInsets, overlayW, overlayH, marginPx = 24,
        )
        // Device rotates: 2400x1080, cutout/nav insets move to the sides.
        val landscapePos = OverlayBounds.reclampForNewDisplay(
            portraitPos.first, portraitPos.second, overlayW, overlayH,
            oldDisplayWidth = 1080, oldDisplayHeight = 2400,
            newDisplayWidth = 2400, newDisplayHeight = 1080,
            newInsets = landscapeInsets, marginPx = 24,
        )
        assertInsideSafeArea(
            landscapePos, overlayW, overlayH, 2400, 1080, landscapeInsets, marginPx = 24,
        )
        // The portrait spot was already clamped to x=696 (centre 876, i.e.
        // fraction 876/1080 = 0.8111), so in landscape the centre is
        // (0.8111*2400, 0.80*1080) = (1946.7, 864) -> top-left (1767, 684),
        // inside the landscape safe area without further clamping.
        assertEquals(1767, landscapePos.first)
        assertEquals(684, landscapePos.second)
    }

    @Test
    fun reclampAfterRotationPullsStrandedPillBackOnScreen() {
        // HUD pill parked at the portrait top-centre; after rotating, its
        // raw x/y would still be on-screen but the y (status-bar depth in
        // portrait) is fine, while a pill parked bottom-right in portrait
        // (y near 2400) lies wholly below the landscape display.
        val stranded = OverlayBounds.reclampForNewDisplay(
            x = 700, y = 2000, overlayWidth = 360, overlayHeight = 192,
            oldDisplayWidth = 1080, oldDisplayHeight = 2400,
            newDisplayWidth = 2400, newDisplayHeight = 1080,
            newInsets = landscapeInsets, marginPx = 24,
        )
        assertInsideSafeArea(stranded, 360, 192, 2400, 1080, landscapeInsets, marginPx = 24)
    }

    @Test
    fun reclampRoundTripBackToPortraitPreservesRelativeSpot() {
        val overlayW = 360
        val overlayH = 360
        val portraitPos = OverlayBounds.positionForCenterFractions(
            0.60f, 0.50f, 1080, 2400, portraitInsets, overlayW, overlayH, marginPx = 24,
        )
        val landscapePos = OverlayBounds.reclampForNewDisplay(
            portraitPos.first, portraitPos.second, overlayW, overlayH,
            1080, 2400, 2400, 1080, landscapeInsets, marginPx = 24,
        )
        val backAgain = OverlayBounds.reclampForNewDisplay(
            landscapePos.first, landscapePos.second, overlayW, overlayH,
            2400, 1080, 1080, 2400, portraitInsets, marginPx = 24,
        )
        // Fractions survive the swap untouched when nothing had to clamp.
        assertEquals(portraitPos, backAgain)
    }

    @Test
    fun reclampWithUnknownOldDisplayJustClampsIntoNewBounds() {
        val pos = OverlayBounds.reclampForNewDisplay(
            x = 5000, y = 5000, overlayWidth = 360, overlayHeight = 360,
            oldDisplayWidth = 0, oldDisplayHeight = 0,
            newDisplayWidth = 2400, newDisplayHeight = 1080,
            newInsets = landscapeInsets, marginPx = 24,
        )
        assertEquals((2400 - 48 - 24 - 360) to (1080 - 24 - 360), pos)
    }

    @Test
    fun restoredHudFractionsFromPortraitLandInsideLandscapeSafeArea() {
        // ensureHudStartPosition path: fractions persisted in portrait,
        // HUD recreated after the device rotated.
        val pos = OverlayBounds.positionForCenterFractions(
            0.50f, 0.06f, // top-centre default-ish HUD spot in portrait
            2400, 1080, landscapeInsets,
            overlayWidth = 360, overlayHeight = 192, marginPx = 24,
        )
        assertInsideSafeArea(pos, 360, 192, 2400, 1080, landscapeInsets, marginPx = 24)
        // No top inset in landscape here, so y pins at the margin.
        assertEquals(24, pos.second)
    }
}
