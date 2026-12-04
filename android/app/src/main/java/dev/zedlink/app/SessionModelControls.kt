package dev.zedlink.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.text.NumberFormat

/** `thread.settings` → settings, with modes and agent options (`SessionManager.loadThreadSettings`). */
object ThreadSettingsDecoder {
    private fun int(row: JSONObject?, key: String): Int? = row?.let { ExtrasJson.int(it.opt(key)) }

    fun decode(result: JSONObject): NativeThreadSettings {
        val selected = result.optJSONObject("model")
        val usage = result.optJSONObject("context_usage")
        val modelRows = result.optJSONArray("models")
        val models = (0 until (modelRows?.length() ?: 0)).mapNotNull { index ->
            val row = modelRows!!.optJSONObject(index) ?: return@mapNotNull null
            val modelId = row.opt("id") as? String ?: return@mapNotNull null
            val providerId = row.opt("provider_id") as? String ?: return@mapNotNull null
            if (modelId.isBlank() || providerId.isBlank()) null
            else NativeModelOption("$providerId\n$modelId", modelId, providerId, (row.opt("name") as? String) ?: modelId)
        }
        val profileRows = result.optJSONArray("profiles")
        val profiles = (0 until (profileRows?.length() ?: 0)).mapNotNull { index ->
            val row = profileRows!!.optJSONObject(index) ?: return@mapNotNull null
            val id = row.opt("id") as? String ?: return@mapNotNull null
            val name = row.opt("name") as? String ?: return@mapNotNull null
            NativeAgentProfile(id, name)
        }
        return NativeThreadSettings(selected?.opt("id") as? String, selected?.opt("provider_id") as? String, models,
            int(usage, "used_tokens"), int(usage, "max_tokens"),
            (result.opt("profile_id") as? String)?.takeIf { it.isNotBlank() }, profiles,
            result.opt("thinking_enabled") as? Boolean, result.opt("thinking_supported") as? Boolean ?: false,
            result.opt("thinking_can_disable") as? Boolean ?: false,
            int(usage, "input_tokens"), int(usage, "output_tokens"), int(usage, "remaining_tokens"),
            result.opt("editable") as? Boolean, result.opt("configuration_owner") as? String,
            NativeThreadSettings.decodeModes(result.opt("modes")), NativeThreadSettings.decodeConfigOptions(result.opt("config_options")))
    }

    /** Agents that own their configuration (`UNSUPPORTED_CAPABILITY`) are not an error for the phone. */
    val managedByAgent = NativeThreadSettings(null, null, emptyList(), null, null, editable = false)

    fun supportsImages(result: JSONObject): Boolean? = result.opt("supports_images") as? Boolean
}

private fun tokens(value: Int): String = NumberFormat.getIntegerInstance().format(value)

