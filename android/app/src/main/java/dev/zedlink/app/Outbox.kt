package dev.zedlink.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Queued and scheduled messages of a thread (AutopilotViews.swift ThreadOutboxBar, ThreadOutbox).

/** Scheduled jobs of this thread (warm-ups are the autopilot's own business), earliest first. */
internal fun outboxJobs(model: ZedLinkViewModel, state: AppState, threadId: String): List<AutopilotJob> {
    val profile = state.profile ?: return emptyList()
    val target = state.targetId ?: return emptyList()
    val status = model.extras.autopilotStatus(profile.gatewayId) ?: return emptyList()
    return status.jobs.filter { it.targetId == target && it.threadId == threadId && it.kind != "warm" }.sortedBy { it.at }
}

/** "В очереди 2 · Запланировано 1", empty when nothing waits. */
internal fun outboxTitle(queued: Int, scheduled: Int): String =
    listOfNotNull(if (queued > 0) "В очереди $queued" else null, if (scheduled > 0) "Запланировано $scheduled" else null).joinToString(" · ")

/** One line above the composer: how many messages wait. Tap opens them, holding it offers the frequent actions. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ThreadOutboxBar(state: AppState, model: ZedLinkViewModel, threadId: String) {
    var showing by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val jobs = outboxJobs(model, state, threadId)
    val title = outboxTitle(state.queuedMessages.size, jobs.size)
    LaunchedEffect(threadId, state.profile?.gatewayId) {
        // The gateway sends jobs on its own: keep the count current while it is on screen.
        while (true) {
            val profile = state.profile
            if (profile != null && model.extras.autopilotStatus(profile.gatewayId) != null) runCatching { model.extras.refreshAutopilot(profile) }
            delay(15_000)
        }
    }
    if (title.isNotEmpty()) Box {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).background(Surface)
            .combinedClickable(onClick = { showing = true }, onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true })
            .padding(horizontal = 14.dp).testTag("thread-outbox"), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Inbox, null, tint = Ink, modifier = Modifier.size(18.dp))
            Text(title, color = Ink, fontSize = 13.sp, maxLines = 1, modifier = Modifier.weight(1f))
            Icon(Icons.Default.KeyboardArrowUp, null, tint = Ink)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            val close = { menu = false }
            state.queuedMessages.firstOrNull()?.takeIf { state.canActOnQueued(it) }?.let { next ->
                MenuAction("Отправить следующее сейчас", Icons.Default.Send, close) { model.sendQueuedNow(next) }
            }
            MenuAction("Показать всё", Icons.Default.List, close) { showing = true }
            if (state.queuedMessages.isNotEmpty() && "thread.queue.clear" in state.capabilities) {
                MenuAction("Очистить очередь", Icons.Default.Delete, close, danger = true) { model.clearQueue() }
            }
        }
    }
    if (showing) ThreadOutboxSheet(state, model, threadId) { showing = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThreadOutboxSheet(state: AppState, model: ZedLinkViewModel, threadId: String, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<AutopilotJob?>(null) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var more by remember { mutableStateOf(false) }
    val jobs = outboxJobs(model, state, threadId)
    val enabled = !busy && state.selectedThreadId == threadId
    val thread = state.threads.firstOrNull { it.id == threadId }
    fun perform(action: suspend (ConnectionProfile) -> Unit) {
        val profile = state.profile ?: return
        busy = true; issue = ""
        scope.launch {
            try { action(profile) } catch (error: Exception) { issue = AutopilotText.failure(error) } finally { busy = false }
        }
    }
    fun edit(entry: NativeQueueEntry) {
        if (entry.text == null) { issue = "Это сообщение с вложениями или слишком длинное: измените его на компьютере."; return }
        model.editQueued(entry) { close() }
    }
    ModalBottomSheet(onDismissRequest = close, containerColor = Black) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = close) { Text("Закрыть") }
            Text("Ожидают отправки", modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Box {
                if (state.queuedMessages.isNotEmpty() && "thread.queue.clear" in state.capabilities) {
                    IconButton(onClick = { more = true }) { Icon(Icons.Default.MoreHoriz, "Ещё") }
                } else Spacer(Modifier.width(48.dp))
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    MenuAction("Очистить очередь", Icons.Default.Delete, { more = false }, danger = true) { model.clearQueue() }
                }
            }
        }
        LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            if (state.queuedMessages.isEmpty() && jobs.isEmpty()) item { Text("Ничего не ждёт отправки.", color = Muted, modifier = Modifier.padding(16.dp)) }
            if (issue.isNotEmpty()) item { Text(issue, color = DangerRed, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            if (state.issue.isNotEmpty()) item { Text(state.issue, color = Warning, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            if (state.queuedMessages.isNotEmpty()) {
                item { OutboxHeader("В очереди Zed") }
                items(state.queuedMessages, key = { "q:${it.entryId ?: it.id}:${it.id}" }) { entry ->
                    if (state.canActOnQueued(entry)) OutboxRow(entry.preview, null, enabled, startLabel = "Сейчас", endLabel = "Удалить",
                        onTap = { edit(entry) }, onStart = { model.sendQueuedNow(entry) }, onEnd = { model.deleteQueued(entry) }) { close ->
                        MenuAction("Отправить сейчас", Icons.Default.Send, close) { model.sendQueuedNow(entry) }
                        if (entry.text != null) MenuAction("Изменить", Icons.Default.Edit, close) { edit(entry) }
                        MenuAction("Удалить", Icons.Default.Delete, close, danger = true) { model.deleteQueued(entry) }
                    } else Text(entry.preview, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(16.dp, 10.dp))
                }
            }
            if (jobs.isNotEmpty()) {
                item { OutboxHeader("Запланировано") }
                items(jobs, key = { "j:${it.jobId}" }) { job ->
                    OutboxRow(job.text ?: job.kindLabel, ExtrasFormat.time(job.at) + (job.sequence?.let { " · " + it.progressLabel } ?: ""), enabled,
                        startLabel = "Сейчас", endLabel = "Отменить",
                        onTap = { editing = job }, onStart = { perform { model.extras.runNow(it, job.jobId) } },
                        onEnd = { perform { model.extras.cancel(it, job.jobId) } }) { close ->
                        MenuAction("Отправить сейчас", Icons.Default.Send, close) { perform { model.extras.runNow(it, job.jobId) } }
                        MenuAction("Изменить", Icons.Default.Edit, close) { editing = job }
                        MenuAction(if (job.sequence == null) "Отменить" else "Отменить всю серию", Icons.Default.Delete, close, danger = true) {
                            perform { model.extras.cancel(it, job.jobId) }
                        }
                    }
                }
            }
        }
    }
    val profile = state.profile
    if (profile != null) editing?.let { job ->
        AutopilotJobEditor(model.extras, profile, job, thread?.title ?: "Тред", thread?.agentName) { editing = null }
    }
}

@Composable private fun OutboxHeader(title: String) =
    Text(title.uppercase(), color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp))

/** Swipe right to send now, left to delete; hold for the menu; tap to edit. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun OutboxRow(text: String, detail: String?, enabled: Boolean, startLabel: String, endLabel: String,
                      onTap: () -> Unit, onStart: () -> Unit, onEnd: () -> Unit,
                      menuItems: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val swipe = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
        when (value) {
            SwipeToDismissBoxValue.StartToEnd -> if (enabled) onStart()
            SwipeToDismissBoxValue.EndToStart -> if (enabled) onEnd()
            SwipeToDismissBoxValue.Settled -> {}
        }
        false // The row stays until the refreshed list drops it.
    })
    SwipeToDismissBox(swipe, enableDismissFromStartToEnd = enabled, enableDismissFromEndToStart = enabled, backgroundContent = {
        val start = swipe.dismissDirection == SwipeToDismissBoxValue.StartToEnd
        Row(Modifier.fillMaxSize().background(if (start) Blue.copy(alpha = 0.25f) else DangerRed.copy(alpha = 0.25f)).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (start) Arrangement.Start else Arrangement.End) {
            Icon(if (start) Icons.Default.Send else Icons.Default.Delete, null, tint = Ink)
            Spacer(Modifier.width(6.dp))
            Text(if (start) startLabel else endLabel, color = Ink)
        }
    }) {
        Box {
            Column(Modifier.fillMaxWidth().background(Black)
                .combinedClickable(enabled = enabled, onClick = onTap, onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true })
                .padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(text, color = Ink, maxLines = 3, overflow = TextOverflow.Ellipsis)
                detail?.let { Text(it, color = Muted, fontSize = 12.sp) }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) { menuItems { menu = false } }
        }
    }
    HorizontalDivider(color = Line)
}
