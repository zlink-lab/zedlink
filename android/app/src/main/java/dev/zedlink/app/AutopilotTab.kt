package dev.zedlink.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Saved gateways that answered `autopilot.status`, in profile order. */
private fun autopilotGateways(model: ZedLinkViewModel): List<Pair<ConnectionProfile, AutopilotStatus>> =
    GatewayExtrasStore.gateways(model.state.profiles, model.state.profile)
        .mapNotNull { profile -> model.extras.autopilotStatus(profile.gatewayId)?.let { profile to it } }

/** The «Автопилот» tab root (iOS `AutopilotTabView`): upcoming jobs and threads on autopilot of every gateway. */
@Composable internal fun AutopilotTab(model: ZedLinkViewModel) {
    val nav = model.navigator
    val state = model.state
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Pair<ConnectionProfile, AutopilotJob>?>(null) }
    var issue by remember { mutableStateOf("") }
    LaunchedEffect(state.profiles.size) {
        GatewayExtrasStore.gateways(state.profiles, state.profile).forEach { runCatching { model.extras.refreshAutopilot(it) } }
    }
    val gateways = autopilotGateways(model)
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Автопилот") {
            IconButton(onClick = { nav.push(Route.AutopilotHistory()) }) { Icon(Icons.Default.History, "История", tint = Ink) }
            IconButton(onClick = { nav.push(Route.AutopilotSettings) }, enabled = gateways.isNotEmpty()) { Icon(Icons.Default.Tune, "Настройки", tint = Ink) }
        }
        if (issue.isNotEmpty()) Notice(issue)
        Refreshable({ GatewayExtrasStore.gateways(state.profiles, state.profile).forEach { runCatching { model.extras.refreshAutopilot(it) } } }) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (gateways.isEmpty()) item("empty") {
                    MutedNote("Автопилот недоступен: ни один сохранённый gateway не ответил на autopilot.status.", modifier = Modifier.padding(16.dp))
                }
                gateways.forEach { (profile, status) ->
                    item("head:" + profile.gatewayId) {
                        if (gateways.size > 1) SectionCaption(profile.name)
                        val settings = status.settings
                        MutedNote(listOfNotNull(
                            if (settings.hasEnabled && !settings.enabled) "Выключен" else "Включён",
                            "до ${settings.dailyLimit} продолжений в день на тред",
                            "стоп на ${settings.stopPercent} %",
                        ).joinToString(" · "), modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                    val jobs = status.jobs.sortedBy { it.at }
                    item("jobs:" + profile.gatewayId) { SectionCaption(if (jobs.isEmpty()) "Заданий нет" else "Задания · ${jobs.size}") }
                    items(jobs, key = { profile.gatewayId + "/job/" + it.jobId }) { job ->
                        JobRow(model, profile, job, edit = { editing = profile to job }, onIssue = { issue = it })
                    }
                    val threads = status.threads.filter { it.autoContinue }
                    if (threads.isNotEmpty()) {
                        item("threads:" + profile.gatewayId) { SectionCaption("Треды на автопилоте · ${threads.size}") }
                        items(threads, key = { profile.gatewayId + "/thread/" + it.targetId + "/" + it.threadId }) { thread ->
                            val title = model.summary.title(profile.gatewayId, thread.targetId, thread.threadId)
                            Row(Modifier.fillMaxWidth().tapAndHold(onLongClick = null) {
                                scope.launch { model.workspaces.openThread(profile.gatewayId, thread.targetId, thread.threadId, null, null, state.profiles, MainTab.SUMMARY) }
                            }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(title, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("сегодня ${thread.actionsToday}", color = Muted, fontSize = 11.sp)
                            }
                        }
                    }
                    item("divider:" + profile.gatewayId) { HorizontalDivider(color = Line, modifier = Modifier.padding(vertical = 8.dp)) }
                }
                item("bottom") { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
    editing?.let { (profile, job) ->
        AutopilotJobEditor(model.extras, profile, job, model.summary.title(profile.gatewayId, job.targetId, job.threadId),
            model.summary.agent(profile.gatewayId, job.targetId, job.threadId)) { editing = null }
    }
}

@Composable private fun JobRow(model: ZedLinkViewModel, profile: ConnectionProfile, job: AutopilotJob, edit: () -> Unit, onIssue: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun act(block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try { block(); model.extras.refreshAutopilot(profile) } catch (error: Exception) { onIssue(AutopilotText.failure(error)) }
            finally { busy = false }
        }
    }
    Box {
        Row(Modifier.fillMaxWidth().tapAndHold(enabled = !busy, onLongClick = { menu = true }, onClick = edit).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(model.summary.title(profile.gatewayId, job.targetId, job.threadId), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(job.kindLabel, ExtrasFormat.time(job.at), job.reasonLabel.takeIf { it.isNotEmpty() }).joinToString(" · "), color = Muted, fontSize = 12.sp)
                job.text?.takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                job.sequence?.let { Text("Серия · ${it.messages.size} сообщ. × ${it.cycles}", color = Muted, fontSize = 11.sp) }
            }
            if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp)
        }
        HoldMenu(menu, { menu = false }, listOf(
            HoldAction("Изменить…", action = edit),
            HoldAction("Отправить сейчас") { act { model.extras.runNow(profile, job.jobId) } },
            HoldAction("Отменить") { act { model.extras.cancel(profile, job.jobId) } },
        ))
    }
    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 16.dp))
}

