package dev.zedlink.app

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** Token counts of a turn, a thread or a usage row (iOS `TokenCounts` in GatewayExtras.swift). */
data class TokenCounts(
    val input: Int = 0,
    val output: Int = 0,
    val cacheRead: Int = 0,
    val cacheWrite: Int = 0,
    val thought: Int = 0,
    /** The gateway's own total when it sends one. */
    val reportedTotal: Int? = null,
) {
    /** Thought tokens are shown on their own: agents count them inside `output`. */
    val total: Int get() = reportedTotal ?: (input + output + cacheRead + cacheWrite)

    operator fun plus(other: TokenCounts): TokenCounts = TokenCounts(
        input = input + other.input,
        output = output + other.output,
        cacheRead = cacheRead + other.cacheRead,
        cacheWrite = cacheWrite + other.cacheWrite,
        thought = thought + other.thought,
        reportedTotal = if (reportedTotal != null && other.reportedTotal != null) reportedTotal + other.reportedTotal else null,
    )

    companion object {
        fun parse(row: JSONObject): TokenCounts {
            val source = row.optJSONObject("tokens") ?: row.optJSONObject("usage") ?: row
            return TokenCounts(
                input = value(source, "input_tokens", "input"),
                output = value(source, "output_tokens", "output"),
                cacheRead = value(source, "cache_read_tokens", "cache_read", "cached_read_tokens"),
                cacheWrite = value(source, "cache_write_tokens", "cache_write", "cached_write_tokens"),
                thought = value(source, "thought_tokens", "thought"),
                reportedTotal = listOf("total_tokens", "total").firstNotNullOfOrNull { ExtrasJson.int(source.opt(it)) },
            )
        }

        private fun value(row: JSONObject, vararg keys: String): Int {
            for (key in keys) ExtrasJson.int(row.opt(key))?.let { return maxOf(0, it) }
            return 0
        }
    }
}

// MARK: Usage by model and project (`stats.models`)

data class ModelUsageRow(
    val agent: String,
    val model: String,
    val project: String,
    val requests: Int,
    val tokens: TokenCounts,
)

data class ModelUsageGroup(
    val name: String,
    val requests: Int,
    val tokens: TokenCounts,
    /** The same rows split by the other dimension; empty inside a part. */
    val parts: List<ModelUsageGroup>,
) {
    val id: String get() = name
}

enum class ModelUsageDimension(val label: String) {
    MODEL("Модели"),
    PROJECT("Проекты");

    val other: ModelUsageDimension get() = if (this == MODEL) PROJECT else MODEL

    fun name(row: ModelUsageRow): String = if (this == MODEL) row.model else row.project

    /** What a group is called on screen: a project by its folder name (`lastPathComponent`). */
    fun title(name: String): String {
        if (this != PROJECT) return name
        val trimmed = name.trimEnd('/')
        if (trimmed.isEmpty()) return if (name.isEmpty()) "" else "/"
        return trimmed.substringAfterLast('/')
    }
}

data class ModelUsageReport(
    val rows: List<ModelUsageRow>,
    /** When the gateway last read the logs; null while the first read is running. */
    val scannedAt: Instant?,
    val truncated: Boolean,
) {
    val total: ModelUsageGroup get() = group("", rows, emptyList())

    /** Largest first, each with its split by the other dimension. */
    fun groups(by: ModelUsageDimension): List<ModelUsageGroup> =
        split(rows, by) { split(it, by.other) { emptyList() } }

    companion object {
        fun parse(result: JSONObject): ModelUsageReport {
            val array = result.opt("rows") as? JSONArray ?: JSONArray()
            val rows = (0 until array.length()).mapNotNull { index ->
                val row = array.opt(index) as? JSONObject ?: return@mapNotNull null
                val model = row.opt("model") as? String ?: return@mapNotNull null
                val project = row.opt("project") as? String ?: return@mapNotNull null
                ModelUsageRow(agent = row.opt("agent") as? String ?: "?", model = model, project = project,
                    requests = ExtrasJson.int(row.opt("requests")) ?: 0, tokens = TokenCounts.parse(row))
            }
            return ModelUsageReport(
                rows = rows,
                scannedAt = ExtrasJson.instant(result.opt("scanned_at")),
                truncated = result.opt("truncated") as? Boolean ?: false,
            )
        }

        private fun split(rows: List<ModelUsageRow>, by: ModelUsageDimension,
                          parts: (List<ModelUsageRow>) -> List<ModelUsageGroup>): List<ModelUsageGroup> =
            rows.groupBy { by.name(it) }
                .map { (name, members) -> group(name, members, parts(members)) }
                .sortedWith(compareByDescending<ModelUsageGroup> { it.tokens.total }.thenBy { it.name })

        private fun group(name: String, rows: List<ModelUsageRow>, parts: List<ModelUsageGroup>): ModelUsageGroup =
            ModelUsageGroup(name = name, requests = rows.sumOf { it.requests },
                tokens = rows.fold(TokenCounts()) { sum, row -> sum + row.tokens }, parts = parts)
    }
}
