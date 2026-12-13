package dev.zedlink.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** How the thread lists are grouped; one setting of this phone for Sessions and Сводка. */
@Composable internal fun rememberThreadGrouping(): MutableState<ThreadGrouping> {
    val preferences = LocalContext.current.getSharedPreferences("zedlink-profile", 0)
    return remember { mutableStateOf(ThreadGrouping.of(preferences.getString(ThreadGrouping.KEY, null))) }
}

@Composable internal fun ThreadGroupingChoice(grouping: MutableState<ThreadGrouping>, modifier: Modifier = Modifier) {
    val preferences = LocalContext.current.getSharedPreferences("zedlink-profile", 0)
    SegmentedChoice(ThreadGrouping.entries.map { it to it.label }, grouping.value, modifier) { next ->
        grouping.value = next
        preferences.edit().putString(ThreadGrouping.KEY, next.name).apply()
    }
}

/**
 * The threads of the connected gateway and Zed target (iOS `SessionsView`): search, filters, time or
 * project grouping, the workspace filter set from Сводка or Проекты, and a long-press menu per row.
 */
@Composable internal fun SessionsScreen(model: ZedLinkViewModel) {
    val state = model.state
    val nav = model.navigator
    val workspaces = model.workspaces
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("All") }
    var showingNew by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf<ThreadRef?>(null) }
    val grouping = rememberThreadGrouping()
    var accordion by remember(state.profile?.gatewayId, state.targetId) { mutableStateOf(ProjectAccordion()) }
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(state.live, state.instanceId, state.epoch) { if (state.live && workspaces.supported) runCatching { workspaces.load() } }

    val place = workspaces.filter
    val threads = state.threads.filter {
        val activity = SessionActivity.from(it)
        (query.isBlank() || "${it.title} ${it.agentName} ${it.id} ${it.searchText}".contains(query, true)) &&
            workspaces.matchesFilter(it) &&
            // Archived threads show only under "Archive", the rest under every other filter.
            (state.profile?.let { p -> state.targetId?.let { t -> model.isArchived(p.gatewayId, t, it.id) } } == true) == (filter == "Archive") &&
            (filter == "All" || filter == "Archive" || filter == "Needs attention" && activity.attention || filter == "Running" && activity.running || filter == "Pinned" && it.id in state.pinnedThreads)
    }
    fun open(thread: NativeThread) { focusManager.clearFocus(force = true); nav.showThread(thread.id, MainTab.SESSIONS) }

    Column(Modifier.fillMaxSize()) {
        Header("Sessions", "") {
            Row {
                if (workspaces.supported) IconButton(onClick = { nav.push(Route.Workspaces) }) { Icon(Icons.Default.FolderOpen, "Проекты", tint = Ink) }
                IconButton(onClick = { showingNew = true }, enabled = state.live && "thread.create" in state.capabilities) { Icon(Icons.Default.Add, "Create Agent session", tint = Ink) }
                IconButton(onClick = model::refresh, enabled = state.profile != null) { Icon(Icons.Default.Refresh, "Refresh", tint = Ink) }
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            item("controls") {
                if (state.profile == null) TextButton(onClick = nav::showConnections) { Text("Choose a connection") } else ConnectionStrip(state, model)
                if (state.issue.isNotBlank()) Notice(state.issue)
                if (workspaces.issue.isNotBlank()) Notice(workspaces.issue)
                if (place != null) Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    InputChip(selected = true, onClick = { workspaces.setFilter(null) },
                        label = { Text(listOfNotNull(place.hostLabel, place.projectName).joinToString(" › "), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = { Icon(Icons.Default.Close, "Показать все проекты", Modifier.size(16.dp)) })
                }
                OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    placeholder = { Text("Search sessions or agents") }, leadingIcon = { Icon(Icons.Default.Search, null) },
                    singleLine = true, shape = RoundedCornerShape(16.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("All", "Needs attention", "Running", "Pinned", "Archive").forEach { label ->
                        FilterChip(selected = filter == label, onClick = { filter = label; focusManager.clearFocus() },
                            label = { Text(label) }, shape = RoundedCornerShape(12.dp))
                    }
                }
                ThreadGroupingChoice(grouping, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
            if (threads.isEmpty()) item("empty") {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (state.profile == null) "Choose a connection" else if (state.threads.isEmpty()) { if (state.live) "No exposed sessions" else "Sessions unavailable" } else "No matching sessions", fontSize = 19.sp)
                    Text(if (state.threads.isEmpty()) "Expose a conversation with /remote-control in desktop Zed, or create a session using +." else "Try another search or filter.", color = Muted)
                }
            }
            if (grouping.value == ThreadGrouping.PROJECT) {
                val ordered = threads.sortedWith(ThreadOrder.comparator({ it.lastMessageAt }, { it.id }))
                fun projectOf(thread: NativeThread): ProjectKey {
                    val (host, project) = workspaces.place(thread)
                    return ProjectKey(host = host, project = project)
                }
                val rows = ThreadListItem.list(ordered, ThreadGrouping.PROJECT, { it.id }, { accordion.expanded(it, query.isNotBlank()) }, Int.MAX_VALUE, ::projectOf)
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is ThreadListItem.Header -> {
                            // Long press: a new chat in this project, next to its latest thread (iOS `newChat(in:rows:)`).
                            val ref = if ("thread.create" in state.capabilities)
                                ordered.firstOrNull { projectOf(it).id == row.project.id }?.let { workspaces.threadRef(it.id) } else null
                            ProjectHeader(row.project, row.count, row.expanded, ref?.let { r ->
                                { focusManager.clearFocus(force = true); scope.launch { workspaces.createThreadNextTo(r, state.profiles) } }
                            }) { accordion = accordion.toggle(row.project.id) }
                        }
                        is ThreadListItem.Thread -> SessionRow(model, row.row, ::open) { info = it }
                    }
                }
            } else {
                val pinnedFirst = threads.sortedWith(compareByDescending<NativeThread> { it.id in state.pinnedThreads }
                    .then(ThreadOrder.comparator({ it.lastMessageAt }, { it.id })))
                val recent = if (query.isBlank() && filter == "All" && place == null)
                    state.recentThreadIds.mapNotNull { id -> threads.firstOrNull { it.id == id } }.take(3) else emptyList()
                val recentIds = recent.map { it.id }.toSet()
                if (recent.isNotEmpty()) {
                    item("recent-heading") { SectionHeading("RECENTLY OPENED", recent.size.toString()) }
                    items(recent, key = { "recent:${it.id}" }) { SessionRow(model, it, ::open) { ref -> info = ref } }
                }
                listOf("Needs attention", "Running", "Ready & other").forEach { group ->
                    val rows = pinnedFirst.filter { SessionActivity.from(it).group == group && it.id !in recentIds }
                    if (rows.isNotEmpty()) {
                        item("heading:$group") { SectionHeading(group.uppercase(), rows.size.toString()) }
                        items(rows, key = { "$group:${it.id}" }) { SessionRow(model, it, ::open) { ref -> info = ref } }
                    }
                }
            }
            item("bottom") { Spacer(Modifier.height(24.dp)) }
        }
    }
    if (showingNew) NewSessionDialog(state, model) { showingNew = false }
    info?.let { ref -> ThreadInfoSheet(model, ref) { info = null } }
}

