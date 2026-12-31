package dev.zedlink.app

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

// Wave 3 gateway-local state (docs/zlink-wave3-contract.md §§ 1–4): unread counts, subscription
// limits and the autopilot. A gateway that predates a method answers HTTP 403
// `UNSUPPORTED_CAPABILITY`; its feature is then hidden silently and asked again after a while.

object ExtrasJson {
    fun number(value: Any?): Double? = when (value) {
        null, JSONObject.NULL -> null
        is Boolean -> null
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }

    fun int(value: Any?): Int? = number(value)?.let { if (it.isNaN()) null else it.roundToInt() }

    fun instantOf(seconds: Double): Instant = Instant.ofEpochMilli((seconds * 1000).toLong())

    /** Epoch seconds; null for missing, zero or negative values. */
    fun instant(value: Any?): Instant? = number(value)?.takeIf { it > 0 }?.let(::instantOf)

    fun text(value: Any?): String? = when (value) {
        null, JSONObject.NULL -> null
        is String -> value
        is Double -> if (value % 1.0 == 0.0 && kotlin.math.abs(value) < 1e15) value.toLong().toString() else value.toString()
        is Float -> text(value.toDouble())
        is Number -> value.toString()
        else -> null
    }

    fun string(row: JSONObject, key: String): String? = row.opt(key) as? String

    fun strings(value: Any?): List<String>? {
        val array = value as? JSONArray ?: return null
        return (0 until array.length()).map { array.opt(it) as? String ?: return null }
    }
}

object ExtrasFormat {
    private val ru = Locale.forLanguageTag("ru-RU")
    private val clock = DateTimeFormatter.ofPattern("HH:mm", ru)
    private val dayClock = DateTimeFormatter.ofPattern("d MMM, HH:mm", ru)

    /** "14:30" today, "28 нояб., 14:30" on another day. */
    fun time(instant: Instant, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
        val date = instant.atZone(zone)
        return if (date.toLocalDate() == now.atZone(zone).toLocalDate()) clock.format(date) else dayClock.format(date)
    }

    /** Age of a thread's last message: "только что", "12 мин назад", "5 ч 12 мин назад", "3 дн 5 ч назад". */
    fun ago(instant: Instant, now: Instant = Instant.now()): String {
        val minutes = maxOf(0L, (now.toEpochMilli() - instant.toEpochMilli()) / 60_000)
        if (minutes < 1) return "только что"
        if (minutes < 60) return "$minutes мин назад"
        val hours = minutes / 60
        if (hours < 24) return if (minutes % 60 == 0L) "$hours ч назад" else "$hours ч ${minutes % 60} мин назад"
        return if (hours % 24 == 0L) "${hours / 24} дн назад" else "${hours / 24} дн ${hours % 24} ч назад"
    }

    fun reset(instant: Instant) = "сброс в " + time(instant)

    fun percent(value: Double) = "${value.roundToInt()} %"
}

// MARK: Limits (`limits.list`)

data class LimitWindow(
    val kind: String,
    val usedPercent: Double,
    val resetsAt: Instant?,
    val status: String?,
    /** The window's `resets_at` is in the past; `usedPercent` is 0 until a new observation. */
    val reset: Boolean,
) {
    val label: String get() = label(kind)

    val statusLabel: String? get() = when (val value = status.orEmpty()) {
        "" -> null
        "allowed" -> "в норме"
        "allowed_warning" -> "близко к лимиту"
        "rejected" -> "лимит исчерпан"
        else -> value
    }

    /** 0…1 for a progress bar. */
    val fraction: Double get() = usedPercent / 100

    companion object {
        fun parse(row: JSONObject): LimitWindow? {
            val kind = (row.opt("kind") as? String)?.takeIf(String::isNotEmpty) ?: return null
            return LimitWindow(kind, (ExtrasJson.number(row.opt("used_percent")) ?: 0.0).coerceIn(0.0, 100.0),
                ExtrasJson.instant(row.opt("resets_at")), row.opt("status") as? String, row.opt("reset") as? Boolean ?: false)
        }

        fun label(kind: String): String = when (kind) {
            "five_hour" -> "5 часов"
            "seven_day" -> "7 дней"
            "seven_day_opus" -> "7 дней · Opus"
            "seven_day_sonnet" -> "7 дней · Sonnet"
            else -> {
                val minutes = if (kind.endsWith("m")) kind.dropLast(1).toIntOrNull() else null
                when {
                    minutes == null -> kind
                    minutes % 60 == 0 -> "${minutes / 60} ч"
                    else -> "$minutes мин"
                }
            }
        }
    }
}

