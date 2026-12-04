package dev.zedlink.app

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
import org.json.JSONObject

/** A loaded value, the reason it failed, or neither while loading. */
private data class Loaded<T>(val value: T? = null, val issue: String? = null)

@Composable private fun TokenLine(label: String, tokens: TokenCounts, extra: String? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("вход ${TokenFormat.short(tokens.input)} · выход ${TokenFormat.short(tokens.output)} · кэш ${TokenFormat.short(tokens.cacheRead + tokens.cacheWrite)}",
                color = Muted, fontSize = 11.sp)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(TokenFormat.short(tokens.total), fontWeight = FontWeight.SemiBold)
            extra?.let { Text(it, color = Muted, fontSize = 11.sp) }
        }
    }
}

/** iOS `StatisticsView`: tokens by agent, by day and by thread for each saved gateway (`stats.usage`). */
@Composable internal fun StatisticsScreen(model: ZedLinkViewModel) {
    val state = model.state
    val profiles = GatewayExtrasStore.gateways(state.profiles, state.profile)
    var selected by remember { mutableStateOf(profiles.firstOrNull { it.gatewayId.equals(state.profile?.gatewayId, true) } ?: profiles.firstOrNull()) }
    var days by remember { mutableStateOf(7) }
    var loaded by remember { mutableStateOf(Loaded<UsageStats>()) }
    val profile = selected
    LaunchedEffect(profile?.gatewayId, days) {
        loaded = Loaded()
        if (profile == null) return@LaunchedEffect
        loaded = try { Loaded(model.extras.usageStats(profile, days)) } catch (error: Exception) { Loaded(issue = AutopilotText.failure(error)) }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Статистика", onBack = { model.navigator.pop() }) {
            if (profile != null) TextButton(onClick = { model.navigator.push(Route.ModelUsage(profile.gatewayId)) }) { Text("Модели") }
        }
        if (profiles.size > 1 && profile != null) SegmentedChoice(profiles.map { it to it.name }, profile) { selected = it }
        SegmentedChoice(listOf(1 to "Сутки", 7 to "7 дней", 30 to "30 дней"), days) { days = it }
        val stats = loaded.value
        LazyColumn(Modifier.fillMaxSize()) {
            when {
                profile == null -> item { MutedNote("Нет сохранённых подключений.", modifier = Modifier.padding(16.dp)) }
                loaded.issue != null -> item { MutedNote(loaded.issue!!, Warning, Modifier.padding(16.dp)) }
                stats == null -> item { LoadingRow("Считаю токены…") }
                else -> {
                    item { SectionCaption("По агентам") }
                    if (stats.agents.isEmpty()) item { MutedNote("За этот период ходов не было.", modifier = Modifier.padding(horizontal = 16.dp)) }
                    items(stats.agents) { agent ->
                        val (tokens, turns) = stats.totals(agent)
                        TokenLine(agent, tokens, "ходов $turns")
                    }
                    val byDay = stats.days.groupBy { it.day }.toSortedMap(compareByDescending { it })
                    if (days > 1 && byDay.isNotEmpty()) {
                        item { SectionCaption("По дням") }
                        items(byDay.entries.toList(), key = { "day:" + it.key }) { (day, rows) ->
                            TokenLine(day.toString(), rows.fold(TokenCounts()) { sum, row -> sum + row.tokens }, "ходов ${rows.sumOf { it.turns }}")
                        }
                    }
                    if (stats.threads.isNotEmpty()) {
                        item { SectionCaption("Треды") }
                        items(stats.threads.sortedByDescending { it.tokens.total }.take(30), key = { "thread:" + it.targetId + "/" + it.threadId }) { row ->
                            TokenLine(model.summary.title(profile.gatewayId, row.targetId, row.threadId), row.tokens, "ходов ${row.turns}")
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** iOS `ModelUsageView`: requests and tokens by model or by project (`stats.models`). */
@Composable internal fun ModelUsageScreen(model: ZedLinkViewModel, gatewayId: String) {
    val profile = GatewayExtrasStore.route(gatewayId, model.state.profiles, model.state.profile)
    var days by remember { mutableStateOf(7) }
    var dimension by remember { mutableStateOf(ModelUsageDimension.MODEL) }
    var loaded by remember { mutableStateOf(Loaded<ModelUsageReport>()) }
    var expanded by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(profile?.gatewayId, days) {
        loaded = Loaded()
        if (profile == null) return@LaunchedEffect
        loaded = try { Loaded(model.extras.modelUsage(profile, JSONObject().put("days", days))) } catch (error: Exception) { Loaded(issue = AutopilotText.failure(error)) }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Модели и проекты", onBack = { model.navigator.pop() })
        SegmentedChoice(listOf(1 to "Сутки", 7 to "7 дней", 30 to "30 дней"), days) { days = it }
        SegmentedChoice(ModelUsageDimension.entries.map { it to it.label }, dimension) { dimension = it; expanded = null }
        val report = loaded.value
        LazyColumn(Modifier.fillMaxSize()) {
            when {
                profile == null -> item { MutedNote("Это подключение не сохранено на телефоне.", modifier = Modifier.padding(16.dp)) }
                loaded.issue != null -> item { MutedNote(loaded.issue!!, Warning, Modifier.padding(16.dp)) }
                report == null -> item { LoadingRow("Считаю…") }
                else -> {
                    item { TokenLine("Всего", report.total.tokens, "запросов ${report.total.requests}") }
                    if (report.truncated) item { MutedNote("Показана часть истории: gateway ограничил объём.", modifier = Modifier.padding(horizontal = 16.dp)) }
                    report.groups(dimension).forEach { group ->
                        item("group:" + group.id) {
                            Column(Modifier.fillMaxWidth().tapAndHold(onLongClick = null) { expanded = if (expanded == group.id) null else group.id }) {
                                TokenLine(group.name.ifEmpty { "—" }, group.tokens, "запросов ${group.requests}")
                            }
                        }
                        if (expanded == group.id) items(group.parts, key = { "part:" + group.id + "/" + it.id }) { part ->
                            Box(Modifier.padding(start = 16.dp)) { TokenLine(part.name.ifEmpty { "—" }, part.tokens, "запросов ${part.requests}") }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** iOS `ThreadStatsView` ("Статистика треда"), opened from «Параметры треда». */
@Composable internal fun ThreadTokensScreen(model: ZedLinkViewModel, gatewayId: String, targetId: String, threadId: String, title: String) {
    val profile = GatewayExtrasStore.route(gatewayId, model.state.profiles, model.state.profile)
    var loaded by remember { mutableStateOf(Loaded<ThreadTokenStats>()) }
    LaunchedEffect(gatewayId, targetId, threadId) {
        if (profile == null) { loaded = Loaded(issue = "Это подключение не сохранено на телефоне."); return@LaunchedEffect }
        loaded = try { Loaded(model.extras.threadStats(profile, targetId, threadId)) } catch (error: Exception) { Loaded(issue = AutopilotText.failure(error)) }
    }
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Статистика треда", onBack = { model.navigator.pop() })
        Text(title, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        val stats = loaded.value
        when {
            loaded.issue != null -> MutedNote(loaded.issue!!, Warning, Modifier.padding(16.dp))
            stats == null -> LoadingRow("Считаю токены…")
            else -> {
                TokenLine("Всего", stats.tokens, "ходов ${stats.turns}")
                ValueRow("Вход", TokenFormat.short(stats.tokens.input))
                ValueRow("Выход", TokenFormat.short(stats.tokens.output))
                ValueRow("Чтение кэша", TokenFormat.short(stats.tokens.cacheRead))
                ValueRow("Запись кэша", TokenFormat.short(stats.tokens.cacheWrite))
                if (stats.tokens.thought > 0) ValueRow("Размышления", TokenFormat.short(stats.tokens.thought))
                stats.compactions?.let { ValueRow("Сжатий контекста", it.toString()) }
            }
        }
    }
}
