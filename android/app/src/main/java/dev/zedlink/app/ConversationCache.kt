package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant

/** Display-only transcript pages (`ConversationCache.swift`). A cached state never authorizes a native operation. */
data class CachedConversation(
    val gatewayId: String,
    val targetId: String,
    val threadId: String,
    val title: String,
    val entries: List<String>,
    val entryStartIndex: Int,
    val totalEntries: Int,
    val updatedAt: Instant,
    val entryTimes: Map<Int, NativeEntryTime> = emptyMap(),
) {
    val id: String get() = listOf(gatewayId, targetId, threadId).joinToString("\n")
    /** The newest message time in the copy, else when the copy was saved. */
    val lastMessageAt: Instant get() = entryTimes.values.maxOfOrNull { it.updatedAt } ?: updatedAt

    fun displaySnapshot(visibleCount: Int = 24): ThreadSnapshot {
        val visible = entries.takeLast(maxOf(1, visibleCount))
        val visibleStart = entryStartIndex + entries.size - visible.size
        return ThreadSnapshot(threadId, title, "Saved copy", null, "", "", 0, visible, visibleStart, totalEntries,
            visibleStart > 0, emptyList(), visibleStart > 0, false, emptyList(), emptyList(), emptyList(), entryTimes = entryTimes)
    }

    fun toJson(): JSONObject = JSONObject().put("gateway_id", gatewayId).put("target_id", targetId).put("thread_id", threadId)
        .put("title", title).put("entries", JSONArray(entries)).put("entry_start_index", entryStartIndex)
        .put("total_entries", totalEntries).put("updated_at", updatedAt.toEpochMilli())
        .put("entry_times", JSONArray().apply {
            entryTimes.toSortedMap().forEach { (index, time) ->
                put(JSONObject().put("index", index).put("at", time.at.toEpochMilli() / 1000.0).put("updated_at", time.updatedAt.toEpochMilli() / 1000.0))
            }
        })

    companion object {
        const val MAX_ENTRIES = 128
        const val MAX_ENTRY_BYTES = 512 * 1024

        /** Keeps a contiguous suffix of the loaded page; earlier entries remain on the gateway. */
        fun of(gatewayId: String, targetId: String, snapshot: ThreadSnapshot, updatedAt: Instant = Instant.now()): CachedConversation? {
            val suffix = mutableListOf<String>()
            var bytes = 0
            for (entry in snapshot.entries.takeLast(MAX_ENTRIES).asReversed()) {
                val size = entry.toByteArray(Charsets.UTF_8).size
                if (bytes + size > MAX_ENTRY_BYTES) break
                suffix += entry
                bytes += size
            }
            if (suffix.isEmpty()) return null
            val start = snapshot.entryStartIndex + snapshot.entries.size - suffix.size
            return CachedConversation(gatewayId.lowercase(), targetId, snapshot.threadId, snapshot.title, suffix.asReversed().toList(),
                start, snapshot.totalEntries, Instant.ofEpochMilli(updatedAt.toEpochMilli()), snapshot.entryTimes.filterKeys { it >= start })
        }

        fun fromJson(row: JSONObject): CachedConversation? {
            val gateway = row.optString("gateway_id").ifEmpty { return null }
            val target = row.optString("target_id").ifEmpty { return null }
            val thread = row.optString("thread_id").ifEmpty { return null }
            val entries = row.optJSONArray("entries") ?: return null
            if (!row.has("updated_at")) return null
            return CachedConversation(gateway, target, thread, row.optString("title"),
                (0 until entries.length()).map { entries.optString(it) }, row.optInt("entry_start_index"), row.optInt("total_entries"),
                Instant.ofEpochMilli(row.optLong("updated_at")), NativeEntryTime.page(row.optJSONArray("entry_times")))
        }
    }
}

/**
 * Saved conversation copies, one JSON file each, in the app's no-backup storage. Bounded by count,
 * age and total size; the newest copies win.
 */
class ConversationCache(private val directory: File) {
    private var records: List<CachedConversation>? = null
    private val recordSizes = mutableMapOf<String, Int>()
    private val lifetimeMillis = 90L * 24 * 60 * 60 * 1000
    private val maxRecords = 24
    private val maxTotalBytes = 8 * 1024 * 1024

