package dev.zedlink.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant

/**
 * Conversation reading state kept next to `AppState` (thread recovery, saved copies, closed
 * projects, session controls). Compose observes every field.
 */
class ConversationTalk {
    /** Some session controls (settings, queue, inputs…) did not load; the conversation is live. */
    var controlsIssue: String
        get() = controlsIssueState
        set(value) {
            if (value.isNotBlank() && value != controlsIssueState) ErrorLog.recordNotice("управление тредом", value)
            controlsIssueState = value
        }
    private var controlsIssueState by mutableStateOf("")
    /** `thread.open` is loading this thread in Zed. */
    var recoveringThreadId by mutableStateOf<String?>(null)
    /** `PROJECT_NOT_OPEN`: a closed SSH project cannot be read until Zed opens it. */
    var projectNotOpen by mutableStateOf(false)
    var workspaceProgress by mutableStateOf<String?>(null)
    var workspaceIssue: String
        get() = workspaceIssueState
        set(value) {
            if (value.isNotBlank() && value != workspaceIssueState) ErrorLog.recordNotice("проект", value)
            workspaceIssueState = value
        }
    private var workspaceIssueState by mutableStateOf("")
    /** Saved copies for the current gateway + target. */
    var cachedConversations by mutableStateOf<List<CachedConversation>>(emptyList())
    var lastSnapshotAt by mutableStateOf<Instant?>(null)
    var forkingAnswer by mutableStateOf(false)
    internal var workspaceHosts: List<WorkspaceHost> = emptyList()
    internal var workspaceHostsScope: List<Any?> = emptyList()
    internal var cacheJob: Job? = null
    internal var searchRequest = 0

    fun cached(threadId: String?): CachedConversation? = cachedConversations.firstOrNull { it.threadId == threadId }
}

data class ProjectSearchMatch(val path: String, val line: Int, val column: Int, val preview: String) {
    val id: String get() = "$path:$line:$column"
}

internal fun ZedLinkViewModel.workspaceScope(): List<Any?> =
    listOf(generation, state.profile?.id, state.targetId, state.instanceId, state.epoch)

private fun ZedLinkViewModel.workspaceParams(): JSONObject = JSONObject().put("instance_id", state.instanceId ?: "").put("epoch", state.epoch ?: "")

/**
 * `thread.open` for a thread Zed knows but has not loaded (`THREAD_NOT_LOADED`, or
 * `THREAD_NOT_EXPOSED` after a restart), then waits until `thread.list` lists it. A second caller
 * for the same thread waits for the first instead of reopening it.
 */
internal suspend fun ZedLinkViewModel.recoverThread(id: String): Boolean = ServerActivity.around("Открываю тред в Zed…") {
    if (talk.recoveringThreadId == id) {
        for (wait in 0 until 120) { if (talk.recoveringThreadId != id) break; delay(500) }
        return@around state.threads.any { it.id == id }
    }
    val client = rpcClient
    if ("thread.open" !in state.capabilities || client == null || talk.recoveringThreadId != null) return@around false
    val scope = workspaceScope()
    talk.recoveringThreadId = id
    try {
        val result = client.rpc("thread.open", workspaceParams().put("thread_id", id))
        val outcome = result.optString("outcome")
        if (outcome != "loading" && outcome != "loaded") throw GatewayException("Gateway returned an invalid response.")
        for (attempt in 0 until 60) {
            if (attempt > 0) delay(1_000)
            if (scope != workspaceScope()) return@around false
            reloadThreads()
            if (scope != workspaceScope()) return@around false
            if (state.threads.any { it.id == id }) {
                // A reloaded thread restarts its event sequence; the old page must not block it.
                if (state.selectedThreadId == id) mutate { it.copy(snapshot = null) }
                return@around true
            }
        }
        throw GatewayException("Zed has not loaded this thread yet. Check desktop Zed, then try again. (THREAD_NOT_LOADED)", "THREAD_NOT_LOADED")
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) {
        if (scope == workspaceScope()) mutate { it.copy(issue = "Could not reopen the thread in Zed: " + failureText(error)) }
        false
    } finally {
        if (talk.recoveringThreadId == id) talk.recoveringThreadId = null
    }
}

