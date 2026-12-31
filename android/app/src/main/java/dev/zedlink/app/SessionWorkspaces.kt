package dev.zedlink.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** What a thread row knows about its thread: enough for the long-press menu, the info sheet and "go to workspace" on any connection. */
data class ThreadRef(
    val gatewayId: String,
    val targetId: String,
    val threadId: String,
    val title: String,
    val connectionName: String,
    val hostId: String? = null,
    val hostLabel: String? = null,
    val projectId: String? = null,
    val workspaceLabel: String? = null,
    val paths: List<String> = emptyList(),
    val agent: String? = null,
    val state: String? = null,
    val updated: Instant? = null,
) {
    val id: String get() = GatewayExtrasStore.threadKey(gatewayId, targetId, threadId)

    companion object {
        fun of(entry: SummaryEntry) = ThreadRef(entry.gatewayId, entry.targetId, entry.threadId, entry.title, entry.connectionName,
            entry.hostId, entry.hostLabel, entry.projectId, entry.workspaceLabel, agent = entry.agent, state = entry.status.label,
            updated = entry.activityAt)
    }
}

/**
 * Hosts, projects and thread history (`workspace.list`) of the active connection, the breadcrumb
 * filter of the Sessions list, and the actions that open workspaces and threads in Zed: what iOS
 * keeps in `SessionManager`. Requests use their own client for the active profile and target;
 * the thread list itself stays with the ViewModel. Touched on the main thread only.
 */
class SessionWorkspaces(private val application: Application, private val model: ZedLinkViewModel) {
    private val preferences = application.getSharedPreferences("zedlink-profile", 0)
    private var storedHosts by mutableStateOf<List<WorkspaceHost>>(emptyList())
    private var storedScope by mutableStateOf<List<String?>>(emptyList())
    var loaded by mutableStateOf(false); private set
    /** "Opening … in Zed" while a workspace or history thread is being opened. */
    var progress by mutableStateOf<String?>(null); private set
    var issue by mutableStateOf(""); private set
    var creating by mutableStateOf(false); private set
    var handoffRef by mutableStateOf<ThreadRef?>(null)
    private var recovering: String? = null
    private var filterRevision by mutableIntStateOf(0)

    private val state get() = model.state
    private fun scope(): List<String?> = listOf(state.profile?.id, state.targetId, state.instanceId, state.epoch)

    val hosts: List<WorkspaceHost> get() = if (storedScope == scope()) storedHosts else emptyList()
    val supported: Boolean get() = "workspace.list" in state.capabilities
    /** SSH connections Zed saved without any project (bare IPs) are hidden. */
    val visibleHosts: List<WorkspaceHost> get() = hosts.filter { !it.isSsh || it.projects.isNotEmpty() }

    fun clearIssue() { issue = "" }

    private fun client(): GatewayClient? {
        val profile = state.profile ?: return null
        val token = TokenVault.read(application, profile.gatewayId) ?: return null
        return GatewayClient(profile, token, state.targetId)
    }

    private fun params(vararg extra: Pair<String, Any?>): JSONObject =
        jsonParams("instance_id" to (state.instanceId ?: ""), "epoch" to (state.epoch ?: ""), *extra)

    // MARK: Breadcrumb filter (per connection)

    private fun filterKey(profileId: String) = "zedlink.workspaceFilter.$profileId"

    val filter: WorkspaceFilter?
        get() {
            filterRevision
            val profile = state.profile ?: return null
            val text = preferences.getString(filterKey(profile.id), null) ?: return null
            return runCatching {
                val row = JSONObject(text)
                WorkspaceFilter(row.getString("host_id"), row.getString("host_label"),
                    (row.opt("project_id") as? String), (row.opt("project_name") as? String))
            }.getOrNull()
        }

    fun setFilter(next: WorkspaceFilter?) {
        issue = ""
        val profile = state.profile ?: return
        if (next == null) preferences.edit().remove(filterKey(profile.id)).apply()
        else preferences.edit().putString(filterKey(profile.id), JSONObject().put("host_id", next.hostId).put("host_label", next.hostLabel)
            .put("project_id", next.projectId).put("project_name", next.projectName).toString()).apply()
        filterRevision++
    }