data class AgentLimits(
    val agent: String,
    val label: String,
    val source: String?,
    val observedAt: Instant?,
    val windows: List<LimitWindow>,
) {
    val sourceLabel: String get() = when (val value = source.orEmpty()) {
        "" -> "неизвестно"
        "acp" -> "Claude Agent (ACP)"
        "codex_rollout" -> "журнал Codex"
        else -> value
    }

    /** The window closest to its limit, for the one-line summary. */
    val tightest: LimitWindow? get() = windows.maxByOrNull { it.usedPercent }

    companion object {
        fun parse(row: JSONObject): AgentLimits? {
            val agent = (row.opt("agent") as? String)?.takeIf(String::isNotEmpty) ?: return null
            return AgentLimits(agent, (row.opt("label") as? String)?.takeIf(String::isNotEmpty) ?: agent, row.opt("source") as? String,
                ExtrasJson.instant(row.opt("observed_at")), row.optJSONArray("windows").objectList().mapNotNull(LimitWindow::parse))
        }
    }
}

data class GatewayLimits(val gatewayId: String, val connectionName: String, val agents: List<AgentLimits>, val fetchedAt: Instant) {
    val id: String get() = gatewayId.lowercase()
}

/** Quick choices for a scheduled time: as soon as possible, hours from now, or a later 5-hour limit cycle. */
object SchedulePreset {
    val hours = listOf(1, 2, 3, 5)
    const val CYCLE_SECONDS = 5L * 60 * 60
    /** Sent a little after the reset, so the message does not land in the old window. */
    const val RESET_MARGIN_SECONDS = 2L * 60
    /** The shortest wait the time sheets accept. */
    const val MINIMUM_LEAD_SECONDS = 60L
    /** "Soon": just over the minimum, so it is still accepted when confirmed at once. */
    const val SOON_LEAD_SECONDS = 75L

    fun soon(now: Instant): Instant = now.plusSeconds(SOON_LEAD_SECONDS)

    /** A time that came too close while the sheet stayed open is moved just far enough to be accepted. */
    fun sendable(date: Instant, now: Instant): Instant = maxOf(date, now.plusSeconds(MINIMUM_LEAD_SECONDS + 5))

    fun after(hours: Int, now: Instant): Instant = now.plusSeconds(hours * 3600L)

    /** `cycles` 1: right after the running window resets; 2: one window later. Null when no window is running. */
    fun cycle(cycles: Int, reset: Instant?, now: Instant): Instant? {
        if (reset == null || !reset.isAfter(now) || cycles < 1) return null
        return reset.plusSeconds((cycles - 1) * CYCLE_SECONDS + RESET_MARGIN_SECONDS)
    }

    /**
     * The running 5-hour window of the thread's agent, matched by name as the gateway does.
     * Without a name the answer is given only when a single agent has such a window.
     */
    fun fiveHourReset(agents: List<AgentLimits>, agent: String?, now: Instant): Instant? {
        val name = agent.orEmpty().lowercase()
        var candidates = agents
        if (name.isNotEmpty()) {
            val key = listOf("claude", "codex").firstOrNull { it in name } ?: return null
            candidates = agents.filter { it.agent == key }
        }
        val resets = candidates.mapNotNull { limits -> limits.windows.firstOrNull { it.kind == "five_hour" && !it.reset }?.resetsAt }
            .filter { it.isAfter(now) }
        return resets.singleOrNull()
    }
}

// MARK: Autopilot (`autopilot.*`)

