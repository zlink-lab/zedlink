package dev.zedlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

/** Port of `ConversationCacheTests.swift` (Android never had the legacy single-file cache). */
class ConversationCacheTest {
    private fun snapshot(thread: String = "thread", title: String = "Fixture", entries: List<String> = listOf("## Assistant\n\nHello"), total: Int = entries.size) =
        ThreadSnapshot(thread, title, "Idle", null, "instance", "epoch", 1, entries, 0, total, false, emptyList(), false, false,
            emptyList(), emptyList(), emptyList())

    private fun directory(): File = Files.createTempDirectory("zedlink-cache-test").toFile()

    @Test fun persistsAndSkipsUnchangedWrite() {
        val dir = directory()
        try {
            val original = CachedConversation.of("gateway", "project", snapshot(), Instant.now().minusSeconds(5))!!
            ConversationCache(dir).save(original)
            val cache = ConversationCache(dir)
            assertEquals(original.entries, cache.read("gateway", "project", "thread")?.entries)
            cache.save(CachedConversation.of("gateway", "project", snapshot())!!)
            assertEquals(original.updatedAt, cache.read("gateway", "project", "thread")?.updatedAt)
            assertEquals(original.entries, ConversationCache(dir).read("gateway", "project", "thread")?.entries)
        } finally { dir.deleteRecursively() }
    }

    @Test fun cacheEvictsOldestConversation() {
        val dir = directory()
        try {
            val cache = ConversationCache(dir)
            val start = Instant.now().minusSeconds(100)
            for (index in 0 until 25) {
                cache.save(CachedConversation.of("gateway", "project", snapshot("thread-$index", "Fixture $index"), start.plusSeconds(index.toLong()))!!)
            }
            val restored = ConversationCache(dir).list("gateway", "project")
            assertEquals(24, restored.size)
            assertFalse(restored.any { it.threadId == "thread-0" })
            assertTrue(restored.any { it.threadId == "thread-24" })
        } finally { dir.deleteRecursively() }
    }

    @Test fun cacheKeepsRecentConversationsWithinDiskBudget() {
        val dir = directory()
        try {
            val cache = ConversationCache(dir)
            val start = Instant.now().minusSeconds(100)
            for (index in 0 until 20) {
                cache.save(CachedConversation.of("gateway", "project", snapshot("thread-$index", "Fixture $index",
                    listOf("## Assistant\n\n" + "x".repeat(450_000))), start.plusSeconds(index.toLong()))!!)
            }
            val restored = ConversationCache(dir).list("gateway", "project")
            assertTrue(restored.size < 20)
            assertTrue(restored.any { it.threadId == "thread-19" })
            assertFalse(restored.any { it.threadId == "thread-0" })
            assertTrue(restored.sumOf { it.toJson().toString().toByteArray().size } <= 8 * 1024 * 1024)
        } finally { dir.deleteRecursively() }
    }

    @Test fun olderSaveCannotReplaceNewerConversation() {
        val dir = directory()
        try {
            val cache = ConversationCache(dir)
            val now = Instant.now()
            val older = CachedConversation.of("gateway", "project", snapshot(title = "Older", entries = listOf("## Assistant\n\nOlder")), now.minusSeconds(2))!!
            val newer = CachedConversation.of("gateway", "project", snapshot(title = "Newer", entries = listOf("## Assistant\n\nNewer")), now.minusSeconds(1))!!
            cache.save(newer)
            cache.save(older)
            assertEquals("Newer", cache.read("gateway", "project", "thread")?.title)
        } finally { dir.deleteRecursively() }
    }

    @Test fun savedPageIsBoundedScopedAndRemovedOnUnexpose() {
        val dir = directory()
        try {
            val cache = ConversationCache(dir)
            val entries = (0 until 140).map { "## Assistant\n\nEntry $it" }
            val saved = CachedConversation.of("Gateway", "project", snapshot(entries = entries, total = 140))!!
            assertEquals(12, saved.entryStartIndex)
            assertEquals(128, saved.entries.size)
            assertEquals(116, saved.displaySnapshot().entryStartIndex)
            assertEquals(entries[116], saved.displaySnapshot().entries.first())
            assertEquals(entries.last(), saved.displaySnapshot().entries.last())
            assertEquals(12, saved.displaySnapshot(128).entryStartIndex)
            cache.save(saved)
            val restored = ConversationCache(dir)
            assertEquals(entries.last(), restored.read("gateway", "project", "thread")?.entries?.last())
            assertTrue(restored.list("gateway", "other").isEmpty())
            restored.remove("gateway", "project", "thread")
            assertTrue(ConversationCache(dir).list("gateway", "project").isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun keepsEntryTimesOfTheSavedRange() {
        val times = mapOf(0 to NativeEntryTime(Instant.ofEpochSecond(1_800_000_000), Instant.ofEpochSecond(1_800_000_010)),
            139 to NativeEntryTime(Instant.ofEpochSecond(1_800_000_100), Instant.ofEpochSecond(1_800_000_200)))
        val entries = (0 until 140).map { "## User\n\n$it" }
        val saved = CachedConversation.of("g", "t", snapshot(entries = entries).copy(entryTimes = times))!!
        assertEquals(setOf(139), saved.entryTimes.keys)
        val decoded = CachedConversation.fromJson(org.json.JSONObject(saved.toJson().toString()))
        assertNotNull(decoded)
        assertEquals(Instant.ofEpochSecond(1_800_000_200), decoded!!.lastMessageAt)
    }
}
