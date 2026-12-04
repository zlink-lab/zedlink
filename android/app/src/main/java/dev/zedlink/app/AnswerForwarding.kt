package dev.zedlink.app

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** An answer carried into a new thread (`ForkedAnswer` in `MessageActions.swift`). */
object ForkedAnswer {
    const val FILE_NAME = "answer.md"
    /** The bridge's limit for the text of one message. */
    const val MAX_DRAFT_BYTES = 3000
    /** The bridge embeds text prompt attachments (`text/` types) up to this size. */
    const val MAX_ATTACHMENT_BYTES = 256 * 1024

    enum class Route { ATTACHMENT, UPLOAD, DRAFT, NONE }

    /** How the answer travels: as a file when possible, a short answer as the draft otherwise. */
    fun route(bytes: Int, attachments: Boolean, uploads: Boolean): Route = when {
        attachments && bytes <= MAX_ATTACHMENT_BYTES -> Route.ATTACHMENT
        uploads -> Route.UPLOAD
        bytes <= MAX_DRAFT_BYTES -> Route.DRAFT
        else -> Route.NONE
    }
}


/**
 * «В новый чат»: a new session in the same workspace and with the same agent as `threadId`, opened
 * with the answer attached as `answer.md`. Nothing is sent until the user writes the message.
 */
fun ZedLinkViewModel.forkAnswer(threadId: String, answer: String): Job = viewModelScope.launch {
    if (talk.forkingAnswer) return@launch
    talk.forkingAnswer = true
    try {
        val id = createSiblingThread(threadId) ?: return@launch
        if (state.selectedThreadId == id) attachForkedAnswer(answer)
    } finally { talk.forkingAnswer = false }
}

/** Starts a session next to `threadId` (same workspace, same agent) and opens it; null on failure. */
internal suspend fun ZedLinkViewModel.createSiblingThread(threadId: String): String? = ServerActivity.around("Создаю тред…") {
    val thread = state.threads.firstOrNull { it.id == threadId }
    if (thread == null) { reportIssue("This thread is no longer exposed in desktop Zed."); return@around null }
    val hosts = loadWorkspaceHosts()
    var agentId = thread.agentId
    if (agentId == null) {
        if (state.createAgents.isEmpty()) loadCreateOptions().join()
        agentId = state.createAgents.firstOrNull { it.name == thread.agentName }?.id
    }
    var location = workspaceLocation(thread, hosts)
    location?.takeIf { !it.project.open }?.let { target ->
        if ("workspace.open" !in state.capabilities) { reportIssue("Open ${target.project.name} in desktop Zed first."); return@around null }
        if (!openWorkspace(target.host, target.project.paths, target.project.name)) {
            reportIssue(talk.workspaceIssue.ifEmpty { "Zed could not open ${target.project.name}." }); return@around null
        }
        val host = talk.workspaceHosts.firstOrNull { it.id == target.host.id }
        location = host?.projects?.firstOrNull { it.paths == target.project.paths }?.let { WorkspaceLocation(host, it) } ?: target
    }
    val client = rpcClient
    val instance = state.instanceId
    val epoch = state.epoch
    if ("thread.create" !in state.capabilities || client == null || instance == null || epoch == null || state.creatingThread) return@around null
    val params = JSONObject().put("instance_id", instance).put("epoch", epoch).put("title", JSONObject.NULL)
        .put("agent_id", agentId ?: state.createAgents.firstOrNull()?.id ?: "zed-agent")
    location?.let { params.put("host_id", it.host.id).put("project_id", it.project.id).put("workspace_paths", JSONArray(it.project.paths)) }
    val requestId = UUID.randomUUID().toString()
    mutate { it.copy(creatingThread = true) }
    try {
        repeat(40) {
            val result = client.rpc("thread.create", params, requestId)
            val id = result.optString("thread_id")
            if (result.optString("outcome") == "ready" && id.isNotBlank()) {
                reloadThreads()
                mutate { it.copy(creatingThread = false) }
                selectThread(id).join()
                return@around id
            }
            if (result.optString("outcome") != "creating") throw GatewayException("Zed returned an invalid creation state.")
            delay(250)
        }
        throw GatewayException("Zed is still creating the session. Refresh to check its status.")
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) { reportIssue(error.message.orEmpty()); null }
    finally { mutate { it.copy(creatingThread = false) } }
}

/** It travels as a file: Zed takes at most 3000 bytes of message text. */
internal suspend fun ZedLinkViewModel.attachForkedAnswer(answer: String) {
    val data = answer.toByteArray(Charsets.UTF_8)
    val attachments = "thread.attachments" in state.capabilities && state.attachments.size + state.contextPaths.size < 8
    when (ForkedAnswer.route(data.size, attachments, state.supportsUploads)) {
        ForkedAnswer.Route.ATTACHMENT -> mutate { it.copy(attachments = it.attachments + PromptImageAttachment(
            name = ForkedAnswer.FILE_NAME, mimeType = "text/markdown", data = data)) }
        // A chip in the composer, like any phone file; its `upload_ref` goes with the next send.
        ForkedAnswer.Route.UPLOAD -> addUpload(ForkedAnswer.FILE_NAME, "text/markdown", data)
        ForkedAnswer.Route.DRAFT -> setDraft(answer)
        ForkedAnswer.Route.NONE -> reportIssue("The new session is open, but this Zed version cannot attach the answer. Copy it and paste it in parts.")
    }
}
