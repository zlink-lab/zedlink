package dev.zedlink.app

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

// Composer actions outside the send path itself: uploads into the project, text files for older
// bridges, Zed's queue (send now / delete / edit) and inserting text into the draft.

/** Running uploads by chip id, so removing a chip cancels (and aborts) its upload. */
private object UploadJobs {
    val jobs = mutableMapOf<String, Job>()
}

val AppState.supportsUploads: Boolean get() = ProjectUploader.CAPABILITY in capabilities

/** New bridges take any file into the project (project.upload.*); older ones take small attachments. */
val AppState.canAttachFiles: Boolean get() = supportsUploads || "thread.attachments" in capabilities

/** Text, attachments or finished uploads, and no upload still running. */
val AppState.hasSendableContent: Boolean get() {
    if (uploads.any { it.isUploading }) return false
    return draft.isNotBlank() || attachments.isNotEmpty() || contextPaths.isNotEmpty() || uploads.any { it.ref != null }
}

/**
 * Uploads a phone file into the selected thread's project; the chip shows progress and the
 * committed `upload_ref` goes into the next `thread.send`.
 */
fun ZedLinkViewModel.addUpload(fileName: String, mimeType: String?, data: ByteArray) {
    val client = rpcClient
    val instance = state.instanceId
    val epoch = state.epoch
    val threadId = state.selectedThreadId
    if (!state.supportsUploads || client == null || instance == null || epoch == null || threadId == null) {
        reportIssue("This Zed version does not accept file uploads from the phone."); return
    }
    if (state.uploads.size >= ProjectUploader.MAX_REFS_PER_MESSAGE) { reportIssue("A message can carry at most ten uploaded files."); return }
    val file = ProjectUploader.prepare(fileName, mimeType, data)
    if (file.data.isEmpty()) { reportIssue("This file is empty."); return }
    if (file.data.size > ProjectUploader.MAX_BYTES) { reportIssue("Files can be up to 25 MiB."); return }
    val chip = ComposerUpload(name = file.fileName, mimeType = file.mimeType, size = file.data.size)
    updateState { it.copy(uploads = it.uploads + chip) }
    val projectId = state.threads.firstOrNull { it.id == threadId }?.projectId
    fun change(update: (ComposerUpload) -> ComposerUpload) =
        updateState { current -> current.copy(uploads = current.uploads.map { if (it.id == chip.id) update(it) else it }) }
    UploadJobs.jobs[chip.id] = viewModelScope.launch {
        try {
            val committed = ProjectUploader.upload(client, instance, epoch, threadId, projectId, file) { fraction ->
                // The chip was removed or the thread changed: stop and abort on the desktop.
                if (state.uploads.none { it.id == chip.id }) throw CancellationException("Upload removed")
                change { it.copy(progress = fraction) }
            }
            change { it.copy(ref = committed.ref, progress = 1.0) }
        } catch (_: CancellationException) {
        } catch (error: Exception) {
            change { it.copy(failure = ProjectUploader.describe(error)) }
        } finally {
            UploadJobs.jobs.remove(chip.id)
        }
    }
}

/** Removes a chip; an upload still in progress is cancelled and aborted on the desktop. */
fun ZedLinkViewModel.removeUpload(id: String) {
    UploadJobs.jobs.remove(id)?.cancel()
    updateState { it.copy(uploads = it.uploads.filterNot { upload -> upload.id == id }) }
}

/** A text file from the phone for bridges without uploads (embedded as a text resource, 256 KiB). */
fun ZedLinkViewModel.addTextFile(name: String, mimeType: String, data: ByteArray) {
    if ("thread.attachments" !in state.capabilities) { reportIssue("This Zed version does not accept attachments from the phone."); return }
    if (state.attachments.size + state.contextPaths.size >= 8) { reportIssue("A prompt can include at most eight attachments."); return }
    if (data.size > 256 * 1024) { reportIssue("Text files can be up to 256 KiB."); return }
    updateState { it.copy(attachments = it.attachments + PromptImageAttachment(name = name, mimeType = mimeType, data = data)) }
}

