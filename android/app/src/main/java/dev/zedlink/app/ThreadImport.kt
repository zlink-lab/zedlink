package dev.zedlink.app

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** One agent on one host, a row of Zed's "Import External Agent Threads" window. */
data class ImportAgent(
    val hostId: String,
    val agentId: String,
    val name: String,
    val status: String,
    val importable: Int,
    val total: Int,
    val error: String?,
) {
    val key: String get() = hostId + "\n" + agentId
    val selectable: Boolean get() = status == "ready" && importable > 0
    val caption: String
        get() = when (status) {
            "loading" -> "загружаю список…"
            "unsupported" -> "не умеет отдавать список сессий"
            "error" -> error ?: "не удалось получить список"
            else -> when {
                total == 0 -> "тредов нет"
                importable == 0 -> "всё уже импортировано · $total"
                else -> "новых: $importable из $total"
            }
        }
}

data class ImportHost(val id: String, val label: String, val agents: List<ImportAgent>)

/** `import.scan`: what every agent on the open hosts has to import. */
data class ImportScan(
    val id: String,
    val loading: Boolean,
    val hosts: List<ImportHost>,
    val closedHosts: List<String>,
    val otherChannels: List<String>,
) {
    /** Checked rows are every selectable one the user did not uncheck, as in Zed. */
    fun selected(unchecked: Set<String>): List<ImportAgent> =
        hosts.flatMap { it.agents }.filter { it.selectable && it.key !in unchecked }

    companion object {
        fun decode(result: JSONObject): ImportScan? {
            val id = (result.opt("scan_id") as? String)?.takeIf(String::isNotEmpty) ?: return null
            val hosts = result.optJSONArray("hosts").objectList().mapNotNull { row ->
                val hostId = (row.opt("host_id") as? String) ?: return@mapNotNull null
                val agents = row.optJSONArray("agents").objectList().mapNotNull agents@{ agent ->
                    val agentId = (agent.opt("agent_id") as? String) ?: return@agents null
                    ImportAgent(hostId, agentId, (agent.opt("name") as? String) ?: agentId,
                        agent.optString("status"), agent.optInt("importable"), agent.optInt("total"),
                        (agent.opt("error") as? String)?.takeIf(String::isNotEmpty))
                }
                ImportHost(hostId, (row.opt("label") as? String) ?: hostId, agents)
            }
            val channels = result.optJSONArray("other_channels")
            return ImportScan(id, result.optString("state") == "loading", hosts,
                result.optJSONArray("closed_hosts").objectList().mapNotNull { it.opt("label") as? String },
                (0 until (channels?.length() ?: 0)).mapNotNull { channels?.opt(it) as? String })
        }
    }
}

/** A saved thread of Zed's thread history (`history.list`). */
data class HistoryThread(
    val id: String,
    val title: String,
    val agentName: String,
    val hostId: String,
    val hostLabel: String,
    val paths: List<String>,
    val updatedAt: String,
    val archived: Boolean,
    /** The project folder is gone from the computer, so the agent cannot resume there. */
    val folderMissing: Boolean,
) {
    companion object {
        fun decode(row: JSONObject): HistoryThread? {
            val id = (row.opt("thread_id") as? String)?.takeIf(String::isNotEmpty) ?: return null
            val paths = row.optJSONArray("paths")
            return HistoryThread(id, (row.opt("title") as? String)?.takeIf(String::isNotBlank) ?: "Без названия",
                (row.opt("agent_name") as? String) ?: "Agent", (row.opt("host_id") as? String) ?: "local",
                (row.opt("host_label") as? String) ?: "",
                (0 until (paths?.length() ?: 0)).mapNotNull { paths?.opt(it) as? String },
                (row.opt("updated_at") as? String) ?: "", row.opt("archived") as? Boolean ?: false,
                row.opt("folder_missing") as? Boolean ?: false)
        }
    }
}

private fun ZedLinkViewModel.instanceParams(vararg extra: Pair<String, Any?>): JSONObject =
    jsonParams("instance_id" to (state.instanceId ?: ""), "epoch" to (state.epoch ?: ""), *extra)

private suspend fun ZedLinkViewModel.importRpc(method: String, params: JSONObject): JSONObject =
    (rpcClient ?: throw GatewayException("Нет подключения к серверу.")).rpc(method, params)

/**
 * Zed's "Import External Agent Threads" for the connected server, or for one of its projects.
 * The desktop does the listing and saving; imported threads land in its thread history.
 */
