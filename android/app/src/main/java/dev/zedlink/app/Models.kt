package dev.zedlink.app

data class ConnectionProfile(
    val name: String,
    val endpoint: String,
    val gatewayId: String,
    val id: String = java.util.UUID.randomUUID().toString(),
    val route: String = "Private HTTPS",
    /** A second address of the same gateway on the Yggdrasil mesh; profiles saved before it have none. */
    val meshEndpoint: String? = null,
    /** The address (`endpoint` or `meshEndpoint`) that passed the identity check last. */
    val lastWorkingEndpoint: String? = null,
) {
    /** The configured addresses of this gateway: the main one first, then the mesh one. */
    val endpoints: List<String> get() {
        val mesh = meshEndpoint?.trim().orEmpty()
        return if (mesh.isEmpty() || mesh == endpoint) listOf(endpoint) else listOf(endpoint, mesh)
    }
    /** Where a connection attempt starts: the address that worked last, else the main one. */
    val preferredEndpoint: String get() = lastWorkingEndpoint?.takeIf { it in endpoints } ?: endpoint
    fun isMeshEndpoint(address: String) = endpoints.size > 1 && address == endpoints[1]
    /** "через локалку" / "через mesh" for the address in use. */
    fun routeLabel(address: String): String = when {
        isMeshEndpoint(address) || (address == endpoint && route == RouteKind.MESH) -> "через mesh"
        route == RouteKind.LOCAL -> "через локалку"
        else -> "через $route"
    }
}

data class ZedTarget(val id: String, val label: String, val available: Boolean)
data class AgentOption(val id: String, val name: String, val kind: String)

