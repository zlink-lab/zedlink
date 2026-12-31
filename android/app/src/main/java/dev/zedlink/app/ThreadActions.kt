package dev.zedlink.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** Whether `ref` is pinned; reads the same preferences the Sessions list pins with. */
@Composable internal fun isPinned(model: ZedLinkViewModel, ref: ThreadRef): Boolean {
    val context = LocalContext.current
    SessionPins.revision
    model.state.pinnedThreads
    return SessionPins.isPinned(context.getSharedPreferences("zedlink-profile", 0), ref.gatewayId, ref.targetId, ref.threadId)
}

/** Long press on a thread row (iOS `ThreadActionsMenu`): mark read, pin, go to its workspace, a new thread like it, parameters, archive. */
@Composable internal fun threadHoldActions(model: ZedLinkViewModel, ref: ThreadRef?, showInfo: (ThreadRef) -> Unit): List<HoldAction> {
    ref ?: return emptyList()
    val scope = rememberCoroutineScope()
    val pinned = isPinned(model, ref)
    val archived = model.isArchived(ref.gatewayId, ref.targetId, ref.threadId)
    val unread = model.extras.unreadCount(ref.id) > 0
    return listOfNotNull(
        if (unread) HoldAction("Отметить прочитанным") {
            scope.launch { model.extras.markAllRead(listOf(ref.id), model.state.profiles, model.state.profile) }
        } else null,
        HoldAction(if (pinned) "Открепить" else "Закрепить") { model.setPin(ref.gatewayId, ref.targetId, ref.threadId, !pinned) },
        HoldAction("Перейти в воркспейс") { scope.launch { model.workspaces.showWorkspace(ref, model.state.profiles) } },
        if (!model.state.creatingThread && model.workspaces.progress == null)
            HoldAction("Новый тред как этот") { scope.launch { model.workspaces.createThreadNextTo(ref, model.state.profiles) } } else null,
        HoldAction("Продолжить у другого агента…") { model.workspaces.handoffRef = ref },
        HoldAction("Параметры треда") { showInfo(ref) },
        if (archived) HoldAction("Вернуть из архива") { model.setArchived(ref.gatewayId, ref.targetId, ref.threadId, false) }
        else HoldAction("Архивировать") { model.setArchived(ref.gatewayId, ref.targetId, ref.threadId, true) },
    )
}

@Composable internal fun AgentHandoffDialog(workspaces: SessionWorkspaces, ref: ThreadRef) {
    val scope = rememberCoroutineScope()
    var agents by remember(ref.id) { mutableStateOf(emptyList<AgentOption>()) }
    var agent by remember(ref.id) { mutableStateOf<AgentOption?>(null) }
    var loading by remember(ref.id) { mutableStateOf(true) }
    var working by remember(ref.id) { mutableStateOf(false) }
    var issue by remember(ref.id) { mutableStateOf<String?>(null) }
    var progress by remember(ref.id) { mutableStateOf("") }
    LaunchedEffect(ref.id) {
        try {
            agents = workspaces.handoffAgents(ref)
            agent = agents.singleOrNull()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            issue = error.message
        } finally {
            loading = false
        }
    }
    AlertDialog(
        onDismissRequest = { if (!working) workspaces.handoffRef = null },
        title = { Text("Продолжить у другого агента") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Zed остановит тред, сохранит переписку в .zlink/ctx и откроет новый чат.")
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                for (option in agents) {
                    Row(Modifier.fillMaxWidth().selectable(agent == option, enabled = !working) { agent = option },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(agent == option, onClick = null, enabled = !working, modifier = Modifier.padding(8.dp))
                        Text(option.name)
                    }
                }
                if (working) Text(progress)
                if (!loading && agents.isEmpty() && issue == null) Text("Для этого проекта нет другого доступного агента.")
                issue?.let { Text(it, color = Danger) }
            }
        },
        confirmButton = {
            val selected = agent
            if (selected != null) TextButton(enabled = !working, onClick = {
                working = true
                issue = null
                progress = "Подготавливаю перенос…"
                scope.launch {
                    try {
                        workspaces.handoff(ref, selected) { progress = it }
                        workspaces.handoffRef = null
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        issue = error.message
                    } finally {
                        working = false
                    }
                }
            }) { Text(if (issue == null) "Перенести" else "Повторить") }
        },
        dismissButton = { TextButton(enabled = !working, onClick = { workspaces.handoffRef = null }) { Text("Закрыть") } },
    )
}

