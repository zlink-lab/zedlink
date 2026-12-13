package dev.zedlink.app

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Duration
import java.time.Instant

/** The state of a thread in Сводка. */
enum class SummaryStatus(val label: String) {
    RUNNING("Running"), WAITING("Waiting for you"), DONE("Done"), ERROR("Error");

    companion object {
        fun of(thread: NativeThread): SummaryStatus {
            val activity = SessionActivity.from(thread)
            if (activity == SessionActivity.APPROVAL || activity == SessionActivity.INPUT) return WAITING
            if (activity == SessionActivity.FAILED) return ERROR
            if (activity.running) return RUNNING
            return DONE
        }

        /** From a raw `thread.list` row. */
        fun of(row: JSONObject): SummaryStatus {
            val status = row.opt("status") as? String ?: "Unknown"
            val turn = (row.opt("current_turn_id") as? Number)?.toInt()
            val activity = NativeAgentActivity.decode(row.opt("activity"), status, turn)
            if (activity.isWaitingForApproval || activity.phase == "waiting_for_input") return WAITING
            if (activity.isWorking || status == "Generating") return RUNNING
            if (row.opt("had_error") == true || row.opt("agent_error") is JSONObject) return ERROR
            return DONE
        }
    }
}

/**
 * One thread in the Сводка tab: which connection, Zed target, host and workspace it lives in, and
 * its last known state. Persisted so the tab still reads when a gateway is offline. Only routing
 * metadata and titles are stored, never transcript text.
 */
data class SummaryEntry(
    val gatewayId: String,
    val connectionName: String,
    val targetId: String,
    val hostId: String? = null,
    val hostLabel: String? = null,
    val projectId: String? = null,
    val workspaceLabel: String? = null,
    val threadId: String,
    val title: String,
    val agent: String? = null,
    val status: SummaryStatus,
    val updatedAt: Instant,
    /** Last message (the gateway's time, else Zed's history time); null when neither is known. */
    val messageAt: Instant? = null,
) {
    /** What the list is sorted by and shows. */
    val activityAt: Instant get() = messageAt ?: updatedAt
    /** Same key as `summary.unread` (`GatewayExtrasStore.threadKey`). */
    val id: String get() = GatewayExtrasStore.threadKey(gatewayId, targetId, threadId)
    val searchText: String get() = listOf(title, connectionName, hostLabel.orEmpty(), workspaceLabel.orEmpty(), agent.orEmpty(), status.label).joinToString(" ")

    fun toJson(): JSONObject = JSONObject().put("gateway", gatewayId).put("connection", connectionName).put("target", targetId)
        .put("host_id", hostId).put("host_label", hostLabel).put("project_id", projectId).put("workspace", workspaceLabel)
        .put("thread", threadId).put("title", title).put("agent", agent).put("status", status.name)
        .put("updated", updatedAt.toEpochMilli()).put("message", messageAt?.toEpochMilli())

    companion object {
        fun fromJson(row: JSONObject): SummaryEntry? {
            fun text(key: String) = (row.opt(key) as? String)?.takeIf(String::isNotEmpty)
            return SummaryEntry(text("gateway") ?: return null, text("connection") ?: "", text("target") ?: return null,
                text("host_id"), text("host_label"), text("project_id"), text("workspace"), text("thread") ?: return null,
                text("title") ?: "Untitled Agent thread", text("agent"),
                SummaryStatus.entries.firstOrNull { it.name == row.opt("status") } ?: SummaryStatus.DONE,
                Instant.ofEpochMilli((row.opt("updated") as? Number)?.toLong() ?: return null),
                (row.opt("message") as? Number)?.toLong()?.let(Instant::ofEpochMilli))
        }
    }
}

/** What the Сводка tab shows. */
enum class SummaryScope {
    ALL, UNREAD, NOTIFICATIONS, ARCHIVE;

    /** A tap on the already selected tab: to what is new, and from there back to everything. */
    fun afterRetap(unreadThreads: Int, newNotifications: Int): SummaryScope {
        if (this != ALL) return ALL
        if (unreadThreads > 0) return UNREAD
        return if (newNotifications > 0) NOTIFICATIONS else ALL
    }
}