/** Error text with the native code, so a failure the app cannot recover from is identifiable. */
internal fun failureText(error: Throwable): String {
    val text = error.message.orEmpty()
    val code = (error as? GatewayException)?.code
    return if (code != null && code !in text && code.all { it.isUpperCase() || it == '_' }) "$text ($code)" else text
}

/** `loadSnapshot`, reopening the thread once when Zed reports it is not loaded. */
internal suspend fun ZedLinkViewModel.loadSnapshotRecovering(id: String) {
    try {
        reloadSnapshot(id)
    } catch (failure: GatewayException) {
        if (!GatewayErrors.isThreadNotLoaded(failure)) throw failure
        if ("thread.open" !in state.capabilities || !recoverThread(id)) throw failure
        var last: Exception = failure
        for (attempt in 0 until 15) {
            if (attempt > 0) delay(1_000)
            try { reloadSnapshot(id); return } catch (next: GatewayException) {
                if (!GatewayErrors.isThreadNotLoaded(next)) throw next
                last = next
            }
        }
        throw last
    }
}

/**
 * Project file methods for a thread; a saved thread of a project closed in Zed is not loaded, so
 * the request falls back from `thread_id` to the thread's `project_id`. `PROJECT_NOT_OPEN` marks
 * the project closed (its files are readable after «Открыть в Zed»).
 */
internal suspend fun ZedLinkViewModel.projectRpc(client: GatewayClient, method: String, threadId: String, params: JSONObject): JSONObject {
    try {
        return try {
            client.rpc(method, JSONObject(params.toString()).put("thread_id", threadId))
        } catch (error: GatewayException) {
            if (!GatewayErrors.isThreadNotLoaded(error)) throw error
            val projectId = state.threads.firstOrNull { it.id == threadId }?.projectId
                ?: talk.workspaceHosts.flatMap { it.projects }.firstOrNull { project -> project.threads.any { it.id == threadId } }?.id
            if (projectId.isNullOrEmpty()) throw error
            client.rpc(method, JSONObject(params.toString()).put("project_id", projectId))
        }
    } catch (error: GatewayException) {
        if (GatewayErrors.isProjectNotOpen(error)) talk.projectNotOpen = true
        throw error
    }
}

/** `workspace.list` (hosts, projects and their history), kept for the current instance. */
internal suspend fun ZedLinkViewModel.loadWorkspaceHosts(force: Boolean = false): List<WorkspaceHost> {
    val client = rpcClient ?: return emptyList()
    if ("workspace.list" !in state.capabilities) return emptyList()
    val scope = workspaceScope()
    if (!force && talk.workspaceHostsScope == scope && talk.workspaceHosts.isNotEmpty()) return talk.workspaceHosts
    return try {
        val result = client.rpc("workspace.list", workspaceParams())
        if (scope != workspaceScope()) return emptyList()
        if (result.optJSONArray("hosts") == null) throw GatewayException("Gateway returned an invalid response.")
        WorkspaceHost.list(result).also { talk.workspaceHosts = it; talk.workspaceHostsScope = scope }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) {
        if (scope == workspaceScope()) talk.workspaceIssue = error.message.orEmpty()
        talk.workspaceHosts
    }
}

/** The workspace that owns `thread`, from `workspace.list`. */
internal fun workspaceLocation(thread: NativeThread, hosts: List<WorkspaceHost>): WorkspaceLocation? {
    for (host in hosts) {
        if (thread.hostId != null && thread.hostId != host.id) continue
        val project = thread.projectId?.let { id -> host.projects.firstOrNull { it.id == id } }
        if (project != null) return WorkspaceLocation(host, project)
    }
    for (host in hosts) {
        if (thread.hostId != null && thread.hostId != host.id) continue
        host.projects.firstOrNull { WorkspaceFilter.belongs(thread, it) }?.let { return WorkspaceLocation(host, it) }
    }
    return null
}

