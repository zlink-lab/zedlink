package dev.zedlink.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// "Параметры треда" (ThreadActions.swift ThreadInfoSheet, AutopilotViews.swift ThreadAutopilotSection
// and ThreadStatsView).

/** What the info sheet knows about a thread; any connection, not only the open one. */
data class ThreadInfoRef(
    val gatewayId: String,
    val targetId: String,
    val threadId: String,
    val title: String,
    val connectionName: String,
    val hostLabel: String? = null,
    val workspaceLabel: String? = null,
    val paths: List<String> = emptyList(),
    val agent: String? = null,
    val state: String? = null,
    val updated: Instant? = null,
) {
    companion object {
        /** A thread of the connected target; null while no connection is selected. */
        fun of(state: AppState, threadId: String): ThreadInfoRef? {
            val profile = state.profile ?: return null
            val target = state.targetId ?: return null
            val thread = state.threads.firstOrNull { it.id == threadId }
            return ThreadInfoRef(profile.gatewayId, target, threadId, thread?.title ?: state.snapshot?.title?.takeIf { state.snapshot.threadId == threadId } ?: "Тред",
                profile.name, thread?.hostLabel, thread?.workspaceLabel ?: thread?.project, thread?.workspacePaths.orEmpty(),
                thread?.agentName, thread?.status, thread?.lastMessageAt)
        }
    }
}

private val updatedFormat = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.forLanguageTag("ru-RU"))

@Composable
private fun InfoRow(name: String, value: String?) {
    if (value.isNullOrEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(name, modifier = Modifier.weight(1f))
        SelectionContainer { Text(value, color = Muted, textAlign = TextAlign.End) }
    }
}

/**
 * Parameters of a thread: state, agent, where it lives, its autopilot and token statistics.
 * `pinned`/`togglePin` and `showWorkspace` are optional so lists of other connections can reuse it.
 */
@Composable
internal fun ThreadInfoSheet(model: ZedLinkViewModel, ref: ThreadInfoRef, close: () -> Unit,
                             pinned: Boolean? = null, togglePin: (() -> Unit)? = null, showWorkspace: (() -> Unit)? = null) {
    val state = model.state
    val profile = GatewayExtrasStore.route(ref.gatewayId, state.profiles, state.profile)
    var showingStats by remember { mutableStateOf(false) }
    LaunchedEffect(ref.gatewayId) {
        // A list may open this sheet before the gateway's autopilot was ever loaded.
        if (profile != null && model.extras.autopilotStatus(ref.gatewayId) == null) runCatching { model.extras.refreshAutopilot(profile) }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Black) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(80.dp))
                    Text("Параметры треда", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                    TextButton(onClick = close, modifier = Modifier.width(80.dp)) { Text("Закрыть") }
                }
                HorizontalDivider(color = Line)
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    FormSection {
                        Text(ref.title, fontWeight = FontWeight.Medium)
                        InfoRow("Состояние", ref.state)
                        InfoRow("Агент", ref.agent)
                        InfoRow("Изменён", ref.updated?.let { updatedFormat.format(it.atZone(ZoneId.systemDefault())) })
                    }
                    FormSection("Где") {
                        InfoRow("Подключение", ref.connectionName)
                        InfoRow("Хост", ref.hostLabel)
                        InfoRow("Воркспейс", ref.workspaceLabel)
                        ref.paths.forEach { path -> SelectionContainer { Text(path, fontFamily = FontFamily.Monospace, fontSize = 12.sp) } }
                        InfoRow("ID треда", ref.threadId)
                    }
                    ThreadAutopilotSection(model, ref, profile)
                    FormSection {
                        if (pinned != null && togglePin != null) TextButton(onClick = togglePin) {
                            Icon(Icons.Default.PushPin, null); Spacer(Modifier.width(8.dp)); Text(if (pinned) "Открепить" else "Закрепить")
                        }
                        if (showWorkspace != null) TextButton(onClick = { close(); showWorkspace() }) {
                            Icon(Icons.Default.Folder, null); Spacer(Modifier.width(8.dp)); Text("Перейти в воркспейс")
                        }
                        if (profile != null) TextButton(onClick = { showingStats = true }) {
                            Icon(Icons.Default.BarChart, null); Spacer(Modifier.width(8.dp)); Text("Токены")
                        }
                    }
                }
            }
        }
    }
    if (showingStats && profile != null) ThreadStatsSheet(state, model, profile, ref.targetId, ref.threadId, ref.title) { showingStats = false }
}