/**
 * Pinned threads, stored as the Sessions list stores them (`sessionPins.<gateway>\n<target>` →
 * thread ids in the `zedlink-profile` preferences), so a pin shows on every tab.
 */
object SessionPins {
    /** Bumped on every change, so composables reading pins recompose. */
    var revision by mutableIntStateOf(0); private set

    fun key(gatewayId: String, targetId: String) = "sessionPins.$gatewayId\n$targetId"

    fun pinned(preferences: SharedPreferences, gatewayId: String, targetId: String): Set<String> {
        val exact = preferences.getStringSet(key(gatewayId, targetId), null)
        if (exact != null) return exact
        // A profile saved with another letter case of the same gateway id.
        val prefix = "sessionPins."
        return preferences.all.entries.firstOrNull { (name, _) ->
            name.startsWith(prefix) && name.removePrefix(prefix).equals("$gatewayId\n$targetId", true)
        }?.value as? Set<String> ?: emptySet()
    }

    fun isPinned(preferences: SharedPreferences, gatewayId: String, targetId: String, threadId: String) =
        threadId in pinned(preferences, gatewayId, targetId)

    fun set(preferences: SharedPreferences, gatewayId: String, targetId: String, threadId: String, pinned: Boolean) {
        val current = pinned(preferences, gatewayId, targetId)
        preferences.edit().putStringSet(key(gatewayId, targetId), if (pinned) current + threadId else current - threadId).apply()
        revision++
    }

    fun bump() { revision++ }
}

/**
 * Threads moved to the archive on this phone (`sessionArchive.<gateway>\n<target>` → thread ids in
 * the `zedlink-profile` preferences): hidden from the lists, shown by the archive filter. The
 * thread stays in Zed as it is.
 */
object SessionArchive {
    /** Bumped on every change, so composables reading the archive recompose. */
    var revision by mutableIntStateOf(0); private set

    private fun key(gatewayId: String, targetId: String) = "sessionArchive.${gatewayId.lowercase()}\n$targetId"

    fun archived(preferences: SharedPreferences, gatewayId: String, targetId: String): Set<String> =
        preferences.getStringSet(key(gatewayId, targetId), null) ?: emptySet()

    fun isArchived(preferences: SharedPreferences, gatewayId: String, targetId: String, threadId: String) =
        threadId in archived(preferences, gatewayId, targetId)

    fun set(preferences: SharedPreferences, gatewayId: String, targetId: String, threadId: String, archived: Boolean) {
        val current = archived(preferences, gatewayId, targetId)
        preferences.edit().putStringSet(key(gatewayId, targetId), if (archived) current + threadId else current - threadId).apply()
        revision++
    }
}

/** Threads across every saved connection, Zed target, host and workspace, newest first. */
/** A remote project whose Zed window shows the Disconnected overlay. */
data class DisconnectedProject(
    val gatewayId: String,
    val connectionName: String,
    val targetId: String,
    val hostId: String,
    val hostLabel: String,
    val projectName: String,
    val paths: List<String>,
    val reconnectAt: Instant?,
    val reconnecting: Boolean,
    val error: String?,
) {
    val id: String get() = listOf(gatewayId.lowercase(), targetId, hostId, paths.joinToString("\u0001")).joinToString("\n")

    companion object {
        fun of(gatewayId: String, connectionName: String, targetId: String, hosts: List<WorkspaceHost>) =
            hosts.flatMap { host ->
                host.projects.filter { it.disconnected }.map { project ->
                    DisconnectedProject(gatewayId, connectionName, targetId, host.id, host.label, project.name, project.paths,
                        project.reconnectAt, project.opening, project.error)
                }
            }
    }
}

