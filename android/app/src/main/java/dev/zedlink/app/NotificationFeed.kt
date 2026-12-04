package dev.zedlink.app

import android.content.SharedPreferences
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

// MARK: Notification feed (`notifications.list`)

/** A push the gateway raised, or the text of a tapped alert that belongs to no thread. */
data class FeedItem(
    val gatewayId: String,
    val number: Int,
    val at: Instant,
    val event: String,
    val title: String,
    val subtitle: String?,
    val body: String,
    val targetId: String,
    val threadId: String?,
    val projectId: String?,
    val hostId: String?,
    val entryIndex: Int?,
) {
    val id: String get() = "${gatewayId.lowercase()}\n$number\n${at.epochSecond}"

    /** SF Symbol name used by the iOS app; map it to a Material icon in the UI. */
    val symbol: String
        get() = when (event) {
            "approval" -> "hand.raised"
            "input" -> "questionmark.bubble"
            "done" -> "checkmark.circle"
            "error" -> "exclamationmark.triangle"
            "stopped" -> "stop.circle"
            "autopilot" -> "clock.arrow.circlepath"
            "zed_hung" -> "exclamationmark.octagon"
            "zed_update" -> "arrow.down.circle"
            else -> "bell"
        }

    companion object {
        fun parse(row: JSONObject, gatewayId: String): FeedItem? {
            val number = ExtrasJson.int(row.opt("id")) ?: return null
            val at = ExtrasJson.instant(row.opt("at")) ?: return null
            return FeedItem(
                gatewayId = gatewayId,
                number = number,
                at = at,
                event = row.opt("event") as? String ?: "",
                title = row.opt("title") as? String ?: "ZLink",
                subtitle = (row.opt("subtitle") as? String)?.takeIf { it.isNotEmpty() },
                body = row.opt("body") as? String ?: "",
                targetId = row.opt("target_id") as? String ?: "",
                threadId = (row.opt("thread_id") as? String)?.takeIf { it.isNotEmpty() },
                projectId = row.opt("project_id") as? String,
                hostId = row.opt("host_id") as? String,
                entryIndex = ExtrasJson.int(row.opt("entry_index")),
            )
        }

        /** The text of a tapped push without a thread, taken from the alert itself. */
        fun fromAlert(data: Map<String, String>, now: Instant = Instant.now()): FeedItem? {
            val gateway = data["gateway"] ?: return null
            val body = data["alert_body"] ?: return null
            return FeedItem(
                gatewayId = gateway,
                number = 0,
                at = data["created"]?.toDoubleOrNull()?.let(::instantOfSeconds) ?: now,
                event = data["event"] ?: data["type"] ?: "",
                title = data["alert_title"] ?: "ZLink",
                subtitle = data["alert_subtitle"],
                body = body,
                targetId = data["target"] ?: "",
                threadId = null,
                projectId = null,
                hostId = null,
                entryIndex = null,
            )
        }

        private fun instantOfSeconds(seconds: Double): Instant? {
            if (!seconds.isFinite()) return null
            val whole = Math.floor(seconds)
            return Instant.ofEpochSecond(whole.toLong(), ((seconds - whole) * 1e9).toLong())
        }
    }
}

/**
 * Which notifications this phone has already shown. A notification about a thread also counts
 * as read once the thread itself has nothing unread. Immutable: the mark functions return a new state.
 */
data class FeedReadState(
    /** Everything up to this moment is read ("Прочитать всё"). */
    val through: Instant = DISTANT_PAST,
    /** Newer ones that were opened one by one (`FeedItem.id`), oldest first. */
    val opened: List<String> = emptyList(),
) {
    /** `threadUnread`: the thread's `summary.unread` count, null when the gateway does not count. */
    fun isUnread(item: FeedItem, threadUnread: Int?): Boolean {
        if (item.at <= through || opened.contains(item.id)) return false
        if (item.threadId != null && threadUnread == 0 && THREAD_EVENTS.contains(item.event)) return false
        return true
    }

    fun markOpened(items: List<FeedItem>): FeedReadState {
        val next = opened.toMutableList()
        for (item in items) if (item.at > through && !next.contains(item.id)) next.add(item.id)
        return copy(opened = if (next.size > OPENED_LIMIT) next.drop(next.size - OPENED_LIMIT) else next)
    }

    fun markAll(through: Instant): FeedReadState = FeedReadState(maxOf(this.through, through), emptyList())

    fun toJson(): String = JSONObject()
        .put("through_s", through.epochSecond)
        .put("through_ns", through.nano)
        .put("opened", JSONArray(opened))
        .toString()

    fun save(prefs: SharedPreferences) {
        prefs.edit().putString(KEY, toJson()).apply()
    }

    companion object {
        const val KEY = "zedlink.feedRead"
        /** Stands in for Swift's `Date.distantPast`. */
        val DISTANT_PAST: Instant = Instant.parse("0001-01-01T00:00:00Z")
        private const val OPENED_LIMIT = 500
        /** Events the gateway also counts per thread (`summary.unread`). */
        private val THREAD_EVENTS = setOf("approval", "input", "done", "error", "stopped")

        /** Anything unreadable gives the empty state, as on iOS. */
        fun fromJson(text: String?): FeedReadState {
            if (text.isNullOrEmpty()) return FeedReadState()
            return try {
                val json = JSONObject(text)
                val through = if (json.has("through_s"))
                    Instant.ofEpochSecond(json.getLong("through_s"), json.optLong("through_ns", 0)) else DISTANT_PAST
                val array = json.optJSONArray("opened") ?: JSONArray()
                val opened = (0 until array.length()).mapNotNull { array.opt(it) as? String }
                FeedReadState(through, opened)
            } catch (_: Exception) {
                FeedReadState()
            }
        }

        fun load(prefs: SharedPreferences): FeedReadState = fromJson(prefs.getString(KEY, null))
    }
}

/** The chips of the notification list. */
enum class FeedFilter(val label: String) {
    ALL("Все"),
    NEW("Новые"),
    DECISIONS("Ждут меня"),
    DONE("Готово"),
    PROBLEMS("Проблемы"),
    SYSTEM("Система");

    val id: String get() = name.lowercase()

    fun matches(item: FeedItem, unread: Boolean): Boolean = when (this) {
        ALL -> true
        NEW -> unread
        DECISIONS -> item.event in listOf("approval", "input")
        DONE -> item.event == "done"
        PROBLEMS -> item.event in listOf("error", "stopped", "zed_hung")
        SYSTEM -> item.event in listOf("autopilot", "zed_update", "zed_hung")
    }
}

/** Where a conversation should scroll when it was opened from a notification. */
class ThreadFocus(
    val threadId: String,
    /** The transcript entry the notification is about. */
    val entryIndex: Int?,
    event: String?,
    val created: Instant = Instant.now(),
) {
    val id: UUID = UUID.randomUUID()
    /** The notification asks for a decision: show the pending request. */
    val review: Boolean = event == "approval" || event == "input"

    /** A conversation that could not be shown in time keeps its normal position. */
    fun isCurrent(now: Instant = Instant.now()): Boolean = Duration.between(created, now) < Duration.ofSeconds(90)
}