/** iOS `AutopilotHistoryView`: what the autopilot did, newest first, paged by time. */
@Composable internal fun AutopilotHistoryScreen(model: ZedLinkViewModel, scope: AutopilotHistoryScope) {
    val state = model.state
    val jobs = rememberCoroutineScope()
    val profiles = GatewayExtrasStore.gateways(state.profiles, state.profile)
        .filter { scope.gatewayId == null || it.gatewayId.equals(scope.gatewayId, true) }
    var rows by remember(scope) { mutableStateOf<List<Pair<ConnectionProfile, AutopilotLogEntry>>>(emptyList()) }
    var complete by remember(scope) { mutableStateOf(false) }
    var loading by remember(scope) { mutableStateOf(false) }
    var issue by remember(scope) { mutableStateOf("") }
    suspend fun load(more: Boolean) {
        if (loading) return
        loading = true
        try {
            val before = if (more) rows.lastOrNull()?.second?.at else null
            var done = true
            val loaded = profiles.flatMap { profile ->
                runCatching { model.extras.history(profile, scope.targetId, scope.threadId, before) }
                    .onFailure { issue = AutopilotText.failure(it) }
                    .getOrNull()?.let { (entries, last) -> if (!last) done = false; entries.map { profile to it } }.orEmpty()
            }.sortedByDescending { it.second.at }
            rows = (if (more) rows else emptyList()) + loaded
            complete = done
        } finally { loading = false }
    }
    LaunchedEffect(scope) { load(false) }
    val stopPercent = profiles.firstNotNullOfOrNull { model.extras.autopilotStatus(it.gatewayId)?.settings?.stopPercent } ?: 98
    Column(Modifier.fillMaxSize()) {
        ScreenBar("История автопилота", onBack = { model.navigator.pop() })
        if (issue.isNotEmpty()) Notice(issue)
        LazyColumn(Modifier.fillMaxSize()) {
            if (rows.isEmpty() && !loading) item("empty") { MutedNote("Автопилот пока ничего не делал.", modifier = Modifier.padding(16.dp)) }
            items(rows, key = { it.first.gatewayId + "/" + it.second.id }) { (profile, entry) ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(entry.icon, null, tint = Muted, modifier = Modifier.size(14.dp))
                        Text(entry.actionLabel, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Text(ExtrasFormat.time(entry.at), color = Muted, fontSize = 11.sp)
                    }
                    if (scope.threadId == null && entry.threadId != null) Text(model.summary.title(profile.gatewayId, entry.targetId, entry.threadId),
                        color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(entry.note(stopPercent), fontSize = 12.sp)
                }
                HorizontalDivider(color = Line, modifier = Modifier.padding(start = 16.dp))
            }
            if (loading) item("loading") { LoadingRow("Загружаю…") }
            else if (!complete && rows.isNotEmpty()) item("more") {
                TextButton(onClick = { jobs.launch { load(true) } }, modifier = Modifier.fillMaxWidth()) { Text("Раньше") }
            }
        }
    }
}