class SummaryStore(
    context: Context,
    private val scope: CoroutineScope,
    private val storage: File? = File(context.filesDir, "summary-v1.json"),
    private val pinPreferences: SharedPreferences = context.getSharedPreferences("zedlink-profile", 0),
) {
    var entries by mutableStateOf<List<SummaryEntry>>(emptyList()); private set
    var refreshing by mutableStateOf(false); private set
    /** Connection name → why it could not be refreshed (its rows stay as last known). */
    var issues by mutableStateOf<Map<String, String>>(emptyMap()); private set
    var lastRefresh by mutableStateOf<Instant?>(null); private set
    /** Remote projects Zed lost the connection to, kept per gateway until its next refresh. */
    var disconnected by mutableStateOf<List<DisconnectedProject>>(emptyList()); private set

    init {
        entries = runCatching {
            val text = storage?.takeIf { it.exists() }?.readText() ?: return@runCatching emptyList()
            JSONArray(text).let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(SummaryEntry::fromJson) } }
        }.getOrDefault(emptyList())
    }

    fun title(gatewayId: String, targetId: String?, threadId: String?): String {
        if (targetId == null || threadId == null) return "Zed"
        val id = GatewayExtrasStore.threadKey(gatewayId, targetId, threadId)
        return entries.firstOrNull { it.id == id }?.title ?: "Тред ${threadId.take(8)}"
    }

    fun agent(gatewayId: String, targetId: String?, threadId: String?): String? {
        if (targetId == null || threadId == null) return null
        val id = GatewayExtrasStore.threadKey(gatewayId, targetId, threadId)
        return entries.firstOrNull { it.id == id }?.agent
    }

    /**
     * Asks every saved gateway (one working route per gateway id) for its targets, threads and
     * history. A gateway that fails keeps its last known rows.
     */
    suspend fun refresh(profiles: List<ConnectionProfile>, client: (ConnectionProfile, String?) -> GatewayClient) {
        if (refreshing) return
        refreshing = true
        try {
            val seen = mutableSetOf<String>()
            val nextIssues = mutableMapOf<String, String>()
            for (profile in profiles) {
                val gateway = profile.gatewayId.lowercase()
                if (!seen.add(gateway)) continue
                var lastError: String? = null
                var refreshed = false
                for (route in profiles.filter { it.gatewayId.lowercase() == gateway }) {
                    try { refreshGateway(route, client); refreshed = true; break } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        lastError = error.message ?: error.javaClass.simpleName
                    }
                }
                if (!refreshed && lastError != null) nextIssues[profile.name] = lastError
            }
            // Rows of removed connections disappear.
            entries = entries.filter { entry -> profiles.any { it.gatewayId.equals(entry.gatewayId, true) } }
            disconnected = disconnected.filter { item -> profiles.any { it.gatewayId.equals(item.gatewayId, true) } }
            issues = nextIssues
            save()
        } finally {
            refreshing = false
            lastRefresh = Instant.now()
        }
    }

    private suspend fun refreshGateway(profile: ConnectionProfile, client: (ConnectionProfile, String?) -> GatewayClient) {
        val registry = client(profile, null).rpc("instance.list")
        val rows = registry.optJSONArray("targets") ?: throw GatewayException("Gateway response was incomplete.")
        for (row in rows.objectList()) {
            val targetId = row.opt("target_id") as? String ?: continue
            if (row.opt("available") != true) continue
            val target = client(profile, targetId)
            val info = target.rpc("instance.info")
            val instance = info.opt("instance_id") as? String ?: continue
            val epoch = info.opt("epoch") as? String ?: continue
            val capabilities = ExtrasJson.strings(info.opt("capabilities")).orEmpty().toSet()
            val list = target.rpc("thread.list")
            val threadRows = list.optJSONArray("threads").objectList()
            val hosts = if ("workspace.list" in capabilities) runCatching {
                WorkspaceHost.list(target.rpc("workspace.list", jsonParams("instance_id" to instance, "epoch" to epoch)))
            }.getOrDefault(emptyList()) else emptyList()
            entries = replace(entries, profile.gatewayId, profile.name, targetId, threadRows, hosts, Instant.now()) { isPinned(it) }
            disconnected = disconnected.filterNot { it.gatewayId.equals(profile.gatewayId, true) && it.targetId == targetId } +
                DisconnectedProject.of(profile.gatewayId, profile.name, targetId, hosts)
        }
    }

    /** Asks Zed to reconnect now (`workspace.open` of a dead project), then reads the outcome. */
    suspend fun reconnect(project: DisconnectedProject, profiles: List<ConnectionProfile>,
                          client: (ConnectionProfile, String?) -> GatewayClient) {
        val profile = profiles.firstOrNull { it.gatewayId.equals(project.gatewayId, true) }
            ?: throw GatewayException("Подключение удалено.")
        val target = client(profile, project.targetId)
        val info = target.rpc("instance.info")
        val instance = info.opt("instance_id") as? String ?: throw GatewayException("Gateway response was incomplete.")
        val epoch = info.opt("epoch") as? String ?: throw GatewayException("Gateway response was incomplete.")
        target.rpc("workspace.open", JSONObject().put("instance_id", instance).put("epoch", epoch)
            .put("host_id", project.hostId).put("paths", JSONArray(project.paths)))
        disconnected = disconnected.map { if (it.id == project.id) it.copy(reconnecting = true, error = null) else it }
        // The SSH handshake and project load take a few seconds.
        repeat(6) {
            kotlinx.coroutines.delay(5_000)
            refresh(profiles, client)
            if (disconnected.none { it.id == project.id && it.reconnecting }) return
        }
    }

    /** Live updates from the connected session between full refreshes. */
    fun absorb(threads: List<NativeThread>, profile: ConnectionProfile?, targetId: String?, hosts: List<WorkspaceHost>) {
        if (profile == null || targetId == null || threads.isEmpty()) return
        val next = absorb(entries, threads, profile, targetId, hosts, Instant.now())
        if (next != entries) { entries = normalize(next, Instant.now()) { isPinned(it) }; save() }
    }

    /** Pinned and archived rows are both kept. */
    private fun isPinned(entry: SummaryEntry) = SessionPins.isPinned(pinPreferences, entry.gatewayId, entry.targetId, entry.threadId) ||
        SessionArchive.isArchived(pinPreferences, entry.gatewayId, entry.targetId, entry.threadId)

    private fun save() {
        val file = storage ?: return
        val text = JSONArray(entries.map { it.toJson() }).toString()
        scope.launch { withContext(Dispatchers.IO) { runCatching { file.writeText(text) } } }
    }

    companion object {
        val KEEP_FOR: Duration = Duration.ofDays(60)
        const val MAX_ENTRIES = 500

        /** The rows of one gateway target after a `thread.list` and `workspace.list`. */
        fun replace(entries: List<SummaryEntry>, gatewayId: String, connectionName: String, targetId: String,
                    rows: List<JSONObject>, hosts: List<WorkspaceHost>, now: Instant,
                    pinned: (SummaryEntry) -> Boolean): List<SummaryEntry> {
            fun mine(entry: SummaryEntry) = entry.gatewayId.equals(gatewayId, true) && entry.targetId == targetId
            val previous = entries.filter(::mine).associateBy { it.threadId }
            val fresh = linkedMapOf<String, SummaryEntry>()
            for (history in RecentHistoryThread.recent(hosts)) {
                val date = history.thread.updatedAt ?: continue
                if (Duration.between(date, now) > KEEP_FOR) continue
                fresh[history.id] = SummaryEntry(gatewayId, connectionName, targetId, history.hostId, history.hostLabel,
                    history.projectId, history.project, history.id, history.thread.title ?: "Untitled thread", history.thread.agent,
                    if (previous[history.id]?.status == SummaryStatus.ERROR) SummaryStatus.ERROR else SummaryStatus.DONE,
                    date, history.thread.activityAt)
            }
            for (row in rows) {
                val threadId = row.opt("thread_id") as? String ?: continue
                val status = SummaryStatus.of(row)
                var entry = fresh[threadId] ?: previous[threadId] ?: SummaryEntry(gatewayId, connectionName, targetId,
                    threadId = threadId, title = "Untitled Agent thread", status = status, updatedAt = now)
                fun text(key: String) = (row.opt(key) as? String)?.takeIf(String::isNotEmpty)
                entry = entry.copy(connectionName = connectionName,
                    messageAt = ExtrasJson.instant(row.opt("last_message_at")) ?: entry.messageAt ?: previous[threadId]?.messageAt,
                    title = text("title") ?: entry.title,
                    hostId = text("host_id") ?: entry.hostId,
                    projectId = text("project_id") ?: entry.projectId,
                    hostLabel = text("host_label") ?: entry.hostLabel,
                    workspaceLabel = text("workspace_label") ?: entry.workspaceLabel ?: text("project"),
                    agent = (row.optJSONObject("agent")?.opt("name") as? String)?.takeIf(String::isNotEmpty) ?: entry.agent)
                // A change of state keeps the row from expiring.
                if (status != previous[threadId]?.status || status == SummaryStatus.RUNNING || status == SummaryStatus.WAITING) {
                    entry = entry.copy(updatedAt = maxOf(entry.updatedAt, now))
                }
                fresh[threadId] = entry.copy(status = status)
            }
            // A pinned thread stays even when Zed no longer lists it.
            for ((threadId, entry) in previous) if (threadId !in fresh && pinned(entry)) fresh[threadId] = entry
            return normalize(entries.filterNot(::mine) + fresh.values, now, pinned)
        }

        fun absorb(entries: List<SummaryEntry>, threads: List<NativeThread>, profile: ConnectionProfile, targetId: String,
                   hosts: List<WorkspaceHost>, now: Instant): List<SummaryEntry> {
            val next = entries.toMutableList()
            for (thread in threads) {
                val status = SummaryStatus.of(thread)
                val id = GatewayExtrasStore.threadKey(profile.gatewayId, targetId, thread.id)
                val index = next.indexOfFirst { it.id == id }
                if (index >= 0) {
                    var entry = next[index]
                    if (entry.status != status) entry = entry.copy(status = status, updatedAt = now)
                    if (entry.title != thread.title && thread.title.isNotEmpty()) entry = entry.copy(title = thread.title)
                    thread.hostLabel?.let { entry = entry.copy(hostLabel = it) }
                    thread.workspaceLabel?.let { entry = entry.copy(workspaceLabel = it) }
                    thread.lastMessageAt?.let { entry = entry.copy(messageAt = it) }
                    next[index] = entry
                } else {
                    var host: WorkspaceHost? = null
                    var project: WorkspaceProject? = null
                    for (candidate in hosts) {
                        if (project != null) break
                        candidate.projects.firstOrNull { p -> p.threads.any { it.id == thread.id } }?.let { host = candidate; project = it }
                    }
                    next += SummaryEntry(profile.gatewayId, profile.name, targetId, thread.hostId ?: host?.id,
                        thread.hostLabel ?: host?.label, thread.projectId ?: project?.id,
                        thread.workspaceLabel ?: project?.name ?: thread.project, thread.id, thread.title, thread.agentName,
                        status, now, thread.lastMessageAt ?: project?.threads?.firstOrNull { it.id == thread.id }?.activityAt)
                }
            }
            return next
        }

        /** Drops expired rows (not pinned ones), sorts newest first and caps the count. */
        fun normalize(entries: List<SummaryEntry>, now: Instant, pinned: (SummaryEntry) -> Boolean): List<SummaryEntry> {
            val kept = entries.filter { Duration.between(it.updatedAt, now) <= KEEP_FOR || pinned(it) }
                .sortedWith(compareByDescending<SummaryEntry> { it.activityAt }.thenBy { it.id })
                .toMutableList()
            var excess = kept.size - MAX_ENTRIES
            var index = kept.size - 1
            while (excess > 0 && index >= 0) {
                if (!pinned(kept[index])) { kept.removeAt(index); excess-- }
                index--
            }
            return kept
        }
    }
}
