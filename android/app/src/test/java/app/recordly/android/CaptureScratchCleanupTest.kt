package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CaptureScratchCleanupTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val twoHoursMs = CaptureScratchCleanup.MAX_ORPHAN_AGE_MS

    @Test
    fun scratchDirNames() {
        assertTrue(CaptureScratchCleanup.isScratchDirName("capture"))
        assertTrue(CaptureScratchCleanup.isScratchDirName("capture-123456789"))
        assertFalse(CaptureScratchCleanup.isScratchDirName("captureX"))
        assertFalse(CaptureScratchCleanup.isScratchDirName("media"))
        assertFalse(CaptureScratchCleanup.isScratchDirName("recordings"))
    }

    @Test
    fun orphanAgeGateIsStrictlyOlderThanMaxAge() {
        val now = 100L * twoHoursMs
        assertFalse(
            CaptureScratchCleanup.isOrphan("capture-1", now - twoHoursMs, now, null, "/x/capture-1"),
        )
        assertTrue(
            CaptureScratchCleanup.isOrphan("capture-1", now - twoHoursMs - 1, now, null, "/x/capture-1"),
        )
        assertFalse(
            CaptureScratchCleanup.isOrphan("capture-1", now, now, null, "/x/capture-1"),
        )
    }

    @Test
    fun activeDirIsNeverOrphan() {
        val now = 100L * twoHoursMs
        assertFalse(
            CaptureScratchCleanup.isOrphan(
                "capture-1",
                now - 10 * twoHoursMs,
                now,
                "/x/capture-1",
                "/x/capture-1",
            ),
        )
    }

    @Test
    fun unknownOrFutureAgeIsNotOrphan() {
        val now = 100L * twoHoursMs
        assertFalse(CaptureScratchCleanup.isOrphan("capture-1", 0L, now, null, "/x/capture-1"))
        assertFalse(
            CaptureScratchCleanup.isOrphan("capture-1", now + 1000L, now, null, "/x/capture-1"),
        )
    }

    @Test
    fun nonScratchNamesAreNeverOrphan() {
        val now = 100L * twoHoursMs
        assertFalse(
            CaptureScratchCleanup.isOrphan("media", now - 10 * twoHoursMs, now, null, "/x/media"),
        )
    }

    @Test
    fun sweepDeletesOnlyOldNonActiveScratchDirs() {
        val root = folder.newFolder("files")
        val now = System.currentTimeMillis()
        val old = now - twoHoursMs - 60_000L

        val orphan = File(root, "capture-111").apply {
            mkdirs()
            File(this, "segment-0.mp4").writeBytes(byteArrayOf(1, 2, 3))
            assertTrue(setLastModified(old))
        }
        val recent = File(root, "capture-222").apply {
            mkdirs()
            assertTrue(setLastModified(now))
        }
        val active = File(root, "capture-333").apply {
            mkdirs()
            assertTrue(setLastModified(old))
        }
        val media = File(root, "media").apply {
            mkdirs()
            File(this, "recordings").mkdirs()
            assertTrue(setLastModified(old))
        }
        val scratchFile = File(root, "capture-not-a-dir").apply {
            writeBytes(byteArrayOf(9))
            assertTrue(setLastModified(old))
        }

        val deleted = CaptureScratchCleanup.sweep(root, active, now)

        assertEquals(listOf(orphan), deleted)
        assertFalse(orphan.exists())
        assertTrue(recent.exists())
        assertTrue(active.exists())
        assertTrue(media.exists())
        assertTrue(scratchFile.exists())
    }

    @Test
    fun sweepMissingDirReturnsEmpty() {
        val missing = File(folder.root, "does-not-exist")
        assertTrue(CaptureScratchCleanup.sweep(missing, null).isEmpty())
    }
}
