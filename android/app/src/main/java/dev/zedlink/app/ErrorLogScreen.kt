package dev.zedlink.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

/** «Ошибки»: every failure the app saw, newest first; tap one to copy it, or copy them all. */
@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ErrorLogDialog() {
    if (!ErrorLog.showing) return
    val close = { ErrorLog.showing = false }
    val clipboard = LocalClipboardManager.current
    val revision = ErrorLog.revision
    val entries = remember(revision) { ErrorLog.entries().asReversed() }
    var copied by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied.isNotEmpty()) { delay(2000); copied = "" } }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
            ScreenBar("Ошибки", onBack = close) {
                TextButton(onClick = { clipboard.setText(AnnotatedString(ErrorLog.report())); copied = "Скопировано: ${entries.size}" },
                    enabled = entries.isNotEmpty()) { Text("Копировать всё") }
                TextButton(onClick = { confirmClear = true }, enabled = entries.isNotEmpty()) { Text("Очистить") }
            }
            Text(copied.ifEmpty { "Нажмите на ошибку, чтобы скопировать её. Долгое нажатие выделяет текст." },
                color = if (copied.isEmpty()) Muted else Ink, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            HorizontalDivider(color = Line)
            if (entries.isEmpty()) MutedNote("Ошибок нет.", modifier = Modifier.padding(16.dp))
            else LazyColumn(Modifier.fillMaxSize()) {
                items(entries, key = { "${it.firstAt}:${it.source}:${it.code}:${it.message.hashCode()}" }) { entry ->
                    var selecting by remember { mutableStateOf(false) }
                    Column(Modifier.fillMaxWidth()
                        .combinedClickable(onClick = { clipboard.setText(AnnotatedString(ErrorJournal.text(entry))); copied = "Ошибка скопирована" },
                            onLongClick = { selecting = !selecting })
                        .padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(ExtrasFormat.time(java.time.Instant.ofEpochMilli(entry.at)) + " · " + entry.source, color = Subtle, fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                            if (entry.count > 1) Text("×${entry.count}", color = Subtle, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                        entry.code?.let { Text(it, color = Warning, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold) }
                        val body: @Composable () -> Unit = {
                            Column {
                                Text(entry.message, fontSize = 14.sp)
                                if (entry.detail.isNotBlank()) Text(entry.detail, color = Muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                        if (selecting) androidx.compose.foundation.text.selection.SelectionContainer { body() } else body()
                    }
                    HorizontalDivider(color = Line, modifier = Modifier.padding(start = 16.dp))
                }
            }
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false }, title = { Text("Очистить журнал ошибок?") },
        confirmButton = { TextButton(onClick = { ErrorLog.clear(); confirmClear = false }) { Text("Очистить") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Отмена") } })
}