/** Asks Zed to open a project the way its sidebar does, then polls `workspace.list` until it is open. */
internal suspend fun ZedLinkViewModel.openWorkspace(host: WorkspaceHost, paths: List<String>, name: String): Boolean =
    ServerActivity.around("Открываю проект в Zed…") {
        val client = rpcClient
        if ("workspace.open" !in state.capabilities || client == null || talk.workspaceProgress != null || paths.isEmpty()) return@around false
        val scope = workspaceScope()
        talk.workspaceIssue = ""
        talk.workspaceProgress = if (host.isSsh) "Opening $name on ${host.label}. Zed may ask for a password on the desktop…" else "Opening $name…"
        try {
            val result = client.rpc("workspace.open", workspaceParams().put("host_id", host.id).put("paths", org.json.JSONArray(paths)))
            val outcome = result.optString("outcome")
            if (outcome != "open" && outcome != "opening") throw GatewayException("Gateway returned an invalid response.")
            for (attempt in 0 until 40) {
                if (attempt > 0 || outcome == "opening") delay(1_500)
                val hosts = loadWorkspaceHosts(force = true)
                if (scope != workspaceScope()) return@around false
                if (hosts.firstOrNull { it.id == host.id }?.projects?.firstOrNull { it.paths == paths }?.open == true) {
                    runCatching { reloadThreads() }
                    return@around true
                }
            }
            throw GatewayException("Zed is still opening $name. Check desktop Zed, then refresh.")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            if (scope == workspaceScope()) talk.workspaceIssue = error.message.orEmpty()
            false
        } finally { talk.workspaceProgress = null }
    }

/** «Открыть в Zed» for the selected thread's closed project, then reloads its files. */
fun ZedLinkViewModel.openSelectedThreadProject(afterOpen: () -> Unit = {}): Job = viewModelScope.launch {
    val threadId = state.selectedThreadId ?: return@launch
    val thread = state.threads.firstOrNull { it.id == threadId } ?: return@launch
    val hosts = loadWorkspaceHosts()
    val location = workspaceLocation(thread, hosts)
    if (location == null) { reportIssue("Не удалось определить проект этого треда. Откройте его в Zed на компьютере."); return@launch }
    if ("workspace.open" !in state.capabilities) { reportIssue("Откройте ${location.project.name} в Zed на компьютере."); return@launch }
    if (!openWorkspace(location.host, location.project.paths, location.project.name)) {
        if (talk.workspaceIssue.isEmpty()) reportIssue("Zed не смог открыть ${location.project.name}.")
        return@launch
    }
    talk.projectNotOpen = false
    loadProjectContext().join()
    afterOpen()
}

/** `project.search` over the selected thread's project; polls while the bridge is still searching. */
suspend fun ZedLinkViewModel.searchProject(query: String): Pair<List<ProjectSearchMatch>, Boolean> = ServerActivity.around("Ищу по проекту…") {
    val client = rpcClient
    val thread = state.selectedThreadId
    if (!state.live || "project.search" !in state.capabilities || client == null || thread == null) throw GatewayException("Project search is unavailable.")
    val scope = workspaceScope() + thread
    val request = ++talk.searchRequest
    repeat(40) {
        val result = projectRpc(client, "project.search", thread, workspaceParams().put("query", query).put("case_sensitive", false))
        if (scope != workspaceScope() + state.selectedThreadId || request != talk.searchRequest) throw CancellationException("stale search")
        if (result.optString("outcome") == "ready") {
            val rows = result.optJSONArray("matches")
            val matches = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
                val row = rows!!.optJSONObject(index) ?: return@mapNotNull null
                val path = row.opt("path") as? String ?: return@mapNotNull null
                val line = ExtrasJson.int(row.opt("line")) ?: return@mapNotNull null
                val column = ExtrasJson.int(row.opt("column")) ?: return@mapNotNull null
                val preview = row.opt("preview") as? String ?: return@mapNotNull null
                ProjectSearchMatch(path, line, column, preview)
            }
            return@around matches to result.optBoolean("truncated")
        }
        delay(250)
    }
    throw GatewayException("Project search timed out. Try again.")
}

