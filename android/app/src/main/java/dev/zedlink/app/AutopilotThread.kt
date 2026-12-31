package dev.zedlink.app

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import java.time.Instant
import kotlin.math.abs

// The autopilot inside a thread (AutopilotViews.swift: AutopilotThreadStrip, AutopilotThreadNotes,
// ThreadContinueSheet; Views.swift autopilotNoteRow).

/** Whether the autopilot strip is shown under thread headers. A setting of this phone. */
object AutopilotStripVisibility {
    const val KEY = "zedlink.thread.autopilotStrip"
    private var loaded = false
    private var stored by mutableStateOf(true)

    private fun preferences(context: Context) = context.getSharedPreferences("zedlink-thread", 0)

    fun visible(context: Context): Boolean {
        if (!loaded) { stored = preferences(context).getBoolean(KEY, true); loaded = true }
        return stored
    }

    fun set(context: Context, value: Boolean) {
        stored = value; loaded = true
        preferences(context).edit().putBoolean(KEY, value).apply()
    }

    /** A swipe up or far enough to a side (in dp) dismisses the strip. */
    fun dismisses(dx: Float, dy: Float): Boolean = dy < -24 || abs(dx) > 80
}

internal val AutopilotLogEntry.icon: ImageVector get() = when (action) {
    "continued" -> Icons.Default.PlayCircle
    "warmed" -> Icons.Default.LocalFireDepartment
    "compacted" -> Icons.Default.Compress
    "context_saved" -> Icons.Default.Description
    "new_thread" -> Icons.Default.AddComment
    "deferred", "scheduled" -> Icons.Default.Schedule
    "skipped", "dropped" -> Icons.Default.FastForward
    "zed_started", "zed_restarted" -> Icons.Default.PowerSettingsNew
    "stopped", "hard_stop", "cancelled_turn", "stall_cancelled" -> Icons.Default.StopCircle
    "failed" -> Icons.Default.Warning
    else -> Icons.Default.Circle
}

/**
 * The autopilot strip under the thread header (§6.1): status, on/off, "Продолжить в…", "История"
 * and token statistics. Swiping it away hides it; "Параметры треда" has the same actions and
 * brings it back. Hidden on gateways without `autopilot.status`.
 */