data class AutopilotSettings(
    /** Master switch (§6.1). `hasEnabled` / `hasStopPercent`: the gateway reported the field. */
    val enabled: Boolean = true,
    val continueText: String = "продолжай",
    val dailyLimit: Int = 5,
    val allowZedStart: Boolean = true,
    val allowZedRestart: Boolean = false,
    val holdPercent: Int = 95,
    val stopPercent: Int = 98,
    val holdMinResetMinutes: Int = 60,
    val stallMinutes: Int = 15,
    val hasEnabled: Boolean = false,
    val hasStopPercent: Boolean = false,
    /** Turns the user started are never hard-stopped. Off (default): they obey `stopPercent` too. */
    val userTurnsBypassLimits: Boolean = false,
    val hasUserTurnsBypassLimits: Boolean = false,
    /** Above this context share a thread stopped by a limit is compacted or continued in a new one. */
    val compactEnabled: Boolean = true,
    val hasCompactEnabled: Boolean = false,
    val compactPercent: Int = 25,
    val hasCompactPercent: Boolean = false,
) {
    /** Defaults, keeping which optional fields this gateway knows. */
    fun resetToDefaults() = AutopilotSettings(hasEnabled = hasEnabled, hasStopPercent = hasStopPercent,
        hasUserTurnsBypassLimits = hasUserTurnsBypassLimits, hasCompactEnabled = hasCompactEnabled,
        hasCompactPercent = hasCompactPercent)

    val payload: Map<String, Any> get() {
        val result = linkedMapOf<String, Any>(
            "continue_text" to continueText, "daily_limit" to dailyLimit,
            "allow_zed_start" to allowZedStart, "allow_zed_restart" to allowZedRestart,
            "hold_percent" to holdPercent, "hold_min_reset_minutes" to holdMinResetMinutes,
            "stall_minutes" to stallMinutes,
        )
        if (hasEnabled) result["enabled"] = enabled
        if (hasStopPercent) result["stop_percent"] = stopPercent
        if (hasUserTurnsBypassLimits) result["user_turns_bypass_limits"] = userTurnsBypassLimits
        if (hasCompactEnabled) result["compact_enabled"] = compactEnabled
        if (hasCompactPercent) result["compact_percent"] = compactPercent
        return result
    }

    /** `autopilot.settings` takes partial settings: only the fields that differ from `old`. */
    fun changes(old: AutopilotSettings): Map<String, Any> {
        val theirs = old.payload
        return payload.filter { (key, value) -> theirs[key] != value }
    }

    companion object {
        /** Missing or malformed fields keep the contract defaults. */
        fun parse(row: JSONObject?): AutopilotSettings {
            var s = AutopilotSettings()
            if (row == null) return s
            (row.opt("enabled") as? Boolean)?.let { s = s.copy(enabled = it, hasEnabled = true) }
            (row.opt("continue_text") as? String)?.let { s = s.copy(continueText = it) }
            ExtrasJson.int(row.opt("daily_limit"))?.let { s = s.copy(dailyLimit = it) }
            (row.opt("allow_zed_start") as? Boolean)?.let { s = s.copy(allowZedStart = it) }
            (row.opt("allow_zed_restart") as? Boolean)?.let { s = s.copy(allowZedRestart = it) }
            ExtrasJson.int(row.opt("hold_percent"))?.let { s = s.copy(holdPercent = it) }
            ExtrasJson.int(row.opt("stop_percent"))?.let { s = s.copy(stopPercent = it, hasStopPercent = true) }
            ExtrasJson.int(row.opt("hold_min_reset_minutes"))?.let { s = s.copy(holdMinResetMinutes = it) }
            (row.opt("user_turns_bypass_limits") as? Boolean)?.let { s = s.copy(userTurnsBypassLimits = it, hasUserTurnsBypassLimits = true) }
            (row.opt("compact_enabled") as? Boolean)?.let { s = s.copy(compactEnabled = it, hasCompactEnabled = true) }
            ExtrasJson.int(row.opt("compact_percent"))?.let { s = s.copy(compactPercent = it, hasCompactPercent = true) }
            ExtrasJson.int(row.opt("stall_minutes"))?.let { s = s.copy(stallMinutes = it) }
            return s
        }
    }
}