@Composable internal fun ImportThreadsScreen(model: ZedLinkViewModel, projectId: String?, projectName: String?) {
    val state = model.state
    val scope = rememberCoroutineScope()
    var scan by remember { mutableStateOf<ImportScan?>(null) }
    var unchecked by remember { mutableStateOf(emptySet<String>()) }
    var otherChannels by remember { mutableStateOf(true) }
    var issue by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var imported by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val supported = "import.scan" in state.capabilities

    LaunchedEffect(state.instanceId, state.epoch, projectId, attempt) {
        if (!state.live || !supported) return@LaunchedEffect
        issue = ""; scan = null
        try {
            var current = ImportScan.decode(model.importRpc("import.scan", model.instanceParams("project_id" to projectId)))
                ?: throw GatewayException("Gateway returned an invalid response.")
            scan = current
            while (current.loading) {
                delay(1_500)
                current = ImportScan.decode(model.importRpc("import.scan",
                    model.instanceParams("project_id" to projectId, "scan_id" to current.id)))
                    ?: throw GatewayException("Gateway returned an invalid response.")
                scan = current
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { issue = failureText(error) }
    }

    val current = scan
    val selected = current?.selected(unchecked).orEmpty()
    val channels = otherChannels && current?.otherChannels?.isNotEmpty() == true

    Column(Modifier.fillMaxSize()) {
        ScreenBar("Импорт тредов", onBack = { model.navigator.pop() }) {
            TextButton(onClick = { imported = null; attempt++ }, enabled = state.live && supported && !importing) { Text("Обновить") }
        }
        MutedNote(if (projectName != null) "Проект $projectName. Треды агентов, в том числе запущенные вне Zed, появятся в истории тредов."
            else "Треды Claude, Codex и других агентов, в том числе запущенные вне Zed, появятся в истории тредов.")
        if (!supported) { MutedNote("Эта версия Zed ещё не умеет импортировать с телефона. Обновите Zed и шлюз."); return@Column }
        if (!state.live) { MutedNote("Нет подключения к серверу."); return@Column }
        if (issue.isNotBlank()) Notice(issue)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (current == null && issue.isBlank()) item("wait") { LoadingRow("Спрашиваю агентов…") }
            current?.hosts?.forEach { host ->
                item("host:" + host.id) { SectionCaption(host.label) }
                if (host.agents.isEmpty()) item("none:" + host.id) { MutedNote("Внешних агентов нет.") }
                items(host.agents, key = { it.key }) { agent ->
                    ImportRow(agent.name, agent.caption, checked = agent.selectable && agent.key !in unchecked,
                        enabled = agent.selectable && !importing, busy = agent.status == "loading", failed = agent.status == "error") {
                        unchecked = if (agent.key in unchecked) unchecked - agent.key else unchecked + agent.key
                    }
                }
            }
            if (current != null && current.otherChannels.isNotEmpty()) item("channels") {
                SectionCaption("Другие версии Zed")
                ImportRow(current.otherChannels.joinToString(", "), "треды из их истории", otherChannels, !importing) {
                    otherChannels = !otherChannels
                }
            }
            if (current != null && current.closedHosts.isNotEmpty()) item("closed") {
                SectionCaption("Не открыты")
                MutedNote(current.closedHosts.joinToString(", ") + ": откройте проект на этом сервере, чтобы импортировать его треды.")
            }
        }
        imported?.let {
            MutedNote(if (it == 0) "Новых тредов не нашлось." else "Импортировано тредов: $it.", color = Green)
        }
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { model.navigator.push(Route.ThreadHistory(projectId, projectName)) },
                modifier = Modifier.weight(1f)) { Text("История") }
            Button(modifier = Modifier.weight(1f), enabled = !importing && current != null && (selected.isNotEmpty() || channels), onClick = {
                val scanned = current ?: return@Button
                importing = true; issue = ""
                scope.launch {
                    try {
                        val agents = JSONArray()
                        selected.forEach { agents.put(JSONObject().put("host_id", it.hostId).put("agent_id", it.agentId)) }
                        val result = model.importRpc("import.run", model.instanceParams(
                            "scan_id" to scanned.id, "agents" to agents, "other_channels" to channels))
                        imported = result.optInt("imported")
                        // The counts are computed against what is saved now.
                        scan = ImportScan.decode(model.importRpc("import.scan",
                            model.instanceParams("project_id" to projectId, "scan_id" to scanned.id))) ?: scanned
                        otherChannels = false
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { issue = failureText(error) }
                    finally { importing = false }
                }
            }) {
                val count = selected.sumOf { it.importable }
                Text(if (importing) "Импортирую…" else if (count > 0) "Импортировать ($count)" else "Импортировать")
            }
        }
    }
}

