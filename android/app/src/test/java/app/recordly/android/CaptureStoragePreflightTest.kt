package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CaptureStoragePreflightTest {

    private val minFree = CaptureStoragePreflight.MIN_FREE_BYTES

    @Test
    fun minimumIs100Mb() {
        assertEquals(100L * 1024L * 1024L, minFree)
    }

    @Test
    fun criticallyLowBelowMinimumIncludingZero() {
        assertTrue(CaptureStoragePreflight.isCriticallyLow(0L))
        assertTrue(CaptureStoragePreflight.isCriticallyLow(1L))
        assertTrue(CaptureStoragePreflight.isCriticallyLow(minFree - 1))
    }

    @Test
    fun exactlyMinimumIsNotCriticallyLow() {
        assertFalse(CaptureStoragePreflight.isCriticallyLow(minFree))
        assertFalse(CaptureStoragePreflight.isCriticallyLow(minFree + 1))
        assertFalse(CaptureStoragePreflight.isCriticallyLow(10L * minFree))
    }

    @Test
    fun unknownReadingNeverBlocks() {
        // -1 means the stat failed; a broken stat is not a full disk.
        assertFalse(CaptureStoragePreflight.isCriticallyLow(-1L))
        assertNull(CaptureStoragePreflight.preflightMessage(-1L))
    }

    @Test
    fun preflightMessageOnlyWhenCriticallyLow() {
        assertEquals(
            CaptureStoragePreflight.LOW_STORAGE_MESSAGE,
            CaptureStoragePreflight.preflightMessage(0L),
        )
        assertEquals(
            CaptureStoragePreflight.LOW_STORAGE_MESSAGE,
            CaptureStoragePreflight.preflightMessage(minFree - 1),
        )
        assertNull(CaptureStoragePreflight.preflightMessage(minFree))
        assertNull(CaptureStoragePreflight.preflightMessage(minFree * 2))
    }

    @Test
    fun customMinimumIsRespected() {
        assertTrue(CaptureStoragePreflight.isCriticallyLow(99L, minimumFreeBytes = 100L))
        assertFalse(CaptureStoragePreflight.isCriticallyLow(100L, minimumFreeBytes = 100L))
        assertEquals(
            CaptureStoragePreflight.LOW_STORAGE_MESSAGE,
            CaptureStoragePreflight.preflightMessage(99L, minimumFreeBytes = 100L),
        )
    }

    @Test
    fun noSpaceErrorMatchesOsWording() {
        assertTrue(
            CaptureStoragePreflight.isNoSpaceError(IOException("No space left on device")),
        )
        assertTrue(
            CaptureStoragePreflight.isNoSpaceError(IOException("no space left on device")),
        )
        assertTrue(
            CaptureStoragePreflight.isNoSpaceError(IOException("/data/x: No space left")),
        )
    }

    @Test
    fun noSpaceErrorMatchesErrnoForms() {
        assertTrue(CaptureStoragePreflight.isNoSpaceError(IOException("ENOSPC (28)")))
        assertTrue(CaptureStoragePreflight.isNoSpaceError(IOException("write failed: enospc")))
        assertTrue(CaptureStoragePreflight.isNoSpaceError(IOException("Errno 28")))
    }

    @Test
    fun noSpaceErrorWalksCauseChain() {
        val wrapped = RuntimeException(
            "encoder segment failed",
            IllegalStateException("muxer", IOException("No space left on device")),
        )
        assertTrue(CaptureStoragePreflight.isNoSpaceError(wrapped))
    }

    @Test
    fun unrelatedAndMissingErrorsAreNotNoSpace() {
        assertFalse(CaptureStoragePreflight.isNoSpaceError(null))
        assertFalse(CaptureStoragePreflight.isNoSpaceError(IOException("disk input/output error")))
        assertFalse(CaptureStoragePreflight.isNoSpaceError(IllegalStateException("encoder stopped")))
        assertFalse(CaptureStoragePreflight.isNoSpaceError(RuntimeException()))
        assertFalse(
            CaptureStoragePreflight.isNoSpaceError(
                RuntimeException("outer", IOException("some other failure")),
            ),
        )
    }

    @Test
    fun noSpaceFailureCombinesErrorAndFreeSpace() {
        val plenty = minFree * 4
        // Error says full disk even though the reading recovered.
        assertTrue(
            CaptureStoragePreflight.isNoSpaceFailure(
                IOException("No space left on device"), plenty,
            ),
        )
        // No exception (truncated mux) but the disk is critically low now.
        assertTrue(CaptureStoragePreflight.isNoSpaceFailure(null, 0L))
        assertTrue(CaptureStoragePreflight.isNoSpaceFailure(null, minFree - 1))
        // Neither signal: not a storage failure.
        assertFalse(
            CaptureStoragePreflight.isNoSpaceFailure(
                IllegalStateException("encoder stopped"), plenty,
            ),
        )
        assertFalse(CaptureStoragePreflight.isNoSpaceFailure(null, plenty))
        assertFalse(CaptureStoragePreflight.isNoSpaceFailure(null, -1L))
    }
}