/** iOS `AutopilotSettingsView`: the autopilot settings of one gateway (`autopilot.settings`). */
@Composable internal fun AutopilotSettingsScreen(model: ZedLinkViewModel) {
    val gateways = autopilotGateways(model)
    var selected by remember { mutableStateOf(gateways.firstOrNull { it.first.gatewayId.equals(model.state.profile?.gatewayId, true) }?.first ?: gateways.firstOrNull()?.first) }
    val profile = selected
    val original = profile?.let { model.extras.autopilotStatus(it.gatewayId)?.settings }
    var draft by remember(profile?.gatewayId, original) { mutableStateOf(original) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Настройки автопилота", onBack = { model.navigator.pop() }) {
            TextButton(enabled = !busy && profile != null && original != null && draft != null && draft != original, onClick = {
                busy = true; issue = ""
                scope.launch {
                    try { draft = model.extras.updateSettings(profile!!, draft!!, original!!) } catch (error: Exception) { issue = AutopilotText.failure(error) }
                    finally { busy = false }
                }
            }) { Text("Сохранить") }
        }
        val settings = draft
        if (profile == null || settings == null) { MutedNote("Нет gateway с автопилотом.", modifier = Modifier.padding(16.dp)); return@Column }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (gateways.size > 1) SegmentedChoice(gateways.map { it.first to it.first.name }, profile) { selected = it }
            if (issue.isNotEmpty()) Text(issue, color = Danger, fontSize = 12.sp)
            fun set(next: AutopilotSettings) { draft = next }
            if (settings.hasEnabled) SwitchRow("Автопилот включён", settings.enabled) { set(settings.copy(enabled = it)) }
            SectionCaption("Продолжение")
            OutlinedTextField(settings.continueText, { set(settings.copy(continueText = it)) }, label = { Text("Текст продолжения") }, modifier = Modifier.fillMaxWidth())
            StepperRow("В день на тред: ${settings.dailyLimit}", settings.dailyLimit, 0..50, onChange = { set(settings.copy(dailyLimit = it)) })
            StepperRow("Ждать сброса при ${settings.holdPercent} %", settings.holdPercent, 50..100, onChange = { set(settings.copy(holdPercent = it)) })
            if (settings.hasStopPercent) StepperRow("Остановить ход при ${settings.stopPercent} %", settings.stopPercent, 50..100, onChange = { set(settings.copy(stopPercent = it)) })
            if (settings.hasUserTurnsBypassLimits) SwitchRow("Мои ходы не останавливать", settings.userTurnsBypassLimits) { set(settings.copy(userTurnsBypassLimits = it)) }
            StepperRow("Мин. до сброса: ${settings.holdMinResetMinutes}", settings.holdMinResetMinutes, 0..600, 15, onChange = { set(settings.copy(holdMinResetMinutes = it)) })
            StepperRow("Зависший ход, мин: ${settings.stallMinutes}", settings.stallMinutes, 0..240, 5, onChange = { set(settings.copy(stallMinutes = it)) })
            if (settings.hasCompactEnabled) {
                SectionCaption("Контекст при остановке по лимиту")
                SwitchRow("Сжатие и новый тред при лимите", settings.compactEnabled) { set(settings.copy(compactEnabled = it)) }
                if (settings.compactEnabled && settings.hasCompactPercent) {
                    StepperRow("Если контекст больше ${settings.compactPercent} %", settings.compactPercent, 5..95, 5, onChange = { set(settings.copy(compactPercent = it)) })
                }
                Text("Пауза между ходами: тред сжимается. Обрыв посреди работы: переписка сохраняется в .zlink/ctx, а работа продолжается в новом треде.", fontSize = 12.sp)
            }
            SectionCaption("Zed")
            SwitchRow("Запускать Zed, если закрыт", settings.allowZedStart) { set(settings.copy(allowZedStart = it)) }
            SwitchRow("Перезапускать зависший Zed", settings.allowZedRestart) { set(settings.copy(allowZedRestart = it)) }
            TextButton(onClick = { set(settings.resetToDefaults()) }) { Text("Сбросить к значениям по умолчанию") }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked, onChange)
    }
}