/** A thread of the connected target with its long-press menu. */
@Composable private fun SessionRow(model: ZedLinkViewModel, thread: NativeThread, open: (NativeThread) -> Unit, showInfo: (ThreadRef) -> Unit) {
    val state = model.state
    var menu by remember { mutableStateOf(false) }
    val ref = model.workspaces.threadRef(thread.id)
    val unread = ref?.let { model.extras.unreadCount(it.id) } ?: 0
    val (host, project) = model.workspaces.place(thread)
    Box {
        ThreadRow(thread, state.live, thread.id in state.pinnedThreads, thread.id in state.updatedThreads || unread > 0, host, project,
            { model.toggleSessionPin(thread.id) }, { menu = true }) { open(thread) }
        HoldMenu(menu, { menu = false }, threadHoldActions(model, ref, showInfo))
    }
}

@Composable
internal fun ThreadRow(thread: NativeThread, live: Boolean, pinned: Boolean, updated: Boolean, host: String?, project: String?,
                       togglePin: () -> Unit, hold: (() -> Unit)?, open: () -> Unit) {
    val activity = SessionActivity.from(thread)
    val tint = if (activity.attention) Warning else if (activity.running) Blue else Muted
    val shape = RoundedCornerShape(16.dp)
    Row(Modifier.padding(horizontal = 16.dp, vertical = 5.dp).fillMaxWidth()
        .clip(shape).background(Surface).border(1.dp, Line, shape),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).tapAndHold(onLongClick = hold, onClick = open).padding(start = 16.dp, end = 4.dp, top = 14.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)) {
            val count = when {
                activity == SessionActivity.APPROVAL && thread.approvalCount != null -> " (${thread.approvalCount})"
                activity == SessionActivity.INPUT && thread.inputCount != null -> " (${thread.inputCount})"
                else -> ""
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (live && activity.running) BlinkingDot(tint, 7.dp) else Box(Modifier.size(7.dp).background(tint, CircleShape))
                Text(thread.agentName.uppercase(), style = monoLabel(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("${if (live) "" else "Last known · "}${activity.label}$count", color = tint, fontSize = 11.sp, modifier = Modifier.widthIn(max = 150.dp))
            }
            Text(thread.title, fontWeight = if (updated) FontWeight.Bold else FontWeight.SemiBold, fontSize = 16.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { PlaceLabel(host, project) }
                thread.lastMessageAt?.let { Text(ExtrasFormat.ago(it), color = Muted, fontSize = 11.sp) }
            }
            if (updated) Text("New activity", color = Blue, fontSize = 12.sp)
        }
        IconButton(onClick = togglePin) { Icon(Icons.Default.PushPin, if (pinned) "Unpin session" else "Pin session", tint = if (pinned) Blue else Subtle, modifier = Modifier.size(18.dp)) }
    }
}

