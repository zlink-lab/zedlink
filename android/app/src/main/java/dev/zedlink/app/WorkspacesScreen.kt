package dev.zedlink.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Hosts and projects of desktop Zed (`workspace.list`, iOS `WorkspacesView`). A tap narrows Sessions
 * to the project; a closed project opens in Zed first; a long press starts a new session in it.
 */
@Composable internal fun WorkspacesScreen(model: ZedLinkViewModel) {
    val workspaces = model.workspaces
    val state = model.state
    val scope = rememberCoroutineScope()
    var addingHost by remember { mutableStateOf(false) }
    LaunchedEffect(state.instanceId, state.epoch) { if (state.live && workspaces.supported) workspaces.load() }

    fun show(host: WorkspaceHost, project: WorkspaceProject?) {
        workspaces.setFilter(WorkspaceFilter(host.id, host.label, project?.id, project?.name))
        model.navigator.showSessions()
    }

    Column(Modifier.fillMaxSize()) {
        ScreenBar("Проекты", onBack = { model.navigator.pop() }) {
            if ("history.list" in state.capabilities) IconButton(onClick = { model.navigator.push(Route.ThreadHistory()) }) {
                Icon(Icons.Default.History, "История тредов", tint = Ink)
            }
            if ("import.scan" in state.capabilities) IconButton(onClick = { model.navigator.push(Route.ImportThreads()) }) {
                Icon(Icons.Default.Download, "Импорт тредов", tint = Ink)
            }
            if ("host.add" in state.capabilities) IconButton(onClick = { addingHost = true }) { Icon(Icons.Default.Add, "Добавить сервер", tint = Ink) }
        }
        if (!workspaces.supported) { MutedNote("Эта версия Zed не сообщает проекты.", modifier = Modifier.padding(16.dp)); return@Column }
        if (workspaces.issue.isNotBlank()) Notice(workspaces.issue)
        Refreshable({ workspaces.load() }) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (!workspaces.loaded) item("loading") { LoadingRow("Загружаю проекты…") }
                item("all") {
                    TextButton(onClick = { workspaces.setFilter(null); model.navigator.showSessions() }, modifier = Modifier.padding(horizontal = 8.dp)) {
                        Text("Все проекты")
                    }
                }
                workspaces.visibleHosts.forEach { host ->
                    item("host:" + host.id) {
                        Row(Modifier.fillMaxWidth().tapAndHold(onLongClick = null) { show(host, null) }.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(if (host.isSsh) Icons.Default.Dns else Icons.Default.Computer, null, tint = Ink, modifier = Modifier.size(18.dp))
                            Column(Modifier.weight(1f)) {
                                Text(host.label, fontWeight = FontWeight.SemiBold)
                                host.detail?.let { Text(it, color = Muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                            if (host.isSsh) Text(if (host.connected) "подключён" else "не подключён", color = if (host.connected) Green else Muted, fontSize = 11.sp)
                        }
                    }
                    items(host.projects, key = { "project:" + host.id + "/" + it.id }) { project ->
                        ProjectRow(project, workspaces.creating, imports = buildList {
                            if ("import.scan" in state.capabilities) add(HoldAction("Импорт тредов") {
                                model.navigator.push(Route.ImportThreads(project.id, project.name))
                            })
                            if ("history.list" in state.capabilities) add(HoldAction("История тредов") {
                                model.navigator.push(Route.ThreadHistory(project.id, project.name))
                            })
                        }, open = {
                            if (project.open) show(host, project)
                            else scope.launch { if (workspaces.openWorkspace(host, project.paths, project.name)) show(host, project) }
                        }, newSession = {
                            scope.launch {
                                val agent = workspaces.lastUsedAgent(host.id) ?: state.createAgents.firstOrNull()?.id ?: "zed-agent"
                                val location = WorkspaceLocation(host, project)
                                workspaces.createThread("", agent, location, workspaces.settingsSource(agent, location))
                            }
                        })
                    }
                    item("divider:" + host.id) { HorizontalDivider(color = Line) }
                }
                item("bottom") { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
    if (addingHost) AddHostDialog(model) { addingHost = false }
}

@Composable private fun ProjectRow(project: WorkspaceProject, creating: Boolean, imports: List<HoldAction>, open: () -> Unit, newSession: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().tapAndHold(onLongClick = { menu = true }, onClick = open).padding(start = 44.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(if (project.open) Icons.Default.FolderOpen else Icons.Default.Folder, null, tint = if (project.open) Ink else Muted, modifier = Modifier.size(16.dp))
            Column(Modifier.weight(1f)) {
                Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(project.paths.joinToString(", "), color = Muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (project.threads.isNotEmpty()) CountBadge(project.threads.size)
            if (!project.open) Text("закрыт", color = Muted, fontSize = 11.sp)
        }
        HoldMenu(menu, { menu = false }, listOf(
            HoldAction(if (project.open) "Показать треды" else "Открыть в Zed", action = open),
            HoldAction("Новый чат", enabled = !creating, action = newSession),
        ) + imports)
    }
}

/** `host.add`: an SSH server for Zed, the way its "Connect to server" dialog takes it. */
@Composable private fun AddHostDialog(model: ZedLinkViewModel, dismiss: () -> Unit) {
    var command by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!busy) dismiss() }, title = { Text("Добавить сервер") }, containerColor = Surface,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(command, { command = it; issue = "" }, singleLine = true, placeholder = { Text("ssh user@host -p 22") },
                    enabled = !busy, modifier = Modifier.fillMaxWidth())
                Text("Zed подключится к серверу на компьютере; пароль он может спросить там.", color = Muted, fontSize = 12.sp)
                if (issue.isNotEmpty()) Text(issue, color = Danger, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && SshCommand.normalized(command) != null, onClick = {
                busy = true
                scope.launch {
                    try { model.workspaces.addHost(SshCommand.normalized(command)!!); model.workspaces.load(); dismiss() }
                    catch (error: Exception) { issue = error.message.orEmpty() }
                    finally { busy = false }
                }
            }) { Text("Добавить") }
        },
        dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text("Отмена") } })
}