/** Agent settings: mode, agent options, profile, thinking, model and context (`SessionModelControls`). */
@Composable
fun SessionModelControls(state: AppState, model: ZedLinkViewModel, close: () -> Unit) {
    val settings = state.threadSettings
    val controlsDisabled = !state.live || state.snapshot?.status != "Idle" || state.updatingModel || "thread.settings.update" !in state.capabilities
    val agentName = state.threads.firstOrNull { it.id == state.selectedThreadId }?.agentName ?: "This agent"
    AlertDialog(onDismissRequest = close, title = { Text("Agent settings") }, confirmButton = { TextButton(onClick = close) { Text("Done") } },
        containerColor = Surface, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (model.talk.controlsIssue.isNotEmpty()) {
                Text("Some session controls didn't load (${model.talk.controlsIssue}). The conversation is live.", color = Warning, fontSize = 12.sp)
                TextButton(onClick = { model.refreshSessionControls() }) { Text("Retry session controls") }
            }
            if (state.issue.isNotBlank()) Text(state.issue, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            if (settings == null) {
                Text("Model selection is not advertised by this Agent. Its configuration stays in desktop Zed.")
                return@Column
            }
            if (settings.managedByAgent) {
                Text("Managed by the agent", fontWeight = FontWeight.SemiBold)
                Text(if (settings.modes == null && settings.configOptions.isEmpty() && settings.models.isEmpty())
                    "$agentName keeps its own model and settings. Change them in desktop Zed or in the agent's configuration."
                    else "$agentName keeps its own configuration. The options it shares with Zed are listed below.", color = Muted, fontSize = 12.sp)
            }
            settings.modes?.let { modes ->
                SectionTitle("Mode")
                ChoiceMenu(modes.available.firstOrNull { it.id == modes.currentId }?.name ?: "—", modes.available.map { it.id to it.name },
                    !controlsDisabled) { id -> model.updateAgentSettings(modeId = id) }
                modes.available.firstOrNull { it.id == modes.currentId }?.description?.let { Text(it, color = Muted, fontSize = 12.sp) }
            }
            if (settings.configOptions.isNotEmpty()) {
                SectionTitle("Agent options")
                settings.configOptions.forEach { option ->
                    Text(option.name, fontSize = 13.sp)
                    ChoiceMenu(option.options.firstOrNull { it.value == option.currentValue }?.name ?: option.currentValue ?: "—",
                        option.options.map { it.value to it.name }, !controlsDisabled) { value -> model.updateAgentSettings(configOption = option.id to value) }
                    option.description?.let { Text(it, color = Muted, fontSize = 12.sp) }
                }
            }
            if (settings.profiles.isNotEmpty()) {
                SectionTitle("Agent profile")
                settings.profiles.forEach { profile ->
                    CheckRow(profile.name, null, profile.id == settings.profileId, !controlsDisabled && !settings.managedByAgent) {
                        model.updateAgentSettings(profileId = profile.id)
                    }
                }
            }
            val thinking = settings.thinkingEnabled
            if (settings.thinkingSupported && thinking != null) {
                SectionTitle("Thinking")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Model thinking", modifier = Modifier.weight(1f))
                    Switch(thinking, { model.updateAgentSettings(thinking = it) }, enabled = !controlsDisabled && settings.thinkingCanDisable && !settings.managedByAgent)
                }
                if (!settings.thinkingCanDisable) Text("This model requires thinking.", color = Muted, fontSize = 12.sp)
            }
            if (settings.models.isNotEmpty() || !settings.managedByAgent) {
                SectionTitle(if (settings.managedByAgent) "Model" else "Zed model")
                if (settings.models.isEmpty()) Text("This Agent does not advertise a remote model selector. Configure it in desktop Zed.", fontSize = 12.sp)
                settings.models.forEach { option ->
                    CheckRow(option.name, option.providerId.takeIf { it != "acp" },
                        option.modelId == settings.modelId && option.providerId == settings.providerId, !controlsDisabled && settings.canSelectModels) {
                        model.selectModel(option)
                    }
                }
            }
            SectionTitle("Context · last reported by Zed")
            val used = settings.usedTokens; val maximum = settings.maxTokens
            if (used != null && maximum != null && maximum > 0) {
                val share = used.toFloat() / maximum
                Text("Used: ${tokens(used)} / ${tokens(maximum)} tokens", fontSize = 13.sp)
                LinearProgressIndicator(progress = { share.coerceAtMost(1f) }, Modifier.fillMaxWidth(), color = if (share >= 0.8f) Warning else Blue)
                settings.inputTokens?.let { Text("Input ↓ ${tokens(it)} tokens", color = Muted, fontSize = 12.sp) }
                settings.outputTokens?.let { Text("Output ↑ ${tokens(it)} tokens", color = Muted, fontSize = 12.sp) }
                settings.remainingTokens?.let { Text("Remaining: ${tokens(it)} tokens", color = Muted, fontSize = 12.sp) }
                if (share >= 0.8f) Text("Context is filling up. Check desktop Zed's compaction state before sending a long prompt.", color = Warning, fontSize = 12.sp)
            } else Text(if (settings.managedByAgent) "This agent has not reported context usage." else "Zed has not reported context usage for this thread yet.",
                color = Muted, fontSize = 12.sp)
            if (state.updatingModel) Text("Applying in Zed…", color = Muted, fontSize = 12.sp)
        }
    })
}

@Composable private fun SectionTitle(text: String) {
    Text(text.uppercase(), color = Muted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
}

@Composable private fun CheckRow(title: String, detail: String?, selected: Boolean, enabled: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(enabled = enabled, onClick = choose), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) Ink else Muted)
            detail?.let { Text(it, color = Muted, fontSize = 11.sp) }
        }
        if (selected) Icon(Icons.Default.Check, "Selected")
    }
}

@Composable private fun ChoiceMenu(current: String, choices: List<Pair<String, String>>, enabled: Boolean, choose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(current, modifier = Modifier.weight(1f)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { (value, name) -> DropdownMenuItem(text = { Text(name) }, onClick = { open = false; choose(value) }) }
        }
    }
}
