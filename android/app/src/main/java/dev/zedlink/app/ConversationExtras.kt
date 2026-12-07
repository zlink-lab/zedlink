package dev.zedlink.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Thread recovery, a closed project and session controls that did not load, above the transcript. */
@Composable internal fun ConversationNotices(state: AppState, model: ZedLinkViewModel) {
    val talk = model.talk
    val id = state.selectedThreadId ?: return
    if (talk.recoveringThreadId == id) LoadingRow("Открываю тред в Zed…")
    talk.workspaceProgress?.let { LoadingRow(it) }
    if (talk.projectNotOpen) Row(Modifier.fillMaxWidth().background(Surface).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("Проект этого треда закрыт в Zed: файлы недоступны.", color = Warning, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { model.openSelectedThreadProject() }, enabled = talk.workspaceProgress == null) { Text("Открыть в Zed") }
    }
    if (talk.workspaceIssue.isNotBlank()) Notice(talk.workspaceIssue)
    if (talk.controlsIssue.isNotBlank() && state.snapshot?.threadId == id) Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("Часть управления тредом не загрузилась. Разговор работает.", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { ErrorLog.showing = true }) { Text("Подробнее") }
        TextButton(onClick = { model.refreshSessionControls() }) { Text("Повторить") }
    }
    val cached = talk.cached(id)
    if (state.snapshot == null && cached != null) Text("Сохранённая копия · ${ExtrasFormat.time(cached.updatedAt)}. Zed пока не ответил.",
        color = Warning, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().background(Surface).padding(horizontal = 12.dp, vertical = 6.dp))
}

/** The last saved copy of a conversation, read-only, while desktop Zed is unavailable. */
@Composable internal fun CachedTranscript(cached: CachedConversation, modifier: Modifier = Modifier) {
    LazyColumn(modifier.fillMaxWidth(), reverseLayout = false) {
        itemsIndexed(cached.entries, key = { index, _ -> "cached:" + (cached.entryStartIndex + index) }) { index, markdown ->
            val entry = remember(markdown) { NativeEntry.parse(markdown) }
            val time = cached.entryTimes[cached.entryStartIndex + index]?.at
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(entry.label.uppercase() + (time?.let { " · " + ExtrasFormat.time(it) } ?: ""), color = Subtle, fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                SelectionContainer { NativeMarkdown(entry.body.ifEmpty { entry.toolName.orEmpty() }, Modifier, Ink, Muted, Line, Surface) }
            }
            HorizontalDivider(color = Line, modifier = Modifier.padding(start = 14.dp))
        }
    }
}

/** «Отправить позже…» / «Серия по кругу…» from the send menu: the draft goes out through the autopilot. */
@Composable internal fun ComposerScheduleSheet(state: AppState, model: ZedLinkViewModel, series: Boolean, dismiss: () -> Unit) {
    val profile = state.profile
    val targetId = state.targetId
    val threadId = state.selectedThreadId
    if (profile == null || targetId == null || threadId == null) { LaunchedEffect(Unit) { dismiss() }; return }
    val thread = state.threads.firstOrNull { it.id == threadId }
    val status = model.extras.autopilotStatus(profile.gatewayId)
    ContinueAtSheet(thread?.title ?: state.snapshot?.title ?: "Тред", status?.settings?.continueText ?: "продолжай", dismiss,
        heading = if (series) "Серия по кругу…" else "Отправить позже…",
        note = "Gateway отправит сообщение в этот тред в выбранное время; занятый тред поставит его в очередь. Не дальше 7 дней.",
        initialText = state.draft, startsAsSeries = series,
        fiveHourReset = { model.extras.fiveHourReset(profile, thread?.agentName) },
        scheduleSeries = { date, sequence ->
            model.extras.scheduleSeriesFailure(profile, targetId, threadId, date, sequence).also { if (it == null) model.setDraft("") }
        }) { date, text ->
        try {
            model.extras.schedule(profile, targetId, threadId, date, text)
            model.setDraft("")
            runCatching { model.extras.loadThreadNotes(profile, targetId, threadId) }
            null
        } catch (error: Exception) { AutopilotText.failure(error) }
    }
}

/**
 * A file picked on the phone: uploaded into the project (`project.upload.*`, up to 25 MiB) or, on
 * older bridges, a small text file embedded in the prompt.
 */
internal suspend fun attachPhoneFile(context: Context, model: ZedLinkViewModel, uri: Uri) {
    val resolver = context.contentResolver
    val (name, size) = withContext(Dispatchers.IO) {
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) null
                else (cursor.getString(0) ?: "file") to (if (cursor.isNull(1)) null else cursor.getLong(1))
            }
        }.getOrNull() ?: ("file" to null)
    }
    if (size != null && size > ProjectUploader.MAX_BYTES) { model.reportIssue("Files can be up to 25 MiB."); return }
    val mime = resolver.getType(uri)
    val data = withContext(Dispatchers.IO) { runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull() }
    if (data == null) { model.reportIssue("This file could not be read. Check the source app's sharing permission."); return }
    when {
        model.state.supportsUploads -> model.addUpload(name, mime, data)
        mime?.startsWith("text/") == true -> model.addTextFile(name, mime, data)
        else -> model.reportIssue("This Zed version accepts only images and small text files from the phone.")
    }
}

/** What «Поделиться в ZLink» brought: files (content URIs) and/or text. */
data class SharedInbox(val uris: List<Uri>, val text: String?) {
    val summary: String get() = listOfNotNull(
        uris.size.takeIf { it > 0 }?.let { if (it == 1) "1 файл" else "$it файлов" },
        text?.takeIf { it.isNotBlank() }?.let { "текст" },
    ).joinToString(" и ")

    companion object {
        fun from(intent: android.content.Intent): SharedInbox? {
            val uris = when (intent.action) {
                android.content.Intent.ACTION_SEND -> listOfNotNull(streamExtra(intent))
                android.content.Intent.ACTION_SEND_MULTIPLE -> streamList(intent)
                else -> return null
            }
            val text = intent.getStringExtra(android.content.Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
            return if (uris.isEmpty() && text == null) null else SharedInbox(uris, text)
        }

        @Suppress("DEPRECATION")
        private fun streamExtra(intent: android.content.Intent): Uri? =
            if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM)

        @Suppress("DEPRECATION")
        private fun streamList(intent: android.content.Intent): List<Uri> =
            (if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM)).orEmpty()
    }
}

/**
 * Shared files and text wait here until a thread is open: then one tap attaches them (files are
 * uploaded into the project, text goes into the draft). Nothing is sent by itself.
 */
@Composable internal fun SharedInboxBar(model: ZedLinkViewModel) {
    val inbox = model.sharedInbox ?: return
    val state = model.state
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val canAttach = state.live && state.selectedThreadId != null && state.snapshot?.threadId == state.selectedThreadId
    Row(Modifier.fillMaxWidth().background(Raised).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (canAttach) "Поделились: ${inbox.summary}" else "Поделились: ${inbox.summary}. Откройте тред, чтобы прикрепить.",
            fontSize = 12.sp, modifier = Modifier.weight(1f))
        if (canAttach) TextButton(onClick = {
            model.sharedInbox = null
            inbox.text?.let { model.appendToDraft(it) }
            scope.launch { inbox.uris.forEach { attachPhoneFile(context, model, it) } }
        }) { Text("Прикрепить") }
        TextButton(onClick = { model.sharedInbox = null }) { Text("Отмена") }
    }
}
