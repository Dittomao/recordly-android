package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mode B (`showCameraPreviewWhileRecording`, default false): the live
 * camera preview stays visible, preview-only, during a take instead of
 * being hidden for a separate `-webcam.mp4` track.
 */
class CameraPreviewWhileRecordingTest {

    @Test
    fun preferenceKeyIsTheRecordingPreferencesJsonKey() {
        assertEquals(
            "showCameraPreviewWhileRecording",
            SettingsStore.KEY_SHOW_CAMERA_PREVIEW_WHILE_RECORDING,
        )
    }

    @Test
    fun defaultOffKeepsExistingTrackBehaviour() {
        // showCameraPreviewWhileRecording=false (the default), camera on:
        // hide the preview and record the separate track, as before.
        assertFalse(
            CameraPreviewWhileRecordingPolicy.effectiveShowPreviewWhileRecording(
                showCameraPreviewWhileRecording = false,
                cameraEnabled = true,
            ),
        )
        assertTrue(
            CameraPreviewWhileRecordingPolicy.shouldHidePreviewForRecording(
                showCameraPreviewWhileRecording = false,
                cameraEnabled = true,
            ),
        )
        assertTrue(
            CameraPreviewWhileRecordingPolicy.shouldRecordSeparateTrack(
                showCameraPreviewWhileRecording = false,
                cameraEnabled = true,
            ),
        )
    }

    @Test
    fun modeBKeepsPreviewAndSkipsSeparateTrack() {
        assertTrue(
            CameraPreviewWhileRecordingPolicy.effectiveShowPreviewWhileRecording(
                showCameraPreviewWhileRecording = true,
                cameraEnabled = true,
            ),
        )
        assertFalse(
            CameraPreviewWhileRecordingPolicy.shouldHidePreviewForRecording(
                showCameraPreviewWhileRecording = true,
                cameraEnabled = true,
            ),
        )
        assertFalse(
            CameraPreviewWhileRecordingPolicy.shouldRecordSeparateTrack(
                showCameraPreviewWhileRecording = true,
                cameraEnabled = true,
            ),
        )
    }

    @Test
    fun cameraOffMeansNoPreviewAndNoTrackEitherWay() {
        for (pref in listOf(false, true)) {
            assertFalse(
                CameraPreviewWhileRecordingPolicy.effectiveShowPreviewWhileRecording(pref, false),
            )
            assertFalse(
                CameraPreviewWhileRecordingPolicy.shouldHidePreviewForRecording(pref, false),
            )
            assertFalse(
                CameraPreviewWhileRecordingPolicy.shouldRecordSeparateTrack(pref, false),
            )
        }
    }

    @Test
    fun overlayHideNeverStopsTheBubbleMidTake() {
        // Recording (track mode) and Mode B preview alike: the capture
        // service owns the bubble until finalize stops it.
        assertFalse(CameraPreviewWhileRecordingPolicy.shouldStopBubbleOnOverlayHide(true, false))
        assertFalse(CameraPreviewWhileRecordingPolicy.shouldStopBubbleOnOverlayHide(true, true))
        // Between takes: an idle overlay dismissal always cleans up, even
        // if a stale Mode B flag survived the last take — otherwise the
        // camera would leak behind a dismissed setup.
        assertTrue(CameraPreviewWhileRecordingPolicy.shouldStopBubbleOnOverlayHide(false, true))
        assertTrue(CameraPreviewWhileRecordingPolicy.shouldStopBubbleOnOverlayHide(false, false))
    }

    @Test
    fun modeBNeedsOverlayPermissionElseFallsBackToSeparateTrack() {
        // Mode B burns the preview *window* into the take; without the
        // overlay permission there is nothing to burn in, so the take
        // must record the separate track instead of silently losing the
        // camera.
        assertFalse(
            CameraPreviewWhileRecordingPolicy.effectiveShowPreviewWhileRecording(
                showCameraPreviewWhileRecording = true,
                cameraEnabled = true,
                canDrawOverlays = false,
            ),
        )
        assertTrue(
            CameraPreviewWhileRecordingPolicy.shouldRecordSeparateTrack(
                showCameraPreviewWhileRecording = true,
                cameraEnabled = true,
                canDrawOverlays = false,
            ),
        )
        assertTrue(
            CameraPreviewWhileRecordingPolicy.effectiveShowPreviewWhileRecording(
                showCameraPreviewWhileRecording = true,
                cameraEnabled = true,
                canDrawOverlays = true,
            ),
        )
        assertFalse(
            CameraPreviewWhileRecordingPolicy.shouldRecordSeparateTrack(
                showCameraPreviewWhileRecording = true,
                cameraEnabled = true,
                canDrawOverlays = true,
            ),
        )
    }
}