/** The autopilot of one thread in "Параметры треда". Hidden on gateways without `autopilot.status`. */
@Composable
private fun ThreadAutopilotSection(model: ZedLinkViewModel, ref: ThreadInfoRef, profile: ConnectionProfile?) {
    val status = model.extras.autopilotStatus(ref.gatewayId) ?: return
    val context = LocalContext.current
    val summary = status.summary(ref.targetId, ref.threadId)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var showingSchedule by remember { mutableStateOf(false) }
    var showingHistory by remember { mutableStateOf(false) }
    FormSection("Автопилот", "Общие настройки: Settings › Автопилот.") {
        Text(summary.statusText, fontSize = 13.sp)
        if (profile != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Автопродолжение", modifier = Modifier.weight(1f))
                Switch(summary.autoContinue, { on ->
                    busy = true; issue = ""
                    scope.launch {
                        try { model.extras.setAutoContinue(profile, ref.targetId, ref.threadId, on) } catch (error: Exception) { issue = AutopilotText.failure(error) }
                        finally { busy = false }
                    }
                }, enabled = !busy, modifier = Modifier.testTag("thread-autopilot-toggle"))
            }
            TextButton(onClick = { showingSchedule = true }, modifier = Modifier.testTag("thread-autopilot-schedule")) {
                Icon(Icons.Default.Schedule, null); Spacer(Modifier.width(8.dp)); Text("Продолжить в…")
            }
            TextButton(onClick = { showingHistory = true }) {
                Icon(Icons.Default.ListAlt, null); Spacer(Modifier.width(8.dp)); Text("История")
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Полоса под шапкой треда", modifier = Modifier.weight(1f))
            Switch(AutopilotStripVisibility.visible(context), { AutopilotStripVisibility.set(context, it) }, modifier = Modifier.testTag("thread-autopilot-strip-visible"))
        }
        if (issue.isNotEmpty()) Text(issue, color = DangerRed, fontSize = 12.sp)
    }
    if (profile != null && showingSchedule) {
        val agent = model.state.threads.firstOrNull { it.id == ref.threadId }?.agentName ?: ref.agent
        ThreadContinueSheet(model.extras, profile, ref.targetId, ref.threadId, ref.title, status.settings.continueText, agent) { showingSchedule = false }
    }
    if (profile != null && showingHistory) ThreadAutopilotHistorySheet(model.extras, profile, ref.targetId, ref.threadId) { showingHistory = false }
}

/** Token statistics of one thread (`stats.thread`, §6.5) and its current context fill. */
@Composable
internal fun ThreadStatsSheet(state: AppState, model: ZedLinkViewModel, profile: ConnectionProfile, targetId: String, threadId: String,
                              title: String, close: () -> Unit) {
    var stats by remember { mutableStateOf<ThreadTokenStats?>(null) }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var revision by remember { mutableStateOf(0) }
    LaunchedEffect(revision) {
        loading = true; issue = ""
        try { stats = model.extras.threadStats(profile, targetId, threadId) } catch (error: Exception) {
            issue = if (GatewayErrors.isUnsupported(error)) "Этот gateway ещё не считает токены тредов." else error.message.orEmpty()
        } finally { loading = false }
    }
    val settings = state.threadSettings.takeIf { state.selectedThreadId == threadId }
    val used = settings?.usedTokens
    val maximum = settings?.maxTokens?.takeIf { it > 0 }
    val number = java.text.NumberFormat.getIntegerInstance(Locale.forLanguageTag("ru-RU"))
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Black) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { revision++ }, enabled = !loading) { Icon(Icons.Default.Refresh, "Обновить") }
                    Text("Статистика треда", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                    TextButton(onClick = close) { Text("Закрыть") }
                }
                HorizontalDivider(color = Line)
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    FormSection { Text(title, fontWeight = FontWeight.Medium, maxLines = 3) }
                    FormSection("Потрачено токенов") {
                        val loaded = stats
                        when {
                            loaded != null -> {
                                InfoRow("Всего", number.format(loaded.tokens.total))
                                InfoRow("Вход", number.format(loaded.tokens.input))
                                InfoRow("Выход", number.format(loaded.tokens.output))
                                InfoRow("Кэш, чтение", number.format(loaded.tokens.cacheRead))
                                InfoRow("Кэш, запись", number.format(loaded.tokens.cacheWrite))
                                if (loaded.tokens.thought > 0) InfoRow("Размышления (входят в выход)", number.format(loaded.tokens.thought))
                                InfoRow("Ходов", number.format(loaded.turns))
                                Text(loaded.compactions?.let { "С учётом сжатий контекста ($it)." } ?: "С учётом сжатий контекста.", color = Muted, fontSize = 12.sp)
                            }
                            loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Загружаю…")
                            }
                            else -> Text(issue.ifEmpty { "Нет данных." }, color = Muted, fontSize = 13.sp)
                        }
                    }
                    FormSection("Контекст сейчас") {
                        if (used != null && maximum != null) {
                            InfoRow("Заполнено", "${number.format(used)} / ${number.format(maximum)}")
                            LinearProgressIndicator(progress = { (minOf(used, maximum).toFloat() / maximum) }, modifier = Modifier.fillMaxWidth())
                        } else Text("Агент не сообщил заполнение контекста.", color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}
