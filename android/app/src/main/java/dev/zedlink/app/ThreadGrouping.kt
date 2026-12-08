package dev.zedlink.app

import java.time.Instant

/**
 * How the thread lists are shown: one history by last message, or grouped by project like Zed's
 * sidebar. One setting of this phone for the Sessions and Сводка lists.
 */
enum class ThreadGrouping(val label: String) {
    TIME("По времени"), PROJECT("По проектам");

    companion object {
        const val KEY = "zedlink.threadGrouping"
        fun of(raw: String?) = entries.firstOrNull { it.name.equals(raw, true) } ?: TIME
    }
}

/** Latest message first; a thread without a date (live, not yet in history) on top; ties by id. */
object ThreadOrder {
    fun precedes(left: Instant?, leftId: String, right: Instant?, rightId: String): Boolean {
        val l = left ?: Instant.MAX
        val r = right ?: Instant.MAX
        return if (l != r) l > r else leftId < rightId
    }

    fun <T> comparator(date: (T) -> Instant?, id: (T) -> String): Comparator<T> = Comparator { a, b ->
        when {
            precedes(date(a), id(a), date(b), id(b)) -> -1
            precedes(date(b), id(b), date(a), id(a)) -> 1
            else -> 0
        }
    }
}

/** The project a row is listed under. */
class ProjectKey(scope: String = "", host: String?, project: String?, connection: String? = null) {
    val id: String = listOf(scope, host.orEmpty(), project.orEmpty()).joinToString("\u001F")
    /** The bare project name (its badge colour); "Без проекта" when there is none. */
    val name: String = project?.takeIf { it.isNotEmpty() } ?: "Без проекта"
    val title: String = run {
        val parts = listOfNotNull(connection, host, project).filter { it.isNotEmpty() }
        if (!project.isNullOrEmpty()) parts.joinToString(" · ") else (parts + "Без проекта").joinToString(" · ")
    }

    override fun equals(other: Any?) = other is ProjectKey && other.id == id && other.title == title
    override fun hashCode() = id.hashCode()
}

/** One line of a thread list: a project header or a thread. */
sealed class ThreadListItem<out T> {
    abstract val key: String

    data class Header(val project: ProjectKey, val count: Int, val expanded: Boolean) : ThreadListItem<Nothing>() {
        override val key: String get() = "header/" + project.id
    }

    /** The key includes the section: a lazy list that sees the same key move between layouts can leave the row blank. */
    data class Thread<T>(val row: T, override val key: String) : ThreadListItem<T>()

    companion object {
        /**
         * `rows` come latest first, so projects are ordered by their latest message too. `TIME` keeps
         * the first `limit` rows; `PROJECT` shows every row of the expanded projects.
         */
        fun <T> list(rows: List<T>, grouping: ThreadGrouping, id: (T) -> String, expanded: (String) -> Boolean, limit: Int,
                     project: (T) -> ProjectKey): List<ThreadListItem<T>> {
            if (grouping != ThreadGrouping.PROJECT) return rows.take(limit).map { Thread(it, "time/" + id(it)) }
            val order = mutableListOf<ProjectKey>()
            val groups = mutableMapOf<String, MutableList<T>>()
            for (row in rows) {
                val key = project(row)
                if (key.id !in groups) order += key
                groups.getOrPut(key.id) { mutableListOf() } += row
            }
            return order.flatMap { key ->
                val members = groups[key.id].orEmpty()
                val open = expanded(key.id)
                listOf<ThreadListItem<T>>(Header(key, members.size, open)) +
                    if (open) members.map { Thread(it, key.id + "/" + id(it)) } else emptyList()
            }
        }
    }
}

/**
 * Projects open like an accordion: a list starts with every project collapsed, expanding one
 * collapses the others, and a search shows every project expanded.
 */
data class ProjectAccordion(val open: String? = null) {
    fun expanded(id: String, searching: Boolean) = searching || open == id
    fun toggle(id: String) = ProjectAccordion(if (open == id) null else id)
}

/**
 * A stable colour slot of a project name, so one project has the same badge colour in every list
 * and on iOS (`ProjectTint.slot` there): djb2 over the lower-cased UTF-8 bytes, modulo `count`.
 */
object ProjectTint {
    const val COUNT = 8

    fun slot(project: String, count: Int = COUNT): Int {
        var hash = 5381u
        for (byte in project.trim().lowercase().toByteArray(Charsets.UTF_8)) hash = hash * 33u + byte.toUByte().toUInt()
        return (hash % count.toUInt()).toInt()
    }
}