/** A series of scheduled messages: `messages` in turn, `cycles` times over. */
data class AutopilotSequence(
    val messages: List<String>,
    val cycles: Int,
    val pauseMinutes: Int,
    /** Zero-based index of the next step. */
    val position: Int = 0,
) {
    val total: Int get() = messages.size * cycles
    val completedCycles: Int get() = position / maxOf(1, messages.size)
    /** Index among `messages` of the one that goes out next. */
    val nextStep: Int get() = position % maxOf(1, messages.size)

    val progressLabel: String get() =
        "шаг ${minOf(position + 1, total)} из $total · цикл ${minOf(position / messages.size + 1, cycles)} из $cycles"

    companion object {
        const val MAXIMUM_MESSAGES = 10
        const val MAXIMUM_CYCLES = 50

        fun parse(row: JSONObject?): AutopilotSequence? {
            if (row == null) return null
            val messages = ExtrasJson.strings(row.opt("messages"))?.takeIf { it.isNotEmpty() } ?: return null
            val cycles = ExtrasJson.int(row.opt("cycles")) ?: return null
            return AutopilotSequence(messages, cycles, ExtrasJson.int(row.opt("pause_minutes")) ?: 0, ExtrasJson.int(row.opt("position")) ?: 0)
        }
    }
}

/**
 * Changes to a waiting series. Each step remembers where it was, so the series goes on from the
 * right message after steps are removed or added.
 */
data class AutopilotSeriesEdit(
    val base: AutopilotSequence,
    val steps: List<Step> = base.messages.mapIndexed { index, text -> Step(text = text, original = index) },
    val cycles: Int = base.cycles,
    val pauseMinutes: Int = base.pauseMinutes,
) {
    data class Step(val id: String = java.util.UUID.randomUUID().toString(), val text: String,
        /** Index in the series being edited; null for a new step. */
        val original: Int? = null)

    /** Where the series goes on in the current cycle; `steps.size` means with the next cycle. */
    val nextStep: Int get() = steps.count { (it.original ?: Int.MAX_VALUE) < base.nextStep }

    /** Finished cycles stay, and at least one message must remain to be sent. */
    val minimumCycles: Int get() = base.completedCycles + if (nextStep >= steps.size) 2 else 1

    val messages: List<String> get() = steps.map { it.text.trim() }

    val isValid: Boolean get() = steps.isNotEmpty() && "" !in messages && minimumCycles <= AutopilotSequence.MAXIMUM_CYCLES

    /** The series as the gateway will store it. */
    val result: AutopilotSequence get() = AutopilotSequence(messages, maxOf(cycles, minimumCycles), pauseMinutes,
        base.completedCycles * steps.size + nextStep)

    val changed: Boolean get() = result != base
}

/** The gateway took a series for a single message (it is older than the series). */
class AutopilotSequenceUnsupported : Exception("Этот gateway ещё не умеет серии. Обновите его.")

data class AutopilotJob(
    val jobId: String,
    val targetId: String,
    val threadId: String,
    val kind: String,
    val at: Instant,
    val text: String?,
    val reason: String,
    val attempts: Int,
    val sequence: AutopilotSequence?,
) {
    val kindLabel: String get() = if (kind == "warm") "Прогрев" else "Продолжение"
    val waitsForReset: Boolean get() = reason in RESET_REASONS
    val reasonLabel: String get() = AutopilotText.reason(reason)

    companion object {
        /** Reasons of jobs that wait for a subscription window to reset. */
        val RESET_REASONS = setOf("rate_limit", "budget_hold", "hard_stop", "stop_percent", "stopped")

        fun parse(row: JSONObject?): AutopilotJob? {
            if (row == null) return null
            val jobId = ExtrasJson.text(row.opt("job_id")) ?: return null
            val target = row.opt("target_id") as? String ?: return null
            val thread = row.opt("thread_id") as? String ?: return null
            val at = ExtrasJson.instant(row.opt("at")) ?: return null
            return AutopilotJob(jobId, target, thread, row.opt("kind") as? String ?: "continue", at, row.opt("text") as? String,
                row.opt("reason") as? String ?: "user", ExtrasJson.int(row.opt("attempts")) ?: 0, AutopilotSequence.parse(row.optJSONObject("sequence")))
        }
    }
}

