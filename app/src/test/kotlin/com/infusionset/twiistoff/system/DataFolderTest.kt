package com.infusionset.twiistoff.system

import com.infusionset.twiistoff.system.DataFolder.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class DataFolderTest {

    private fun log(day: Int, bytes: Long = 10) = Entry("twiistoff-2026-12-%02d.log".format(day), bytes, day.toLong())

    @Test
    fun `log files are named by local date`() {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("twiistoff-2026-12-04.log", DataFolder.logFileName(1_796_385_600_000L)) // 2026-12-04 12:00 UTC
        } finally {
            TimeZone.setDefault(old)
        }
        assertTrue(DataFolder.isLogFile("twiistoff-2026-12-04.log"))
        assertFalse(DataFolder.isLogFile("twiistoff-session-20261204-120000.txt"))
    }

    @Test
    fun `logs past the kept days are pruned, oldest first`() {
        val files = (1..16).map { log(it) }
        assertEquals(listOf("twiistoff-2026-12-02.log", "twiistoff-2026-12-01.log"), DataFolder.logsToPrune(files, keepDays = 14))
    }

    @Test
    fun `logs over the size cap are pruned from the oldest, never today's`() {
        val files = listOf(log(1, 60), log(2, 60), log(3, 60))
        assertEquals(listOf("twiistoff-2026-12-01.log"), DataFolder.logsToPrune(files, keepDays = 14, maxBytes = 130))
        // Today's file alone over the cap stays.
        assertEquals(listOf("twiistoff-2026-12-01.log", "twiistoff-2026-12-02.log"), DataFolder.logsToPrune(files, keepDays = 14, maxBytes = 10))
    }

    @Test
    fun `other files in logs are never pruned`() {
        val files = listOf(log(1), Entry("notes.txt", 999_999_999, 0))
        assertTrue(DataFolder.logsToPrune(files, keepDays = 1, maxBytes = 1).isEmpty())
    }

    @Test
    fun `exports keep the newest`() {
        val files = (1..5).map { Entry("e$it.txt", 1, it.toLong()) }
        assertEquals(listOf("e2.txt", "e1.txt"), DataFolder.exportsToPrune(files, keep = 3))
        assertTrue(DataFolder.exportsToPrune(files, keep = 50).isEmpty())
    }

    @Test
    fun `only plain files inside logs or exports may be served`() {
        assertEquals("logs/twiistoff-2026-12-04.log", DataFolder.safeRelativePath("logs/twiistoff-2026-12-04.log"))
        assertEquals("exports/a.json", DataFolder.safeRelativePath("/exports/a.json"))
        assertNull(DataFolder.safeRelativePath("logs/../exports/a.json"))
        assertNull(DataFolder.safeRelativePath("../shared_prefs/twiistoff.xml"))
        assertNull(DataFolder.safeRelativePath("logs/.."))
        assertNull(DataFolder.safeRelativePath("shared_prefs/twiistoff.xml"))
        assertNull(DataFolder.safeRelativePath("logs"))
        assertNull(DataFolder.safeRelativePath("logs/sub/a.log"))
        assertNull(DataFolder.safeRelativePath(null))
    }

    @Test
    fun `file names are made safe`() {
        assertEquals("twiistoff-session-00000000M-20261204-120000.txt", DataFolder.sanitiseName("twiistoff-session-00000000M-20261204-120000.txt"))
        assertEquals("a_b_c.txt", DataFolder.sanitiseName("a/b\\c.txt"))
        assertEquals("_.._x", DataFolder.sanitiseName("/../x"))
    }

    @Test
    fun `a chosen folder's tree id reads as a path`() {
        assertEquals("Documents/TwiistOff", FolderCopy.treeIdToPath("primary:Documents/TwiistOff"))
        assertEquals("internal storage", FolderCopy.treeIdToPath("primary:"))
        assertEquals("1234-ABCD: TwiistOff", FolderCopy.treeIdToPath("1234-ABCD:TwiistOff"))
    }
}
