package dev.zedlink.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.Instant

/** One usage bar of a subscription window (iOS `LimitBar`). */
@Composable private fun LimitBar(window: LimitWindow, height: Dp = 6.dp, modifier: Modifier = Modifier) {
    val tint = when {
        window.status == "rejected" || window.usedPercent >= 95 -> Danger
        window.status == "allowed_warning" || window.usedPercent >= 80 -> Warning
        else -> Green
    }
    PercentBar(window.usedPercent, tint, height, modifier)
}

/** A 0…100 capsule bar; a non-zero value is at least as wide as it is high. */
@Composable private fun PercentBar(percent: Double?, tint: Color, height: Dp, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth().height(height).clip(CircleShape).background(Line)) {
        if (percent != null) {
            val width = (maxWidth * (percent.coerceIn(0.0, 100.0) / 100).toFloat()).coerceAtLeast(if (percent > 0) height else 0.dp)
            Box(Modifier.width(width).fillMaxHeight().clip(CircleShape).background(tint))
        }
    }
}

/** The limits card of Сводка: one line per agent with a bar for each window (iOS `LimitsCard`). */
@Composable internal fun LimitsCard(limits: List<GatewayLimits>, modifier: Modifier = Modifier) {
    val showsConnection = limits.count { it.agents.isNotEmpty() } > 1
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Surface).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Default.Speed, null, tint = Ink, modifier = Modifier.size(16.dp))
            Text("Лимиты", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ink)
        }
        limits.forEach { gateway ->
            gateway.agents.forEach { agent ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (showsConnection) "${agent.label} · ${gateway.connectionName}" else agent.label, fontSize = 12.sp,
                            fontWeight = FontWeight.Medium, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        agent.tightest?.let { tightest ->
                            val parts = mutableListOf(ExtrasFormat.percent(tightest.usedPercent))
                            if (tightest.resetsAt != null && !tightest.reset) parts += ExtrasFormat.reset(tightest.resetsAt)
                            Text(parts.joinToString(" · "), fontSize = 11.sp, color = Muted, maxLines = 1)
                        }
                    }
                    if (agent.windows.isEmpty()) Text("Нет данных", fontSize = 11.sp, color = Muted)
                    else Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        agent.windows.forEach { window ->
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                LimitBar(window)
                                Text(window.label, fontSize = 11.sp, color = Muted, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** "3 мин назад" for the observation time (iOS `.relative(presentation: .named)`). */
private fun relative(at: Instant, now: Instant = Instant.now()): String {
    val seconds = Duration.between(at, now).seconds
    return if (seconds < 0) "через ${ExtrasFormat.ago(now, at).removeSuffix(" назад")}" else ExtrasFormat.ago(at, now)
}

/** Every window of every agent, with when it was observed and where the value came from (iOS `LimitsView`). */
@Composable internal fun LimitsScreen(model: ZedLinkViewModel) {
    val extras = model.extras
    suspend fun refresh() = extras.refreshLimits(model.state.profiles, model.state.profile)
    LaunchedEffect(Unit) { refresh() }
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Лимиты", onBack = { model.navigator.pop() })
        Refreshable({ refresh() }) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                if (extras.limits.all { it.agents.isEmpty() }) item {
                    MutedNote(if (extras.limitsRefreshing) "Загружаю лимиты…" else
                        "Данных о лимитах пока нет. Claude сообщает их во время хода агента, Codex — в своём журнале сессий.")
                }
                items(extras.limitsIssues.keys.sorted()) { name ->
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.WifiOff, null, tint = Warning, modifier = Modifier.size(14.dp))
                        Text("$name: ${extras.limitsIssues[name].orEmpty()} · показаны последние данные", color = Warning, fontSize = 12.sp)
                    }
                }
                extras.limits.forEach { gateway ->
                    gateway.agents.forEach { agent ->
                        item(key = gateway.id + "/" + agent.agent) {
                            SectionCaption(if (extras.limits.size > 1) "${agent.label} · ${gateway.connectionName}" else agent.label)
                            Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Surface)
                                .padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                agent.windows.forEach { window -> WindowRow(window) }
                                if (agent.windows.isEmpty()) Text("Окна лимитов не сообщались.", fontSize = 13.sp, color = Muted)
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    val observedAt = agent.observedAt
                                    Text(if (observedAt != null) "Замер: ${ExtrasFormat.time(observedAt)} (${relative(observedAt)})" else "Время замера неизвестно",
                                        fontSize = 12.sp, color = Muted)
                                    Text("Источник: ${agent.sourceLabel}", fontSize = 12.sp, color = Muted)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun WindowRow(window: LimitWindow) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row {
            Text(window.label, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(ExtrasFormat.percent(window.usedPercent), fontSize = 14.sp)
        }
        LimitBar(window, height = 8.dp)
        val parts = mutableListOf<String>()
        if (window.reset) parts += "окно сброшено, ждём новый замер"
        else window.resetsAt?.let { parts += ExtrasFormat.reset(it) }
        window.statusLabel?.let { parts += "· $it" }
        if (parts.isNotEmpty()) Text(parts.joinToString(" "), fontSize = 12.sp, color = Muted)
    }
}
