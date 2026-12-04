package dev.zedlink.app

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONArray
import org.json.JSONObject

// Saved prompts and pinned / recent slash commands per Zed workspace, kept on this phone
// (ComposerLibrary.swift, Views.swift SlashCommandPicker).

data class ComposerScope(val gatewayId: String, val targetId: String) {
    companion object {
        fun of(state: AppState): ComposerScope? {
            val gateway = state.profile?.gatewayId ?: return null
            val target = state.targetId ?: return null
            return ComposerScope(gateway.lowercase(), target)
        }
    }
}

data class PromptSnippet(val id: String = java.util.UUID.randomUUID().toString(), val title: String, val body: String)

/** The stored records. Pure, so the rules are testable on the JVM. */
data class ComposerRecords(val records: Map<ComposerScope, Record> = emptyMap()) {
    data class Record(val pinned: List<String> = emptyList(), val recent: List<String> = emptyList(), val snippets: List<PromptSnippet> = emptyList())

    fun record(scope: ComposerScope) = records[scope] ?: Record()
    private fun with(scope: ComposerScope, change: (Record) -> Record) = ComposerRecords(records + (scope to change(record(scope))))

    fun togglePin(name: String, scope: ComposerScope) = with(scope) { record ->
        if (name in record.pinned) record.copy(pinned = record.pinned - name) else record.copy(pinned = (listOf(name) + record.pinned).take(24))
    }

    fun recordChoice(name: String, scope: ComposerScope) = with(scope) { it.copy(recent = (listOf(name) + (it.recent - name)).take(12)) }

    /** The new records, or the message why the snippet cannot be saved. */
    fun saveSnippet(snippet: PromptSnippet, scope: ComposerScope): Pair<ComposerRecords?, String?> {
        val title = snippet.title.trim()
        val body = snippet.body.trim()
        if (title.isEmpty() || title.length > 80 || body.isEmpty() || body.length > 3000) {
            return null to "Use a title up to 80 characters and prompt text up to 3,000 characters."
        }
        val updated = snippet.copy(title = title, body = body)
        val current = record(scope)
        if (current.snippets.any { it.id == snippet.id }) {
            return with(scope) { it.copy(snippets = it.snippets.map { old -> if (old.id == snippet.id) updated else old }) } to null
        }
        if (current.snippets.size >= 20) return null to "This workspace already has 20 saved prompts. Remove one before adding another."
        return with(scope) { it.copy(snippets = it.snippets + updated) } to null
    }

    fun deleteSnippet(id: String, scope: ComposerScope) = with(scope) { it.copy(snippets = it.snippets.filterNot { s -> s.id == id }) }

    fun forgetGateway(gatewayId: String) = ComposerRecords(records.filterKeys { it.gatewayId != gatewayId.lowercase() })

    fun encode(): String = JSONArray(records.map { (scope, record) ->
        JSONObject().put("gateway_id", scope.gatewayId).put("target_id", scope.targetId)
            .put("pinned", JSONArray(record.pinned)).put("recent", JSONArray(record.recent))
            .put("snippets", JSONArray(record.snippets.map { JSONObject().put("id", it.id).put("title", it.title).put("body", it.body) }))
    }).toString()

    companion object {
        fun decode(text: String?): ComposerRecords {
            val rows = runCatching { JSONArray(text ?: return ComposerRecords()) }.getOrNull() ?: return ComposerRecords()
            val records = mutableMapOf<ComposerScope, Record>()
            for (row in rows.objectList()) {
                val gateway = row.opt("gateway_id") as? String ?: continue
                val target = row.opt("target_id") as? String ?: continue
                val snippets = row.optJSONArray("snippets").objectList().mapNotNull { item ->
                    val title = item.opt("title") as? String ?: return@mapNotNull null
                    val body = item.opt("body") as? String ?: return@mapNotNull null
                    PromptSnippet((item.opt("id") as? String) ?: java.util.UUID.randomUUID().toString(), title, body)
                }
                records[ComposerScope(gateway.lowercase(), target)] = Record(ExtrasJson.strings(row.opt("pinned")).orEmpty(),
                    ExtrasJson.strings(row.opt("recent")).orEmpty(), snippets)
            }
            return ComposerRecords(records)
        }
    }
}

object ComposerLibrary {
    private const val KEY = "shortcuts"
    var records by mutableStateOf(ComposerRecords()); private set
    var saveIssue by mutableStateOf<String?>(null); private set
    private var loaded = false