@Composable
internal fun AutopilotThreadStrip(state: AppState, model: ZedLinkViewModel, threadId: String, threadTitle: String) {
    val context = LocalContext.current
    val profile = state.profile
    val targetId = state.targetId
    LaunchedEffect(profile?.gatewayId) {
        // The strip needs `autopilot.status`; Summary usually loaded it already.
        if (profile != null && model.extras.autopilotStatus(profile.gatewayId) == null) runCatching { model.extras.refreshAutopilot(profile) }
    }
    val status = profile?.let { model.extras.autopilotStatus(it.gatewayId) }
    if (!AutopilotStripVisibility.visible(context) || status == null || profile == null || targetId == null) return
    val summary = status.summary(targetId, threadId)
    val jobs = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var showingSchedule by remember { mutableStateOf(false) }
    var showingHistory by remember { mutableStateOf(false) }
    var showingStats by remember { mutableStateOf(false) }
    var drag by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val density = LocalDensity.current
    val shownX by animateFloatAsState(drag.x, label = "strip-x")
    val shownY by animateFloatAsState(drag.y, label = "strip-y")
    fun toggle(on: Boolean) {
        busy = true; issue = ""
        jobs.launch {
            try { model.extras.setAutoContinue(profile, targetId, threadId, on) } catch (error: Exception) { issue = AutopilotText.failure(error) }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxWidth()
        .graphicsLayer { translationX = shownX; translationY = shownY }
        .background(Surface)
        .pointerInput(Unit) {
            detectDragGestures(onDragEnd = {
                val dx = with(density) { drag.x.toDp().value }
                val dy = with(density) { drag.y.toDp().value }
                if (AutopilotStripVisibility.dismisses(dx, dy)) AutopilotStripVisibility.set(context, false)
                drag = androidx.compose.ui.geometry.Offset.Zero
            }, onDragCancel = { drag = androidx.compose.ui.geometry.Offset.Zero }) { change, amount ->
                change.consume()
                val next = drag + amount
                // Follow the finger along one axis; the strip cannot be pulled down.
                drag = if (abs(next.x) > abs(next.y)) androidx.compose.ui.geometry.Offset(next.x, 0f)
                    else androidx.compose.ui.geometry.Offset(0f, minOf(0f, next.y))
            }
        }
        .semantics { customActions = listOf(CustomAccessibilityAction("Скрыть полосу автопилота") { AutopilotStripVisibility.set(context, false); true }) }
        .padding(horizontal = 12.dp, vertical = 6.dp)
        .testTag("autopilot-strip"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (summary.active) Icons.Default.Bolt else Icons.Default.FlashOff, null,
                tint = if (summary.active) Green else Muted, modifier = Modifier.size(18.dp))
            Text(summary.statusText, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag("autopilot-strip-status"))
            if (busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            StripButton(if (summary.autoContinue) "Выключить" else "Включить", enabled = !busy, tag = "autopilot-strip-toggle") { toggle(!summary.autoContinue) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StripButton("Продолжить в…", tag = "autopilot-strip-schedule") { showingSchedule = true }
            StripButton("История", tag = "autopilot-strip-history") { showingHistory = true }
            StripButton("Токены", tag = "autopilot-strip-stats") { showingStats = true }
        }
        if (issue.isNotEmpty()) Text(issue, color = DangerRed, fontSize = 11.sp, maxLines = 3)
    }
    val thread = state.threads.firstOrNull { it.id == threadId }
    if (showingSchedule) ThreadContinueSheet(model.extras, profile, targetId, threadId, threadTitle, status.settings.continueText, thread?.agentName) { showingSchedule = false }
    if (showingHistory) ThreadAutopilotHistorySheet(model.extras, profile, targetId, threadId) { showingHistory = false }
    if (showingStats) ThreadStatsSheet(state, model, profile, targetId, threadId, threadTitle) { showingStats = false }
}

@Composable
private fun StripButton(label: String, enabled: Boolean = true, tag: String, action: () -> Unit) {
    OutlinedButton(onClick = action, enabled = enabled, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
        modifier = Modifier.heightIn(min = 30.dp).testTag(tag)) { Text(label, fontSize = 12.sp) }
}

/** "Продолжить в…" for one thread. */
@Composable
internal fun ThreadContinueSheet(extras: GatewayExtrasStore, profile: ConnectionProfile, targetId: String, threadId: String,
                                 threadTitle: String, defaultText: String, agent: String?, dismiss: () -> Unit) {
    ContinueAtSheet(threadTitle, defaultText, dismiss, fiveHourReset = { extras.fiveHourReset(profile, agent) },
        scheduleSeries = { date, series -> extras.scheduleSeriesFailure(profile, targetId, threadId, date, series) }) { date, text ->
        try {
            extras.schedule(profile, targetId, threadId, date, text)
            extras.loadThreadNotes(profile, targetId, threadId)
            null
        } catch (error: Exception) { AutopilotText.failure(error) }
    }
}

/** The thread's autopilot history (`autopilot.history`, newest first, paged by `before`). */
@Composable
internal fun ThreadAutopilotHistorySheet(extras: GatewayExtrasStore, profile: ConnectionProfile, targetId: String, threadId: String, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(listOf<AutopilotLogEntry>()) }
    var complete by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    fun load(more: Boolean) {
        if (loading) return
        loading = true; issue = ""
        scope.launch {
            try {
                val before = if (more) rows.minOfOrNull { it.at } else null
                val (entries, done) = extras.history(profile, targetId, threadId, before, 100)
                val known = if (more) rows.map { it.id }.toSet() else emptySet()
                rows = ((if (more) rows else emptyList()) + entries.filter { it.id !in known }).sortedByDescending { it.at }
                complete = done
            } catch (error: Exception) { issue = "${profile.name}: ${AutopilotText.failure(error)}" } finally { loading = false }
        }
    }
    LaunchedEffect(Unit) { load(false) }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Black) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { load(false) }, enabled = !loading) { Icon(Icons.Default.Refresh, "Обновить") }
                    Text("Автопилот в треде", modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                    TextButton(onClick = close) { Text("Закрыть") }
                }
                HorizontalDivider(color = Line)
                LazyColumn(Modifier.fillMaxSize()) {
                    if (rows.isEmpty()) item {
                        Text(if (loading) "Загружаю историю…" else issue.ifEmpty { "Автопилот ещё ничего не делал." }, color = Muted, modifier = Modifier.padding(16.dp))
                    } else if (issue.isNotEmpty()) item { Text(issue, color = Warning, fontSize = 12.sp, modifier = Modifier.padding(16.dp, 8.dp)) }
                    items(rows, key = { it.id }) { entry -> ThreadAutopilotLogLine(entry) }
                    if (rows.isNotEmpty() && !complete) item {
                        TextButton(onClick = { load(true) }, enabled = !loading, modifier = Modifier.padding(8.dp)) { Text(if (loading) "Загружаю…" else "Показать ещё") }
                    }
                }
            }
        }
    }
}

