package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorJournalTest {
    private fun entry(at: Long, message: String = "This operation is unavailable in the current Zed build.", source: String = "rpc thread.edit_review") =
        ErrorEntry(at, source, "UNSUPPORTED_CAPABILITY", message, "gateway laptop · thread t1")

    @Test fun repeatsFoldIntoOneEntry() {
        val journal = ErrorJournal()
        journal.add(entry(1_000)); journal.add(entry(2_000)); journal.add(entry(3_000))
        val entries = journal.entries()
        assertEquals(1, entries.size)
        assertEquals(3, entries[0].count)
        assertEquals(1_000, entries[0].firstAt)
        assertEquals(3_000, entries[0].at)
    }

    @Test fun oldRepeatStartsANewEntry() {
        val journal = ErrorJournal(foldWindowMillis = 1_000)
        journal.add(entry(0)); journal.add(entry(5_000))
        assertEquals(2, journal.entries().size)
    }

    @Test fun boundedNewestKept() {
        val journal = ErrorJournal(limit = 3)
        (1..5).forEach { journal.add(entry(it * 1L, message = "m$it")) }
        assertEquals(listOf("m3", "m4", "m5"), journal.entries().map { it.message })
    }

    @Test fun blankIsIgnoredAndNoticeDedupedAgainstRequest() {
        val journal = ErrorJournal()
        assertFalse(journal.add(ErrorEntry(1, "экран", null, "  ")))
        journal.add(entry(10_000, message = "Desktop Zed is unavailable."))
        assertTrue(journal.hasRecentMessage("Desktop Zed is unavailable.", 12_000))
        assertFalse(journal.hasRecentMessage("Desktop Zed is unavailable.", 20_000))
    }

    @Test fun roundTripAndText() {
        val journal = ErrorJournal()
        journal.add(entry(1_000)); journal.add(entry(2_000)); journal.add(ErrorEntry(3_000, "экран", null, "Live updates reconnecting"))
        val decoded = ErrorJournal.decode(ErrorJournal.encode(journal.entries()))
        assertEquals(journal.entries(), decoded)
        val text = ErrorJournal.text(decoded[0])
        assertTrue(text.contains("rpc thread.edit_review"))
        assertTrue(text.contains("×2"))
        assertTrue(text.contains("code: UNSUPPORTED_CAPABILITY"))
        assertTrue(text.contains("thread t1"))
        val report = ErrorJournal.report(decoded, "ZLink test")
        assertTrue(report.startsWith("ZLink test\nОшибок: 2"))
        assertTrue(report.indexOf("Live updates") < report.indexOf("edit_review"))
    }
}