@Composable private fun ImportRow(
    name: String, caption: String, checked: Boolean, enabled: Boolean,
    busy: Boolean = false, failed: Boolean = false, toggle: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = toggle).heightIn(min = 56.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Ink)
        else Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(name, color = if (enabled) Ink else Muted)
            Text(caption, color = if (failed) Danger else Muted, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Zed's thread history of the connected server: every saved thread, imported ones included. */
@Composable internal fun ThreadHistoryScreen(model: ZedLinkViewModel, projectId: String?, projectName: String?) {
    val state = model.state
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var threads by remember { mutableStateOf<List<HistoryThread>>(emptyList()) }
    var total by remember { mutableIntStateOf(0) }
    var next by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(true) }
    var issue by remember { mutableStateOf("") }
    val supported = "history.list" in state.capabilities

    suspend fun load(offset: Int) {
        loading = true
        try {
            val result = model.importRpc("history.list", model.instanceParams(
                "project_id" to projectId, "query" to query.trim().takeIf(String::isNotEmpty), "offset" to offset))
            val page = result.optJSONArray("threads").objectList().mapNotNull(HistoryThread::decode)
            threads = if (offset == 0) page else (threads + page).distinctBy { it.id }
            total = result.optInt("total")
            next = (result.opt("next_offset") as? Number)?.toInt()
            issue = ""
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { issue = failureText(error) }
        loading = false
    }

    LaunchedEffect(state.instanceId, state.epoch, projectId, query) {
        if (!state.live || !supported) { loading = false; return@LaunchedEffect }
        if (query.isNotEmpty()) delay(400)
        load(0)
    }

    Column(Modifier.fillMaxSize()) {
        ScreenBar("История тредов", onBack = { model.navigator.pop() }) {
            if ("import.scan" in state.capabilities) TextButton(onClick = { model.navigator.push(Route.ImportThreads(projectId, projectName)) }) {
                Text("Импорт")
            }
        }
        if (!supported) { MutedNote("Эта версия Zed ещё не отдаёт историю тредов. Обновите Zed и шлюз."); return@Column }
        OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Поиск по названию и папке") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
        MutedNote((projectName?.let { "$it · " } ?: "") + "тредов: $total")
        if (issue.isNotBlank()) Notice(issue)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(threads, key = { it.id }) { thread ->
                Column(Modifier.fillMaxWidth().clickable {
                    val profile = state.profile ?: return@clickable
                    scope.launch {
                        model.workspaces.openThread(profile.gatewayId, state.targetId, thread.id, thread.hostId, null,
                            state.profiles, MainTab.SESSIONS)
                    }
                }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(thread.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(thread.agentName, thread.hostLabel.takeIf { thread.hostId != "local" },
                        thread.paths.joinToString(", ") { HostPath.lastComponent(it) },
                        WorkspaceHistoryThread.date(thread.updatedAt)?.let { DateUtils.getRelativeTimeSpanString(it.toEpochMilli()).toString() })
                        .joinToString(" · "), color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (thread.folderMissing) Text("папка проекта удалена", color = Muted, fontSize = 11.sp)
                }
                HorizontalDivider(color = Line)
            }
            if (loading) item("loading") { LoadingRow("Загружаю…") }
            else if (threads.isEmpty() && issue.isBlank()) item("empty") {
                MutedNote(if (query.isBlank()) "История пуста. Импортируйте треды агентов." else "Ничего не найдено.")
            }
            next?.let { offset ->
                if (!loading) item("more") { TextButton(onClick = { scope.launch { load(offset) } }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Показать ещё") } }
            }
        }
    }
}

/**
 * `thread.reload`: Zed reads the session again from its agent. A thread driven in a terminal does
 * not stream here, so this is how its newer messages appear.
 */
internal suspend fun ZedLinkViewModel.reloadFromAgent(id: String) = ServerActivity.around("Перечитываю сессию…") {
    val profile = state.profile?.id
    val target = state.targetId
    val epoch = state.epoch
    fun sameConnection() = state.profile?.id == profile && state.targetId == target && state.epoch == epoch
    try {
        importRpc("thread.reload", instanceParams("thread_id" to id))
        for (attempt in 0 until 60) {
            delay(1_500)
            if (!sameConnection()) return@around
            reloadThreads()
            if (state.threads.any { it.id == id }) break
        }
        if (!sameConnection() || state.selectedThreadId != id) return@around
        // A reloaded thread restarts its event sequence; the old page must not block it.
        mutate { it.copy(snapshot = null) }
        reloadSnapshot(id)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (error: Exception) {
        if (!sameConnection()) return@around
        reportIssue(if ((error as? GatewayException)?.code == "THREAD_BUSY") "Тред сейчас занят: дождитесь конца ответа и очереди."
            else failureText(error))
    }
}