data class AutopilotThreadState(val targetId: String, val threadId: String, val autoContinue: Boolean, val actionsToday: Int) {
    companion object {
        fun parse(row: JSONObject): AutopilotThreadState? {
            val target = row.opt("target_id") as? String ?: return null
            val thread = row.opt("thread_id") as? String ?: return null
            // §6.1: on unless explicitly switched off.
            return AutopilotThreadState(target, thread, row.opt("auto_continue") as? Boolean ?: true, ExtrasJson.int(row.opt("actions_today")) ?: 0)
        }
    }
}

/** One autopilot action (`autopilot.status` `log`, `autopilot.history` rows). Codes only, never transcript text. */
data class AutopilotLogEntry(
    val at: Instant,
    val targetId: String?,
    val threadId: String?,
    val action: String,
    val reason: String?,
    val detail: String?,
    val id: String,
) {
    val actionLabel: String get() = when (action) {
        "continued" -> "Продолжил"
        "warmed" -> "Прогрел"
        "compacted" -> "Запустил сжатие"
        "context_saved" -> "Сохранил переписку"
        "new_thread" -> "Перешёл в новый тред"
        "deferred" -> "Отложил"
        "skipped" -> "Пропустил"
        "zed_started" -> "Запустил Zed"
        "zed_restarted" -> "Перезапустил Zed"
        "stall_cancelled" -> "Остановил зависший ход"
        "stopped", "hard_stop", "cancelled_turn" -> "Остановил ход"
        "dropped" -> "Снял задание"
        "scheduled" -> "Запланировал"
        "failed" -> "Ошибка"
        else -> action
    }

    /** "Автопилот: продолжил после сброса лимита" — the note shown inside the thread. */
    fun note(stopPercent: Int): String {
        val why = reason.orEmpty()
        val suffix = detail?.let { " ($it)" }.orEmpty()
        val text = when (action) {
            "continued" -> when (why) {
                "rate_limit", "budget_hold", "hard_stop", "stop_percent", "stopped" -> "продолжил после сброса лимита"
                "max_turn_requests" -> "продолжил после лимита запросов хода"
                "stalled" -> "продолжил после зависания"
                "user" -> "продолжил по расписанию"
                else -> "продолжил"
            }
            "warmed" -> "прогрел кэш, пока ждём сброса"
            "compacted" -> "сжимает контекст перед ожиданием сброса"
            "context_saved" -> "сохранил переписку в .zlink/ctx"
            "new_thread" -> "продолжает в новом треде с чистым контекстом"
            "deferred" -> if (why.isEmpty()) "отложил продолжение" else "отложил продолжение (${AutopilotText.reason(why)})"
            "skipped" -> "пропустил продолжение$suffix"
            "zed_started" -> "запустил Zed"
            "zed_restarted" -> "перезапустил зависший Zed"
            "stall_cancelled" -> "остановил зависший ход"
            "stopped", "hard_stop", "cancelled_turn" -> "остановил на ${percent(detail) ?: stopPercent} %"
            "dropped" -> "снял задание$suffix"
            "scheduled" -> "запланировал продолжение"
            "failed" -> "ошибка$suffix"
            else -> action + suffix
        }
        return "Автопилот: $text"
    }

    companion object {
        fun parse(row: JSONObject, index: Int): AutopilotLogEntry? {
            val at = ExtrasJson.instant(row.opt("at")) ?: return null
            val action = row.opt("action") as? String ?: return null
            val thread = row.opt("thread_id") as? String
            val detail = (row.opt("detail") as? String)?.takeIf(String::isNotEmpty)
            val rowId = ExtrasJson.text(row.opt("id")) ?: ExtrasJson.text(row.opt("log_id"))
            return AutopilotLogEntry(at, row.opt("target_id") as? String, thread, action, (row.opt("reason") as? String)?.takeIf(String::isNotEmpty), detail,
                rowId ?: listOf(at.epochSecond.toString(), action, thread.orEmpty(), detail.orEmpty(), index.toString()).joinToString(":"))
        }

        fun list(rows: JSONArray?): List<AutopilotLogEntry> =
            rows.objectList().mapIndexedNotNull { index, row -> parse(row, index) }.sortedByDescending { it.at }

        /** A percentage in a detail code such as `used 98.4` or `98`. */
        private fun percent(detail: String?): Int? {
            if (detail == null) return null
            val digits = detail.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() || it == '.' }
            val value = digits.toDoubleOrNull() ?: return null
            return if (value in 1.0..100.0) value.roundToInt() else null
        }
    }
}

