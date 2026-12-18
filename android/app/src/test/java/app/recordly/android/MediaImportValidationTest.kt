package app.recordly.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SAF import pre-validation (extension/MIME/track probe decisions) and the
 * cancellable chunked copy that replaces the blocking whole-file copy.
 */
class MediaImportValidationTest {

    // ------------------------------------------------------------------ //
    // Extensions
    // ------------------------------------------------------------------ //

    @Test
    fun videoExtensions_preservePlayableContainers() {
        for (extension in listOf("mp4", "mov", "m4v", "webm")) {
            assertTrue(extension, MediaImportValidation.isSupportedVideoExtension(extension))
        }
    }

    @Test
    fun videoExtensions_rejectAviAndMkvUpFront() {
        // Refused before any copy, instead of failing later in WebCodecs.
        assertFalse(MediaImportValidation.isSupportedVideoExtension("avi"))
        assertFalse(MediaImportValidation.isSupportedVideoExtension("mkv"))
        assertFalse(MediaImportValidation.isSupportedVideoExtension("wmv"))
        assertFalse(MediaImportValidation.isSupportedVideoExtension(""))
    }

    @Test
    fun extensionChecks_areCaseInsensitive() {
        assertTrue(MediaImportValidation.isSupportedVideoExtension("MP4"))
        assertFalse(MediaImportValidation.isSupportedVideoExtension("MKV"))
        assertTrue(MediaImportValidation.isSupportedAudioExtension("MP3"))
    }

    @Test
    fun audioExtensions_preserved() {
        for (extension in listOf("mp3", "wav", "aac", "m4a", "flac", "ogg")) {
            assertTrue(extension, MediaImportValidation.isSupportedAudioExtension(extension))
        }
        assertFalse(MediaImportValidation.isSupportedAudioExtension("mp4"))
    }

    @Test
    fun extensionOf_takesLastSuffixLowercased() {
        assertEquals("mp4", MediaImportValidation.extensionOf("take.MP4"))
        assertEquals("gz", MediaImportValidation.extensionOf("archive.tar.gz"))
        assertEquals("", MediaImportValidation.extensionOf("noext"))
    }

    @Test
    fun projectFiles_recognizedAndBypassMediaChecks() {
        assertTrue(MediaImportValidation.isProjectFile("trip.recordly"))
        assertTrue(MediaImportValidation.isProjectFile("trip.OpenScreen"))
        assertTrue(MediaImportValidation.isProjectFile("trip.recordly.json"))
        assertFalse(MediaImportValidation.isProjectFile("trip.mp4"))
        assertFalse(MediaImportValidation.isProjectFile("trip.recordly.mp4"))
    }

    // ------------------------------------------------------------------ //
    // Provider MIME
    // ------------------------------------------------------------------ //

    @Test
    fun supportedMime_videoFamily() {
        assertTrue(MediaImportValidation.isSupportedMime("video/mp4", isVideo = true))
        assertTrue(MediaImportValidation.isSupportedMime("video/quicktime", isVideo = true))
        assertTrue(MediaImportValidation.isSupportedMime("application/mp4", isVideo = true))
        assertTrue(MediaImportValidation.isSupportedMime("application/quicktime", isVideo = true))
        assertFalse(MediaImportValidation.isSupportedMime("image/png", isVideo = true))
        assertFalse(MediaImportValidation.isSupportedMime("audio/mpeg", isVideo = true))
        assertFalse(MediaImportValidation.isSupportedMime("video/mp4", isVideo = false))
    }

    @Test
    fun supportedMime_audioFamily() {
        assertTrue(MediaImportValidation.isSupportedMime("audio/mpeg", isVideo = false))
        assertTrue(MediaImportValidation.isSupportedMime("audio/ogg", isVideo = false))
        assertTrue(MediaImportValidation.isSupportedMime("application/ogg", isVideo = false))
        assertFalse(MediaImportValidation.isSupportedMime("video/mp4", isVideo = false))
    }

    @Test
    fun supportedMime_unknownPassesToTrackProbe() {
        assertTrue(MediaImportValidation.isSupportedMime(null, isVideo = true))
        assertTrue(MediaImportValidation.isSupportedMime("", isVideo = true))
        assertTrue(MediaImportValidation.isSupportedMime("*/*", isVideo = true))
        assertTrue(MediaImportValidation.isSupportedMime("application/octet-stream", isVideo = false))
    }

    // ------------------------------------------------------------------ //
    // Track probe decisions
    // ------------------------------------------------------------------ //

