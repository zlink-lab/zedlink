package dev.zedlink.app

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant

/**
 * Gateway-local state of every saved gateway, one client per profile (not the active connection):
 * unread counts, limits, autopilot, machines and the notification feed. All members are touched on
 * the main thread; network calls suspend.
 */
class GatewayExtrasStore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val preferences: SharedPreferences = context.getSharedPreferences("zedlink-extras", 0),
) {
    /** Key `gateway(lowercased)\ntarget\nthread` → unread agent events. */
    var unread by mutableStateOf<Map<String, Int>>(emptyMap()); private set
    /** Lowercased gateway id → `total` of `summary.unread`; only gateways that support it. */
    var unreadTotals by mutableStateOf<Map<String, Int>>(emptyMap()); private set
    var limits by mutableStateOf<List<GatewayLimits>>(emptyList()); private set
    var limitsRefreshing by mutableStateOf(false); private set
    /** Connection name → why its limits could not be refreshed (last known values stay). */
    var limitsIssues by mutableStateOf<Map<String, String>>(emptyMap()); private set
    /** Lowercased gateway id → `autopilot.status`. */
    var autopilot by mutableStateOf<Map<String, AutopilotStatus>>(emptyMap()); private set
    var connectionNames by mutableStateOf<Map<String, String>>(emptyMap()); private set
    /** Thread key → latest autopilot actions of that thread (newest first). */
    var threadNotes by mutableStateOf<Map<String, List<AutopilotLogEntry>>>(emptyMap()); private set
    var machines by mutableStateOf<List<Machine>>(emptyList()); private set
    var feed by mutableStateOf<List<FeedItem>>(emptyList()); private set
    var feedRead by mutableStateOf(FeedReadState.load(preferences)); private set

    private val unsupportedUntil = mutableMapOf<String, Instant>()
    private val markJobs = mutableMapOf<String, Job>()
    private val lastMarked = mutableMapOf<String, Instant>()
    private var refreshingAll = false
    private val recheckUnsupportedSeconds = 15L * 60

    val unreadTotal: Int get() = unreadTotals.values.sum()
    fun unreadCount(key: String) = unread[key] ?: 0
    fun autopilotStatus(gatewayId: String) = autopilot[gatewayId.lowercase()]
    val allLimitAgents: Int get() = limits.sumOf { it.agents.size }

    // MARK: Support memory

    private fun key(gateway: String, feature: String) = gateway.lowercase() + "\n" + feature
    private fun isUnsupported(gateway: String, feature: String) = unsupportedUntil[key(gateway, feature)]?.isAfter(Instant.now()) == true
    private fun markUnsupported(gateway: String, feature: String) { unsupportedUntil[key(gateway, feature)] = Instant.now().plusSeconds(recheckUnsupportedSeconds) }
    private fun markSupported(gateway: String, feature: String) { unsupportedUntil.remove(key(gateway, feature)) }
    fun isFeatureUnsupported(gatewayId: String, feature: String) = isUnsupported(gatewayId.lowercase(), feature)

    fun client(profile: ConnectionProfile): GatewayClient {
        val token = TokenVault.read(context, profile.gatewayId) ?: throw GatewayException("Pair this device first.", "UNAUTHENTICATED")
        return GatewayClient(profile, token)
    }

    // MARK: Refresh

    /** Unread, limits and autopilot of every saved gateway. Failures keep the last known values. */
    suspend fun refresh(profiles: List<ConnectionProfile>, current: ConnectionProfile? = null) {
        if (refreshingAll) return
        refreshingAll = true
        try {
            val routes = gateways(profiles, current)
            forget(routes)
            for (profile in routes) {
                connectionNames = connectionNames + (profile.gatewayId.lowercase() to profile.name)
                val client = runCatching { client(profile) }.getOrNull() ?: continue
                loadUnread(profile, client)
                loadLimits(profile, client)
                loadAutopilot(profile, client)
                loadMachines(profile, client)
                loadFeed(profile, client)
            }
        } finally { refreshingAll = false }
    }

    suspend fun refreshUnread(profiles: List<ConnectionProfile>, current: ConnectionProfile? = null) {
        val routes = gateways(profiles, current)
        forget(routes)
        for (profile in routes) loadUnread(profile, runCatching { client(profile) }.getOrNull() ?: continue)
    }

    suspend fun refreshLimits(profiles: List<ConnectionProfile>, current: ConnectionProfile? = null) {
        if (limitsRefreshing) return
        limitsRefreshing = true
        try {
            for (profile in gateways(profiles, current)) {
                try { loadLimits(profile, client(profile)) } catch (error: Exception) {
                    limitsIssues = limitsIssues + (profile.name to (error.message ?: "Ошибка"))
                }
            }
        } finally { limitsRefreshing = false }
    }

    /** Reset of the running 5-hour window for a thread's agent, from a fresh `limits.list`. */
    suspend fun fiveHourReset(profile: ConnectionProfile, agent: String?): Instant? {
        runCatching { client(profile) }.getOrNull()?.let { loadLimits(profile, it) }
        val agents = limits.firstOrNull { it.id == profile.gatewayId.lowercase() }?.agents.orEmpty()
        return SchedulePreset.fiveHourReset(agents, agent, Instant.now())
    }

    suspend fun refreshAutopilot(profile: ConnectionProfile) {
        loadAutopilot(profile, runCatching { client(profile) }.getOrNull() ?: return)
    }

    suspend fun refreshMachines(profile: ConnectionProfile) {
        loadMachines(profile, runCatching { client(profile) }.getOrNull() ?: return)
    }

    suspend fun refreshFeed(profiles: List<ConnectionProfile>, current: ConnectionProfile? = null) {
        for (profile in gateways(profiles, current)) loadFeed(profile, runCatching { client(profile) }.getOrNull() ?: continue)
    }

    suspend fun machineHistory(profile: ConnectionProfile, hostId: String, hours: Int): MachineHistory =
        MachineHistory.parse(client(profile).rpc("metrics.history", jsonParams("host_id" to hostId, "hours" to hours.coerceIn(1, 720))))

    /** Drops values of gateways that are no longer saved. */
    private fun forget(routes: List<ConnectionProfile>) {
        val kept = routes.map { it.gatewayId.lowercase() }.toSet()
        unread = unread.filterKeys { it.substringBefore('\n') in kept }
        unreadTotals = unreadTotals.filterKeys { it in kept }
        limits = limits.filter { it.id in kept }
        autopilot = autopilot.filterKeys { it in kept }
        machines = machines.filter { it.gatewayId.lowercase() in kept }
        feed = feed.filter { it.gatewayId.lowercase() in kept }
    }

    private suspend fun loadUnread(profile: ConnectionProfile, client: GatewayClient) {
        val gateway = profile.gatewayId.lowercase()
        if (isUnsupported(gateway, "unread")) return
        try {
            val result = client.rpc("summary.unread")
            markSupported(gateway, "unread")
            val next = unread.filterKeys { !it.startsWith("$gateway\n") }.toMutableMap()
            result.optJSONArray("threads").objectList().forEach { row ->
                val target = row.opt("target_id") as? String ?: return@forEach
                val thread = row.opt("thread_id") as? String ?: return@forEach
                val count = ExtrasJson.int(row.opt("unread")) ?: return@forEach
                if (count > 0) next[threadKey(gateway, target, thread)] = count
            }
            // A thread open on screen stays read even if the reply raced a newer event.
            markJobs.keys.filter { it.startsWith("$gateway\n") }.forEach { next.remove(it) }
            unread = next
            unreadTotals = unreadTotals + (gateway to (ExtrasJson.int(result.opt("total"))
                ?: next.filterKeys { it.startsWith("$gateway\n") }.values.sum()))
        } catch (error: Exception) {
            if (GatewayErrors.isUnsupported(error)) {
                markUnsupported(gateway, "unread")
                unread = unread.filterKeys { !it.startsWith("$gateway\n") }
                unreadTotals = unreadTotals - gateway
            }
        }
    }

    private suspend fun loadLimits(profile: ConnectionProfile, client: GatewayClient) {
        val gateway = profile.gatewayId.lowercase()
        if (isUnsupported(gateway, "limits")) return
        try {
            val result = client.rpc("limits.list")
            markSupported(gateway, "limits")
            val entry = GatewayLimits(profile.gatewayId, profile.name, result.optJSONArray("agents").objectList().mapNotNull(AgentLimits::parse), Instant.now())
            limits = if (limits.any { it.id == gateway }) limits.map { if (it.id == gateway) entry else it } else limits + entry
            limitsIssues = limitsIssues - profile.name
        } catch (error: Exception) {
            if (GatewayErrors.isUnsupported(error)) {
                markUnsupported(gateway, "limits")
                limits = limits.filter { it.id != gateway }
                limitsIssues = limitsIssues - profile.name
            } else if (limits.any { it.id == gateway }) {
                limitsIssues = limitsIssues + (profile.name to (error.message ?: "Ошибка"))
            }
        }
    }

    private suspend fun loadAutopilot(profile: ConnectionProfile, client: GatewayClient) {
        val gateway = profile.gatewayId.lowercase()
        if (isUnsupported(gateway, "autopilot")) return
        try {
            val status = AutopilotStatus.parse(client.rpc("autopilot.status"))
            markSupported(gateway, "autopilot")
            autopilot = autopilot + (gateway to status)
        } catch (error: Exception) {
            if (GatewayErrors.isUnsupported(error)) {
                markUnsupported(gateway, "autopilot")
                autopilot = autopilot - gateway
            }
        }
    }

    private suspend fun loadMachines(profile: ConnectionProfile, client: GatewayClient) {
        val gateway = profile.gatewayId.lowercase()
        if (isUnsupported(gateway, "metrics")) return
        try {
            val result = client.rpc("metrics.hosts")
            markSupported(gateway, "metrics")
            val loaded = result.optJSONArray("hosts").objectList().mapNotNull { Machine.parse(it, profile.gatewayId, profile.name) }
            // A stable order: by connection, the gateway computer before its SSH hosts.
            machines = (machines.filter { it.gatewayId.lowercase() != gateway } + loaded)
                .sortedWith(compareBy<Machine>({ it.connectionName }, { !it.isLocal }, { it.label }))
        } catch (error: Exception) {
            if (GatewayErrors.isUnsupported(error)) {
                markUnsupported(gateway, "metrics")
                machines = machines.filter { it.gatewayId.lowercase() != gateway }
            }
        }
    }

    private suspend fun loadFeed(profile: ConnectionProfile, client: GatewayClient) {
        val gateway = profile.gatewayId.lowercase()
        if (isUnsupported(gateway, "feed")) return
        try {
            val result = client.rpc("notifications.list", jsonParams("limit" to 100))
            markSupported(gateway, "feed")
            val loaded = result.optJSONArray("items").objectList().mapNotNull { FeedItem.parse(it, profile.gatewayId) }
            feed = (feed.filter { it.gatewayId.lowercase() != gateway } + loaded)
                .sortedWith(compareByDescending<FeedItem> { it.at }.thenByDescending { it.number })
        } catch (error: Exception) {
            if (GatewayErrors.isUnsupported(error)) {
                markUnsupported(gateway, "feed")
                feed = feed.filter { it.gatewayId.lowercase() != gateway }
            }
        }
    }

    // MARK: Read marks

    /** `summary.mark_read` for a thread on screen: at once, then at most every three seconds. */
    fun markRead(profile: ConnectionProfile, targetId: String, threadId: String) {
        val gateway = profile.gatewayId.lowercase()
        if (isUnsupported(gateway, "unread")) return
        val entry = threadKey(gateway, targetId, threadId)
        unread[entry]?.let { count ->
            unread = unread - entry
            unreadTotals[gateway]?.let { unreadTotals = unreadTotals + (gateway to maxOf(0, it - count)) }
        }
        if (markJobs.containsKey(entry)) return
        val last = lastMarked[entry]
        val waitMillis = if (last == null) 0L else maxOf(0L, 3000 - (Instant.now().toEpochMilli() - last.toEpochMilli()))
        markJobs[entry] = scope.launch {
            if (waitMillis > 0) delay(waitMillis)
            sendMarkRead(profile, targetId, threadId, entry)
        }
    }

    private suspend fun sendMarkRead(profile: ConnectionProfile, targetId: String, threadId: String, entry: String) {
        val gateway = profile.gatewayId.lowercase()
        try {
            val result = client(profile).rpc("summary.mark_read", jsonParams("target_id" to targetId, "thread_id" to threadId))
            markSupported(gateway, "unread")
            unread = unread - entry
            ExtrasJson.int(result.opt("total"))?.let { unreadTotals = unreadTotals + (gateway to it) }
        } catch (error: Exception) {
            if (GatewayErrors.isUnsupported(error)) {
                markUnsupported(gateway, "unread")
                unreadTotals = unreadTotals - gateway
            }
        } finally {
            markJobs.remove(entry); lastMarked[entry] = Instant.now()
        }
    }

    /** Every given thread key, one request after another. */
    suspend fun markAllRead(keys: List<String>, profiles: List<ConnectionProfile>, current: ConnectionProfile? = null) =
        ServerActivity.around("Отмечаю прочитанным…") {
            for (key in keys) {
                val parts = key.split('\n')
                if (parts.size != 3) continue
                val profile = route(parts[0], profiles, current) ?: continue
                sendMarkRead(profile, parts[1], parts[2], key)
            }
        }

    fun isUnread(item: FeedItem): Boolean {
        val gateway = item.gatewayId.lowercase()
        val threadUnread = item.threadId?.takeIf { unreadTotals.containsKey(gateway) }?.let { unreadCount(threadKey(gateway, item.targetId, it)) }
        return feedRead.isUnread(item, threadUnread)
    }

    val unreadFeedCount: Int get() = feed.count(::isUnread)

    fun markFeedRead(items: List<FeedItem>) { feedRead = feedRead.markOpened(items).also { it.save(preferences) } }

    fun markWholeFeedRead() {
        val newest = feed.maxOfOrNull { it.at } ?: return
        feedRead = feedRead.markAll(newest).also { it.save(preferences) }
    }

    // MARK: Updates

    suspend fun gatewayBuild(profile: ConnectionProfile): String? = client(profile).gatewayBuild()

    /** `gateway.update`: `check` also makes the computer look for a new Zed; `install` restarts the gateway. */
    suspend fun gatewayUpdate(profile: ConnectionProfile, action: String): JSONObject =
        ServerActivity.around("Проверяю обновления…") { client(profile).rpc("gateway.update", jsonParams("action" to action)) }

    // MARK: Autopilot actions

    suspend fun schedule(profile: ConnectionProfile, targetId: String, threadId: String, at: Instant, text: String?): AutopilotJob? =
        ServerActivity.around("Планирую…") {
            val result = client(profile).rpc("autopilot.schedule", jsonParams("target_id" to targetId, "thread_id" to threadId,
                "at" to at.epochSecond, "text" to text?.trim()?.takeIf(String::isNotEmpty)))
            refreshAutopilot(profile)
            AutopilotJob.parse(result.optJSONObject("job"))
        }

    /** A series: the first step at `at`, each next one after the thread is free again. */
    suspend fun scheduleSequence(profile: ConnectionProfile, targetId: String, threadId: String, at: Instant, sequence: AutopilotSequence) =
        ServerActivity.around("Планирую серию…") {
            val result = client(profile).rpc("autopilot.schedule", jsonParams("target_id" to targetId, "thread_id" to threadId,
                "at" to at.epochSecond, "messages" to sequence.messages, "cycles" to sequence.cycles, "pause_minutes" to sequence.pauseMinutes))
            val job = AutopilotJob.parse(result.optJSONObject("job"))
            if (job != null && job.sequence == null) {
                // An older gateway ignored `messages` and scheduled its default text: take it back.
                cancel(profile, job.jobId)
                throw AutopilotSequenceUnsupported()
            }
            refreshAutopilot(profile)
        }

    /** `scheduleSequence` for a sheet: null on success, else the message to show. */
    suspend fun scheduleSeriesFailure(profile: ConnectionProfile, targetId: String, threadId: String, at: Instant, series: AutopilotSequence): String? =
        try {
            scheduleSequence(profile, targetId, threadId, at, series)
            loadThreadNotes(profile, targetId, threadId)
            null
        } catch (error: AutopilotSequenceUnsupported) { error.message } catch (error: Exception) { AutopilotText.failure(error) }

    /** The gateway sends the job at once; a running turn is interrupted, as with Zed's Send Now. */
    suspend fun runNow(profile: ConnectionProfile, jobId: String) = ServerActivity.around("Отправляю сейчас…") {
        client(profile).rpc("autopilot.run_now", jsonParams("job_id" to jobId))
        refreshAutopilot(profile)
    }

    /** Null `text` keeps the current one. For a series it replaces the next step's message. */
    suspend fun update(profile: ConnectionProfile, jobId: String, at: Instant, text: String?) = ServerActivity.around("Сохраняю задание…") {
        client(profile).rpc("autopilot.update", jsonParams("job_id" to jobId, "at" to at.epochSecond, "text" to text?.takeIf(String::isNotEmpty)))
        refreshAutopilot(profile)
    }

    /** Saves a whole series and, with `at`, moves its next message. */
    suspend fun updateSeries(profile: ConnectionProfile, jobId: String, at: Instant?, edit: AutopilotSeriesEdit) = ServerActivity.around("Сохраняю серию…") {
        val expected = edit.result
        val params = jsonParams("job_id" to jobId, "at" to at?.epochSecond)
        if (edit.changed) {
            params.put("messages", org.json.JSONArray(expected.messages)).put("cycles", expected.cycles)
                .put("pause_minutes", expected.pauseMinutes).put("position", edit.base.position).put("next_step", edit.nextStep)
        }
        val result = try { client(profile).rpc("autopilot.update", params) } catch (error: Exception) {
            // The job may have moved on or gone: show what the gateway has now.
            refreshAutopilot(profile); throw error
        }
        refreshAutopilot(profile)
        if (!edit.changed) return@around
        // An older gateway moves the time and ignores the messages. `/compact` may come back spelled differently.
        val saved = AutopilotJob.parse(result.optJSONObject("job"))?.sequence
        val same = saved != null && saved.messages.size == expected.messages.size && saved.cycles == expected.cycles &&
            saved.pauseMinutes == expected.pauseMinutes && saved.position == expected.position &&
            saved.messages.zip(expected.messages).all { (a, b) -> a == b || a == "/compact" }
        if (!same) throw AutopilotSequenceUnsupported()
    }

    suspend fun cancel(profile: ConnectionProfile, jobId: String) = ServerActivity.around("Отменяю задание…") {
        val gateway = profile.gatewayId.lowercase()
        // The row leaves at once; a failure brings it back with the refresh below.
        autopilot[gateway]?.let { autopilot = autopilot + (gateway to it.copy(jobs = it.jobs.filter { job -> job.jobId != jobId })) }
        try { client(profile).rpc("autopilot.cancel", jsonParams("job_id" to jobId)) }
        finally { scope.launch { refreshAutopilot(profile) } }
    }

    suspend fun setAutoContinue(profile: ConnectionProfile, targetId: String, threadId: String, on: Boolean) = ServerActivity.around("Переключаю автопилот…") {
        client(profile).rpc("autopilot.thread", jsonParams("target_id" to targetId, "thread_id" to threadId, "auto_continue" to on))
        refreshAutopilot(profile)
    }

    /** Sends only the fields that differ from `original` (the gateway's current values). */
    suspend fun updateSettings(profile: ConnectionProfile, settings: AutopilotSettings, original: AutopilotSettings): AutopilotSettings =
        ServerActivity.around("Сохраняю настройки…") {
            val changes = settings.changes(original)
            if (changes.isEmpty()) return@around original
            val result = client(profile).rpc("autopilot.settings", JSONObject(changes))
            val saved = AutopilotSettings.parse(result.optJSONObject("settings") ?: JSONObject(settings.payload))
            val gateway = profile.gatewayId.lowercase()
            autopilot[gateway]?.let { autopilot = autopilot + (gateway to it.copy(settings = saved)) }
            saved
        }

    // MARK: Autopilot history (§6.4)

    /** `autopilot.history`, newest first. Gateways without it: the `autopilot.status` log (last 50). */
    suspend fun history(profile: ConnectionProfile, targetId: String?, threadId: String?, before: Instant? = null,
                        limit: Int = 100): Pair<List<AutopilotLogEntry>, Boolean> {
        val gateway = profile.gatewayId.lowercase()
        if (!isUnsupported(gateway, "history")) {
            val params = jsonParams("limit" to limit.coerceIn(1, 200), "target_id" to targetId, "thread_id" to threadId, "before" to before?.epochSecond)
            try {
                val result = client(profile).rpc("autopilot.history", params)
                markSupported(gateway, "history")
                val rows = result.optJSONArray("rows") ?: result.optJSONArray("history") ?: result.optJSONArray("log") ?: result.optJSONArray("entries")
                val entries = AutopilotLogEntry.list(rows)
                return entries to (entries.size < limit)
            } catch (error: Exception) {
                if (!GatewayErrors.isUnsupported(error)) throw error
                markUnsupported(gateway, "history")
            }
        }
        refreshAutopilot(profile)
        val log = autopilot[gateway]?.log.orEmpty().filter { entry ->
            (targetId == null || entry.targetId == targetId) && (threadId == null || entry.threadId == threadId) &&
                (before == null || entry.at.isBefore(before))
        }
        return log to true
    }

    /** The latest autopilot actions of one thread, shown as notes inside it. */
    suspend fun loadThreadNotes(profile: ConnectionProfile, targetId: String, threadId: String) {
        val gateway = profile.gatewayId.lowercase()
        if (autopilot[gateway] == null && isUnsupported(gateway, "history")) return
        val loaded = runCatching { history(profile, targetId, threadId, limit = 20) }.getOrNull() ?: return
        threadNotes = threadNotes + (threadKey(gateway, targetId, threadId) to loaded.first.take(20))
    }

    fun notes(gatewayId: String, targetId: String, threadId: String) = threadNotes[threadKey(gatewayId.lowercase(), targetId, threadId)].orEmpty()

    // MARK: Statistics (§6.5, §6.6)

    private suspend fun stats(method: String, feature: String, profile: ConnectionProfile, params: JSONObject): JSONObject {
        val gateway = profile.gatewayId.lowercase()
        if (isUnsupported(gateway, feature)) throw GatewayException("This operation is unavailable in the current Zed build.", "UNSUPPORTED_CAPABILITY")
        try {
            return client(profile).rpc(method, params).also { markSupported(gateway, feature) }
        } catch (error: Exception) {
            if (GatewayErrors.isUnsupported(error)) markUnsupported(gateway, feature)
            throw error
        }
    }

    suspend fun threadStats(profile: ConnectionProfile, targetId: String, threadId: String) =
        ThreadTokenStats.parse(stats("stats.thread", "stats.thread", profile, jsonParams("target_id" to targetId, "thread_id" to threadId)))

    suspend fun usageStats(profile: ConnectionProfile, days: Int) =
        UsageStats.parse(stats("stats.usage", "stats.usage", profile, jsonParams("days" to days.coerceIn(1, 90))))

    suspend fun modelUsage(profile: ConnectionProfile, query: JSONObject) =
        ModelUsageReport.parse(stats("stats.models", "stats.models", profile, query))

    suspend fun limitSamples(profile: ConnectionProfile, agent: String, hours: Int) =
        LimitSample.list(stats("stats.limits", "stats.limits", profile, jsonParams("agent" to agent, "hours" to hours.coerceIn(1, 168))))

    companion object {
        fun threadKey(gateway: String, target: String, thread: String) = listOf(gateway.lowercase(), target, thread).joinToString("\n")

        /** One saved route per gateway id (the first one), preferring `current`. */
        fun gateways(profiles: List<ConnectionProfile>, current: ConnectionProfile? = null): List<ConnectionProfile> {
            val seen = mutableSetOf<String>()
            return (listOfNotNull(current) + profiles).filter { profile ->
                profiles.any { it.id == profile.id } && seen.add(profile.gatewayId.lowercase())
            }
        }

        fun route(gatewayId: String, profiles: List<ConnectionProfile>, current: ConnectionProfile?): ConnectionProfile? {
            if (current != null && current.gatewayId.equals(gatewayId, true) && profiles.any { it.id == current.id }) return current
            return profiles.firstOrNull { it.gatewayId.equals(gatewayId, true) }
        }
    }
}