data class AutopilotStatus(
    val settings: AutopilotSettings,
    val jobs: List<AutopilotJob>,
    val threads: List<AutopilotThreadState>,
    val log: List<AutopilotLogEntry>,
) {
    fun thread(targetId: String, threadId: String) = threads.firstOrNull { it.targetId == targetId && it.threadId == threadId }
    fun jobs(targetId: String, threadId: String) = jobs.filter { it.targetId == targetId && it.threadId == threadId }

    /** The state the thread strip shows. A thread without a record is on (§6.1). */
    fun summary(targetId: String, threadId: String): AutopilotThreadSummary {
        val record = thread(targetId, threadId)
        return AutopilotThreadSummary(settings.enabled, record?.autoContinue ?: true, jobs(targetId, threadId).firstOrNull(),
            record?.actionsToday ?: 0, settings.dailyLimit)
    }

    companion object {
        fun parse(result: JSONObject) = AutopilotStatus(
            AutopilotSettings.parse(result.optJSONObject("settings")),
            result.optJSONArray("jobs").objectList().mapNotNull(AutopilotJob::parse).sortedBy { it.at },
            result.optJSONArray("threads").objectList().mapNotNull(AutopilotThreadState::parse),
            AutopilotLogEntry.list(result.optJSONArray("log")),
        )
    }
}

data class AutopilotThreadSummary(
    val globallyEnabled: Boolean,
    val autoContinue: Boolean,
    val nextJob: AutopilotJob?,
    val actionsToday: Int,
    val dailyLimit: Int,
) {
    val active: Boolean get() = globallyEnabled && autoContinue

    /** "Автопилот: вкл / выкл / ждёт сброса до 14:30 / задание в 15:00". */
    val statusText: String get() {
        nextJob?.let { job ->
            val time = ExtrasFormat.time(job.at)
            val base = if (job.waitsForReset) "Автопилот: ждёт сброса до $time" else "Автопилот: задание в $time"
            return if (globallyEnabled) base else "$base · выключен в настройках"
        }
        if (!globallyEnabled) return "Автопилот: выкл (в настройках)"
        return if (autoContinue) "Автопилот: вкл" else "Автопилот: выкл"
    }
}

/** `/auto …` typed on the phone is handled by the gateway itself (§3); nothing reached the agent. */
object AutopilotInterception {
    fun message(result: JSONObject): String? {
        if (result.opt("intercepted") != "autopilot") return null
        val text = (result.opt("message") as? String)?.trim().orEmpty()
        return text.ifEmpty { "Команда автопилота выполнена." }
    }
}

object AutopilotText {
    fun reason(code: String): String = when (code) {
        "user" -> "вручную"
        "rate_limit" -> "после лимита"
        "max_turn_requests" -> "лимит запросов хода"
        "stalled" -> "агент завис"
        "budget_hold" -> "ждёт сброса лимита"
        "hard_stop", "stop_percent", "stopped" -> "остановлен у предела лимита"
        "warm" -> "прогрев кэша"
        else -> code
    }

    fun failure(error: Throwable): String {
        if (GatewayErrors.isUnsupported(error)) return "Автопилот не поддерживается этим gateway."
        when ((error as? GatewayException)?.code) {
            "INVALID_REQUEST" -> return "Gateway не принял значение (INVALID_REQUEST). Проверьте время и поля."
            "NOT_FOUND", "UNKNOWN_JOB" -> return "Задание уже выполнено или отменено."
        }
        return error.message ?: "Ошибка запроса."
    }
}

// MARK: Token statistics (`stats.thread`, `stats.usage`, `stats.limits`)

object TokenFormat {
    /** 1 234 567 → "1,2 млн"; small values in full. */
    fun short(value: Int): String = when {
        value >= 1_000_000 -> String.format(Locale.US, "%.1f млн", value / 1_000_000.0).replace('.', ',')
        value >= 10_000 -> "${(value / 1000.0).roundToInt()} тыс."
        else -> String.format(Locale.forLanguageTag("ru-RU"), "%,d", value)
    }
}