@Composable
internal fun NewSessionDialog(state: AppState, model: ZedLinkViewModel, dismiss: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var agentId by remember { mutableStateOf("zed-agent") }
    var expanded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val location = model.workspaces.filteredLocation
    LaunchedEffect(Unit) { model.loadCreateOptions() }
    LaunchedEffect(state.createAgents) {
        val remembered = model.workspaces.lastUsedAgent(location?.host?.id)
        if (state.createAgents.none { it.id == agentId }) agentId = state.createAgents.firstOrNull { it.id == remembered }?.id ?: state.createAgents.firstOrNull()?.id ?: "zed-agent"
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("New Agent session") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(title, { title = it }, label = { Text("Optional title") }, singleLine = true)
                Box {
                    OutlinedButton(onClick = { expanded = true }, Modifier.fillMaxWidth()) {
                        Text(state.createAgents.firstOrNull { it.id == agentId }?.name ?: "Choose agent")
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        state.createAgents.forEach { agent ->
                            DropdownMenuItem(text = { Text("${agent.name}${if (agent.kind == "external_acp") " · ACP" else ""}") },
                                onClick = { agentId = agent.id; expanded = false })
                        }
                    }
                }
                location?.let { Text("Проект: ${it.project.name} · ${it.host.label}", color = Muted, fontSize = 12.sp) }
                Text("The model and mode are taken from the latest thread of this agent here; tools, permissions, and project remain configured in desktop Zed.", color = Muted, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = state.createAgents.isNotEmpty() && !state.creatingThread, onClick = {
                if (location != null) scope.launch { model.workspaces.createThread(title, agentId, location, model.workspaces.settingsSource(agentId, location)) } else model.createThread(title, agentId)
                dismiss()
            }) { Text("CREATE") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("CANCEL") } },
        containerColor = Surface,
    )
}

@Composable
private fun ConnectionStrip(state: AppState, model: ZedLinkViewModel) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        .clip(RoundedCornerShape(14.dp)).background(Surface).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            TextButton(onClick = { expanded = true }) {
                Text("${state.profile?.name} › ${state.targets.firstOrNull { it.id == state.targetId }?.label ?: "Workspace"} ▾", color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text(model.activeRouteLabel ?: state.profile?.endpoint.orEmpty()) }, onClick = {}, enabled = false)
                state.targets.forEach { target -> DropdownMenuItem(text = { Text(target.label + if (target.available) "" else " · unavailable") }, enabled = target.available, onClick = { expanded = false; model.selectTarget(target.id) }) }
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Manage connections") }, onClick = { expanded = false; model.navigator.showConnections() })
            }
        }
        Box(Modifier.size(7.dp).background(if (state.live) Green else Warning, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(if (state.live) "Live" else state.status, color = if (state.live) Green else Warning,
            fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 104.dp))
        Spacer(Modifier.width(8.dp))
    }
}
