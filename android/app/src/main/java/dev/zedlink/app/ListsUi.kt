package dev.zedlink.app

import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

// Shared pieces of the list screens (Сводка, Sessions, Workspaces, Автопилот, Settings).

/** iOS `ZLTheme.danger`. */
internal val Danger: Color @Composable get() = MaterialTheme.colorScheme.error

/** A navigation bar of a pushed or root screen: back arrow, title, trailing actions. */
@Composable internal fun ScreenBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад", tint = Ink) }
        else Spacer(Modifier.width(12.dp))
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        actions()
    }
    HorizontalDivider(color = Line, thickness = 1.dp)
}

/** A small upper-case caption above a group of rows (iOS `SectionLabel`). */
@Composable internal fun SectionCaption(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), color = Muted, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
        fontSize = 10.sp, letterSpacing = 1.1.sp, modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 6.dp))
}

/** A caption that folds its section (iOS `CollapsibleHeader`). */
@Composable internal fun FoldHeader(title: String, expanded: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = toggle).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title.uppercase(), color = Muted, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
            fontSize = 10.sp, letterSpacing = 1.1.sp, modifier = Modifier.weight(1f))
        Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, if (expanded) "свернуть" else "развернуть",
            tint = Muted, modifier = Modifier.size(18.dp))
    }
}

/** Badge hues of projects (slot from `ProjectTint`); the same order as iOS `ProjectBadge.hues`. */
private val projectHues = listOf(Color(0xFF2BB3A3), Color(0xFF8E6CF0), Color(0xFFF08A3C), Color(0xFFE05A9A),
    Color(0xFF5DB85C), Color(0xFF3D8BF2), Color(0xFFD9A62E), Color(0xFFE0605A))

internal fun projectHue(project: String): Color = projectHues[ProjectTint.slot(project, projectHues.size)]

