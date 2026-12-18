package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraOrientationTest {

    @Test
    fun frontSensor270_allDisplayRotations() {
        assertEquals(270, CameraOrientation.uprightRotationDegrees(270, 0, true))
        assertEquals(0, CameraOrientation.uprightRotationDegrees(270, 90, true))
        assertEquals(90, CameraOrientation.uprightRotationDegrees(270, 180, true))
        assertEquals(180, CameraOrientation.uprightRotationDegrees(270, 270, true))
        assertEquals(90, CameraOrientation.uprightRotationDegrees(90, 0, true))
    }

    @Test
    fun backSensor90_allDisplayRotations() {
        // (90 - display + 360) % 360.
        assertEquals(90, CameraOrientation.uprightRotationDegrees(90, 0, false))
        assertEquals(0, CameraOrientation.uprightRotationDegrees(90, 90, false))
        assertEquals(270, CameraOrientation.uprightRotationDegrees(90, 180, false))
        assertEquals(180, CameraOrientation.uprightRotationDegrees(90, 270, false))
    }

    @Test
    fun inputsAreNormalized() {
        assertEquals(270, CameraOrientation.normalizeDegrees(-90))
        assertEquals(90, CameraOrientation.normalizeDegrees(450))
        assertEquals(0, CameraOrientation.normalizeDegrees(360))
        // Unnormalized inputs give the same hint as normalized ones.
        assertEquals(
            CameraOrientation.uprightRotationDegrees(270, 0, true),
            CameraOrientation.uprightRotationDegrees(630, 360, true),
        )
    }

    @Test
    fun compatibleForJoin_sameHintSameSize() {
        assertTrue(
            CameraOrientation.compatibleForJoin(90, 1280, 720, 90, 1280, 720),
        )
    }

    @Test
    fun compatibleForJoin_hintMismatchAfterRotation() {
        // Device rotated across pause/resume: the later part must not be
        // muxed under the first part's hint (it would play sideways).
        assertFalse(
            CameraOrientation.compatibleForJoin(90, 1280, 720, 180, 1280, 720),
        )
        assertFalse(
            CameraOrientation.compatibleForJoin(90, 1280, 720, 270, 1280, 720),
        )
    }

    @Test
    fun compatibleForJoin_sizeMismatchRejected_unknownSizeAccepted() {
        assertFalse(
            CameraOrientation.compatibleForJoin(90, 1280, 720, 90, 640, 480),
        )
        assertTrue(
            CameraOrientation.compatibleForJoin(90, 1280, 720, 90, 0, 0),
        )
        assertTrue(
            CameraOrientation.compatibleForJoin(90, 0, 0, 90, 1280, 720),
        )
    }
}