    @Test
    fun usableVideoTrack_requiresDecodableVideoTrack() {
        assertTrue(MediaImportValidation.hasUsableVideoTrack(listOf("video/avc")))
        assertTrue(
            MediaImportValidation.hasUsableVideoTrack(listOf("audio/aac", "video/hevc")),
        )
        assertFalse(MediaImportValidation.hasUsableVideoTrack(emptyList()))
        assertFalse(MediaImportValidation.hasUsableVideoTrack(listOf("audio/aac")))
        // Container tracks WebCodecs cannot decode do not count.
        assertFalse(MediaImportValidation.hasUsableVideoTrack(listOf("video/x-msvideo")))
        assertFalse(MediaImportValidation.hasUsableVideoTrack(listOf("video/x-matroska")))
        assertTrue(
            MediaImportValidation.hasUsableVideoTrack(
                listOf("video/x-matroska", "video/vp9"),
            ),
        )
    }

    @Test
    fun usableAudioTrack_requiresAudioTrack() {
        assertTrue(MediaImportValidation.hasUsableAudioTrack(listOf("audio/mp4a-latm")))
        assertFalse(MediaImportValidation.hasUsableAudioTrack(listOf("video/avc")))
        assertFalse(MediaImportValidation.hasUsableAudioTrack(emptyList()))
    }

    @Test
    fun videoProbe_isAuthoritative() {
        assertTrue(MediaImportValidation.isUsableProbe(true, listOf("video/avc")))
        assertFalse(MediaImportValidation.isUsableProbe(true, null))
        assertFalse(MediaImportValidation.isUsableProbe(true, emptyList()))
        assertFalse(MediaImportValidation.isUsableProbe(true, listOf("audio/aac")))
        assertFalse(MediaImportValidation.isUsableProbe(true, listOf("video/x-msvideo")))
    }

    @Test
    fun audioProbe_onlySuccessfulProbeWithoutAudioRejects() {
        // MediaExtractor coverage for wav/flac is spotty, so an unprobeable
        // audio file falls back to its extension/MIME instead of rejecting.
        assertTrue(MediaImportValidation.isUsableProbe(false, null))
        assertTrue(MediaImportValidation.isUsableProbe(false, emptyList()))
        assertTrue(MediaImportValidation.isUsableProbe(false, listOf("audio/mpeg")))
        assertFalse(MediaImportValidation.isUsableProbe(false, listOf("video/avc")))
    }

    @Test
    fun unsupportedMessages_areHonestAndSpecific() {
        assertEquals(
            "Unsupported format. Please choose an MP4, MOV, or WebM video.",
            MediaImportValidation.UNSUPPORTED_VIDEO_MESSAGE,
        )
    }

    // ------------------------------------------------------------------ //
    // Chunked copy + cancellation cleanup
    // ------------------------------------------------------------------ //

    @Test
    fun chunkedCopy_copiesAllBytesAndReportsCount() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val copied = ChunkedCopy.copy(ByteArrayInputStream(data), out)
        assertEquals(data.size.toLong(), copied)
        assertArrayEquals(data, out.toByteArray())
    }

    @Test
    fun chunkedCopy_cancelledBeforeStartWritesNothing() {
        val out = ByteArrayOutputStream()
        assertThrows(ImportCancelledException::class.java) {
            ChunkedCopy.copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), out, isCancelled = { true })
        }
        assertEquals(0, out.size())
    }

    @Test
    fun chunkedCopy_cancelledMidTransferAbortsAndLeavesPartialOutput() {
        // The caller deletes the partial temp file on ImportCancelledException;
        // the copy itself must stop promptly instead of draining the stream.
        val cancelled = AtomicBoolean(false)
        val data = ByteArray(64 * 1024 * 4) { 7 }
        val flipping = object : InputStream() {
            private val delegate = ByteArrayInputStream(data)
            private var reads = 0

            override fun read(): Int = delegate.read()

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val read = delegate.read(buffer, offset, length)
                reads++
                if (reads >= 2) cancelled.set(true)
                return read
            }
        }
        val out = ByteArrayOutputStream()
        assertThrows(ImportCancelledException::class.java) {
            ChunkedCopy.copy(flipping, out, { cancelled.get() })
        }
        assertTrue("partial output expected", out.size() > 0)
        assertTrue("copy must stop before EOF", out.size() < data.size)
    }

    @Test
    fun chunkedCopy_emptyInputCopiesZeroBytes() {
        val out = ByteArrayOutputStream()
        assertEquals(0L, ChunkedCopy.copy(ByteArrayInputStream(ByteArray(0)), out))
        assertEquals(0, out.size())
    }
}