/** A project name as a coloured capsule, so a thread's project is found at a glance. */
@Composable internal fun ProjectBadge(project: String, modifier: Modifier = Modifier) {
    val hue = projectHue(project)
    Row(modifier.clip(RoundedCornerShape(6.dp)).background(hue.copy(alpha = 0.22f)).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(7.dp).background(hue, CircleShape))
        Text(project, color = Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Where a thread lives: its project as a coloured badge, then the host letter and name (iOS
 * `PlaceBadge`). `note` (a connection name) follows the host in muted text.
 */
@Composable internal fun PlaceLabel(host: String?, workspace: String?, note: String? = null, onProject: (() -> Unit)? = null) {
    if (host == null && workspace.isNullOrEmpty() && note == null) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        // With `onProject`, the badge takes the tap (the Summary list filters by it); the rest of the row opens.
        if (!workspace.isNullOrEmpty()) ProjectBadge(workspace, Modifier.weight(1f, fill = false)
            .then(if (onProject != null) Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onProject) else Modifier))
        if (host != null) {
            val letter = host.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
            Box(Modifier.size(16.dp).clip(RoundedCornerShape(4.dp)).background(Muted), contentAlignment = Alignment.Center) {
                Text(letter, color = Black, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            }
        }
        val rest = listOfNotNull(host, note).joinToString(" · ")
        if (rest.isNotEmpty()) Text(rest, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A project header of the "По проектам" layout: fold arrow, coloured dot, title, count. */
@Composable internal fun ProjectHeader(project: ProjectKey, count: Int, expanded: Boolean, newChat: (() -> Unit)? = null, toggle: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().tapAndHold(onLongClick = newChat?.let { { menu = true } }, onClick = toggle)
            .heightIn(min = 44.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight, if (expanded) "свернуть" else "развернуть",
                tint = Muted, modifier = Modifier.size(18.dp))
            Box(Modifier.size(10.dp).background(projectHue(project.name), CircleShape))
            Text(project.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(count.toString(), color = Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
        if (newChat != null) HoldMenu(menu, { menu = false }, listOf(HoldAction("Новый чат", action = newChat)))
    }
}

/** A capsule count ("99+" above 99). */
@Composable internal fun CountBadge(count: Int, selected: Boolean = false) {
    Box(Modifier.defaultMinSize(minWidth = 20.dp, minHeight = 20.dp).clip(CircleShape).background(if (selected) Black else Blue)
        .padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
        Text(if (count > 99) "99+" else count.toString(), color = if (selected) Ink else Black, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

/** A plain row with a muted note. */
@Composable internal fun MutedNote(text: String, color: Color = Muted, modifier: Modifier = Modifier) {
    Text(text, color = color, fontSize = 13.sp, modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
}

/** A label/value line of a details screen (iOS `LabeledContent`). */
@Composable internal fun ValueRow(label: String, value: String?) {
    if (value.isNullOrEmpty()) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.Top) {
        Text(label, fontSize = 14.sp, modifier = Modifier.padding(end = 12.dp))
        Spacer(Modifier.weight(1f))
        Text(value, color = Muted, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

/**
 * One choice out of a few, as a segmented control (iOS `.pickerStyle(.segmented)`). `icon` puts a
 * symbol before a label; its `description` is what TalkBack reads for that option.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun <T> SegmentedChoice(options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier,
                                             icon: (T) -> Pair<ImageVector, String>? = { null }, select: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        options.forEachIndexed { index, (value, label) ->
            SegmentedButton(selected = value == selected, onClick = { select(value) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                colors = SegmentedButtonDefaults.colors(activeContainerColor = Raised, activeContentColor = Ink, inactiveContainerColor = Black,
                    inactiveContentColor = Ink, activeBorderColor = Line, inactiveBorderColor = Line),
                icon = {}) {
                val symbol = icon(value)
                if (symbol == null) Text(label, fontSize = 12.sp, maxLines = 1)
                else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(symbol.first, symbol.second, modifier = Modifier.size(16.dp))
                    if (label.isNotEmpty()) Text(label, fontSize = 12.sp, maxLines = 1, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** Pull to refresh around a list; `refresh` suspends until done. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun Refreshable(refresh: suspend () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = {
        refreshing = true
        scope.launch { try { refresh() } finally { refreshing = false } }
    }, modifier = modifier.fillMaxSize(), content = content)
}

/** Tap and long press (iOS context menus are long presses here). */
@OptIn(ExperimentalFoundationApi::class)
internal fun Modifier.tapAndHold(enabled: Boolean = true, onLongClick: (() -> Unit)?, onClick: () -> Unit): Modifier =
    combinedClickable(enabled = enabled, onLongClick = onLongClick, onClick = onClick)

/** A menu entry of a long-press menu. */
internal data class HoldAction(val label: String, val enabled: Boolean = true, val action: () -> Unit)

/** The long-press menu anchored to a row. */
@Composable internal fun HoldMenu(expanded: Boolean, dismiss: () -> Unit, actions: List<HoldAction>) {
    DropdownMenu(expanded = expanded, onDismissRequest = dismiss) {
        actions.forEach { item ->
            DropdownMenuItem(text = { Text(item.label) }, enabled = item.enabled, onClick = { dismiss(); item.action() })
        }
    }
}

/** A spinner with a caption ("Загружаю…"). */
@Composable internal fun LoadingRow(text: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = Ink)
        Text(text, color = Muted, fontSize = 13.sp)
    }
}

/** Three dots fading in turn: the agent is working on the desktop. */
@Composable internal fun TypingDots(modifier: Modifier = Modifier) {
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "typing")
    val phase by pulse.animateFloat(0f, 3f, androidx.compose.animation.core.infiniteRepeatable(
        androidx.compose.animation.core.tween(1200, easing = androidx.compose.animation.core.LinearEasing)), label = "phase")
    Row(modifier.semantics(mergeDescendants = true) { contentDescription = "Агент работает" },
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { dot ->
            // Each dot is brightest when the phase passes it.
            val distance = minOf(kotlin.math.abs(phase - dot), 3f - kotlin.math.abs(phase - dot))
            Box(Modifier.size(7.dp).alpha(1f - 0.7f * distance.coerceAtMost(1f)).clip(CircleShape).background(Muted))
        }
    }
}
