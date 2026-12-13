package dev.zedlink.app

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Сводка (iOS `SummaryView`): limits and machines of every saved gateway, then the threads of all
 * connections by last message (or by project), the unread ones, or the notification feed.
 */
@Composable internal fun SummaryScreen(model: ZedLinkViewModel) {
    val state = model.state
    val nav = model.navigator
    val summary = model.summary
    val extras = model.extras
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var info by remember { mutableStateOf<ThreadRef?>(null) }
    val grouping = rememberThreadGrouping()
    var accordion by remember { mutableStateOf(ProjectAccordion()) }
    var shown by remember { mutableStateOf(40) }
    // The project picked by tapping a row's project badge; the ✕ chip clears it.
    var projectFilter by remember { mutableStateOf<ProjectKey?>(null) }
    LaunchedEffect(state.profiles.size) { if (summary.lastRefresh == null) runCatching { model.refreshSummary() } }

    fun open(entry: SummaryEntry) = scope.launch {
        model.workspaces.openThread(entry.gatewayId, entry.targetId, entry.threadId, entry.hostId, entry.projectId, state.profiles, MainTab.SUMMARY)
    }

    fun projectOf(entry: SummaryEntry) = ProjectKey(entry.gatewayId + "/" + entry.targetId, entry.hostLabel, entry.workspaceLabel,
        entry.connectionName.takeIf { state.profiles.size > 1 })
    // Finished threads with unread events first (newest first among them), then the rest by last message.
    // Archived threads show only under the archive filter, the rest everywhere else.
    val archive = nav.summaryScope == SummaryScope.ARCHIVE
    val entries = summary.entries
        .filter { model.isArchived(it.gatewayId, it.targetId, it.threadId) == archive }
        .filter { query.isBlank() || it.searchText.contains(query, true) }
        .filter { nav.summaryScope != SummaryScope.UNREAD || extras.unreadCount(it.id) > 0 }
        .filter { entry -> projectFilter.let { it == null || projectOf(entry).id == it.id } }
        .sortedWith(compareBy<SummaryEntry> { if (it.status != SummaryStatus.RUNNING && extras.unreadCount(it.id) > 0) 0 else 1 }
            .then(ThreadOrder.comparator({ it.activityAt }, { it.id })))
    val unreadThreads = summary.entries.count { extras.unreadCount(it.id) > 0 }

    Column(Modifier.fillMaxSize()) {
        ScreenBar("Сводка") {
            if (nav.summaryScope == SummaryScope.NOTIFICATIONS && extras.unreadFeedCount > 0) {
                IconButton(onClick = extras::markWholeFeedRead) { Icon(Icons.Default.DoneAll, "Прочитать все уведомления", tint = Ink) }
            } else if (nav.summaryScope == SummaryScope.UNREAD && entries.isNotEmpty()) {
                IconButton(onClick = { scope.launch { extras.markAllRead(entries.map { it.id }, state.profiles, state.profile) } }) {
                    Icon(Icons.Default.DoneAll, "Отметить все прочитанными", tint = Ink)
                }
            }
            IconButton(onClick = { nav.push(Route.Statistics) }) { Icon(Icons.Default.BarChart, "Статистика", tint = Ink) }
        }
        // Unread threads are letters (an envelope and their count), notifications the bell.
        fun count(n: Int) = when { n <= 0 -> ""; n > 99 -> "99+"; else -> n.toString() }
        SegmentedChoice(listOf(SummaryScope.ALL to "Все",
            SummaryScope.UNREAD to count(unreadThreads),
            SummaryScope.NOTIFICATIONS to count(extras.unreadFeedCount),
            SummaryScope.ARCHIVE to ""),
            nav.summaryScope, icon = { scope ->
                when (scope) {
                    SummaryScope.UNREAD -> Icons.Outlined.Email to (if (unreadThreads > 0) "Непрочитанные: $unreadThreads" else "Непрочитанные")
                    SummaryScope.NOTIFICATIONS -> Icons.Outlined.Notifications to
                        (if (extras.unreadFeedCount > 0) "Уведомления: ${extras.unreadFeedCount}" else "Уведомления")
                    SummaryScope.ARCHIVE -> Icons.Outlined.Archive to "Архив"
                    else -> null
                }
            }) { nav.summaryScope = it }
        summary.disconnected.forEach { project -> key(project.id) { DisconnectedProjectRow(model, project) } }
        Refreshable({
            model.refreshSummary()
            extras.refresh(state.profiles, state.profile)
        }) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (nav.summaryScope == SummaryScope.NOTIFICATIONS) {
                    notificationItems(model)
                    return@LazyColumn
                }
                item("cards") {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (extras.limits.any { it.agents.isNotEmpty() }) LimitsCard(extras.limits, Modifier.clickable { nav.push(Route.Limits) })
                        val showsConnection = extras.machines.map { it.gatewayId.lowercase() }.toSet().size > 1
                        extras.machines.forEach { machine ->
                            MachineCard(machine, showsConnection, Modifier.clickable { nav.push(Route.Machine(machine.id)) })
                        }
                    }
                    OutlinedTextField(query, { query = it }, placeholder = { Text("Поиск по тредам") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
                    ThreadGroupingChoice(grouping)
                    projectFilter?.let { project ->
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(6.dp))
                            .clickable { projectFilter = null }.padding(2.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ProjectBadge(project.name)
                            Icon(Icons.Default.Close, "Показать все проекты", tint = Muted, modifier = Modifier.size(18.dp))
                        }
                    }
                    summary.issues.forEach { (connection, issue) -> MutedNote("$connection: $issue", Warning, Modifier.padding(horizontal = 16.dp)) }
                    if (summary.refreshing && summary.entries.isEmpty()) LoadingRow("Загружаю треды всех подключений…")
                }
                if (entries.isEmpty() && !summary.refreshing) item("empty") {
                    MutedNote(when {
                        state.profiles.isEmpty() -> "Добавьте подключение в Settings › Connections."
                        nav.summaryScope == SummaryScope.UNREAD -> "Всё прочитано."
                        query.isNotBlank() -> "Ничего не найдено."
                        archive -> "Архив пуст. Удерживайте тред и выберите «Архивировать»."
                        else -> "Тредов пока нет."
                    }, modifier = Modifier.padding(16.dp))
                }
                val rows = ThreadListItem.list(entries, grouping.value, { it.id }, { accordion.expanded(it, query.isNotBlank()) }, shown, ::projectOf)
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is ThreadListItem.Header -> {
                            // Long press: a new chat in this project, next to its latest thread (iOS `newChat(in:rows:severalGateways:)`).
                            val latest = entries.firstOrNull { projectOf(it).id == row.project.id }?.takeIf { !it.workspaceLabel.isNullOrEmpty() }
                            ProjectHeader(row.project, row.count, row.expanded, latest?.let { entry ->
                                { scope.launch { model.workspaces.createThreadNextTo(ThreadRef.of(entry), state.profiles) } }
                            }) { accordion = accordion.toggle(row.project.id) }
                        }
                        is ThreadListItem.Thread -> SummaryRow(model, row.row, state.profiles.size > 1, { open(row.row) },
                            row.row.takeIf { !it.workspaceLabel.isNullOrEmpty() }?.let { entry -> { projectFilter = projectOf(entry); shown = 40 } }) { info = it }
                    }
                }
                if (grouping.value == ThreadGrouping.TIME && entries.size > shown) item("more") {
                    TextButton(onClick = { shown += 40 }, modifier = Modifier.fillMaxWidth()) { Text("Показать ещё ${minOf(40, entries.size - shown)}") }
                }
                item("bottom") { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
    info?.let { ref -> ThreadInfoSheet(model, ref) { info = null } }
}