    @Synchronized private fun current(): List<CachedConversation> {
        records?.let { return it }
        val decoded = (directory.listFiles() ?: emptyArray()).filter { it.extension == "json" }.mapNotNull { file ->
            runCatching {
                val text = file.readText()
                CachedConversation.fromJson(JSONObject(text))?.let { it to text.toByteArray().size }
            }.getOrNull()
        }
        val now = System.currentTimeMillis()
        val seen = mutableSetOf<String>()
        val candidates = decoded.filter { now - it.first.updatedAt.toEpochMilli() < lifetimeMillis }
            .sortedByDescending { it.first.updatedAt }
            .filter { seen.add(it.first.id) }
        recordSizes.clear()
        candidates.forEach { recordSizes[it.first.id] = it.second }
        val valid = retained(candidates.map { it.first })
        records = valid
        removeFiles(valid.map { it.id }.toSet())
        return valid
    }

    @Synchronized fun list(gatewayId: String, targetId: String): List<CachedConversation> =
        current().filter { it.gatewayId == gatewayId.lowercase() && it.targetId == targetId }

    @Synchronized fun read(gatewayId: String, targetId: String, threadId: String): CachedConversation? =
        list(gatewayId, targetId).firstOrNull { it.threadId == threadId }

    @Synchronized fun save(conversation: CachedConversation) {
        val next = current().toMutableList()
        next.firstOrNull { it.id == conversation.id }?.let { previous ->
            if (previous.updatedAt > conversation.updatedAt) return
            if (previous.title == conversation.title && previous.entryStartIndex == conversation.entryStartIndex &&
                previous.totalEntries == conversation.totalEntries && previous.entries == conversation.entries &&
                previous.entryTimes == conversation.entryTimes) return
        }
        next.removeAll { it.id == conversation.id }
        next.add(0, conversation)
        if (!writeRecord(conversation)) return
        val kept = retained(next)
        records = kept
        removeFiles(kept.map { it.id }.toSet())
    }

    @Synchronized fun remove(gatewayId: String) {
        val kept = current().filter { it.gatewayId != gatewayId.lowercase() }
        records = kept
        removeFiles(kept.map { it.id }.toSet())
    }

    @Synchronized fun remove(gatewayId: String, targetId: String, threadId: String) {
        val kept = current().filter { it.gatewayId != gatewayId.lowercase() || it.targetId != targetId || it.threadId != threadId }
        records = kept
        removeFiles(kept.map { it.id }.toSet())
    }

    private fun fileName(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) } + ".json"

    /** The newest copies within both a record count and an encoded disk budget. */
    private fun retained(candidates: List<CachedConversation>): List<CachedConversation> {
        val kept = mutableListOf<CachedConversation>()
        var total = 0
        for (candidate in candidates) {
            if (kept.size >= maxRecords) continue
            val size = recordSizes[candidate.id] ?: candidate.toJson().toString().toByteArray().size
            if (total + size > maxTotalBytes) continue
            kept += candidate
            total += size
        }
        return kept
    }

    private fun writeRecord(record: CachedConversation): Boolean = try {
        directory.mkdirs()
        val data = record.toJson().toString().toByteArray()
        val target = File(directory, fileName(record.id))
        val temporary = File(directory, target.name + ".tmp")
        temporary.writeBytes(data)
        if (!temporary.renameTo(target)) { temporary.delete(); throw java.io.IOException("rename") }
        recordSizes[record.id] = data.size
        true
    } catch (_: Exception) {
        // A cache failure must not affect the native session or expose transcript text in logs.
        false
    }

    private fun removeFiles(retained: Set<String>) {
        recordSizes.keys.retainAll(retained)
        val names = retained.map(::fileName).toSet()
        (directory.listFiles() ?: emptyArray()).filter { it.extension == "json" && it.name !in names }.forEach { it.delete() }
    }

    companion object {
        @Volatile private var instance: ConversationCache? = null
        fun shared(context: android.content.Context): ConversationCache = instance ?: synchronized(this) {
            instance ?: ConversationCache(File(context.noBackupFilesDir, "conversations-v2")).also { instance = it }
        }
    }
}
