package dev.zedlink.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

/** Offsets of loaded entries containing `query` (at least two characters), at most 100. */
object ConversationSearch {
    fun matches(entries: List<String>, query: String): List<Int> {
        val needle = query.trim()
        if (needle.length < 2) return emptyList()
        return entries.indices.filter { entries[it].contains(needle, ignoreCase = true) }.take(100)
    }
}

/** «Find in conversation» over the loaded messages (`ConversationSearchSheet` in `Views.swift`). */
@Composable
fun ConversationSearchSheet(snapshot: ThreadSnapshot?, model: ZedLinkViewModel, canLoadEarlier: Boolean, close: () -> Unit, select: (Int) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var loadingHistory by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val matches = remember(snapshot?.entries, query) { snapshot?.let { ConversationSearch.matches(it.entries, query) }.orEmpty() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Black).windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Find in conversation", modifier = Modifier.weight(1f))
                TextButton(onClick = close) { Text("Close") }
            }
            OutlinedTextField(query, { query = it }, placeholder = { Text("Search messages") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
            HorizontalDivider(color = Line, modifier = Modifier.padding(top = 8.dp))
            if (snapshot == null) {
                Text("Conversation unavailable", color = Muted, modifier = Modifier.padding(16.dp))
                return@Column
            }
            LazyColumn(Modifier.weight(1f)) {
                item {
                    val first = if (snapshot.entries.isEmpty()) 0 else snapshot.entryStartIndex + 1
                    Text("Searching messages $first–${snapshot.entryStartIndex + snapshot.entries.size} of ${snapshot.totalEntries}. " +
                        if (snapshot.hasOlderEntries) "Load earlier messages below." else "All messages are loaded.",
                        color = Muted, fontSize = 12.sp, modifier = Modifier.padding(16.dp))
                }
                when {
                    query.trim().length < 2 -> item { Text("Enter at least two characters to search loaded messages.", color = Muted, modifier = Modifier.padding(16.dp)) }
                    matches.isEmpty() -> item { Text("No matches in loaded messages", color = Muted, modifier = Modifier.padding(16.dp)) }
                    else -> items(matches, key = { it }) { offset ->
                        Column(Modifier.fillMaxWidth().clickable { select(snapshot.entryStartIndex + offset) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                            Text("Message ${snapshot.entryStartIndex + offset + 1}", color = Muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                            Text(snapshot.entries[offset], maxLines = 3, overflow = TextOverflow.Ellipsis, color = Ink)
                        }
                        HorizontalDivider(color = Line)
                    }
                }
                if (snapshot.hasOlderEntries && canLoadEarlier) item {
                    TextButton(enabled = !loadingHistory, onClick = {
                        loadingHistory = true
                        scope.launch { try { model.loadEarlierHistory().join() } finally { loadingHistory = false } }
                    }, modifier = Modifier.padding(8.dp)) { Text(if (loadingHistory) "Loading earlier messages…" else "Load earlier messages") }
                }
            }
        }
    }
}