@Composable private fun SummaryRow(model: ZedLinkViewModel, entry: SummaryEntry, showsConnection: Boolean, open: () -> Unit,
                                   filterProject: (() -> Unit)?, showInfo: (ThreadRef) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val unread = model.extras.unreadCount(entry.id)
    val tint = when (entry.status) {
        SummaryStatus.RUNNING -> Blue
        SummaryStatus.WAITING -> Warning
        SummaryStatus.ERROR -> Danger
        SummaryStatus.DONE -> Muted
    }
    Box {
        Row(Modifier.fillMaxWidth().tapAndHold(onLongClick = { menu = true }, onClick = open).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (entry.status == SummaryStatus.RUNNING) BlinkingDot(tint)
            else Box(Modifier.size(8.dp).background(if (unread > 0) Blue else tint.copy(alpha = 0.6f), CircleShape))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                PlaceLabel(entry.hostLabel, entry.workspaceLabel, entry.connectionName.takeIf { showsConnection }, filterProject)
                Text(entry.title, fontWeight = if (unread > 0) FontWeight.Bold else FontWeight.Medium, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(entry.status.label, entry.agent).joinToString(" · "), color = tint, fontSize = 11.sp)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(ExtrasFormat.ago(entry.activityAt), color = Muted, fontSize = 11.sp)
                if (unread > 0) CountBadge(unread)
            }
        }
        HoldMenu(menu, { menu = false }, threadHoldActions(model, ThreadRef.of(entry), showInfo))
    }
    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 34.dp))
}