fun ZedLinkViewModel.dismissLongText() = updateState { it.copy(longTextOffer = null) }

/** Moves an over-long draft into a text file attached to the same message, then sends it. */
fun ZedLinkViewModel.sendLongTextAsFile() {
    dismissLongText()
    val data = state.draft.trim().toByteArray(Charsets.UTF_8)
    when {
        "thread.attachments" in state.capabilities && data.size <= 256 * 1024 -> {
            val before = state.attachments.size
            addTextFile(MessageText.FILE_NAME, "text/markdown", data)
            if (state.attachments.size == before) return
            setDraft("")
            send()
        }
        state.supportsUploads -> {
            addUpload(MessageText.FILE_NAME, "text/markdown", data)
            setDraft("")
            reportIssue("Текст загружается файлом; отправьте сообщение, когда загрузка закончится.")
        }
        else -> reportIssue("Эта версия Zed не принимает файлы с телефона. Сократите текст или разбейте его на части.")
    }
}

/** Plain text added to the draft (phone clipboard, desktop clipboard, saved prompts). */
fun ZedLinkViewModel.appendToDraft(text: String): Boolean {
    if (text.isBlank()) { reportIssue("No text is available to paste into this message."); return false }
    val separator = if (state.draft.isEmpty()) "" else "\n"
    val combined = state.draft + separator + text
    if (combined.toByteArray(Charsets.UTF_8).size > 16_384 || text.any { (it.code < 32 && it != '\t' && it != '\n' && it != '\r') || it.code == 127 }) {
        reportIssue("Use plain text up to 16 KiB without control characters."); return false
    }
    val current = state.draft.trim()
    if (state.commands.any { it.execution == "local" && current == "/${it.name}" }) {
        reportIssue("Run the local slash command separately before adding prompt text."); return false
    }
    setDraft(combined)
    return true
}

/** Per-message queue actions need a bridge that names queue entries. */
fun AppState.canActOnQueued(entry: NativeQueueEntry) = entry.entryId != null && "thread.queue.send_now" in capabilities

fun ZedLinkViewModel.sendQueuedNow(entry: NativeQueueEntry) = viewModelScope.launch { queueAction("thread.queue.send_now", entry, "sent") }

fun ZedLinkViewModel.deleteQueued(entry: NativeQueueEntry) = viewModelScope.launch { queueAction("thread.queue.delete", entry, "removed") }

/** As in Zed: the message leaves the queue and goes back to the composer. */
fun ZedLinkViewModel.editQueued(entry: NativeQueueEntry, done: () -> Unit = {}) = viewModelScope.launch {
    val text = entry.text ?: return@launch
    val threadId = state.selectedThreadId ?: return@launch
    if (queueAction("thread.queue.delete", entry, "removed") && state.selectedThreadId == threadId) {
        setDraft(if (state.draft.isEmpty()) text else state.draft + "\n\n" + text)
    }
    done()
}

private suspend fun ZedLinkViewModel.queueAction(method: String, entry: NativeQueueEntry, expecting: String): Boolean =
    ServerActivity.around("Меняю очередь…") {
        val client = rpcClient ?: return@around false
        val threadId = state.selectedThreadId ?: return@around false
        val entryId = entry.entryId ?: return@around false
        val scope = projectAccessScope(state)
        try {
            val result = client.rpc(method, JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("queue_entry_id", entryId))
            if (scope != projectAccessScope(state)) return@around false
            when (result.opt("outcome") as? String) {
                "not_queued" -> reportIssue("Этого сообщения в очереди уже нет.")
                "desktop_review_required" -> reportIssue("Zed не смог отправить это сообщение. Проверьте тред на компьютере.")
            }
            reloadAuxiliary(threadId)
            result.opt("outcome") == expecting
        } catch (error: Exception) {
            if (scope == projectAccessScope(state)) reportIssue(error.message.orEmpty())
            false
        }
    }
