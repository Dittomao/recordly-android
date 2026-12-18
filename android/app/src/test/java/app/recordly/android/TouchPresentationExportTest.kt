package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Export settings are user choices: [TouchPresentation] validates them
 * instead of forcing hd/60fps/quality on every load and save. Only a
 * missing/invalid value falls back to the platform recipe — an explicit
 * choice (including `medium` on an emulator, where the renderer's runtime
 * encoder probe clamps what cannot encode) is preserved. Project
 * documents are never rewritten by the touch policy at all: export
 * defaults apply only to the editor-preferences blob (the
 * [TouchPresentation.applyTouchPolicyToEditor] /
 * [TouchPresentation.applyPreferencesDefaultsToEditor] split).
 *
 * The JSONObject-level split behavior cannot be exercised here:
 * `org.json` is not mocked in local unit tests, so these tests cover the
 * pure validation functions the preferences defaults delegate to.
 */
class TouchPresentationExportTest {

    @Test
    fun validExportQualityIsPreservedOnPhones() {
        assertEquals("hd", TouchPresentation.validatedExportQuality("hd", emulator = false))
        assertEquals("medium", TouchPresentation.validatedExportQuality("medium", emulator = false))
        assertEquals("hd", TouchPresentation.validatedExportQuality(" HD ", emulator = false))
    }

    @Test
    fun explicitMediumIsPreservedOnEmulators() {
        // The emulator "hd" default applies only when the stored value is
        // blank/missing; an explicit user choice persists (the renderer's
        // mp4Support probe clamps at export time if the encoder caps).
        assertEquals("medium", TouchPresentation.validatedExportQuality("medium", emulator = true))
        assertEquals("hd", TouchPresentation.validatedExportQuality("hd", emulator = true))
    }

    @Test
    fun missingOrUnknownExportQualityFallsBackToPlatformDefault() {
        assertEquals("medium", TouchPresentation.validatedExportQuality(null, emulator = false))
        assertEquals("medium", TouchPresentation.validatedExportQuality("", emulator = false))
        assertEquals("medium", TouchPresentation.validatedExportQuality("fhd", emulator = false))
        assertEquals("hd", TouchPresentation.validatedExportQuality(null, emulator = true))
        assertEquals("hd", TouchPresentation.validatedExportQuality("uhd", emulator = true))
    }

    @Test
    fun validFrameRatesArePreserved() {
        assertEquals(24, TouchPresentation.validatedMp4FrameRate(24))
        assertEquals(30, TouchPresentation.validatedMp4FrameRate(30))
        assertEquals(60, TouchPresentation.validatedMp4FrameRate(60))
        assertEquals(30, TouchPresentation.validatedMp4FrameRate(30.0))
        assertEquals(24, TouchPresentation.validatedMp4FrameRate("24"))
    }

    @Test
    fun invalidFrameRatesFallBackTo60() {
        assertEquals(60, TouchPresentation.validatedMp4FrameRate(null))
        assertEquals(60, TouchPresentation.validatedMp4FrameRate(0))
        assertEquals(60, TouchPresentation.validatedMp4FrameRate(25))
        assertEquals(60, TouchPresentation.validatedMp4FrameRate(120))
        assertEquals(60, TouchPresentation.validatedMp4FrameRate("fast"))
    }

    @Test
    fun validEncodingModesArePreserved() {
        assertEquals("fast", TouchPresentation.validatedExportEncodingMode("fast"))
        assertEquals("balanced", TouchPresentation.validatedExportEncodingMode("balanced"))
        assertEquals("quality", TouchPresentation.validatedExportEncodingMode("quality"))
        assertEquals("balanced", TouchPresentation.validatedExportEncodingMode(" Balanced "))
    }

    @Test
    fun invalidEncodingModesFallBackToQuality() {
        assertEquals("quality", TouchPresentation.validatedExportEncodingMode(null))
        assertEquals("quality", TouchPresentation.validatedExportEncodingMode(""))
        assertEquals("quality", TouchPresentation.validatedExportEncodingMode("lossless"))
    }

    @Test
    fun userPicked720p30BalancedSurvivesTogether() {
        // The exact regression: picking HD + 30 fps + Balanced used to be
        // reverted to medium/60/quality on the next load/save.
        assertEquals("hd", TouchPresentation.validatedExportQuality("hd", emulator = false))
        assertEquals(30, TouchPresentation.validatedMp4FrameRate(30))
        assertEquals("balanced", TouchPresentation.validatedExportEncodingMode("balanced"))
    }
}