/** A running thread: a dot that fades in and out. */
@Composable internal fun BlinkingDot(color: androidx.compose.ui.graphics.Color, size: androidx.compose.ui.unit.Dp = 8.dp) {
    val alpha by rememberInfiniteTransition(label = "running").animateFloat(1f, 0.2f,
        infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "running-alpha")
    Box(Modifier.size(size).alpha(alpha).background(color, CircleShape))
}

/** The notification feed of every saved gateway (`notifications.list`), newest first. */
private fun androidx.compose.foundation.lazy.LazyListScope.notificationItems(model: ZedLinkViewModel) {
    val extras = model.extras
    val feed = extras.feed.sortedByDescending { it.at }
    if (feed.isEmpty()) item("feed-empty") { MutedNote("Уведомлений нет.", modifier = Modifier.padding(16.dp)) }
    items(feed, key = { "feed:" + it.id }) { item ->
        val unread = extras.isUnread(item)
        val scope = rememberCoroutineScope()
        val state = model.state
        Row(Modifier.fillMaxWidth().clickable {
            extras.markFeedRead(listOf(item))
            val thread = item.threadId ?: return@clickable
            scope.launch { model.workspaces.openThread(item.gatewayId, item.targetId, thread, item.hostId, item.projectId, state.profiles, MainTab.SUMMARY) }
        }.padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Default.Notifications, null, tint = if (unread) Blue else Muted, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.title, fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium, fontSize = 14.sp)
                item.subtitle?.let { Text(it, color = Muted, fontSize = 12.sp) }
                if (item.body.isNotBlank()) Text(item.body, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            Text(ExtrasFormat.ago(item.at), color = Muted, fontSize = 11.sp)
        }
        HorizontalDivider(color = Line, modifier = Modifier.padding(start = 44.dp))
    }
}

/** A remote project whose Zed window shows "Disconnected"; Zed retries on its own, the button asks it to try now. */
@Composable private fun DisconnectedProjectRow(model: ZedLinkViewModel, project: DisconnectedProject) {
    val scope = rememberCoroutineScope()
    var requesting by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(java.time.Instant.now()) }
    LaunchedEffect(project.reconnectAt) {
        while (true) { now = java.time.Instant.now(); kotlinx.coroutines.delay(1_000) }
    }
    val busy = requesting || project.reconnecting
    val seconds = project.reconnectAt?.let { java.time.Duration.between(now, it).seconds }
    val status = when {
        busy -> "Zed переподключается…"
        seconds == null -> "Zed больше не пробует сам."
        seconds > 0 -> "Zed попробует сам через $seconds с."
        else -> "Zed переподключается…"
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("${project.hostLabel} › ${project.projectName}: нет связи", color = Warning, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(status, color = Muted, fontSize = 12.sp)
            (failure ?: project.error)?.let { Text(it, color = Muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            OutlinedButton(onClick = {
                requesting = true
                failure = null
                scope.launch {
                    try { model.reconnectProject(project) } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        failure = error.message ?: error.javaClass.simpleName
                    } finally { requesting = false }
                }
            }) { Text("Переподключить") }
        }
    }
}
