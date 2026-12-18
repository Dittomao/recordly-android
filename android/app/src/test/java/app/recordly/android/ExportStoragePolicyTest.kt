package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Storage thresholds and ENOSPC classification for export publishing. */
class ExportStoragePolicyTest {

    @Test
    fun requiredBytes_floorsAtMinimumFreeSpace() {
        assertEquals(
            ExportStoragePolicy.MIN_FREE_BYTES,
            ExportStoragePolicy.requiredBytes(0L),
        )
        assertEquals(
            ExportStoragePolicy.MIN_FREE_BYTES,
            ExportStoragePolicy.requiredBytes(1L),
        )
        assertEquals(
            ExportStoragePolicy.MIN_FREE_BYTES,
            ExportStoragePolicy.requiredBytes(-5L),
        )
    }

    @Test
    fun requiredBytes_usesLargerEstimate() {
        val big = ExportStoragePolicy.MIN_FREE_BYTES + 1L
        assertEquals(big, ExportStoragePolicy.requiredBytes(big))
    }

    @Test
    fun hasEnoughSpace_comparesAvailableToRequired() {
        assertTrue(ExportStoragePolicy.hasEnoughSpace(100L, 100L))
        assertTrue(ExportStoragePolicy.hasEnoughSpace(101L, 100L))
        assertFalse(ExportStoragePolicy.hasEnoughSpace(99L, 100L))
    }

    @Test
    fun isInsufficientFor_finalizedFileSize() {
        // The finalize preflight checks the gallery copy against the
        // finalized temp file's size.
        assertTrue(ExportStoragePolicy.isInsufficientFor(999L, 1000L))
        assertFalse(ExportStoragePolicy.isInsufficientFor(1000L, 1000L))
        assertFalse(ExportStoragePolicy.isInsufficientFor(1001L, 1000L))
        // A zero/unknown size never blocks on its own.
        assertFalse(ExportStoragePolicy.isInsufficientFor(0L, 0L))
    }

    @Test
    fun isOutOfSpaceError_ioExceptionMessages() {
        assertTrue(
            ExportStoragePolicy.isOutOfSpaceError(
                IOException("No space left on device"),
            ),
        )
        assertTrue(
            ExportStoragePolicy.isOutOfSpaceError(
                IOException("write failed: ENOSPC"),
            ),
        )
        assertTrue(
            ExportStoragePolicy.isOutOfSpaceError(
                java.nio.file.FileSystemException(
                    "/data/export-temp/x.mp4",
                    null,
                    "No space left on device",
                ),
            ),
        )
        assertTrue(
            ExportStoragePolicy.isOutOfSpaceError(
                IllegalStateException("Not enough space to write the export"),
            ),
        )
    }

    @Test
    fun isOutOfSpaceError_walksCauseChainAndOtherTexts() {
        assertTrue(
            ExportStoragePolicy.isOutOfSpaceError(
                RuntimeException("publish failed", IOException("No space left on device")),
            ),
        )
        assertTrue(
            ExportStoragePolicy.isOutOfSpaceError(
                RuntimeException("database or disk is full"),
            ),
        )
        // A type named like Android's SQLiteFullException classifies by name,
        // without the test depending on the Android runtime.
        assertTrue(
            ExportStoragePolicy.isOutOfSpaceError(SQLiteFullException("disk full")),
        )
    }

    @Test
    fun isOutOfSpaceError_rejectsOtherFailures() {
        assertFalse(ExportStoragePolicy.isOutOfSpaceError(null))
        assertFalse(
            ExportStoragePolicy.isOutOfSpaceError(
                IOException("Permission denied"),
            ),
        )
        assertFalse(
            ExportStoragePolicy.isOutOfSpaceError(
                IllegalStateException("MediaStore stream unavailable"),
            ),
        )
        assertFalse(
            ExportStoragePolicy.isOutOfSpaceError(RuntimeException("boom")),
        )
    }

    @Test
    fun failureMessages_enospcGetsExplicitStorageMessage() {
        val enospc = IOException("No space left on device")
        assertEquals(
            "Not enough storage space on this device to save the export.",
            ExportStoragePolicy.finalizeFailureMessage(enospc),
        )
        assertEquals(
            "Not enough storage space on this device to save the export.",
            ExportStoragePolicy.galleryFailureMessage(enospc),
        )
    }

    @Test
    fun failureMessages_otherFailuresKeepExistingTexts() {
        // Tier 2 Save Again contract: non-storage failures keep their
        // established messages (and finalize keeps the temp file either way).
        assertEquals(
            "Failed to save exported video",
            ExportStoragePolicy.finalizeFailureMessage(
                IllegalStateException("parent is a file"),
            ),
        )
        assertEquals(
            "Android could not save to your gallery. Use Save Again to retry without re-rendering.",
            ExportStoragePolicy.galleryFailureMessage(
                IllegalStateException("MediaStore stream unavailable"),
            ),
        )
    }

    /** Stand-in with the same simple name as `android.database.sqlite.SQLiteFullException`. */
    private class SQLiteFullException(message: String) : RuntimeException(message)
}