    fun matchesFilter(thread: NativeThread): Boolean = filter?.matches(thread, hosts) ?: true

    val filteredHosts: List<WorkspaceHost> get() = filter?.narrow(hosts) ?: hosts

    /** The workspace selected in the breadcrumb, when it names one project. */
    val filteredLocation: WorkspaceLocation?
        get() {
            val filter = filter ?: return null
            val projectId = filter.projectId ?: return null
            val host = hosts.firstOrNull { it.id == filter.hostId } ?: return null
            val project = host.projects.firstOrNull { it.id == projectId } ?: return null
            return WorkspaceLocation(host, project)
        }

    // MARK: Lookups

    /** The `workspace.list` history row for a thread id. */
    fun historyThread(id: String): RecentHistoryThread? {
        for (host in hosts) for (project in host.projects) {
            project.threads.firstOrNull { it.id == id }?.let {
                return RecentHistoryThread(it, project.name, if (host.isSsh) host.label else null, host.id, project.id, host.label)
            }
        }
        return null
    }

    /** The workspace that owns `thread`. */
    fun location(thread: NativeThread): WorkspaceLocation? {
        for (host in hosts) {
            if (thread.hostId != null && thread.hostId != host.id) continue
            val project = thread.projectId?.let { id -> host.projects.firstOrNull { it.id == id } } ?: continue
            return WorkspaceLocation(host, project)
        }
        for (host in hosts) {
            if (thread.hostId != null && thread.hostId != host.id) continue
            host.projects.firstOrNull { WorkspaceFilter.belongs(thread, it) }?.let { return WorkspaceLocation(host, it) }
        }
        return null
    }

    /** `host · workspace` of a thread: bridge labels first, then `workspace.list`, then the project name. */
    fun place(thread: NativeThread): Pair<String?, String?> {
        val location = location(thread)
        val history = if (thread.hostLabel == null || thread.workspaceLabel == null) historyThread(thread.id) else null
        return (thread.hostLabel ?: location?.host?.label ?: history?.hostLabel) to
            (thread.workspaceLabel ?: location?.project?.name ?: history?.project ?: thread.project)
    }

    /** A history `agent` id such as `claude-acp` as the name `thread.create.options` gives it. */
    fun agentName(raw: String) = state.createAgents.firstOrNull { it.id == raw }?.name ?: raw

    fun threadRef(threadId: String): ThreadRef? {
        val profile = state.profile ?: return null
        val targetId = state.targetId ?: return null
        val thread = state.threads.firstOrNull { it.id == threadId }
        val history = historyThread(threadId)
        val location = thread?.let(::location)
        return ThreadRef(profile.gatewayId, targetId, threadId, thread?.title ?: history?.thread?.title ?: "Тред", profile.name,
            thread?.hostId ?: location?.host?.id ?: history?.hostId,
            thread?.hostLabel ?: location?.host?.label ?: history?.hostLabel,
            thread?.projectId ?: location?.project?.id ?: history?.projectId,
            thread?.workspaceLabel ?: location?.project?.name ?: history?.project ?: thread?.project,
            thread?.workspacePaths?.takeIf { it.isNotEmpty() } ?: location?.project?.paths.orEmpty(),
            thread?.agentName ?: history?.let { agentName(it.thread.agent) }, thread?.status, history?.thread?.activityAt)
    }

    fun historyRef(item: RecentHistoryThread): ThreadRef? {
        val profile = state.profile ?: return null
        val targetId = state.targetId ?: return null
        return ThreadRef(profile.gatewayId, targetId, item.id, item.thread.title ?: "Untitled thread", profile.name,
            item.hostId, item.hostLabel, item.projectId, item.project, agent = agentName(item.thread.agent), updated = item.thread.activityAt)
    }

    // MARK: Last-used agent (per connection and host)

    private fun agentKey(hostId: String?): String? {
        val profile = state.profile ?: return null
        return "zedlink.lastAgent.${profile.gatewayId.lowercase()}.${hostId ?: state.targetId ?: "default"}"
    }