/** A whole project file (binary too) over `project.file` `encoding: base64`, chunk by chunk. */
suspend fun ZedLinkViewModel.fetchProjectFile(path: String): ByteArray = ServerActivity.around("Загружаю файл…") {
    val client = rpcClient ?: throw GatewayException("Desktop Zed is unavailable.", "INSTANCE_UNAVAILABLE")
    val thread = state.selectedThreadId ?: throw GatewayException("Desktop Zed is unavailable.", "INSTANCE_UNAVAILABLE")
    val data = java.io.ByteArrayOutputStream()
    var size: Int? = null
    var waits = 0
    while (true) {
        val result = projectRpc(client, "project.file", thread, workspaceParams().put("path", path).put("encoding", "base64").put("offset", data.size()))
        if (result.optString("outcome") == "pending") {
            waits++
            if (waits >= 40) throw GatewayException("This file is missing or excluded from remote project access.", "FILE_UNAVAILABLE")
            delay(1_000); continue
        }
        val encoded = result.opt("data") as? String
        if (encoded == null) {
            // A bridge without binary reads ignores `encoding` and still serves whole text files.
            val content = result.opt("content") as? String
            if (data.size() != 0 || content == null || result.optBoolean("truncated")) throw GatewayException("This file is binary or is not UTF-8 text. Open it in desktop Zed.", "UNSUPPORTED_FILE")
            return@around content.toByteArray(Charsets.UTF_8)
        }
        val chunk = withContext(Dispatchers.Default) { java.util.Base64.getDecoder().decode(encoded) }
        val total = ExtrasJson.int(result.opt("size")) ?: throw GatewayException("Gateway returned an invalid response.")
        if (size != null && size != total) throw GatewayException("Gateway returned an invalid response.")
        size = total
        data.write(chunk)
        if (result.optBoolean("eof")) {
            if (data.size() != total) throw GatewayException("Gateway returned an invalid response.")
            return@around data.toByteArray()
        }
        if (chunk.isEmpty() || data.size() >= total) throw GatewayException("Gateway returned an invalid response.")
    }
    @Suppress("UNREACHABLE_CODE")
    ByteArray(0)
}

/** Retries loading approvals, queue and agent settings; the conversation is live. */
fun ZedLinkViewModel.refreshSessionControls(): Job = viewModelScope.launch {
    ServerActivity.around("Обновляю управление тредом…") {
        val id = state.selectedThreadId ?: return@around
        if (!state.live) return@around
        reloadAuxiliary(id)
    }
}

/** Saved copies for the current gateway + target. */
internal fun ZedLinkViewModel.loadCachedConversations() {
    val profile = state.profile ?: return
    val target = state.targetId ?: return
    val cache = ConversationCache.shared(getApplication())
    viewModelScope.launch {
        val saved = withContext(Dispatchers.IO) { cache.list(profile.gatewayId, target) }
        if (state.profile?.gatewayId == profile.gatewayId && state.targetId == target) talk.cachedConversations = saved
    }
}

/** A new snapshot was shown: remember when, and save a display copy 10 s later. */
internal fun ZedLinkViewModel.snapshotShown(changed: Boolean) {
    if (changed || talk.lastSnapshotAt?.isBefore(Instant.now().minusSeconds(5)) != false) talk.lastSnapshotAt = Instant.now()
    if (!changed || talk.cacheJob?.isActive == true) return
    talk.cacheJob = viewModelScope.launch {
        delay(10_000)
        persistConversation()
    }
}

internal suspend fun ZedLinkViewModel.persistConversation() {
    val profile = state.profile ?: return
    val target = state.targetId ?: return
    val snapshot = state.snapshot ?: return
    val cached = CachedConversation.of(profile.gatewayId, target, snapshot) ?: return
    val cache = ConversationCache.shared(getApplication())
    val saved = withContext(Dispatchers.IO) { cache.save(cached); cache.list(profile.gatewayId, target) }
    if (state.profile?.gatewayId == profile.gatewayId && state.targetId == target) talk.cachedConversations = saved
}

/** The thread stopped being exposed: its saved copy goes too. */
internal fun ZedLinkViewModel.forgetCachedConversation(threadId: String) {
    val profile = state.profile ?: return
    val target = state.targetId ?: return
    val cache = ConversationCache.shared(getApplication())
    talk.cachedConversations = talk.cachedConversations.filterNot { it.threadId == threadId }
    viewModelScope.launch(Dispatchers.IO) { cache.remove(profile.gatewayId, target, threadId) }
}