/** «Параметры треда» (iOS `ThreadInfoSheet`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ThreadInfoSheet(model: ZedLinkViewModel, ref: ThreadRef, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val profile = GatewayExtrasStore.route(ref.gatewayId, model.state.profiles, model.state.profile)
    val pinned = isPinned(model, ref)
    LaunchedEffect(ref.id) {
        // A list may open this sheet before the gateway's autopilot was ever loaded.
        if (profile != null && model.extras.autopilotStatus(ref.gatewayId) == null) model.extras.refreshAutopilot(profile)
    }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Black) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Параметры треда", fontWeight = FontWeight.SemiBold, fontSize = 17.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = dismiss) { Text("Закрыть") }
            }
            SelectionContainer {
                Column {
                    Text(ref.title, fontWeight = FontWeight.Medium, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    ValueRow("Состояние", ref.state)
                    ValueRow("Агент", ref.agent)
                    ValueRow("Изменён", ref.updated?.let {
                        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(Locale.forLanguageTag("ru-RU"))
                            .format(it.atZone(ZoneId.systemDefault()))
                    })
                    SectionCaption("Где")
                    ValueRow("Подключение", ref.connectionName)
                    ValueRow("Хост", ref.hostLabel)
                    ValueRow("Воркспейс", ref.workspaceLabel)
                    ref.paths.forEach { path ->
                        Text(path, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Muted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
                    }
                    ValueRow("ID треда", ref.threadId)
                }
            }
            ThreadAutopilotRows(model, ref, profile, dismiss)
            HorizontalDivider(color = Line, modifier = Modifier.padding(vertical = 8.dp))
            TextButton(onClick = { model.setPin(ref.gatewayId, ref.targetId, ref.threadId, !pinned) }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(if (pinned) "Открепить" else "Закрепить")
            }
            TextButton(onClick = { dismiss(); scope.launch { model.workspaces.showWorkspace(ref, model.state.profiles) } },
                modifier = Modifier.padding(horizontal = 8.dp)) { Text("Перейти в воркспейс") }
            if (profile != null) TextButton(onClick = {
                dismiss(); model.navigator.push(Route.ThreadTokens(profile.gatewayId, ref.targetId, ref.threadId, ref.title))
            }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Токены") }
        }
    }
}

/** The autopilot of one thread (iOS `ThreadAutopilotSection`). Hidden on gateways without `autopilot.status`. */
@Composable private fun ThreadAutopilotRows(model: ZedLinkViewModel, ref: ThreadRef, profile: ConnectionProfile?, dismiss: () -> Unit) {
    val status = model.extras.autopilotStatus(ref.gatewayId) ?: return
    val summary = status.summary(ref.targetId, ref.threadId)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    SectionCaption("Автопилот")
    Text(summary.statusText, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    if (profile != null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Автопродолжение", modifier = Modifier.weight(1f))
            Switch(summary.autoContinue, enabled = !busy, onCheckedChange = { on ->
                busy = true; issue = ""
                scope.launch {
                    try { model.extras.setAutoContinue(profile, ref.targetId, ref.threadId, on) }
                    catch (error: Exception) { issue = AutopilotText.failure(error) }
                    finally { busy = false }
                }
            })
        }
        TextButton(onClick = {
            dismiss(); model.navigator.push(Route.AutopilotHistory(AutopilotHistoryScope(profile.gatewayId, ref.targetId, ref.threadId)))
        }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("История") }
    }
    if (issue.isNotEmpty()) Text(issue, color = Danger, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp))
    Text("Общие настройки: Settings › Автопилот.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
}
