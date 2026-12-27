package dev.zedlink.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// One send button (Views.swift sendOrStopButton): a tap does the usual thing (Send, or Stop while
// a turn runs and nothing is written); holding it opens every other way to send.

/** What the send button can do right now. */
internal data class SendAvailability(
    val canSend: Boolean,
    val hasContent: Boolean,
    val canCancel: Boolean,
    val canInterrupt: Boolean,
    val canSchedule: Boolean,
    val canSteer: Boolean,
) {
    val showsStop: Boolean get() = canCancel && !hasContent
    val ready: Boolean get() = canSend && hasContent
    val hasMenu: Boolean get() = ready || canSchedule || canCancel

    companion object {
        fun of(state: AppState, pendingDelivery: Boolean, autopilotAvailable: Boolean): SendAvailability {
            val live = state.live && state.selectedThreadId != null && state.snapshot?.threadId == state.selectedThreadId
            val canSend = live && !state.sending && !pendingDelivery
            val canCancel = live && state.snapshot?.currentTurnId != null && "thread.cancel" in state.capabilities
            val canSteer = canSend && "thread.send.steer" in state.capabilities &&
                state.snapshot?.supportsSteering == true && state.snapshot.status == "Generating" &&
                state.snapshot.currentTurnId != null && !state.draft.trimStart().startsWith("/")
            // A scheduled message is plain text: the gateway sends it later through the autopilot.
            val canSchedule = live && state.profile != null && state.targetId != null && autopilotAvailable &&
                state.attachments.isEmpty() && state.contextPaths.isEmpty() && state.uploads.isEmpty()
            return SendAvailability(canSend, state.hasSendableContent, canCancel, "thread.queue.send_now" in state.capabilities, canSchedule, canSteer)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SendButton(
    availability: SendAvailability,
    send: (interrupting: Boolean, steering: Boolean) -> Unit,
    stop: () -> Unit,
    sendLater: (series: Boolean) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val label = when {
        availability.showsStop -> "Stop current turn"
        availability.canSteer -> "Steer"
        availability.canCancel -> "Добавить в очередь"
        else -> "Send"
    }
    val tag = when {
        availability.showsStop -> "stop-current-turn"
        availability.canSteer -> "steer-prompt"
        availability.canCancel -> "queue-prompt"
        else -> "send-prompt"
    }
    Box {
        Box(Modifier.size(44.dp).clip(CircleShape)
            .combinedClickable(
                onClick = { if (availability.showsStop) stop() else if (availability.ready) send(false, availability.canSteer) },
                onLongClick = { if (availability.hasMenu) { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true } },
                onLongClickLabel = "Удерживайте, чтобы выбрать способ отправки",
            )
            .semantics { contentDescription = label; onLongClick("Способы отправки") { menu = availability.hasMenu; true } }
            .testTag(tag), contentAlignment = Alignment.Center) {
            if (availability.showsStop) {
                Box(Modifier.size(32.dp).background(DangerRed.copy(alpha = 0.12f), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Stop, null, tint = DangerRed, modifier = Modifier.size(16.dp))
                }
            } else {
                // Dimmed, not disabled: the menu stays reachable with an empty field.
                Box(Modifier.size(40.dp).alpha(if (availability.ready) 1f else 0.35f).background(Ink, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.ArrowUpward, null, tint = Black)
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            val close = { menu = false }
            if (availability.ready) {
                if (availability.canCancel) {
                    if (availability.canSteer) MenuAction("Steer", Icons.Default.SubdirectoryArrowRight, close) { send(false, true) }
                    if (availability.canInterrupt) MenuAction("Прервать и отправить", Icons.Default.Bolt, close) { send(true, false) }
                    MenuAction("В очередь", Icons.Default.PlaylistAdd, close) { send(false, false) }
                } else MenuAction("Отправить", Icons.Default.ArrowUpward, close) { send(false, false) }
            }
            if (availability.canSchedule) {
                MenuAction("Отправить позже…", Icons.Default.Schedule, close) { sendLater(false) }
                MenuAction("Серия по кругу…", Icons.Default.Repeat, close) { sendLater(true) }
            }
            if (availability.canCancel) MenuAction("Остановить агента", Icons.Default.Stop, close, danger = true) { stop() }
        }
    }
}

@Composable
internal fun MenuAction(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, close: () -> Unit, danger: Boolean = false,
                        enabled: Boolean = true, action: () -> Unit) {
    DropdownMenuItem(text = { Text(text, color = if (danger) DangerRed else Ink) }, enabled = enabled,
        leadingIcon = { Icon(icon, null, tint = if (danger) DangerRed else Ink) }, onClick = { close(); action() })
}

/**
 * A send whose answer never came locks the send button (no duplicate turns). The app asks Zed by
 * request id on its own; this bar says why the button is locked and lets the user drop the record
 * when Zed restarted and can no longer tell.
 */
@Composable
internal fun PendingDeliveryBar(state: AppState, model: ZedLinkViewModel) {
    var confirm by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(Surface).padding(start = 12.dp, end = 4.dp).testTag("pending-delivery"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(state.delivery.ifBlank { "Прошлая отправка не подтверждена, отправка заблокирована." },
            color = Warning, fontSize = 12.sp, modifier = Modifier.weight(1f).padding(vertical = 6.dp))
        if (state.live) TextButton(onClick = { model.reconcilePending() }) { Text("Проверить") }
        TextButton(onClick = { confirm = true }, modifier = Modifier.testTag("pending-delivery-clear")) { Text("Сбросить", color = DangerRed) }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Сбросить зависшую отправку?") },
        text = { Text("Сначала посмотрите тред в Zed: если сообщение там есть, не отправляйте его снова. Сброс только разблокирует кнопку на телефоне.") },
        confirmButton = { TextButton(onClick = { confirm = false; model.clearPending() }) { Text("Сбросить", color = DangerRed) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
        containerColor = Surface,
    )
}
