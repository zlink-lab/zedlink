package dev.zedlink.app

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One failure the app saw: a gateway request that failed (`source` = `rpc thread.settings`) or a
 * notice shown on screen (`source` = `экран`). Repeats of the same failure fold into `count`.
 * Never holds credentials: only method names, codes, messages, hosts and thread ids.
 */
data class ErrorEntry(
    val at: Long,
    val source: String,
    val code: String?,
    val message: String,
    val detail: String = "",
    val count: Int = 1,
    val firstAt: Long = at,
)

/** The journal itself, without Android: newest last, bounded, repeats folded. */
class ErrorJournal(private val limit: Int = 300, private val foldWindowMillis: Long = 10 * 60_000L) {
    private val items = ArrayList<ErrorEntry>()

    @Synchronized fun entries(): List<ErrorEntry> = items.toList()

    @Synchronized fun replace(entries: List<ErrorEntry>) { items.clear(); items.addAll(entries.takeLast(limit)) }

    @Synchronized fun clear() = items.clear()

    /** Adds an entry, or bumps a recent one with the same source, code, message and detail. False when nothing changed. */
    @Synchronized fun add(entry: ErrorEntry): Boolean {
        val message = entry.message.trim()
        if (message.isEmpty() && entry.code.isNullOrBlank()) return false
        val clean = entry.copy(message = message.take(4000), detail = entry.detail.trim().take(4000))
        val start = maxOf(0, items.size - 30)
        for (index in items.indices.reversed()) {
            if (index < start) break
            val old = items[index]
            if (clean.at - old.at > foldWindowMillis) break
            if (old.source == clean.source && old.code == clean.code && old.message == clean.message && old.detail == clean.detail) {
                items.removeAt(index)
                items.add(old.copy(at = clean.at, count = old.count + 1))
                return true
            }
        }
        items.add(clean)
        while (items.size > limit) items.removeAt(0)
        return true
    }

    /** A notice on screen repeats the message of a request that just failed; that one already has the details. */
    @Synchronized fun hasRecentMessage(message: String, now: Long, withinMillis: Long = 5_000L): Boolean =
        items.asReversed().takeWhile { now - it.at <= withinMillis }.any { it.message == message.trim() }

    companion object {
        fun encode(entries: List<ErrorEntry>): String = JSONArray().apply {
            entries.forEach { entry ->
                put(JSONObject().put("at", entry.at).put("first_at", entry.firstAt).put("source", entry.source)
                    .put("code", entry.code ?: JSONObject.NULL).put("message", entry.message).put("detail", entry.detail).put("count", entry.count))
            }
        }.toString()

        fun decode(text: String?): List<ErrorEntry> = runCatching {
            val array = JSONArray(text ?: return emptyList())
            (0 until array.length()).mapNotNull { index ->
                val row = array.optJSONObject(index) ?: return@mapNotNull null
                val at = row.optLong("at")
                ErrorEntry(at, row.optString("source"), row.optString("code").takeIf { it.isNotBlank() && !row.isNull("code") },
                    row.optString("message"), row.optString("detail"), row.optInt("count", 1).coerceAtLeast(1), row.optLong("first_at", at))
            }
        }.getOrDefault(emptyList())

        private fun time(at: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(at))

        /** Plain text for the clipboard: what to paste into a chat or an issue. */
        fun text(entry: ErrorEntry): String = buildString {
            append(time(entry.at)).append("  ").append(entry.source)
            if (entry.count > 1) append("  ×").append(entry.count).append(" с ").append(time(entry.firstAt))
            append('\n')
            if (!entry.code.isNullOrBlank()) append("code: ").append(entry.code).append('\n')
            append(entry.message.ifBlank { "(без текста)" })
            if (entry.detail.isNotBlank()) append('\n').append(entry.detail)
        }

        fun report(entries: List<ErrorEntry>, header: String): String = buildString {
            append(header.trim()).append('\n')
            append("Ошибок: ").append(entries.size).append("\n\n")
            entries.asReversed().forEach { append(text(it)).append("\n\n") }
        }.trimEnd() + "\n"
    }
}

/** The app-wide error journal, kept across restarts. Requests and screens record into it from any thread. */
object ErrorLog {
    private val journal = ErrorJournal()
    private var preferences: SharedPreferences? = null

    /** Bumps on every change so Compose redraws the journal screen and the counters. */
    var revision by mutableIntStateOf(0)
        private set

    /** The journal screen is open (a full-screen dialog over any tab, so an open thread stays open). */
    var showing by androidx.compose.runtime.mutableStateOf(false)

    fun attach(context: Context) {
        if (preferences != null) return
        val stored = context.applicationContext.getSharedPreferences("zedlink-errors", Context.MODE_PRIVATE)
        preferences = stored
        journal.replace(ErrorJournal.decode(stored.getString("entries", null)))
        revision++
    }

    fun entries(): List<ErrorEntry> = journal.entries()

    val count: Int get() = journal.entries().size

    fun clear() { journal.clear(); changed() }

    fun record(source: String, message: String, code: String? = null, detail: String = "") {
        if (journal.add(ErrorEntry(System.currentTimeMillis(), source, code, message, detail))) changed()
    }

    /** A gateway call failed. Cancelled calls are not failures. */
    fun recordFailure(source: String, error: Throwable, detail: String = "") {
        if (error is kotlinx.coroutines.CancellationException) return
        record(source, error.message ?: error.javaClass.simpleName, (error as? GatewayException)?.code,
            listOf(detail, causes(error)).filter { it.isNotBlank() }.joinToString("\n"))
    }

    /** A notice the user saw; skipped when it repeats a request failure recorded a moment ago. */
    fun recordNotice(where: String, message: String) {
        if (message.isBlank() || journal.hasRecentMessage(message, System.currentTimeMillis())) return
        record(where, message)
    }

    fun report(): String {
        val header = "ZLink Android ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, UI ${BuildConfig.UI_REVISION}) · " +
            "Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
        return ErrorJournal.report(entries(), header)
    }

    private fun causes(error: Throwable): String {
        val parts = mutableListOf(error.javaClass.simpleName)
        var cause = error.cause
        var depth = 0
        while (cause != null && cause !== error && depth < 4) {
            parts += "${cause.javaClass.simpleName}: ${cause.message.orEmpty()}".trimEnd(' ', ':')
            cause = cause.cause; depth++
        }
        return parts.joinToString(" ← ")
    }

    private fun changed() {
        preferences?.edit()?.putString("entries", ErrorJournal.encode(journal.entries()))?.apply()
        revision++
    }
}
