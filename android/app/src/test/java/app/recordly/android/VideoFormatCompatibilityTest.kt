package app.recordly.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sample-copy joins may mix samples under one track header only when the
 * full video format matches: dimensions alone are not enough — a
 * transcoded segment can carry a different SPS/PPS (profile, level, color
 * description) than the raw segments it joins, and decoding its P-frames
 * against the wrong parameter sets corrupts the output. These keys are
 * what [VideoFormatCompatibility] compares before the capture joins copy.
 */
class VideoFormatCompatibilityTest {

    private fun keys(
        mime: String? = "video/avc",
        width: Int = 1080,
        height: Int = 2400,
        colorStandard: Int = 1,
        colorTransfer: Int = 3,
        colorRange: Int = 2,
        profile: Int = 8,
        level: Int = 1024,
        csd0Hex: String? = "674d401e",
        csd1Hex: String? = "68ee06b2",
        csd2Hex: String? = null,
    ) = VideoFormatCompatibility.Keys(
        mime, width, height, colorStandard, colorTransfer, colorRange,
        profile, level, csd0Hex, csd1Hex, csd2Hex,
    )

    @Test
    fun identicalFormatsMatch() {
        assertTrue(VideoFormatCompatibility.matches(keys(), keys()))
    }

    @Test
    fun differentCsdParameterSetsDoNotMatch() {
        // The SPS/PPS divergence case: same size and profile, different
        // parameter bytes (e.g. transcoded vs raw encoder output).
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(csd0Hex = "674da01e")))
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(csd1Hex = "68ee01b2")))
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(csd0Hex = null)))
    }

    @Test
    fun differentColorDescriptionDoesNotMatch() {
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(colorStandard = 4)))
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(colorTransfer = 8)))
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(colorRange = 1)))
    }

    @Test
    fun differentProfileLevelOrMimeDoesNotMatch() {
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(profile = 2)))
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(level = 2048)))
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(mime = "video/hevc")))
    }

    @Test
    fun differentDimensionsDoNotMatch() {
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(width = 2400, height = 1080)))
    }

    @Test
    fun csd2OnlyConstrainsWhenEitherSideCarriesIt() {
        // Both absent matches; present-vs-absent and differing values do not.
        assertTrue(
            VideoFormatCompatibility.matches(keys(csd2Hex = "010203"), keys(csd2Hex = "010203")),
        )
        assertFalse(VideoFormatCompatibility.matches(keys(), keys(csd2Hex = "010203")))
        assertFalse(
            VideoFormatCompatibility.matches(keys(csd2Hex = "010203"), keys(csd2Hex = "040506")),
        )
    }
}