/** One log line inside a thread: action, time, reason and detail code. */
@Composable
private fun ThreadAutopilotLogLine(entry: AutopilotLogEntry) {
    val detail = listOfNotNull(ExtrasFormat.time(entry.at), entry.reason?.let(AutopilotText::reason), entry.detail).joinToString(" · ")
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(entry.icon, null, tint = if (entry.action == "failed") DangerRed else Muted, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(entry.actionLabel, fontSize = 13.sp, maxLines = 2)
            Text(detail, color = Muted, fontSize = 11.sp, maxLines = 2)
        }
    }
    HorizontalDivider(color = Line)
}

/**
 * Autopilot actions of this thread as small system notes (§6.4). They are never sent to the
 * agent. Transcript entries carry no time, so the notes of the last day follow the messages.
 */
@Composable
internal fun AutopilotThreadNotes(model: ZedLinkViewModel, snapshot: ThreadSnapshot) {
    val state = model.state
    val profile = state.profile ?: return
    val targetId = state.targetId ?: return
    val trigger = listOf(snapshot.status, snapshot.currentTurnId ?: -1, snapshot.totalEntries, model.autopilotNote.orEmpty())
    LaunchedEffect(snapshot.threadId, trigger) { runCatching { model.extras.loadThreadNotes(profile, targetId, snapshot.threadId) } }
    val stopPercent = model.extras.autopilotStatus(profile.gatewayId)?.settings?.stopPercent ?: 98
    val notes = threadNotes(model.extras.notes(profile.gatewayId, targetId, snapshot.threadId), Instant.now())
    if (notes.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        notes.forEach { entry ->
            Row(Modifier.fillMaxWidth().testTag("autopilot-note-" + entry.id), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(entry.icon, null, tint = Muted, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(4.dp))
                Text("${ExtrasFormat.time(entry.at)} · ${entry.note(stopPercent)}", color = Muted, fontSize = 11.sp, textAlign = TextAlign.Center)
            }
        }
    }
}

/** Up to three notes of the last day, oldest first (`notes` come newest first). */
internal fun threadNotes(notes: List<AutopilotLogEntry>, now: Instant): List<AutopilotLogEntry> {
    val since = now.minusSeconds(24 * 3600)
    return notes.filter { !it.at.isBefore(since) }.take(3).reversed()
}

/** The gateway's reply to a `/auto …` command (the command never reached the agent), or a queue note. */
@Composable
internal fun AutopilotNoteRow(note: String, dismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("autopilot-command-note"), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Default.Bolt, null, tint = Ink, modifier = Modifier.size(16.dp))
        Text(note, fontSize = 12.sp, color = Ink, modifier = Modifier.weight(1f))
        IconButton(onClick = dismiss, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Close, "Скрыть", modifier = Modifier.size(16.dp)) }
    }
}