data class NativeThread(
    val id: String,
    val title: String,
    val status: String,
    val currentTurnId: Int?,
    val agentName: String = "Zed Agent", val retrying: Boolean = false, val failed: Boolean = false,
    val approvalCount: Int? = null, val inputCount: Int? = null,
    val activity: NativeAgentActivity = NativeAgentActivity.READY,
    /** Display name of the Zed project that owns this thread, when desktop Zed reports one. */
    val project: String? = null,
    /** Agent id from `thread.list` (`agent.id`), used to start a sibling session with the same agent. */
    val agentId: String? = null,
    /** Workspace identity reported by newer bridges; older bridges omit these. */
    val hostId: String? = null,
    val projectId: String? = null,
    val workspacePaths: List<String> = emptyList(),
    val hostLabel: String? = null,
    val workspaceLabel: String? = null,
    /** When the gateway last saw a message (epoch seconds); null on older gateways. */
    val lastMessageAt: java.time.Instant? = null,
) {
    val searchText: String get() = listOf(title, agentName, id, project.orEmpty(), hostLabel.orEmpty(), workspaceLabel.orEmpty()).joinToString(" ")

    companion object {
        private fun org.json.JSONObject.text(key: String): String? =
            (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

        /** One `thread.list` row; tolerant to fields older bridges omit. */
        fun decode(row: org.json.JSONObject): NativeThread? {
            val id = row.text("thread_id") ?: return null
            val status = row.optString("status", "Unknown")
            val turn = if (row.has("current_turn_id") && !row.isNull("current_turn_id")) row.optInt("current_turn_id") else null
            val agent = row.optJSONObject("agent")
            val paths = row.optJSONArray("workspace_paths")
            return NativeThread(
                id = id, title = row.optString("title", "Untitled Agent thread"), status = status, currentTurnId = turn,
                agentName = agent?.text("name") ?: "Zed Agent",
                retrying = row.optJSONObject("retry_status") != null,
                failed = row.optBoolean("had_error") || row.optJSONObject("agent_error") != null,
                activity = NativeAgentActivity.decode(row.opt("activity"), status, turn),
                project = row.text("project"), agentId = agent?.text("id"),
                hostId = row.text("host_id"), projectId = row.text("project_id"),
                workspacePaths = if (paths == null) emptyList() else (0 until paths.length()).mapNotNull { (paths.opt(it) as? String)?.takeIf(String::isNotEmpty) },
                hostLabel = row.text("host_label"), workspaceLabel = row.text("workspace_label"),
                lastMessageAt = ExtrasJson.instant(row.opt("last_message_at")),
            )
        }
    }
}

data class NativeAgentActivity(val phase: String, val label: String, val detail: String?) {
    val isWorking get() = phase != "idle"
    val isCompacting get() = phase == "compacting"
    val isWaitingForApproval get() = phase == "waiting_for_approval"
    val displayText get() = detail?.let { "$label · $it" } ?: label
    companion object {
        val READY = NativeAgentActivity("idle", "Ready", null)
        fun decode(value: Any?, status: String, currentTurnId: Int?): NativeAgentActivity {
            val row = value as? org.json.JSONObject
            val working = currentTurnId != null || status == "Generating"
            return NativeAgentActivity(
                (row?.opt("phase") as? String) ?: if (working) "responding" else "idle",
                (row?.opt("label") as? String) ?: if (working) "Agent is responding" else "Ready",
                (row?.opt("detail") as? String)?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/** When a transcript entry appeared and last changed, as the gateway saw it. */
data class NativeEntryTime(val at: java.time.Instant, val updatedAt: java.time.Instant) {
    companion object {
        fun page(raw: org.json.JSONArray?): Map<Int, NativeEntryTime> {
            val times = mutableMapOf<Int, NativeEntryTime>()
            if (raw == null) return times
            for (i in 0 until raw.length()) {
                val row = raw.optJSONObject(i) ?: continue
                val index = (row.opt("index") as? Number)?.toInt() ?: continue
                val at = (row.opt("at") as? Number)?.toDouble() ?: continue
                val updated = (row.opt("updated_at") as? Number)?.toDouble() ?: continue
                times[index] = NativeEntryTime(ExtrasJson.instantOf(at), ExtrasJson.instantOf(updated))
            }
            return times
        }
    }
}

enum class SessionActivity(val label: String) {
    APPROVAL("Approval needed"), INPUT("Input needed"), FAILED("Request failed"),
    RETRYING("Retrying"), GENERATING("Generating"), READY("Ready"), UNKNOWN("Unknown");
    val attention get() = this in listOf(APPROVAL, INPUT, FAILED)
    val running get() = this in listOf(RETRYING, GENERATING)
    val group get() = if (attention) "Needs attention" else if (running) "Running" else "Ready & other"
    companion object {
        fun from(thread: NativeThread) = when {
            (thread.approvalCount ?: 0) > 0 -> APPROVAL
            (thread.inputCount ?: 0) > 0 -> INPUT
            thread.retrying -> RETRYING
            thread.status == "Idle" && thread.failed -> FAILED
            thread.status == "Generating" -> GENERATING
            thread.status == "Idle" -> READY
            else -> UNKNOWN
        }
    }
}

data class NativeCommand(
    val name: String,
    val description: String,
    val category: String,
    val requiresArgument: Boolean,
    val inputHint: String? = null, val execution: String = "prompt",
    val confirmation: String? = null, val warning: String? = null,
)

data class NativeApproval(
    val id: String,
    val turnId: Int?,
    val toolName: String,
    val display: String,
    val rawInput: String?,
    val detailsTruncated: Boolean,
    val subagentId: String?,
    val authorizationKind: String,
    val decisions: List<NativeApprovalDecision>,
)

data class NativeApprovalDecision(
    val optionId: String,
    val label: String,
    val optionKind: String,
    val choiceIndex: Int?,
    val selectedPatternIndices: List<Int>,
    val action: String?,
) {
    val isRejecting: Boolean get() = optionKind.startsWith("reject")
    val displayLabel: String get() = action?.let { "${if (it == "allow") "Allow" else "Deny"} · $label" } ?: label
}

data class NativeElicitationField(
    val id: String, val title: String, val type: String, val required: Boolean, val choices: List<String>,
    val defaultValue: String? = null, val defaultArray: List<String>? = null,
    val minimum: Double? = null, val maximum: Double? = null,
    val minLength: Int? = null, val maxLength: Int? = null,
    /** The question itself: a multi-question form carries the header in [title] and the question here. */
    val description: String? = null,
)
data class NativeElicitation(
    val id: String, val message: String, val url: String?, val fields: List<NativeElicitationField>,
)
data class NativeQueueEntry(val id: Int, val preview: String, val steer: Boolean,
    /** The queue's own id; null on bridges without per-message actions. */
    val entryId: Int? = null,
    /** The whole text, when the message can be moved back to the composer. */
    val text: String? = null)
data class NativeEditReview(val changedFiles: Int, val linesAdded: Int, val linesRemoved: Int)
data class NativeModelOption(val id: String, val modelId: String, val providerId: String, val name: String)
data class NativeAgentProfile(val id: String, val name: String)
data class NativeThreadSettings(
    val modelId: String?, val providerId: String?, val models: List<NativeModelOption>,
    val usedTokens: Int?, val maxTokens: Int?,
    val profileId: String? = null, val profiles: List<NativeAgentProfile> = emptyList(),
    val thinkingEnabled: Boolean? = null, val thinkingSupported: Boolean = false, val thinkingCanDisable: Boolean = false,
    val inputTokens: Int? = null, val outputTokens: Int? = null, val remainingTokens: Int? = null,
    /** `false` when the agent (for example an external ACP agent) owns its configuration. */
    val editable: Boolean? = null,
    val configurationOwner: String? = null,
    val modes: NativeSessionModes? = null,
    val configOptions: List<NativeConfigOption> = emptyList(),
) {
    val managedByAgent get() = editable == false
    /** Model choices can still be offered for an external agent that advertises them. */
    val canSelectModels get() = editable != false || models.any { it.providerId == "acp" }

    companion object {
        /** Loosely typed scalar (string, number or bool) as the string the update call sends back. */
        fun scalarText(value: Any?): String? = when (value) {
            is String -> value
            is Boolean -> value.toString()
            is Number -> ExtrasJson.text(value)
            else -> null
        }

        /** `modes: {current, available: [{id, name, description}]}`; null when absent. */
        fun decodeModes(value: Any?): NativeSessionModes? {
            val row = value as? org.json.JSONObject ?: return null
            val rows = row.optJSONArray("available") ?: row.optJSONArray("available_modes") ?: return null
            val available = (0 until rows.length()).mapNotNull { index ->
                val item = rows.optJSONObject(index) ?: return@mapNotNull null
                val id = (item.opt("id") as? String)?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val name = (item.opt("name") as? String)?.takeIf(String::isNotEmpty) ?: id
                NativeSessionMode(id, name, (item.opt("description") as? String)?.takeIf(String::isNotEmpty))
            }
            if (available.isEmpty()) return null
            return NativeSessionModes(scalarText(row.opt("current")) ?: scalarText(row.opt("current_mode_id")), available)
        }

        /** `config_options: [{id, name, description, current_value, options: [{value, name}]}]`. */
        fun decodeConfigOptions(value: Any?): List<NativeConfigOption> {
            val rows = value as? org.json.JSONArray ?: return emptyList()
            return (0 until rows.length()).mapNotNull { index ->
                val row = rows.optJSONObject(index) ?: return@mapNotNull null
                val id = (row.opt("id") as? String)?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val choiceRows = row.optJSONArray("options") ?: org.json.JSONArray()
                val choices = (0 until choiceRows.length()).mapNotNull { i ->
                    val item = choiceRows.optJSONObject(i) ?: return@mapNotNull null
                    val v = scalarText(item.opt("value")) ?: return@mapNotNull null
                    NativeConfigChoice(v, (item.opt("name") as? String)?.takeIf(String::isNotEmpty) ?: v)
                }
                if (choices.isEmpty()) return@mapNotNull null
                NativeConfigOption(id, (row.opt("name") as? String)?.takeIf(String::isNotEmpty) ?: id,
                    (row.opt("description") as? String)?.takeIf(String::isNotEmpty), scalarText(row.opt("current_value")), choices)
            }
        }
    }
}
data class NativeSessionMode(val id: String, val name: String, val description: String?)
data class NativeSessionModes(val currentId: String?, val available: List<NativeSessionMode>)
data class NativeConfigChoice(val value: String, val name: String)
data class NativeConfigOption(val id: String, val name: String, val description: String?, val currentValue: String?, val options: List<NativeConfigChoice>)
data class NativeRewindPoint(val id: String, val entryIndex: Int, val entriesRemoved: Int)
data class NativeSubagent(val id: String, val title: String, val status: String, val currentTurnId: Int?, val entries: List<String>,
    val entryStartIndex: Int = 0, val totalEntries: Int = 0, val entriesTruncated: Boolean = false) {
    val isActive: Boolean get() = currentTurnId != null || status.lowercase() in listOf("pending", "running", "inprogress", "in progress", "waiting", "generating")
}
data class NativeProjectFile(val id: String, val kind: String, val size: Int?)
data class NativeChange(val id: String, val status: String, val staging: String)
data class NativeEntryMeta(val kind: String, val callId: String?, val elicitationId: String?) {
    companion object {
        fun page(value: org.json.JSONArray?, count: Int): List<NativeEntryMeta?> {
            if (value == null || value.length() != count) return List(count) { null }
            return (0 until count).map { index ->
                value.optJSONObject(index)?.let { row ->
                    NativeEntryMeta(row.optString("kind"), row.optString("call_id").takeIf(String::isNotBlank),
                        row.optString("elicitation_id").takeIf(String::isNotBlank))
                }
            }
        }
    }
}
data class PromptImageAttachment(val id: String = java.util.UUID.randomUUID().toString(), val name: String, val mimeType: String, val data: ByteArray)

data class NativeAgentError(val kind: String, val title: String, val message: String, val retrying: Boolean) {
    companion object {
        fun decode(snapshot: org.json.JSONObject): NativeAgentError? {
            val error = snapshot.optJSONObject("agent_error")
            if (error != null && error.opt("title") is String && error.opt("message") is String) {
                return NativeAgentError(error.optString("kind", "agent_error"), error.getString("title"),
                    error.getString("message"), error.optBoolean("retrying"))
            }
            return if (snapshot.optBoolean("had_error")) NativeAgentError("agent_error", "Agent request failed",
                "The last native Zed Agent turn failed. Open desktop Zed for additional details.", false) else null
        }
    }
}

data class ThreadSnapshot(
    val threadId: String,
    val title: String,
    val status: String,
    val currentTurnId: Int?,
    val instanceId: String,
    val epoch: String,
    val lastSequence: Int,
    val entries: List<String>,
    val entryStartIndex: Int,
    val totalEntries: Int,
    val hasOlderEntries: Boolean,
    val activityEntries: List<String>,
    val truncated: Boolean,
    val activityTruncated: Boolean,
    val approvals: List<NativeApproval>,
    val rewindPoints: List<NativeRewindPoint>,
    val subagents: List<NativeSubagent>,
    val agentError: NativeAgentError? = null,
    val entryMeta: List<NativeEntryMeta?> = emptyList(),
    /** By entry index; entries from before the gateway recorded times have none. */
    val entryTimes: Map<Int, NativeEntryTime> = emptyMap(),
    val activity: NativeAgentActivity = NativeAgentActivity.READY,
    val supportsSteering: Boolean = false,
) { val isBusy: Boolean get() = status == "Generating" || currentTurnId != null }

enum class EntryKind { USER, ASSISTANT, TOOL, PLAN, APPROVAL, CONTEXT, OTHER }

data class NativeTerminal(
    val id: String,
    val title: String,
    val workingDirectory: String?,
    val taskLabel: String?,
    val taskState: String?,
)
data class NativeTerminalRun(val text: String, val foreground: String, val background: String, val bold: Boolean, val italic: Boolean, val underline: Boolean, val dim: Boolean)
data class NativeTerminalSnapshot(val terminal: NativeTerminal, val content: String, val truncated: Boolean, val styledRuns: List<NativeTerminalRun> = emptyList())
data class NativeConfiguredTask(val id: String, val label: String, val source: String)
data class NativeDebugScenario(val id: String, val label: String, val adapter: String, val source: String)
data class NativeDebuggerThread(val id: Long, val name: String, val status: String)
data class NativeDebuggerSession(
    val id: String,
    val label: String,
    val adapter: String,
    val terminated: Boolean,
    val canRestart: Boolean,
    val canStepBack: Boolean,
    val threads: List<NativeDebuggerThread>,
)

data class NativeEntry(
    val kind: EntryKind,
    val label: String,
    val body: String,
    val reasoning: List<String>,
    val toolName: String? = null,
    val toolStatus: String? = null,
) {
    companion object {
        private val prefixes = listOf(
            Triple("## User\n\n", EntryKind.USER, "You"),
            Triple("## User (checkpoint)\n\n", EntryKind.USER, "You · checkpoint"),
            Triple("## Assistant\n\n", EntryKind.ASSISTANT, "Zed Agent"),
            Triple("## Input Requested\n\n", EntryKind.APPROVAL, "Input requested"),
            Triple("## Plan\n\n", EntryKind.PLAN, "Plan"),
            Triple("## Context Compaction", EntryKind.CONTEXT, "Context"),
        )

        fun parse(markdown: String): NativeEntry {
            val match = prefixes.firstOrNull { markdown.startsWith(it.first) }
            if (match != null) {
                val payload = markdown.drop(match.first.length)
                return NativeEntry(match.second, match.third, removeReasoning(payload).trim(), extractReasoning(payload))
            }
            val reasoning = extractReasoning(markdown)
            val cleaned = removeReasoning(markdown).trim()
            if (cleaned.startsWith("**Tool Call: ")) {
                val first = cleaned.lineSequence().firstOrNull().orEmpty()
                val name = first.removePrefix("**Tool Call: ").removeSuffix("**")
                val status = cleaned.lineSequence().firstOrNull { it.startsWith("Status: ") }?.removePrefix("Status: ")
                return NativeEntry(EntryKind.TOOL, "Zed tool", cleaned, reasoning, name, status)
            }
            return NativeEntry(EntryKind.OTHER, "Native entry", cleaned, reasoning)
        }

        private fun extractReasoning(markdown: String): List<String> {
            val values = mutableListOf<String>()
            var cursor = 0
            while (true) {
                val start = markdown.indexOf("<thinking>\n", cursor)
                if (start < 0) break
                val contentStart = start + "<thinking>\n".length
                val end = markdown.indexOf("\n</thinking>", contentStart)
                val value = if (end < 0) markdown.substring(contentStart).trim() else markdown.substring(contentStart, end).trim()
                if (value.isNotEmpty()) values += value
                if (end < 0) break
                cursor = end + "\n</thinking>".length
            }
            return values
        }

        private fun removeReasoning(markdown: String): String {
            var result = markdown
            while (true) {
                val start = result.indexOf("<thinking>\n")
                if (start < 0) break
                val end = result.indexOf("\n</thinking>", start + 11)
                result = if (end < 0) result.substring(0, start)
                else result.removeRange(start, end + "\n</thinking>".length)
            }
            return result
        }
    }
}

/**
 * Consecutive tool calls shown as one folded row: «Выполняется · N» while any call is unfinished,
 * «Выполнено · N» once all are. A run is found among the loaded entries; [first] is its entry index.
 */
data class NativeToolRun(val first: Int, val count: Int) {
    val indices: IntRange get() = first until first + count

    fun title(running: Boolean): String = (if (running) "Выполняется" else "Выполнено") + " · $count"

    /** `entries[i]` is entry `start + i`. */
    fun running(entries: List<String>, start: Int): Boolean =
        indices.any { index -> entries.getOrNull(index - start)?.let(::isRunning) == true }

    companion object {
        private val notToolPrefixes = listOf("## User", "## Assistant", "## Input Requested", "## Plan", "## Context Compaction")
        private val finishedStatuses = setOf("completed", "failed", "rejected", "canceled", "cancelled")

        /** Cheap enough to ask about every neighbour of a row; only reasoning-bearing entries are parsed in full. */
        fun isTool(markdown: String): Boolean {
            if (notToolPrefixes.any { markdown.startsWith(it) }) return false
            if (markdown.contains("<thinking>\n")) return NativeEntry.parse(markdown).kind == EntryKind.TOOL
            return markdown.trimStart().startsWith("**Tool Call: ")
        }

        /** A call with a status that is not final (In Progress, Pending, Waiting for confirmation) is still running. */
        fun isRunning(markdown: String): Boolean {
            val line = markdown.take(400).lineSequence().firstOrNull { it.startsWith("Status: ") } ?: return false
            return line.removePrefix("Status: ").trim().lowercase() !in finishedStatuses
        }

        /** The run holding entry [index], or null when that entry is not a tool call. */
        fun containing(index: Int, entries: List<String>, start: Int): NativeToolRun? {
            val offset = index - start
            if (offset !in entries.indices || !isTool(entries[offset])) return null
            var low = offset
            while (low > 0 && isTool(entries[low - 1])) low--
            var high = offset
            while (high + 1 < entries.size && isTool(entries[high + 1])) high++
            return NativeToolRun(start + low, high - low + 1)
        }
    }
}
