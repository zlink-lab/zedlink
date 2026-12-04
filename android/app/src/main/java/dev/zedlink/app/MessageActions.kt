package dev.zedlink.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AltRoute
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.time.Instant

/** The time under a message's sender: when a message was written, when an answer was last extended. */
object MessageTime {
    fun shown(time: NativeEntryTime, kind: EntryKind): Instant = if (kind == EntryKind.USER) time.at else time.updatedAt
}

/** Copies `text` and shows a check mark for a moment (`MessageActions.swift`). */
@Composable
fun CopyButton(text: String, label: String, title: String? = null) {
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copies by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    // Restarted by every tap, so the mark stays for the full time after the last one.
    LaunchedEffect(copies) {
        if (!copied) return@LaunchedEffect
        delay(1_500)
        copied = false
    }
    Row(Modifier.heightIn(min = 44.dp).widthIn(min = 44.dp)
        .clickable {
            clipboard.setText(AnnotatedString(text))
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            copied = true
            copies++
        }
        .semantics { contentDescription = if (copied) "Copied" else label }
        .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
        Icon(if (copied) Icons.Default.Check else Icons.Default.ContentCopy, null, Modifier.size(16.dp), tint = if (copied) Green else Muted)
        if (title != null) Text(title, color = Muted, fontSize = 12.sp)
    }
}

/**
 * Splits the task: a new session in the same workspace and with the same agent, with this answer
 * attached as `answer.md`. Nothing is sent until the user writes the message.
 */
@Composable
fun ForkAnswerButton(model: ZedLinkViewModel, threadId: String, answer: String) {
    val state = model.state
    val busy = model.talk.forkingAnswer
    val available = state.live && "thread.create" in state.capabilities && !state.creatingThread &&
        model.talk.workspaceProgress == null && state.threads.any { it.id == threadId } && !busy
    Row(Modifier.heightIn(min = 44.dp)
        .clickable(enabled = available) { model.forkAnswer(threadId, answer) }
        .semantics { contentDescription = "В новый чат: creates a new session with this answer attached" }
        .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (busy) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
        else Icon(Icons.Default.AltRoute, null, Modifier.size(16.dp), tint = if (available) Muted else Muted.copy(alpha = 0.4f))
        Text("В новый чат", color = if (available) Muted else Muted.copy(alpha = 0.4f), fontSize = 12.sp)
    }
}

/** Actions under a message, where reading ends: copy for every message, «В новый чат» under answers. */
@Composable
fun MessageFooter(model: ZedLinkViewModel?, entry: NativeEntry, forkThreadId: String?) {
    val selectable = (listOf(entry.body) + entry.reasoning).filter { it.isNotEmpty() }.joinToString("\n\n")
    if (selectable.isEmpty()) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (entry.kind == EntryKind.USER) Arrangement.End else Arrangement.Start) {
        CopyButton(selectable, "Copy entire message")
        if (model != null && forkThreadId != null && entry.kind == EntryKind.ASSISTANT && entry.body.isNotEmpty()) {
            ForkAnswerButton(model, forkThreadId, entry.body)
        }
    }
}