    fun lastUsedAgent(hostId: String?): String? = agentKey(hostId)?.let { preferences.getString(it, null) }
    private fun rememberAgent(agentId: String, hostId: String?) { agentKey(hostId)?.let { preferences.edit().putString(it, agentId).apply() } }

    // MARK: Requests

    suspend fun load() = ServerActivity.around(if (loaded) null else "Загружаю проекты…") {
        if (!supported) return@around
        val client = client() ?: return@around
        val scope = scope()
        try {
            val result = client.rpc("workspace.list", params())
            if (scope != scope()) return@around
            if (result.optJSONArray("hosts") == null) throw GatewayException("Gateway response was incomplete.")
            storedHosts = WorkspaceHost.list(result)
            storedScope = scope
            loaded = true
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope == scope()) issue = error.message.orEmpty()
        }
    }

    private fun project(hostId: String, paths: List<String>) = hosts.firstOrNull { it.id == hostId }?.projects?.firstOrNull { it.paths == paths }

    /** Asks Zed to open a project the way its sidebar does, then polls `workspace.list` until it reports `open`. */
    suspend fun openWorkspace(host: WorkspaceHost, paths: List<String>, name: String): Boolean = ServerActivity.around("Открываю проект в Zed…") {
        val client = client()
        if ("workspace.open" !in state.capabilities || client == null || progress != null || paths.isEmpty()) return@around false
        val scope = scope()
        issue = ""
        progress = if (host.isSsh) "Opening $name on ${host.label}. Zed may ask for a password on the desktop…" else "Opening $name…"
        try {
            val result = client.rpc("workspace.open", params("host_id" to host.id, "paths" to paths))
            val outcome = result.opt("outcome") as? String
            if (outcome != "open" && outcome != "opening") throw GatewayException("Gateway response was incomplete.")
            repeat(40) { attempt ->
                if (attempt > 0 || outcome == "opening") delay(1500)
                load()
                if (scope != scope()) return@around false
                if (project(host.id, paths)?.open == true) { model.reloadThreads(); return@around true }
            }
            throw GatewayException("Zed is still opening $name. Check desktop Zed, then refresh.")
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope == scope()) issue = error.message.orEmpty()
            false
        } finally { progress = null }
    }

    /** `thread.open` until `thread.list` lists the thread. */
    private suspend fun loadInZed(threadId: String, client: GatewayClient, scope: List<String?>) {
        val result = client.rpc("thread.open", params("thread_id" to threadId))
        val outcome = result.opt("outcome") as? String
        if (outcome != "loading" && outcome != "loaded") throw GatewayException("Gateway response was incomplete.")
        repeat(60) { attempt ->
            if (attempt > 0) delay(1000)
            if (scope != scope()) return
            model.reloadThreads()
            if (state.threads.any { it.id == threadId }) return
        }
        throw GatewayException("Zed has not exposed this thread yet. Check desktop Zed, then try again.")
    }

    /** Loads an old thread in Zed if needed and returns its id once `thread.list` exposes it. */
    suspend fun openHistoryThread(thread: WorkspaceHistoryThread): String? = ServerActivity.around("Открываю тред из истории…") {
        if (thread.loaded && state.threads.any { it.id == thread.id }) return@around thread.id
        val client = client()
        if ("thread.open" !in state.capabilities || client == null || progress != null) return@around null
        val scope = scope()
        issue = ""
        progress = "Loading ${thread.title ?: "thread"} in Zed…"
        try {
            loadInZed(thread.id, client, scope)
            if (scope == scope() && state.threads.any { it.id == thread.id }) thread.id else null
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope == scope()) issue = error.message.orEmpty()
            null
        } finally { progress = null }
    }

    /** `thread.open` for a thread Zed knows but has not loaded, then waits until it is listed. */
    private suspend fun recoverThread(threadId: String): Boolean = ServerActivity.around("Открываю тред в Zed…") {
        val client = client()
        if ("thread.open" !in state.capabilities || client == null || recovering != null) return@around false
        val scope = scope()
        recovering = threadId
        try {
            loadInZed(threadId, client, scope)
            state.threads.any { it.id == threadId }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (scope == scope()) model.reportIssue("Could not reopen the thread in Zed: " + error.message.orEmpty())
            false
        } finally { recovering = null }
    }

    /** One `host.directory` request. The caller repeats it (about every 700 ms) until `Ready`. */
    suspend fun hostDirectory(hostId: String, path: String): HostDirectoryState = ServerActivity.around("Читаю папку на хосте…") {
        val client = client()
        if ("host.directory" !in state.capabilities || client == null) throw GatewayException("This operation is unavailable in the current Zed build.", "UNSUPPORTED_CAPABILITY")
        val result = client.rpc("host.directory", params("host_id" to hostId, "path" to path))
        when (result.opt("state") as? String) {
            "connecting" -> HostDirectoryState.Connecting
            "loading" -> HostDirectoryState.Loading
            "ready" -> {
                val resolved = result.opt("path") as? String ?: throw GatewayException("Gateway response was incomplete.")
                val rows = result.optJSONArray("entries") ?: throw GatewayException("Gateway response was incomplete.")
                val entries = rows.objectList().mapNotNull { row ->
                    val name = (row.opt("name") as? String)?.takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: return@mapNotNull null
                    HostDirectoryEntry(name, row.opt("is_dir") as? Boolean ?: false)
                }.sortedWith(compareBy<HostDirectoryEntry> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                HostDirectoryState.Ready(HostDirectoryListing(resolved, entries))
            }
            else -> throw GatewayException("Gateway response was incomplete.")
        }
    }

    /** Saves an SSH server in Zed from an `ssh user@host -p 2222` command and returns its host id. */
    suspend fun addHost(command: String): String = ServerActivity.around("Добавляю сервер…") {
        val client = client()
        if ("host.add" !in state.capabilities || client == null) throw GatewayException("This operation is unavailable in the current Zed build.", "UNSUPPORTED_CAPABILITY")
        val result = client.rpc("host.add", params("command" to command))
        val hostId = (result.opt("host_id") as? String)?.takeIf(String::isNotEmpty) ?: throw GatewayException("Gateway response was incomplete.")
        load()
        hostId
    }

    /** A loaded thread with `agentId` in `workspace` (or anywhere without one) whose settings a new thread there starts from. */
    fun settingsSource(agentId: String, workspace: WorkspaceLocation?): String? =
        state.threads.firstOrNull { thread ->
            thread.agentId == agentId && thread.status != "Saved copy" &&
                (workspace == null || location(thread)?.project?.id == workspace.project.id)
        }?.id

    /**
     * Creates a native thread and opens it. With `workspace`, a closed workspace is opened first and
     * its identity is sent as `host_id`/`project_id`/`workspace_paths`. `settingsFrom` names a thread
     * whose model, profile, thinking, mode and agent options the new thread takes over.
     */
    suspend fun createThread(title: String, agentId: String, workspace: WorkspaceLocation? = null,
                             settingsFrom: String? = null): String? = ServerActivity.around("Создаю тред…") {
        if ("thread.create" !in state.capabilities || state.instanceId == null || creating) return@around null
        var location = workspace
        if (workspace != null && !workspace.project.open) {
            if ("workspace.open" !in state.capabilities) { model.reportIssue("Open ${workspace.project.name} in desktop Zed first."); return@around null }
            if (!openWorkspace(workspace.host, workspace.project.paths, workspace.project.name)) {
                model.reportIssue(issue.ifEmpty { "Zed could not open ${workspace.project.name}." }); return@around null
            }
            project(workspace.host.id, workspace.project.paths)?.let { opened ->
                location = WorkspaceLocation(hosts.firstOrNull { it.id == workspace.host.id } ?: workspace.host, opened)
            }
        }
        val client = client() ?: return@around null
        creating = true
        val requestId = UUID.randomUUID().toString()
        val params = params("title" to (title.trim().ifEmpty { null } ?: JSONObject.NULL), "agent_id" to agentId)
        location?.let { params.put("host_id", it.host.id).put("project_id", it.project.id).put("workspace_paths", org.json.JSONArray(it.project.paths)) }
        try {
            repeat(40) {
                val result = client.rpc("thread.create", params, requestId)
                val id = (result.opt("thread_id") as? String)?.takeIf(String::isNotEmpty)
                if (result.opt("outcome") == "ready" && id != null) {
                    rememberAgent(agentId, location?.host?.id)
                    model.reloadThreads()
                    if (settingsFrom != null && settingsFrom != id) model.carrySettings(client, settingsFrom, id)
                    model.selectThread(id).join()
                    return@around id
                }
                if (result.opt("outcome") != "creating") throw GatewayException("Zed returned an invalid creation state.")
                delay(250)
            }
            throw GatewayException("Zed is still creating the session. Refresh to check its status.")
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            model.reportIssue(error.message.orEmpty())
            null
        } finally { creating = false }
    }

    /** Connects to `gatewayId` (and Zed target) when the active connection is another one. */
    private suspend fun reach(gatewayId: String, targetId: String?, profiles: List<ConnectionProfile>, missing: String): Boolean {
        val same = state.profile?.gatewayId.equals(gatewayId, true)
        if (!same || (targetId != null && targetId != state.targetId) || !state.live) {
            val candidate = if (same) state.profile else profiles.firstOrNull { it.gatewayId.equals(gatewayId, true) }
            if (candidate == null) { model.reportIssue(missing); return false }
            model.connectAndWait(candidate, targetId)
        }
        return true
    }

    /** Long press on a project header: a new session in the thread's project with the thread's agent, opened at once. */
    suspend fun createThreadNextTo(ref: ThreadRef, profiles: List<ConnectionProfile>): Boolean {
        if (!reach(ref.gatewayId, ref.targetId, profiles, "This project belongs to a connection that is not saved on this phone.")) return false
        if (!state.live) { if (state.issue.isEmpty()) model.reportIssue("Reconnect before starting a session."); return false }
        if (state.createAgents.isEmpty()) model.loadCreateOptions().join()
        state.threads.firstOrNull { it.id == ref.threadId }?.let { thread ->
            if (supported && hosts.isEmpty()) load()
            val agentId = thread.agentId ?: state.createAgents.firstOrNull { it.name == thread.agentName }?.id
            return createThread("", agentId ?: state.createAgents.firstOrNull()?.id ?: "zed-agent", location(thread), settingsFrom = thread.id) != null
        }
        if (supported) load()
        val host = hosts.firstOrNull { host -> host.projects.any { p -> p.id == ref.projectId || p.threads.any { it.id == ref.threadId } } }
        val project = host?.projects?.firstOrNull { it.id == ref.projectId } ?: host?.projects?.firstOrNull { p -> p.threads.any { it.id == ref.threadId } }
        if (host == null || project == null) { model.reportIssue("The project of this thread is unknown to desktop Zed."); return false }
        val agentId = state.createAgents.firstOrNull { it.id == ref.agent || it.name == ref.agent }?.id ?: state.createAgents.firstOrNull()?.id ?: "zed-agent"
        val location = WorkspaceLocation(host, project)
        return createThread("", agentId, location, settingsSource(agentId, location)) != null
    }

    suspend fun handoffAgents(ref: ThreadRef): List<AgentOption> {
        if (!reach(ref.gatewayId, ref.targetId, state.profiles, "Не найдено подключение для этого треда.")) {
            throw GatewayException("Не найдено подключение для этого треда.")
        }
        val client = client()?.takeIf { state.live && state.targetId == ref.targetId }
            ?: throw GatewayException("Подключитесь к Zed, чтобы перенести тред.")
        repeat(45) {
            val response = client.rpc("thread.handoff.options", jsonParams("thread_id" to ref.threadId))
            response.optJSONArray("agents")?.let { agents ->
                return List(agents.length()) { index ->
                    val agent = agents.getJSONObject(index)
                    AgentOption(agent.getString("id"), agent.getString("name"), agent.optString("kind"))
                }
            }
            delay(700)
        }
        throw GatewayException("Zed всё ещё открывает исходный тред.")
    }

    suspend fun handoff(ref: ThreadRef, agent: AgentOption, progress: (String) -> Unit) {
        val client = client()?.takeIf { state.targetId == ref.targetId && state.profile?.gatewayId.equals(ref.gatewayId, true) }
            ?: throw GatewayException("Подключитесь к Zed, чтобы перенести тред.")
        val params = jsonParams("thread_id" to ref.threadId, "agent_id" to agent.id)
        repeat(90) {
            val result = client.rpc("thread.handoff", params)
            when (result.optString("phase")) {
                "saving" -> progress("Останавливаю тред и сохраняю контекст…")
                "creating" -> progress("Открываю нового агента…")
                "sending" -> progress("Передаю контекст…")
                "ready" -> {
                    val id = result.getString("thread_id")
                    model.reloadThreads()
                    model.navigator.showThread(id)
                    return
                }
                "waiting", "loading" -> Unit
                else -> throw GatewayException("Gateway вернул неизвестное состояние переноса.")
            }
            delay(700)
        }
        throw GatewayException("Перенос занимает больше времени. Нажмите «Повторить», чтобы продолжить.")
    }

    /**
     * Switches to the saved connection of `gatewayId` (and Zed target), narrows the Sessions list to
     * the thread's workspace, loads the thread in Zed if needed and opens it on `destination`'s stack.
     */
    suspend fun openThread(gatewayId: String, targetId: String?, threadId: String, hostId: String?, projectId: String?,
                           profiles: List<ConnectionProfile>, destination: MainTab = MainTab.SUMMARY): Boolean = ServerActivity.aroundCancellable("Открываю тред…") { ticket ->
        val target = targetId?.takeIf(String::isNotEmpty)
        if (!reach(gatewayId, target, profiles, "This thread belongs to a connection that is not saved on this phone.")) return@aroundCancellable false
        if (ticket.isCancelled) return@aroundCancellable false
        if (!state.live) { if (state.issue.isEmpty()) model.reportIssue("Reconnect before opening this thread."); return@aroundCancellable false }
        if (supported && hosts.isEmpty()) load()
        if (ticket.isCancelled) return@aroundCancellable false
        val host = hostId?.let { id -> hosts.firstOrNull { it.id == id } }
            ?: projectId?.let { id -> hosts.firstOrNull { h -> h.projects.any { it.id == id } } }
        if (host != null) {
            val project = projectId?.let { id -> host.projects.firstOrNull { it.id == id } }
            setFilter(WorkspaceFilter(host.id, host.label, project?.id, project?.name))
        } else {
            val current = filter
            val thread = state.threads.firstOrNull { it.id == threadId }
            if (current != null && thread != null && !current.matches(thread, hosts)) setFilter(null)
        }
        if (state.threads.none { it.id == threadId } && !recoverThread(threadId)) return@aroundCancellable false
        // ✕ on the banner: stay where the user is.
        if (ticket.isCancelled) return@aroundCancellable false
        model.navigator.showThread(threadId, destination)
        true
    }

    /** Connects to the thread's gateway and target if needed, narrows the Sessions list to its workspace and shows it. */
    suspend fun showWorkspace(ref: ThreadRef, profiles: List<ConnectionProfile>) = ServerActivity.around("Перехожу в воркспейс…") {
        if (!reach(ref.gatewayId, ref.targetId, profiles, "This thread belongs to a connection that is not saved on this phone.")) {
            model.navigator.showSessions(); return@around
        }
        if (state.live && supported) load()
        val host = hosts.firstOrNull { h -> h.projects.any { p -> p.id == ref.projectId || p.threads.any { it.id == ref.threadId } } }
            ?: hosts.firstOrNull { it.id == ref.hostId }
        when {
            host != null -> {
                val project = host.projects.firstOrNull { it.id == ref.projectId } ?: host.projects.firstOrNull { p -> p.threads.any { it.id == ref.threadId } }
                setFilter(WorkspaceFilter(host.id, host.label, project?.id, project?.name))
            }
            ref.hostId != null && ref.projectId != null ->
                setFilter(WorkspaceFilter(ref.hostId, ref.hostLabel ?: ref.hostId, ref.projectId, ref.workspaceLabel))
            else -> { setFilter(null); model.reportIssue("The workspace of this thread is unknown to desktop Zed.") }
        }
        model.navigator.showSessions()
    }
}