data class ThreadTokenStats(val tokens: TokenCounts, val turns: Int, val compactions: Int?) {
    companion object {
        fun parse(result: JSONObject): ThreadTokenStats {
            val totals = result.optJSONObject("totals") ?: result
            return ThreadTokenStats(TokenCounts.parse(totals),
                ExtrasJson.int(totals.opt("turns")) ?: ExtrasJson.int(result.opt("turns")) ?: 0,
                ExtrasJson.int(totals.opt("compactions")) ?: ExtrasJson.int(result.opt("compactions")) ?: ExtrasJson.int(result.opt("compaction_turns")))
        }
    }
}

data class UsageDay(val day: LocalDate, val agent: String, val tokens: TokenCounts, val turns: Int)
data class UsageThread(val targetId: String, val threadId: String, val agent: String?, val tokens: TokenCounts, val turns: Int)

data class UsageStats(val days: List<UsageDay>, val threads: List<UsageThread>) {
    val agents: List<String> get() = days.map { it.agent }.toSet().sorted()

    fun totals(agent: String): Pair<TokenCounts, Int> {
        var tokens = TokenCounts()
        var turns = 0
        days.filter { it.agent == agent }.forEach { tokens += it.tokens; turns += it.turns }
        return tokens to turns
    }

    companion object {
        fun day(value: Any?): LocalDate? {
            if (value is String) return runCatching { LocalDate.parse(value.take(10)) }.getOrNull()
            return ExtrasJson.instant(value)?.atZone(ZoneOffset.UTC)?.toLocalDate()
        }

        /** `days`: rows per day and agent, or per day with an `agents` list. `threads`/`top_threads`: top threads. */
        fun parse(result: JSONObject): UsageStats {
            val days = mutableListOf<UsageDay>()
            for (row in (result.optJSONArray("days") ?: result.optJSONArray("usage")).objectList()) {
                val day = day(row.opt("day") ?: row.opt("date") ?: row.opt("at")) ?: continue
                val agents = row.optJSONArray("agents")
                if (agents != null) agents.objectList().forEach { agent ->
                    days += UsageDay(day, agent.opt("agent") as? String ?: "?", TokenCounts.parse(agent), ExtrasJson.int(agent.opt("turns")) ?: 0)
                } else days += UsageDay(day, row.opt("agent") as? String ?: "?", TokenCounts.parse(row), ExtrasJson.int(row.opt("turns")) ?: 0)
            }
            val threads = (result.optJSONArray("threads") ?: result.optJSONArray("top_threads")).objectList().mapNotNull { row ->
                val target = row.opt("target_id") as? String ?: row.opt("target") as? String ?: return@mapNotNull null
                val thread = row.opt("thread_id") as? String ?: row.opt("thread") as? String ?: return@mapNotNull null
                UsageThread(target, thread, row.opt("agent") as? String, TokenCounts.parse(row), ExtrasJson.int(row.opt("turns")) ?: 0)
            }.sortedByDescending { it.tokens.total }
            return UsageStats(days.sortedBy { it.day }, threads)
        }
    }
}

data class LimitSample(val kind: String, val at: Instant, val usedPercent: Double, val resetsAt: Instant?) {
    companion object {
        fun parse(row: JSONObject): LimitSample? {
            val at = ExtrasJson.instant(row.opt("at")) ?: return null
            val used = ExtrasJson.number(row.opt("used_percent")) ?: return null
            return LimitSample(row.opt("kind") as? String ?: "?", at, used.coerceIn(0.0, 100.0), ExtrasJson.instant(row.opt("resets_at")))
        }

        fun list(result: JSONObject): List<LimitSample> =
            (result.optJSONArray("samples") ?: result.optJSONArray("points")).objectList().mapNotNull(::parse).sortedBy { it.at }
    }
}

/** JSON params from a Kotlin map (lists become arrays). */
internal fun jsonParams(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
    pairs.forEach { (key, value) ->
        when (value) {
            null -> {}
            is List<*> -> put(key, JSONArray(value))
            else -> put(key, value)
        }
    }
}