    private fun preferences(context: Context) = context.getSharedPreferences("zedlink-composer", 0)

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        records = ComposerRecords.decode(preferences(context).getString(KEY, null))
    }

    private fun save(context: Context, next: ComposerRecords): Boolean {
        val encoded = next.encode()
        if (encoded.length > 1_048_576) { saveIssue = "Local prompt storage is full. Remove saved prompts and try again."; return false }
        preferences(context).edit().putString(KEY, encoded).apply()
        records = next; saveIssue = null
        return true
    }

    fun clearIssue() { saveIssue = null }
    fun pinned(scope: ComposerScope) = records.record(scope).pinned
    fun recent(scope: ComposerScope) = records.record(scope).recent
    fun snippets(scope: ComposerScope) = records.record(scope).snippets
    fun togglePin(context: Context, name: String, scope: ComposerScope) { save(context, records.togglePin(name, scope)) }
    fun recordChoice(context: Context, name: String, scope: ComposerScope) { save(context, records.recordChoice(name, scope)) }
    fun deleteSnippet(context: Context, id: String, scope: ComposerScope) { save(context, records.deleteSnippet(id, scope)) }
    fun forgetGateway(context: Context, gatewayId: String) { load(context); save(context, records.forgetGateway(gatewayId)) }

    fun saveSnippet(context: Context, snippet: PromptSnippet, scope: ComposerScope): Boolean {
        val (next, issue) = records.saveSnippet(snippet, scope)
        if (next == null) { saveIssue = issue; return false }
        return save(context, next)
    }
}

@Composable
private fun SheetHeader(title: String, leading: @Composable () -> Unit, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(96.dp)) { leading() }
        Text(title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
        Box(Modifier.width(96.dp), contentAlignment = Alignment.CenterEnd) { trailing() }
    }
    HorizontalDivider(color = Line)
}

/** Saved prompts of this workspace. Inserting edits the draft; it never sends. */
@Composable
internal fun PromptSnippetsDialog(scope: ComposerScope, currentDraft: String, close: () -> Unit, insert: (String) -> Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) { ComposerLibrary.load(context) }
    var editing by remember { mutableStateOf<PromptSnippet?>(null) }
    var adding by remember { mutableStateOf(false) }
    val snippets = ComposerLibrary.snippets(scope)
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Black) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                SheetHeader("Saved prompts", { TextButton(onClick = close) { Text("Done") } }) {
                    Box {
                        IconButton(onClick = { adding = true }) { Icon(Icons.Default.Add, "Add saved prompt") }
                        DropdownMenu(expanded = adding, onDismissRequest = { adding = false }) {
                            DropdownMenuItem(text = { Text("New blank prompt") }, onClick = { adding = false; ComposerLibrary.clearIssue(); editing = PromptSnippet(title = "", body = "") })
                            DropdownMenuItem(text = { Text("Save current draft") }, enabled = currentDraft.isNotBlank(),
                                onClick = { adding = false; ComposerLibrary.clearIssue(); editing = PromptSnippet(title = "", body = currentDraft) })
                        }
                    }
                }
                LazyColumn(Modifier.fillMaxSize()) {
                    item { Text("Saved on this phone for this Zed workspace. Inserting a prompt edits your draft; it does not send it.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(16.dp)) }
                    if (snippets.isEmpty()) item { Text("No saved prompts yet. Add a reusable instruction or task outline.", color = Muted, modifier = Modifier.padding(16.dp)) }
                    items(snippets, key = { it.id }) { snippet ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable { if (insert(snippet.body)) close() }.padding(16.dp, 10.dp)) {
                                Text(snippet.title, fontWeight = FontWeight.Medium)
                                Text(snippet.body, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { ComposerLibrary.clearIssue(); editing = snippet }) { Icon(Icons.Default.Edit, "Edit ${snippet.title}") }
                            IconButton(onClick = { ComposerLibrary.deleteSnippet(context, snippet.id, scope) }) { Icon(Icons.Default.Delete, "Delete ${snippet.title}") }
                        }
                        HorizontalDivider(color = Line)
                    }
                    ComposerLibrary.saveIssue?.let { issue -> item { Text(issue, color = Warning, modifier = Modifier.padding(16.dp)) } }
                }
            }
        }
    }
    editing?.let { snippet -> PromptSnippetEditor(snippet, ComposerLibrary.saveIssue, { editing = null }) { updated ->
        if (ComposerLibrary.saveSnippet(context, updated, scope)) editing = null
    } }
}

@Composable
private fun PromptSnippetEditor(snippet: PromptSnippet, error: String?, cancel: () -> Unit, save: (PromptSnippet) -> Unit) {
    var title by remember { mutableStateOf(snippet.title) }
    var body by remember { mutableStateOf(snippet.body) }
    val valid = title.isNotBlank() && body.isNotBlank() && title.length <= 80 && body.length <= 3000
    Dialog(onDismissRequest = cancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Black) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                SheetHeader(if (snippet.title.isEmpty()) "New prompt" else "Edit prompt", { TextButton(onClick = cancel) { Text("Cancel") } }) {
                    TextButton(onClick = { save(snippet.copy(title = title, body = body)) }, enabled = valid) { Text("Save") }
                }
                Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(title, { title = it }, label = { Text("Name") }, placeholder = { Text("Example: Review this change") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("${title.length} / 80 characters", color = Muted, fontSize = 11.sp)
                    OutlinedTextField(body, { body = it }, label = { Text("Prompt text") }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp))
                    Text("${body.length} / 3,000 characters", color = Muted, fontSize = 11.sp)
                    Text("Insert this into the chat draft whenever you need it. It will not send automatically.", color = Muted, fontSize = 12.sp)
                    error?.let { Text(it, color = Warning) }
                }
            }
        }
    }
}

/** Every slash command of the thread: pinned, recently chosen, then the rest; pins show in "+". */
@Composable
internal fun SlashCommandPicker(commands: List<NativeCommand>, scope: ComposerScope?, refresh: () -> Unit, close: () -> Unit, choose: (NativeCommand) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) { ComposerLibrary.load(context); refresh() }
    var search by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("All") }
    var choosingCategory by remember { mutableStateOf(false) }
    val categories = listOf("All") + commands.map { it.category }.toSet().sorted()
    val matching = commands.filter { command ->
        (category == "All" || command.category == category) && (search.isEmpty() || command.name.contains(search, true) ||
            command.description.contains(search, true) || command.inputHint?.contains(search, true) == true)
    }
    val pinned = scope?.let { ComposerLibrary.pinned(it).mapNotNull { name -> matching.firstOrNull { c -> c.name == name } } }.orEmpty()
    val recent = scope?.let { ComposerLibrary.recent(it).mapNotNull { name -> if (pinned.any { p -> p.name == name }) null else matching.firstOrNull { c -> c.name == name } } }.orEmpty()
    val highlighted = (pinned + recent).map { it.name }.toSet()
    val others = matching.filter { it.name !in highlighted }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Black) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                SheetHeader("Slash commands", { IconButton(onClick = refresh) { Icon(Icons.Default.Refresh, "Refresh slash commands") } }) {
                    TextButton(onClick = close) { Text("Done") }
                }
                OutlinedTextField(search, { search = it }, placeholder = { Text("Search slash commands") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp))
                LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        Text("These commands come from the selected Zed Agent thread. Choose one for your draft, or pin it for quick access in +.",
                            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                        if (categories.size > 2) Box(Modifier.padding(horizontal = 8.dp)) {
                            TextButton(onClick = { choosingCategory = true }) { Text("Category: $category") }
                            DropdownMenu(expanded = choosingCategory, onDismissRequest = { choosingCategory = false }) {
                                categories.forEach { option -> DropdownMenuItem(text = { Text(option) }, onClick = { category = option; choosingCategory = false }) }
                            }
                        }
                    }
                    if (matching.isEmpty()) item {
                        Text(if (commands.isEmpty()) "No slash commands are advertised by this thread. Reconnect or refresh to check again."
                            else "No commands match this search or category.", color = Muted, modifier = Modifier.padding(16.dp))
                    }
                    fun section(title: String, rows: List<NativeCommand>) {
                        if (rows.isEmpty()) return
                        item { Text(title.uppercase(), color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)) }
                        items(rows, key = { "$title:${it.name}" }) { command ->
                            SlashCommandRow(command, scope?.let { command.name in ComposerLibrary.pinned(it) }, { scope?.let { ComposerLibrary.togglePin(context, command.name, it) } }) {
                                choose(command); close()
                            }
                        }
                    }
                    section("Pinned", pinned)
                    section("Recently chosen", recent)
                    section("All commands", others)
                }
            }
        }
    }
}

@Composable
private fun SlashCommandRow(command: NativeCommand, pinned: Boolean?, togglePin: () -> Unit, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(onClick = choose).padding(16.dp, 8.dp).testTag("slash-command-${command.name}")) {
            Row {
                Text("/${command.name}", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(command.category.uppercase(), color = Muted, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
            }
            Text(command.description, color = Muted, fontSize = 12.sp)
            command.inputHint?.let { Text(it, color = Muted, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            command.warning?.let { Text(it, color = Warning, fontSize = 11.sp) }
        }
        if (pinned != null) IconButton(onClick = togglePin, modifier = Modifier.testTag("slash-pin-${command.name}")) {
            Icon(if (pinned) Icons.Default.PushPin else Icons.Outlined.PushPin, if (pinned) "Unpin /${command.name}" else "Pin /${command.name}")
        }
    }
    HorizontalDivider(color = Line)
}
