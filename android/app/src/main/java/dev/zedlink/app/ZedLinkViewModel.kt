package dev.zedlink.app

import android.app.Application
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import okhttp3.WebSocket

data class AppState(
    val profile: ConnectionProfile? = null,
    val profiles: List<ConnectionProfile> = emptyList(),
    val targets: List<ZedTarget> = emptyList(),
    val targetId: String? = null,
    val status: String = "Offline",
    val live: Boolean = false,
    val connecting: Boolean = false,
    val connectionBusy: Boolean = false,
    val connectionIssue: String = "",
    val threads: List<NativeThread> = emptyList(),
    val pinnedThreads: Set<String> = emptySet(),
    val recentThreadIds: List<String> = emptyList(),
    val updatedThreads: Set<String> = emptySet(),
    val selectedThreadId: String? = null,
    val snapshot: ThreadSnapshot? = null,
    val commands: List<NativeCommand> = emptyList(),
    val localConfirmation: NativeCommand? = null,
    /** Set when the draft is longer than Zed accepts; the composer offers to send it as a file. */
    val longTextOffer: String? = null,
    val createAgents: List<AgentOption> = emptyList(),
    val creatingThread: Boolean = false,
    val capabilities: Set<String> = emptySet(),
    val instanceId: String? = null,
    val epoch: String? = null,
    val draft: String = "",
    val delivery: String = "",
    val issue: String = "",
    val sending: Boolean = false,
    val elicitations: List<NativeElicitation> = emptyList(),
    val resolvingElicitations: Set<String> = emptySet(),
    val queuedMessages: List<NativeQueueEntry> = emptyList(),
    val editReview: NativeEditReview? = null,
    val threadSettings: NativeThreadSettings? = null,
    val projectFiles: List<NativeProjectFile> = emptyList(),
    val changes: List<NativeChange> = emptyList(),
    val changesRevision: String? = null,
    val terminals: List<NativeTerminal> = emptyList(),
    val terminalSnapshot: NativeTerminalSnapshot? = null,
    val terminalInputPending: Boolean = false,
    val creatingTerminal: Boolean = false,
    val terminalInputUncertain: Boolean = false,
    val terminalDelivery: String = "",
    val terminalAcceptedDraft: String? = null,
    val configuredTasks: List<NativeConfiguredTask> = emptyList(),
    val debuggerCatalog: List<NativeDebugScenario> = emptyList(),
    val debuggerSessions: List<NativeDebuggerSession> = emptyList(),
    val notificationsEnabled: Boolean = false,
    val appearance: String = "dark",
    val updatingModel: Boolean = false,
    val projectFolderEntries: List<NativeProjectFile>? = null,
    val projectFolderTruncated: Boolean = false,
    val projectFolderLoading: Boolean = false,
    val projectFolderError: String = "",
    val projectFolderPath: String = "",
    val projectFilesTruncated: Boolean = false,
    val projectFilesLoading: Boolean = false,
    val projectFilesError: String = "",
    val previewReadable: Boolean = false,
    val previewLoading: Boolean = false,
    val previewTruncated: Boolean = false,
    val previewTitle: String = "",
    val previewContent: String = "",
    val previewError: String = "",
    val contextPaths: Set<String> = emptySet(),
    val contextScope: List<String?> = emptyList(),
    val attachments: List<PromptImageAttachment> = emptyList(),
    val supportsImages: Boolean? = null,
    /** Files uploaded into the project for the next message (`project.upload.*`, ProjectUploader.kt). */
    val uploads: List<ComposerUpload> = emptyList(),
)

internal fun AppState.clearProjectAccess() = copy(
    contextPaths = emptySet(), contextScope = emptyList(), attachments = emptyList(), supportsImages = null,
    projectFiles = emptyList(), projectFilesLoading = false, projectFilesError = "", projectFilesTruncated = false,
    projectFolderEntries = null, projectFolderPath = "", projectFolderLoading = false, projectFolderError = "", projectFolderTruncated = false,
    previewTitle = "", previewContent = "", previewLoading = false, previewReadable = false, previewError = "", previewTruncated = false,
    terminalSnapshot = null, terminals = emptyList(), terminalInputPending = false, terminalInputUncertain = false,
    terminalDelivery = "", terminalAcceptedDraft = null, uploads = emptyList(),
)

internal fun projectAccessScope(state: AppState) = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
internal fun terminalDraftKey(state: AppState) = "draft.${state.profile?.gatewayId}.${state.targetId}.${state.instanceId}.${state.epoch}.${state.terminalSnapshot?.terminal?.id}"

class ZedLinkViewModel(application: Application) : AndroidViewModel(application) {
    private val terminalPreferences = application.getSharedPreferences("zedlink-terminal", 0)
    private val stateHolder = mutableStateOf(AppState())
    /**
     * Every change passes here, so errors shown to the user are reported in one place (Telemetry.kt)
     * and also go to the error journal (`ErrorLog`).
     */
    var state: AppState
        get() = stateHolder.value
        private set(value) {
            val previous = stateHolder.value
            stateHolder.value = value
            reportStateChange(previous, value)
            if (value.issue.isNotBlank() && value.issue != previous.issue) ErrorLog.recordNotice("экран", value.issue)
            if (value.connectionIssue.isNotBlank() && value.connectionIssue != previous.connectionIssue) ErrorLog.recordNotice("подключение", value.connectionIssue)
        }
    var notificationRevision by mutableStateOf(0)
        private set
    var notificationMessage by mutableStateOf("")
        private set
    fun notificationPermissionResult(allowed: Boolean) {
        notificationRevision++
        notificationMessage = if (allowed) "" else "Permission was not granted. Allow notifications in Android Settings."
        if (allowed) enableNotifications()
    }
    // Only UI lifecycle state is saved; pairing secrets remain memory-only.
    var pairingScanInFlight by mutableStateOf(false)
    var pairingScanIssue by mutableStateOf("")
        private set
    fun clearPairingScanIssue() { pairingScanIssue = "" }
    fun reportPairingScanIssue(message: String) {
        pairingScanInFlight = false
        pairingScanIssue = message
        reportNotice("pairingScanIssue", message)
        state = state.clearProjectAccess().copy(selectedThreadId = null)
        pairingImportPending = true
        pairingImportRevision++
    }
    var pairingImportPending by mutableStateOf(false)
    var pairingImportRevision by mutableStateOf(0)
        private set
    /** Files or text shared into ZLink («Поделиться»), waiting for a thread to attach to. */
    var sharedInbox by mutableStateOf<SharedInbox?>(null)

    /** A scanned multi-connection invite waiting for «Подключить». */
    var inviteImport by mutableStateOf<List<InviteBundles.Gateway>?>(null)

    fun importPairingLink(value: String) {
        InviteBundles.parse(value)?.let { gateways ->
            pairingScanIssue = ""
            inviteImport = gateways
            state = state.clearProjectAccess().copy(selectedThreadId = null)
            pairingImportRevision++
            return
        }
        runCatching { ConnectionLinks.parse(value) }.onSuccess { (profile, code) ->
            pairingScanIssue = ""
            pairingDraft = ConnectionDraft(name = profile.name, endpoint = profile.endpoint, gateway = profile.gatewayId, code = code.orEmpty(), mesh = profile.meshEndpoint.orEmpty())
            state = state.clearProjectAccess().copy(selectedThreadId = null)
            pairingImportPending = true
            pairingImportRevision++
        }.onFailure { reportPairingScanIssue("Pairing link is invalid. Use the workstation QR or HTTPS pairing link.") }
    }
    var pairingDraft by mutableStateOf(ConnectionDraft())
    val approvalNotifications = ApprovalNotifications(application)
    fun enableNotifications() { approvalNotifications.enable(); state = state.copy(notificationsEnabled = true); approvalNotifications.update(state) }
    fun disableNotifications() { approvalNotifications.disable(); state = state.copy(notificationsEnabled = false) }
    private var directoryRequest = 0
    private var previewRequest = 0
    private var client: GatewayClient? = null
    private var pollJob: Job? = null
    private var connectionJob: Job? = null
    private var connectionGeneration = 0L
    private var eventSocket: WebSocket? = null
    private var eventStreamLive = false
    private var eventStreamGeneration = 0L
    private var pendingId by mutableStateOf<String?>(null)
    private var pendingText by mutableStateOf<String?>(null)
    private var pendingSteerTurnId: Int? = null
    private var pendingSubmittedDraft: String? = null
    private var pendingUploadRefs: List<String> = emptyList()
    private var lastReconcile = 0L
    private var pendingScope: List<String?>? = null
    private var pendingContextPaths: Set<String> = emptySet()
    private var pendingAttachments: List<PromptImageAttachment> = emptyList()
    private var pendingLocalConfirmed = false
    private var localConfirmationScope: List<String?>? = null
    private var localConfirmationText = ""
    private var lastCommandsRefresh = 0L
    private val preferences = application.getSharedPreferences("zedlink-profile", 0)
    /** Unread, limits, autopilot, machines and feed of every saved gateway (one client per profile). */
    val extras = GatewayExtrasStore(application, viewModelScope)
    private var extrasJob: Job? = null
    private var lastMarkedSequence: Pair<String, Int>? = null
    // Lists stream: tabs with their stacks, Сводка, workspaces of the active connection, Zed control.
    val navigator = AppNavigator()
    val summary = SummaryStore(application, viewModelScope)
    val workspaces = SessionWorkspaces(application, this)
    /** Self-update from GitHub Releases (AppUpdater.kt). */
    val updates = AppUpdater(application, viewModelScope)

    /** `thread.list` of the active connection now (the poll would pick it up within seconds). */
    suspend fun reloadThreads() { runCatching { loadThreads() } }

    /** Connects to `profile` (and Zed `targetId`) unless that is already the live connection; true once live there. */
    suspend fun connectAndWait(profile: ConnectionProfile, targetId: String?): Boolean {
        connectionJob?.join()
        val same = state.profile?.gatewayId.equals(profile.gatewayId, true)
        when {
            same && (targetId == null || targetId == state.targetId) -> if (!state.live) connect()
            same -> if (state.targets.any { it.id == targetId && it.available }) selectTarget(targetId!!) else return false
            else -> {
                if (targetId != null) preferences.edit().putString("target.${profile.gatewayId}", targetId).apply()
                connect(profile)
            }
        }
        connectionJob?.join()
        return state.live && state.profile?.gatewayId.equals(profile.gatewayId, true) && (targetId == null || state.targetId == targetId)
    }

    /** Pins of any connection; the active one also updates the Sessions list state. */
    fun setPin(gatewayId: String, targetId: String, threadId: String, pinned: Boolean) {
        if (state.profile?.gatewayId.equals(gatewayId, true) && state.targetId == targetId) {
            if ((threadId in state.pinnedThreads) != pinned) toggleSessionPin(threadId)
            SessionPins.bump()
        } else SessionPins.set(preferences, gatewayId, targetId, threadId, pinned)
    }

    fun isArchived(gatewayId: String, targetId: String, threadId: String): Boolean {
        SessionArchive.revision
        return SessionArchive.isArchived(preferences, gatewayId, targetId, threadId)
    }

    /** Moves a thread to the phone's archive (unpinning it) or brings it back; Zed keeps the thread as it is. */
    fun setArchived(gatewayId: String, targetId: String, threadId: String, archived: Boolean) {
        if (archived) setPin(gatewayId, targetId, threadId, false)
        SessionArchive.set(preferences, gatewayId, targetId, threadId, archived)
    }
    /** Conversation reading state: thread recovery, saved copies, closed projects, session controls (ConversationTalk.kt). */
    val talk = ConversationTalk()
    /** `zed.status/start/restart` for the current gateway + target (ZedControl.kt). */
    val zed = ZedController(viewModelScope, { zedClient() }, { listOf(state.profile?.gatewayId?.lowercase(), state.targetId).joinToString("\n") },
        { state.live }, { state.connecting || state.connectionBusy }, { connect() })

    /** Refreshes every saved gateway's local state now, then once a minute while the app is open. */
    fun startExtrasRefresh() {
        if (extrasJob?.isActive == true) return
        extrasJob = viewModelScope.launch {
            while (isActive) {
                runCatching { extras.refresh(state.profiles, state.profile) }
                runCatching { refreshSummary() }
                delay(60_000)
            }
        }
    }

    fun stopExtrasRefresh() { extrasJob?.cancel(); extrasJob = null }

    /** Сводка: the threads of every saved gateway and Zed target, not only the connected one. */
    suspend fun refreshSummary() {
        val profiles = GatewayExtrasStore.gateways(state.profiles, state.profile)
        summary.refresh(profiles) { profile, target -> GatewayClient(profile, TokenVault.read(getApplication(), profile.gatewayId), target) }
    }

    /** Сводка: asks Zed to reconnect a remote project its window shows as disconnected. */
    suspend fun reconnectProject(project: DisconnectedProject) {
        val profiles = GatewayExtrasStore.gateways(state.profiles, state.profile)
        summary.reconnect(project, profiles) { profile, target -> GatewayClient(profile, TokenVault.read(getApplication(), profile.gatewayId), target) }
    }

    init {
        ErrorLog.attach(application)
        // Remember which of a profile's two addresses worked, so the next launch starts there.
        EndpointSelection.onChange = { profileId, endpoint ->
            viewModelScope.launch(Dispatchers.Main) { rememberWorkingEndpoint(profileId, endpoint) }
        }
        val saved = loadProfiles()
        val preferred = loadProfile(saved)
        state = state.copy(profile = preferred, profiles = saved, notificationsEnabled = approvalNotifications.enabled, appearance = preferences.getString("appearance", "dark") ?: "dark")
        preferred?.let { profile ->
            if (TokenVault.read(application, profile.gatewayId) != null) connect()
        }
    }

    fun setAppearance(value: String) {
        if (value !in setOf("system", "dark", "light")) return
        preferences.edit().putString("appearance", value).apply()
        state = state.copy(appearance = value)
    }

    fun applyPairingLink(text: String): Pair<ConnectionProfile, String?> = GatewayClient.profileFromPairingLink(text)

    fun pair(profile: ConnectionProfile, code: String, deviceName: String, finished: (Boolean) -> Unit = {}) = viewModelScope.launch {
        if (state.connectionBusy || state.connecting) return@launch
        val generation = connectionGeneration
        state = state.copy(connectionBusy = true, connectionIssue = "")
        try {
            val (_, token) = GatewayClient(profile, null).pair(code.trim(), deviceName.trim().ifBlank { "Android" })
            if (generation != connectionGeneration) return@launch
            TokenVault.write(getApplication(), profile.gatewayId, token)
            val saved = saveProfile(profile)
            state = state.copy(profiles = loadProfiles(), connectionBusy = false)
            connect(saved)
            finished(true)
        } catch (error: Exception) {
            if (generation == connectionGeneration) {
                state = state.copy(connectionIssue = connectionFailure(error))
                finished(false)
            }
        } finally { state = state.copy(connectionBusy = false) }
    }

    /**
     * Pairs with every gateway of a scanned invite and saves all its addresses. A gateway this phone
     * is already paired with keeps its credential. Reports each gateway's result through `progress`.
     */
    fun importInvite(gateways: List<InviteBundles.Gateway>, deviceName: String, progress: (String, Boolean, String) -> Unit,
                     finished: () -> Unit) = viewModelScope.launch {
        if (state.connectionBusy || state.connecting) { finished(); return@launch }
        state = state.copy(connectionBusy = true, connectionIssue = "")
        var first: ConnectionProfile? = null
        try {
            for (gateway in gateways) {
                val profiles = InviteBundles.profiles(gateway)
                val lead = profiles.firstOrNull() ?: continue
                try {
                    val message = if (TokenVault.read(getApplication(), gateway.id) != null) "Уже спарено, адреса добавлены" else {
                        val (_, token) = GatewayClient(lead, null).pair(gateway.code, deviceName.trim().ifBlank { "Android" })
                        TokenVault.write(getApplication(), gateway.id, token)
                        "Спарено"
                    }
                    profiles.forEach { profile -> saveProfile(profile).also { if (first == null) first = it } }
                    progress(gateway.id, true, message)
                } catch (error: Exception) { progress(gateway.id, false, connectionFailure(error)) }
            }
            state = state.copy(profiles = loadProfiles())
        } finally { state = state.copy(connectionBusy = false) }
        first?.let { connect(it) }
        finished()
    }

    fun updateRoute(profile: ConnectionProfile, finished: (Boolean) -> Unit = {}) = viewModelScope.launch {
        if (state.connectionBusy || state.connecting) return@launch
        val generation = connectionGeneration
        state = state.copy(connectionBusy = true, connectionIssue = "")
        try {
            val observed = GatewayClient(profile, null).gatewayId()
            if (generation != connectionGeneration) return@launch
            if (!observed.equals(profile.gatewayId, ignoreCase = true)) throw GatewayException("This address belongs to a different gateway. No credential was sent.")
            if (TokenVault.read(getApplication(), profile.gatewayId) == null) throw GatewayException("The saved credential is missing. Pair this device again.")
            val saved = saveProfile(profile)
            state = state.copy(profiles = loadProfiles(), connectionBusy = false)
            connect(saved)
            finished(true)
        } catch (error: Exception) {
            if (generation == connectionGeneration) { state = state.copy(connectionIssue = connectionFailure(error)); finished(false) }
        } finally { state = state.copy(connectionBusy = false) }
    }

    fun connect() {
        if (connectionJob?.isActive == true || state.connectionBusy) return
        requestedTerminalId = null
        // Cold-start notification intents consume their receipt after ViewModel initialization.
        approvalNotifications.clear(preserveReceipts = true)
        val profile = state.profile ?: return
        pollJob?.cancel(); eventSocket?.cancel()
        val generation = ++connectionGeneration
        client = null; eventStreamLive = false
        zed.ensureMonitor()
        val token = TokenVault.read(getApplication(), profile.gatewayId) ?: run {
            state = state.copy(status = "Pair this device", live = false, connecting = false); return
        }
        connectionJob = viewModelScope.launch {
            state = state.copy(status = "Connecting…", live = false, connecting = true, issue = "")
            try {
                val discovery = GatewayClient(profile, token)
                val resumeTarget = state.targetId ?: preferences.getString("target.${profile.gatewayId}", null)
                if (resumeTarget != null && resumeSession(profile, token, resumeTarget, generation)) return@launch
                val registry = discovery.rpc("instance.list")
                if (generation != connectionGeneration) return@launch
                val targets = registry.optJSONArray("targets").objects().mapNotNull { row ->
                    val id = row.optString("target_id")
                    val label = row.optString("label")
                    if (id.isBlank() || label.isBlank()) null else ZedTarget(id, label, row.optBoolean("available"))
                }
                if (targets.isEmpty()) throw GatewayException("This gateway has no configured Zed targets.")
                val savedTarget = preferences.getString("target.${profile.gatewayId}", null)
                val preferredTarget = state.targetId ?: savedTarget ?: registry.optString("default_target_id").takeIf { it.isNotBlank() }
                // Show the discovered choices even when a formerly selected workspace was removed.
                state = state.copy(targets = targets)
                val selectedTarget = if (preferredTarget != null) {
                    targets.firstOrNull { it.id == preferredTarget }
                        ?: run {
                            state = state.clearProjectAccess().copy(targetId = null, instanceId = null, epoch = null,
                                selectedThreadId = null, threads = emptyList(), snapshot = null, capabilities = emptySet(),
                                commands = emptyList(), elicitations = emptyList(), queuedMessages = emptyList(), editReview = null)
                            throw GatewayException("The saved workspace is no longer configured. Choose a workspace in Connections.")
                        }
                } else targets.firstOrNull { it.available } ?: targets.first()
                preferences.edit().putString("target.${profile.gatewayId}", selectedTarget.id).apply()
                val next = GatewayClient(profile, token, selectedTarget.id)
                val info = next.rpc("instance.info")
                if (generation != connectionGeneration) return@launch
                client = next
                val sameEpoch = state.targetId == selectedTarget.id && state.instanceId == info.getString("instance_id") && state.epoch == info.getString("epoch")
                if (!sameEpoch) state = state.clearProjectAccess().copy(
                    snapshot = null,
                    commands = emptyList(),
                    threadSettings = null,
                    elicitations = emptyList(),
                    queuedMessages = emptyList(),
                    editReview = null,
                )
                state = state.copy(
                    status = "Loading sessions…", live = false, connecting = true,
                    targets = targets, targetId = selectedTarget.id,
                    instanceId = info.getString("instance_id"), epoch = info.getString("epoch"),
                    capabilities = info.optJSONArray("capabilities").strings().toSet(), issue = "",
                )
                if (pendingId == null) PendingDelivery.load(preferences, profile.gatewayId, selectedTarget.id)?.let { saved ->
                    // A send from before a relaunch: reconcile by id, never resend.
                    pendingId = saved.id; pendingText = null; pendingSteerTurnId = saved.steerTurnId; pendingSubmittedDraft = null
                    pendingContextPaths = emptySet(); pendingAttachments = emptyList(); pendingUploadRefs = emptyList()
                    pendingScope = listOf(saved.gatewayId, saved.targetId, saved.instanceId, saved.epoch, saved.threadId)
                    state = state.copy(delivery = "Прошлая отправка не подтверждена, проверяю, дошла ли она до Zed…")
                }
                loadCachedConversations()
                val remembered = state.selectedThreadId.also { keptSelection = it }
                loadThreads()
                if (generation != connectionGeneration) return@launch
                if (state.selectedThreadId != null) loadSnapshotUnlessNotLoaded(state.selectedThreadId!!)
                if (generation != connectionGeneration) return@launch
                state = state.copy(status = "Connected to Zed", live = true, connecting = false)
                pollJob = viewModelScope.launch { poll(generation) }
                restoreRememberedThread(remembered, generation)
            } catch (error: Exception) {
                if (generation == connectionGeneration) state = state.copy(status = "Connection failed", live = false, connecting = false, issue = connectionFailure(error))
                // The gateway may be reachable while Zed is closed or hung; `zed.status` tells which.
                if (generation == connectionGeneration) viewModelScope.launch { zed.refreshStatus() }
            }
        }
    }

    fun refresh() = connect()

    // Hooks for the conversation-reading extensions (ConversationTalk.kt, AnswerForwarding.kt).
    internal val generation: Long get() = connectionGeneration
    internal val rpcClient: GatewayClient? get() = client
    internal fun mutate(change: (AppState) -> AppState) { state = change(state) }
    internal suspend fun reloadSnapshot(id: String) = loadSnapshot(id)
    internal suspend fun reloadAuxiliary(id: String) = loadAuxiliaryState(id)

    /** A selection kept across `loadThreads` while Zed has not listed the thread yet (it may be reopened). */
    private var keptSelection: String? = null

    /** `zed.status` works while Zed itself is down, so it needs no live instance, only the gateway token. */
    private fun zedClient(): GatewayClient? {
        val profile = state.profile ?: return null
        client?.takeIf { it.profile.gatewayId == profile.gatewayId }?.let { return it }
        val token = TokenVault.read(getApplication(), profile.gatewayId) ?: return null
        return GatewayClient(profile, token, state.targetId)
    }

    /**
     * `session.resume`: one round trip for instance, threads and pending status of the remembered
     * target. False when the gateway predates it, so the discovery flow runs instead.
     */
    private suspend fun resumeSession(profile: ConnectionProfile, token: String, targetId: String, generation: Long): Boolean {
        val remembered = state.selectedThreadId
        if (pendingId == null) PendingDelivery.load(preferences, profile.gatewayId, targetId)?.let { saved ->
            // A send from before a relaunch: reconcile by id, never resend.
            pendingId = saved.id; pendingText = null; pendingSteerTurnId = saved.steerTurnId; pendingSubmittedDraft = null
            pendingContextPaths = emptySet(); pendingAttachments = emptyList(); pendingUploadRefs = emptyList()
            pendingScope = listOf(saved.gatewayId, saved.targetId, saved.instanceId, saved.epoch, saved.threadId)
            state = state.copy(delivery = "Прошлая отправка не подтверждена, проверяю, дошла ли она до Zed…")
        }
        val params = JSONObject()
        remembered?.let { params.put("thread_id", it) }
        if (state.targetId == targetId && state.instanceId != null && state.epoch != null) params.put("instance_id", state.instanceId).put("epoch", state.epoch)
        pendingId?.let { params.put("pending_request_id", it) }
        val next = GatewayClient(profile, token, targetId)
        val result = try { next.rpc("session.resume", params) } catch (error: GatewayException) {
            if (error.code == "UNKNOWN_TARGET" || GatewayErrors.isUnsupported(error)) return false
            throw error
        }
        if (generation != connectionGeneration) return true
        val instance = result.optString("instance_id").takeIf { it.isNotEmpty() }
        val nextEpoch = result.optString("epoch").takeIf { it.isNotEmpty() }
        val target = result.optJSONObject("target")
        val label = target?.optString("label")?.takeIf { it.isNotEmpty() }
        val rows = result.optJSONArray("threads")
        if (instance == null || nextEpoch == null || target?.optString("target_id") != targetId || label == null || rows == null)
            throw GatewayException("Gateway returned an invalid response.")
        preferences.edit().putString("target.${profile.gatewayId}", targetId).apply()
        client = next
        val sameEpoch = state.targetId == targetId && state.instanceId == instance && state.epoch == nextEpoch
        if (!sameEpoch) state = state.clearProjectAccess().copy(snapshot = null, commands = emptyList(), threadSettings = null,
            elicitations = emptyList(), queuedMessages = emptyList(), editReview = null)
        state = state.copy(status = "Loading sessions…", live = false, connecting = true,
            targets = state.targets.takeIf { list -> list.any { it.id == targetId } } ?: listOf(ZedTarget(targetId, label, true)),
            targetId = targetId, instanceId = instance, epoch = nextEpoch,
            capabilities = result.optJSONArray("capabilities").strings().toSet(), issue = "")
        loadCachedConversations()
        keptSelection = remembered
        loadThreads(JSONObject().put("instance_id", instance).put("epoch", nextEpoch).put("threads", rows))
        if (generation != connectionGeneration) return true
        state.selectedThreadId?.let { loadSnapshotUnlessNotLoaded(it) }
        if (generation != connectionGeneration) return true
        state = state.copy(status = "Connected to Zed", live = true, connecting = false)
        pollJob = viewModelScope.launch { poll(generation) }
        restoreRememberedThread(remembered, generation)
        // The target picker still wants every configured workspace.
        viewModelScope.launch {
            val registry = runCatching { GatewayClient(profile, token).rpc("instance.list") }.getOrNull() ?: return@launch
            if (generation != connectionGeneration) return@launch
            val targets = registry.optJSONArray("targets").objects().mapNotNull { row ->
                val id = row.optString("target_id"); val name = row.optString("label")
                if (id.isBlank() || name.isBlank()) null else ZedTarget(id, name, row.optBoolean("available"))
            }
            if (targets.isNotEmpty()) state = state.copy(targets = targets)
        }
        return true
    }

    /** A thread Zed knows from history but has not loaded yet is recovered once live, not failed here. */
    private suspend fun loadSnapshotUnlessNotLoaded(id: String) {
        try { loadSnapshot(id) } catch (failure: GatewayException) {
            if (!GatewayErrors.isThreadNotLoaded(failure)) throw failure
        }
    }

    /**
     * After connecting: reopens a remembered thread that Zed knows (history or a saved copy) but has
     * not loaded, for example after a Zed restart, and selects it again.
     */
    private fun restoreRememberedThread(id: String?, generation: Long) {
        if (id == null) { keptSelection = null; return }
        viewModelScope.launch {
            try {
                if (generation != connectionGeneration || !state.live) return@launch
                if (state.threads.any { it.id == id }) return@launch
                val known = "thread.open" in state.capabilities &&
                    (talk.cached(id) != null || loadWorkspaceHosts().any { host -> host.projects.any { project -> project.threads.any { it.id == id } } })
                if (generation != connectionGeneration) return@launch
                if (known && recoverThread(id) && generation == connectionGeneration) {
                    keptSelection = null
                    selectThread(id)
                } else if (generation == connectionGeneration && state.selectedThreadId == id && state.threads.none { it.id == id }) {
                    state = state.copy(selectedThreadId = null, snapshot = null)
                }
            } finally { if (keptSelection == id) keptSelection = null }
        }
    }

    fun loadCreateOptions() = viewModelScope.launch {
        if ("thread.create.options" !in state.capabilities) {
            state = state.copy(createAgents = listOf(AgentOption("zed-agent", "Zed Agent", "zed")))
            return@launch
        }
        try {
            val result = client!!.rpc("thread.create.options", JSONObject()
                .put("instance_id", state.instanceId).put("epoch", state.epoch))
            checkIdentity(result)
            val agents = result.optJSONArray("agents").objects().mapNotNull { row ->
                val id = row.optString("id"); val name = row.optString("name")
                if (id.isBlank() || name.isBlank()) null else AgentOption(id, name, row.optString("kind", "external_acp"))
            }
            state = state.copy(createAgents = agents)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun createThread(title: String, agentId: String) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        if (state.creatingThread || "thread.create" !in state.capabilities) return@launch
        val requestId = UUID.randomUUID().toString()
        state = state.copy(creatingThread = true, issue = "")
        try {
            repeat(40) {
                val params = JSONObject().put("instance_id", instance).put("epoch", epoch)
                    .put("title", title.trim().ifEmpty { JSONObject.NULL }).put("agent_id", agentId)
                val result = activeClient.rpc("thread.create", params, requestId)
                if (result.optString("outcome") == "ready" && result.optString("thread_id").isNotBlank()) {
                    val id = result.getString("thread_id")
                    val source = workspaces.settingsSource(agentId, null)
                    loadThreads()
                    if (source != null && source != id) carrySettings(activeClient, source, id)
                    selectThread(id); return@launch
                }
                if (result.optString("outcome") != "creating") throw GatewayException("Zed returned an invalid creation state.")
                delay(250)
            }
            throw GatewayException("Zed is still creating the session. Refresh to check its status.")
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
        finally { state = state.copy(creatingThread = false) }
    }

    fun selectTarget(id: String) {
        if (state.connecting || state.connectionBusy) return
        approvalNotifications.clear(); directoryRequest += 1; previewRequest += 1
        val target = state.targets.firstOrNull { it.id == id && it.available } ?: return
        val profile = state.profile ?: return
        pollJob?.cancel(); client = null; pendingId = null; pendingText = null
        preferences.edit().putString("target.${profile.gatewayId}", target.id).apply()
        state = state.clearProjectAccess().copy(
            targetId = target.id,
            threads = emptyList(),
            selectedThreadId = null,
            updatedThreads = emptySet(),
            pinnedThreads = emptySet(),
            snapshot = null,
            commands = emptyList(),
            instanceId = null,
            epoch = null,
            live = false,
        )
        connect()
    }

    fun connect(profile: ConnectionProfile) {
        if (state.connectionBusy || state.connecting) return
        connectionGeneration++; connectionJob?.cancel(); connectionJob = null
        if (state.profile?.gatewayId?.equals(profile.gatewayId, true) != true) {
            pollJob?.cancel(); client = null; pendingId = null; pendingText = null
            state = state.clearProjectAccess().copy(
                profile = profile,
                threads = emptyList(),
                selectedThreadId = null,
                updatedThreads = emptySet(),
                pinnedThreads = emptySet(),
                snapshot = null,
                commands = emptyList(),
                capabilities = emptySet(),
                targets = emptyList(),
                targetId = null,
                instanceId = null,
                epoch = null,
                issue = "",
                delivery = "",
            )
        }
        state = state.copy(profile = profile)
        preferences.edit().putString("active_profile", profile.id).putString("active_gateway", profile.gatewayId).apply()
        connect()
    }

    fun selectThread(id: String) = viewModelScope.launch {
        if (state.selectedThreadId != id) { childHistory.clear(); talk.projectNotOpen = false; talk.controlsIssue = "" }
        // Known from history or a saved copy, but not loaded in Zed: load it first.
        if (state.threads.none { it.id == id } && !(state.live && recoverThread(id))) return@launch
        val recent = (listOf(id) + state.recentThreadIds.filter { it != id }).take(20)
        preferences.edit().putString(sessionRecentKey(), recent.joinToString("\n")).apply()
        val generation = connectionGeneration
        val draft = draftStorageKey(state.profile?.gatewayId, state.targetId, id)?.let { preferences.getString(it, "") }.orEmpty()
        previewRequest += 1; directoryRequest += 1
        state = state.clearProjectAccess().copy(
            selectedThreadId = id,
            recentThreadIds = recent,
            snapshot = null,
            commands = emptyList(),
            elicitations = emptyList(),
            queuedMessages = emptyList(),
            editReview = null,
            threadSettings = null,
            draft = draft,
            issue = "",
            sending = false,
            updatedThreads = state.updatedThreads - id,
        )
        runCatching { loadSnapshotRecovering(id); if (generation == connectionGeneration && state.selectedThreadId == id) loadCommands(id) }
            .onFailure { if (generation == connectionGeneration && state.selectedThreadId == id) state = state.copy(issue = it.message.orEmpty()) }
        if (generation == connectionGeneration && state.selectedThreadId == id) startEventStream(id)
    }

    fun closeThread() { eventStreamGeneration++; approvalNotifications.clear(); eventSocket?.cancel(); eventSocket = null; eventStreamLive = false; state = state.clearProjectAccess().copy(selectedThreadId = null, snapshot = null, commands = emptyList()) }

    private fun startEventStream(threadId: String) {
        val streamGeneration = ++eventStreamGeneration
        eventSocket?.cancel()
        val activeClient = client ?: return
        val generation = connectionGeneration
        eventSocket = activeClient.eventStream(threadId, state.snapshot?.lastSequence ?: 0, { result ->
            viewModelScope.launch {
                if (streamGeneration != eventStreamGeneration || generation != connectionGeneration || activeClient !== client || state.selectedThreadId != threadId) return@launch
                eventStreamLive = true
                runCatching {
                    checkIdentity(result)
                    approvalNotifications.notifyTurnEvents(state, threadId, result.optJSONArray("events").objects())
                    loadSnapshot(threadId)
                }
                    .onFailure { state = state.copy(issue = it.message.orEmpty()) }
            }
        }, { error -> viewModelScope.launch {
            if (streamGeneration != eventStreamGeneration || generation != connectionGeneration || activeClient !== client || state.selectedThreadId != threadId) return@launch
            eventStreamLive = false
            // Zed unloaded the thread (restart): reopen it, then the next stream starts from a fresh snapshot.
            if (GatewayErrors.isThreadNotLoaded(error) && "thread.open" in state.capabilities && recoverThread(threadId)) {
                runCatching { loadSnapshotRecovering(threadId) }
                if (streamGeneration == eventStreamGeneration && generation == connectionGeneration && state.selectedThreadId == threadId) startEventStream(threadId)
                return@launch
            }
            if (state.selectedThreadId == threadId) {
                state = state.copy(issue = "Live updates reconnecting: ${error.message}")
                delay(1_500)
                if (streamGeneration == eventStreamGeneration && generation == connectionGeneration && activeClient === client && state.selectedThreadId == threadId && !eventStreamLive) startEventStream(threadId)
            }
        } })
    }

    fun renameSelectedThread(proposedTitle: String) = viewModelScope.launch {
        val title = proposedTitle.trim()
        val activeClient = client ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        if (title.isEmpty() || "thread.rename" !in state.capabilities) return@launch
        try {
            val result = activeClient.rpc("thread.rename", JSONObject()
                .put("instance_id", instance).put("epoch", epoch)
                .put("thread_id", threadId).put("title", title))
            if (result.optString("outcome") != "requested") throw GatewayException("Zed did not accept the title change.")
            loadThreads()
            state = state.copy(delivery = "Session renamed in desktop Zed.", issue = "")
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun unexposeSelectedThread() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        if ("thread.unexpose" !in state.capabilities) return@launch
        try {
            val result = activeClient.rpc("thread.unexpose", JSONObject()
                .put("instance_id", instance).put("epoch", epoch).put("thread_id", threadId))
            if (result.optString("outcome") != "unexposed") throw GatewayException("Zed did not stop exposure.")
            forgetCachedConversation(threadId)
            state = state.copy(selectedThreadId = null, snapshot = null, commands = emptyList(),
                delivery = "Remote exposure stopped. The Agent thread remains open in desktop Zed.", issue = "")
            loadThreads()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun setDraft(value: String) {
        state = state.copy(draft = value)
        draftStorageKey(state.profile?.gatewayId, state.targetId, state.selectedThreadId)?.let { preferences.edit().putString(it, value).apply() }
    }

    fun reportIssue(message: String) { state = state.copy(issue = message) }

    fun addImage(data: ByteArray) {
        if (ProjectUploader.CAPABILITY in state.capabilities) {
            if (state.supportsImages == false) { reportIssue("The selected model does not support images."); return }
            addUpload(ProjectUploader.photoName(), "image/jpeg", data)
            return
        }
        if ("thread.attachments" !in state.capabilities || state.supportsImages == false) {
            reportIssue("This thread or model does not support image attachments.")
            return
        }
        if (data.size > 1024 * 1024 || state.attachments.size + state.contextPaths.size >= 8) {
            reportIssue("Use at most eight attachments, each image up to 1 MiB.")
            return
        }
        state = state.copy(attachments = state.attachments + PromptImageAttachment(
            name = "image-${state.attachments.size + 1}.jpg", mimeType = "image/jpeg", data = data))
    }

    fun removeImage(id: String) { state = state.copy(attachments = state.attachments.filterNot { it.id == id }) }

    fun insertCommand(command: NativeCommand) = setDraft("/${command.name}${if (command.requiresArgument) " " else ""}")

    fun prepareSubagentTask() = setDraft("Use the native spawn_agent tool to delegate the following task to a child Zed Agent. Keep the child scoped to this project and return its result in this conversation:\n\nTask: ")

    fun dismissLocalCommand() { state = state.copy(localConfirmation = null) }
    fun confirmLocalCommand() {
        if (state.localConfirmation == null || state.draft.trim() != localConfirmationText || localConfirmationScope != listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) { dismissLocalCommand(); return }
        dismissLocalCommand(); send(localConfirmed = true)
    }

    /** `interrupting`: if Zed queues the message, "Send Now" it, which stops the running turn. */
    fun send(localConfirmed: Boolean = false, interrupting: Boolean = false, steering: Boolean = false) = viewModelScope.launch {
        val text = state.draft.trim()
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        val activeClient = client ?: return@launch
        val generation = connectionGeneration
        val submissionScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
        val submittedDraft = state.draft
        val steerTurnId = if (steering) state.snapshot?.currentTurnId else null
        if (steering && (!SendAvailability.of(state, pendingId != null, false).canSteer || steerTurnId == null)) {
            state = state.copy(issue = "Steer недоступен для текущего хода."); return@launch
        }
        fun current() = generation == connectionGeneration && activeClient === client &&
            submissionScope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (pendingId != null && pendingScope == submissionScope && !state.sending) {
            state = state.copy(delivery = "Delivery unknown: retry the original request before sending another message.")
            return@launch
        }
        if (state.uploads.any { it.isUploading }) { state = state.copy(issue = "Wait for the uploads to finish, or remove them."); return@launch }
        val uploadRefs = state.uploads.mapNotNull { it.ref }
        if ((text.isEmpty() && state.attachments.isEmpty() && state.contextPaths.isEmpty() && uploadRefs.isEmpty()) || state.sending || !state.live) return@launch
        val command = state.commands.firstOrNull { "/${it.name}" == text && it.execution == "local" }
        if (command != null && (state.contextPaths.isNotEmpty() || state.attachments.isNotEmpty() || uploadRefs.isNotEmpty())) { state = state.copy(issue = "Run local commands without attachments."); return@launch }
        if (command != null && !localConfirmed) {
            localConfirmationText = text
            localConfirmationScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
            state = state.copy(localConfirmation = command); return@launch
        }
        if (state.attachments.isNotEmpty() || state.contextPaths.isNotEmpty() || uploadRefs.isNotEmpty()) {
            val first = text.split(Regex("\\s+")).firstOrNull().orEmpty()
            if (state.commands.any { "/${it.name}" == first && it.category == "native" }) {
                state = state.copy(issue = "Send attachments with a normal prompt; run the native slash command separately."); return@launch
            }
        }
        if (state.contextPaths.isNotEmpty() && scopedAttachments(state.contextPaths, state.contextScope, projectAccessScope(state)).isEmpty()) {
            state = state.copy(contextPaths = emptySet(), contextScope = emptyList(), issue = "Attached files belong to another session. Select files again before sending.")
            return@launch
        }
        if (state.contextPaths.isNotEmpty() && "thread.attachments" !in state.capabilities) {
            state = state.copy(contextPaths = emptySet(), contextScope = emptyList(), issue = "Prompt attachments are unavailable in this Zed session. Your message was not sent; send it without attachments or enable them in desktop Zed.")
            return@launch
        }
        if (state.attachments.isNotEmpty() && ("thread.attachments" !in state.capabilities || (state.supportsImages == false && state.attachments.any { it.mimeType.startsWith("image/") }))) {
            state = state.copy(issue = "The selected model does not support images. Remove the image or select a supported model.")
            return@launch
        }
        if (!MessageText.fits(text, state.capabilities)) {
            state = state.copy(longTextOffer = MessageText.tooLongMessage(text, state.capabilities)); return@launch
        }
        val attachmentNames = state.attachments.map { it.name } + state.contextPaths.sorted().map { it.substringAfterLast('/') } +
            state.uploads.filter { it.ref != null }.map { it.name }
        val sentText = MessageText.text(text, attachmentNames, state.capabilities)
        pendingLocalConfirmed = localConfirmed
        val requestId = UUID.randomUUID().toString()
        pendingId = requestId; pendingText = sentText
        pendingSteerTurnId = steerTurnId; pendingSubmittedDraft = submittedDraft
        pendingScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
        pendingContextPaths = state.contextPaths.toSet()
        pendingAttachments = state.attachments.toList()
        pendingUploadRefs = uploadRefs
        PendingDelivery.save(preferences, PendingDelivery(requestId, state.profile?.gatewayId, state.targetId, instance, epoch, threadId, steerTurnId))
        state = state.copy(sending = true, delivery = "Sending to native Zed…")
        try {
            val result = ServerActivity.around("Отправляю сообщение…") {
                activeClient.rpc("thread.send", submissionParams(instance, epoch, threadId, sentText), requestId)
            }
            if (!current() || pendingId != requestId) return@launch
            AutopilotInterception.message(result)?.let { note ->
                // `/auto …` was handled by the gateway and never reached the agent: no receipt to
                // wait for, the draft is done.
                settlePending()
                if (state.draft == submittedDraft) setDraft("")
                state = state.copy(sending = false, delivery = "")
                showAutopilotNote(note)
                return@launch
            }
            if (steerTurnId != null) {
                state = state.copy(sending = false, delivery = "Steer отправлен, ожидается подтверждение агента.")
                reconcileDelivery()
                return@launch
            }
            settlePending()
            if (state.draft == submittedDraft) setDraft("")
            val sentImageIds = pendingAttachments.map { it.id }.toSet()
            val sentRefs = uploadRefs.toSet()
            state = state.copy(sending = false, contextPaths = if (state.contextPaths == pendingContextPaths) emptySet() else state.contextPaths,
                attachments = state.attachments.filterNot { it.id in sentImageIds },
                uploads = state.uploads.filterNot { it.ref in sentRefs },
                delivery = if (result.optString("outcome") == "queued")
                "Queued in desktop Zed." else "Received by desktop Zed. Watching native progress.")
            if (result.optString("outcome") == "local_completed" || result.optString("outcome") == "desktop_review_required") {
                state = state.copy(delivery = if (text == "/not-helpful") "Complete the feedback form in desktop Zed." else "Desktop action completed.")
                if (text == "/remote-control") { closeThread(); loadThreads(); return@launch }
            }
            if (result.optString("outcome") == "queued") {
                val entryId = ExtrasJson.int(result.opt("queue_entry_id"))
                if (interrupting && entryId != null) sendQueuedNow(NativeQueueEntry(-1, "", false, entryId))
                else showAutopilotNote("Агент занят: сообщение добавлено в очередь Zed.")
            }
            loadSnapshot(threadId)
        } catch (error: Exception) {
            if (!current() || pendingId != requestId) return@launch
            val refusal = MessageText.refusal((error as? GatewayException)?.code)
            if (refusal != null) {
                // Zed checked the message and refused it: nothing was delivered, and the same
                // request would be refused again. The draft and attachments stay for editing.
                settlePending()
                state = state.copy(sending = false, delivery = "", issue = refusal)
                return@launch
            }
            state = state.copy(sending = false, delivery = "Delivery unknown: ${error.message}. Check desktop Zed before retrying.")
        }
    }

    private fun submissionParams(instance: String, epoch: String, threadId: String, text: String): JSONObject =
        JSONObject().put("instance_id", instance).put("epoch", epoch).put("thread_id", threadId).put("text", text).apply {
            if (pendingContextPaths.isNotEmpty()) put("context_paths", JSONArray(pendingContextPaths.toList()))
            if (pendingAttachments.isNotEmpty()) put("uploads", JSONArray(pendingAttachments.map { image -> JSONObject()
                .put("name", image.name).put("mime_type", image.mimeType)
                .put("data", Base64.encodeToString(image.data, Base64.NO_WRAP)) }))
            if (pendingUploadRefs.isNotEmpty()) put("upload_refs", JSONArray(pendingUploadRefs))
            if (pendingLocalConfirmed) put("local_confirmed", true)
            pendingSteerTurnId?.let { put("steer_turn_id", it) }
        }

    private fun settlePending() {
        pendingId = null; pendingText = null; pendingSteerTurnId = null; pendingSubmittedDraft = null; pendingUploadRefs = emptyList()
        PendingDelivery.clear(preferences, state.profile?.gatewayId, state.targetId)
    }

    /** Resends the same request id, only on the user's tap: the gateway never runs it twice. */
    fun retryPending() = viewModelScope.launch {
        val id = pendingId ?: return@launch
        val text = pendingText ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val instance = state.instanceId ?: return@launch
        val epoch = state.epoch ?: return@launch
        val activeClient = client ?: return@launch
        if (state.sending || !state.live) return@launch
        val generation = connectionGeneration
        val retryScope = listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)
        val retryDraft = state.draft
        fun current() = generation == connectionGeneration && activeClient === client && pendingId == id &&
            retryScope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (pendingScope != listOf(state.profile?.gatewayId, state.targetId, instance, epoch, threadId)) {
            state = state.copy(delivery = "Delivery remains unknown for the original Zed instance/session. The request was not resent.")
            return@launch
        }
        state = state.copy(sending = true)
        try {
            val result = ServerActivity.around("Отправляю сообщение…") {
                activeClient.rpc("thread.send", submissionParams(instance, epoch, threadId, text), id)
            }
            if (!current()) return@launch
            if (pendingSteerTurnId != null) {
                state = state.copy(sending = false, delivery = "Steer отправлен, ожидается подтверждение агента.")
                reconcileDelivery()
                return@launch
            }
            val sentRefs = pendingUploadRefs.toSet()
            settlePending()
            if (state.draft == retryDraft && retryDraft.trim() == text) setDraft("")
            val sentImageIds = pendingAttachments.map { it.id }.toSet()
            state = state.copy(sending = false, attachments = state.attachments.filterNot { it.id in sentImageIds },
                uploads = state.uploads.filterNot { it.ref in sentRefs }, delivery = "Request reached desktop Zed.")
            AutopilotInterception.message(result)?.let { state = state.copy(delivery = ""); showAutopilotNote(it) }
            loadSnapshot(threadId)
        } catch (error: Exception) {
            if (!current()) return@launch
            val refusal = MessageText.refusal((error as? GatewayException)?.code)
            if (refusal != null) settlePending()
            state = state.copy(sending = false, delivery = if (refusal != null) "" else state.delivery, issue = refusal ?: error.message.orEmpty())
        }
    }

    /** `request.status` for a send whose answer was lost. It never resends anything. */
    fun reconcilePending() = viewModelScope.launch { reconcileDelivery() }

    private suspend fun reconcileDelivery() {
        if (state.sending) return
        val id = pendingId ?: return
        val scope = pendingScope ?: return
        val activeClient = client ?: return
        val generation = connectionGeneration
        lastReconcile = System.currentTimeMillis()
        if (scope.getOrNull(2) != state.instanceId || scope.getOrNull(3) != state.epoch) {
            state = state.copy(delivery = "Zed перезапускался: дошло ли прошлое сообщение, неизвестно. Проверьте тред и сбросьте.")
            return
        }
        try {
            val result = activeClient.rpc("request.status", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3]).put("original_request_id", id))
            if (pendingId != id || generation != connectionGeneration || activeClient !== client || pendingScope != scope) return
            if (pendingSteerTurnId != null) {
                when (PendingDelivery.steerStatus(result)) {
                    PendingDelivery.Companion.SteerStatus.STEERED -> {
                        if (state.selectedThreadId == scope[4]) {
                            if (pendingSubmittedDraft != null && state.draft == pendingSubmittedDraft) setDraft("")
                            val sentImageIds = pendingAttachments.map { it.id }.toSet()
                            val sentRefs = pendingUploadRefs.toSet()
                            state = state.copy(
                                contextPaths = if (state.contextPaths == pendingContextPaths) emptySet() else state.contextPaths,
                                attachments = state.attachments.filterNot { it.id in sentImageIds },
                                uploads = state.uploads.filterNot { it.ref in sentRefs },
                            )
                        }
                        settlePending()
                        state = state.copy(delivery = "Сообщение передано в текущий ход агента.")
                    }
                    PendingDelivery.Companion.SteerStatus.NOT_SENT -> {
                        val draftKept = pendingSubmittedDraft != null && state.selectedThreadId == scope[4]
                        settlePending()
                        state = state.copy(delivery = if (draftKept) "Ход завершился до steer. Сообщение осталось в черновике." else "Ход завершился до steer. Сообщение не было отправлено.")
                    }
                    PendingDelivery.Companion.SteerStatus.PENDING -> state = state.copy(delivery = "Steer отправлен, ожидается подтверждение агента.")
                    PendingDelivery.Companion.SteerStatus.UNKNOWN -> state = state.copy(delivery = "Доставка steer не подтверждена. Проверьте разговор в Zed.")
                }
                return
            }
            // Same Zed instance and epoch: Zed remembers every send it received, so "known" means
            // delivered and "not known" means it never arrived. Either way the send is settled and
            // the button unlocks; the draft was kept for a resend.
            settlePending()
            state = state.copy(delivery = PendingDelivery.statusText(result))
        } catch (error: Exception) {
            if (pendingId == id && generation == connectionGeneration && activeClient === client && pendingScope == scope) state = state.copy(delivery = "Request status unavailable: ${error.message}")
        }
    }

    /** Forgets an uncertain send on this phone only; the user checked the desktop thread. */
    fun clearPending() {
        settlePending()
        state = state.copy(sending = false, delivery = "")
    }

    // MARK: Composer support (ComposerActions.kt, SendMenu.kt, Outbox.kt)

    val hasPendingDelivery: Boolean get() = pendingId != null
    val pendingCanRetry: Boolean get() = pendingId != null && pendingText != null
    internal fun updateState(change: (AppState) -> AppState) { state = change(state) }

    /** The gateway's answer to `/auto …`, or that the agent was busy; hides itself after 8 s. */
    var autopilotNote by mutableStateOf<String?>(null)
        private set
    private var autopilotNoteJob: Job? = null
    fun showAutopilotNote(message: String) {
        autopilotNote = message
        autopilotNoteJob?.cancel()
        autopilotNoteJob = viewModelScope.launch { delay(8_000); if (autopilotNote == message) autopilotNote = null }
        state.profile?.let { profile -> viewModelScope.launch { runCatching { extras.refreshAutopilot(profile) } } }
    }
    fun dismissAutopilotNote() { autopilotNoteJob?.cancel(); autopilotNote = null }

    fun cancel() = viewModelScope.launch {
        val snapshot = state.snapshot ?: return@launch
        val turn = snapshot.currentTurnId ?: return@launch
        try {
            client?.rpc("thread.cancel", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", snapshot.threadId).put("turn_id", turn))
            state = state.copy(delivery = "Stop requested for this desktop Zed turn.")
            loadSnapshot(snapshot.threadId)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun loadEarlierHistory() = viewModelScope.launch {
        val old = state.snapshot ?: return@launch
        val activeClient = client ?: return@launch
        if (old.entryStartIndex <= 0 || "thread.history" !in state.capabilities) return@launch
        try {
            val result = activeClient.rpc("thread.history", JSONObject()
                .put("thread_id", old.threadId).put("before_entry_index", old.entryStartIndex))
            checkIdentity(result)
            val current = state.snapshot
            if (state.selectedThreadId != old.threadId || current == null
                || current.threadId != old.threadId || current.entryStartIndex != old.entryStartIndex
                || result.optString("thread_id") != old.threadId
                || result.optInt("entry_end_index", -1) != old.entryStartIndex) return@launch
            val start = result.optInt("entry_start_index", -1)
            val entries = result.optJSONArray("entries_markdown").strings()
            if (start < 0 || start + entries.size != old.entryStartIndex) return@launch
            val pageMeta = NativeEntryMeta.page(result.optJSONArray("entries_meta"), entries.size)
            val currentMeta = current.entryMeta.takeIf { it.size == current.entries.size } ?: List(current.entries.size) { null }
            state = state.copy(snapshot = current.copy(
                entries = entries + current.entries,
                entryMeta = pageMeta + currentMeta,
                entryStartIndex = start,
                totalEntries = maxOf(current.totalEntries, result.optInt("total_entries")),
                hasOlderEntries = start > 0,
                truncated = start > 0,
            ))
        } catch (error: Exception) {
            state = state.copy(issue = error.message.orEmpty())
        }
    }

    fun forget() {
        approvalNotifications.clear()
        state.profile?.let(::forget)
    }

    fun removeConnection(profile: ConnectionProfile) {
        if (state.connectionBusy || state.connecting) return
        val remaining = loadProfiles().filterNot { it.id == profile.id }
        val linked = remaining.any { it.gatewayId.equals(profile.gatewayId, true) }
        if (!linked) TokenVault.clear(getApplication(), profile.gatewayId)
        persistProfiles(remaining)
        if (state.profile?.id != profile.id) { state = state.copy(profiles = remaining); return }
        connectionGeneration++; connectionJob?.cancel(); connectionJob = null
        pollJob?.cancel(); eventSocket?.cancel(); eventSocket = null; eventStreamLive = false; client = null
        approvalNotifications.clear()
        val next = remaining.firstOrNull()
        preferences.edit().putString("active_profile", next?.id).putString("active_gateway", next?.gatewayId).apply()
        state = AppState(profile = next, profiles = remaining, appearance = state.appearance,
            notificationsEnabled = approvalNotifications.enabled, status = if (next == null) "Pair this device" else "Offline")
    }

    fun forget(profile: ConnectionProfile) {
        val active = state.profile?.gatewayId?.equals(profile.gatewayId, true) == true
        if (active) {
            connectionGeneration++; connectionJob?.cancel(); connectionJob = null
            approvalNotifications.clear()
            pollJob?.cancel(); eventSocket?.cancel(); eventSocket = null; eventStreamLive = false; client = null
        }
        TokenVault.clear(getApplication(), profile.gatewayId)
        val remaining = loadProfiles().filterNot { it.gatewayId.equals(profile.gatewayId, true) }
        persistProfiles(remaining)
        if (!active) { state = state.copy(profiles = remaining); return }
        val next = remaining.firstOrNull()
        preferences.edit().putString("active_profile", next?.id).putString("active_gateway", next?.gatewayId).apply()
        state = AppState(profile = next, profiles = remaining, appearance = state.appearance,
            notificationsEnabled = approvalNotifications.enabled, status = if (next == null) "Pair this device" else "Offline")
    }

    private suspend fun poll(generation: Long) {
        while (viewModelScope.isActive && generation == connectionGeneration) {
            try {
                val selected = state.selectedThreadId
                if (selected == null) loadThreads() else {
                    val events = client!!.rpc("thread.events", JSONObject().put("thread_id", selected)
                        .put("after_sequence", state.snapshot?.lastSequence ?: 0))
                    if (generation != connectionGeneration) return
                    checkIdentity(events)
                    val eventRows = events.optJSONArray("events").objects()
                    approvalNotifications.notifyTurnEvents(state, selected, eventRows)
                    if (eventRows.any { it.optString("kind") == "entry.removed" }) {
                        state = state.copy(snapshot = null)
                    }
                    // Like iOS: settings, queue and elicitations follow new events at most every 2 s instead of
                    // every busy poll; events skipped inside the window are caught up once it has passed.
                    if (eventRows.isNotEmpty()) auxiliaryDue = true
                    val auxiliary = state.snapshot?.threadId != selected || (auxiliaryDue && System.currentTimeMillis() - lastAuxiliaryRefresh >= 2000)
                    if (auxiliary || eventRows.isNotEmpty() || state.snapshot?.isBusy == true || (state.snapshot?.subagents?.isNotEmpty() == true && System.currentTimeMillis() - lastChildSnapshot > 3000)) {
                        loadSnapshot(selected, refreshAuxiliary = auxiliary)
                    }
                }
                if (state.selectedThreadId != null && System.currentTimeMillis() - lastCommandsRefresh >= 5000) loadCommands(state.selectedThreadId!!)
                if (pendingId != null && !state.sending && System.currentTimeMillis() - lastReconcile >= (if (pendingSteerTurnId != null) 2_000 else 15_000)) reconcileDelivery()
                if (generation != connectionGeneration) return
                state = state.copy(live = true, status = "Connected to Zed", issue = "")
            } catch (error: Exception) {
                if (generation != connectionGeneration) return
                val notLoaded = state.selectedThreadId?.takeIf { GatewayErrors.isThreadNotLoaded(error) && "thread.open" in state.capabilities }
                if (notLoaded != null && recoverThread(notLoaded)) {
                    if (generation != connectionGeneration) return
                    runCatching { loadSnapshotRecovering(notLoaded) }
                        .onFailure { if (generation == connectionGeneration) state = state.copy(issue = "Conversation could not refresh: " + failureText(it)) }
                } else if (error.message?.contains("no longer exposed") == true) {
                    state = state.copy(selectedThreadId = null, snapshot = null, commands = emptyList(), issue = error.message.orEmpty())
                    runCatching { loadThreads() }
                } else if (error.message?.contains("event history changed") == true && state.selectedThreadId != null) {
                    state = state.copy(snapshot = null)
                    runCatching { loadSnapshot(state.selectedThreadId!!) }
                } else {
                    if (state.live) viewModelScope.launch { zed.refreshStatus() }
                    state = state.copy(live = false, status = "Reconnecting", issue = error.message.orEmpty())
                }
            }
            delay(if (state.live) if (eventStreamLive) 10_000 else 1_000 else 3_000)
        }
    }

    private suspend fun loadThreads(prefetched: JSONObject? = null) {
        val rpcClient = client ?: return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)
        val result = prefetched ?: rpcClient.rpc("thread.list")
        if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
        checkIdentity(result)
        val threads = result.optJSONArray("threads").objects().mapNotNull(NativeThread::decode).map { thread ->
            if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
            if (state.selectedThreadId != null) thread else {
                val cacheKey = (scope + thread.id).joinToString("\n")
                val cached = sessionCounts[cacheKey]
                if (cached != null && System.currentTimeMillis() - cached.first < 5000 && cached.second.currentTurnId == thread.currentTurnId && cached.second.status == thread.status) {
                    thread.copy(approvalCount = cached.second.approvalCount, inputCount = cached.second.inputCount)
                } else {
                    val params = JSONObject().put("thread_id", thread.id).put("instance_id", state.instanceId).put("epoch", state.epoch)
                    val approvals = if ("thread.approvals" in state.capabilities) rpcClient.rpc("thread.approvals", params).optJSONArray("approvals")?.length() else null
                    if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
                    val inputs = if ("thread.elicitations" in state.capabilities) rpcClient.rpc("thread.elicitations", params).optJSONArray("elicitations").objects().count { it.optString("status") == "pending" } else null
                    thread.copy(approvalCount = approvals, inputCount = inputs).also { sessionCounts[cacheKey] = System.currentTimeMillis() to it }
                }
            }
        }
        if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch)) return
        val changed = threads.filter { thread -> state.threads.any { it.id == thread.id && it != thread } && thread.id != state.selectedThreadId }.map { it.id }.toSet()
        val selected = state.selectedThreadId?.takeIf { id -> threads.any { it.id == id } || id == keptSelection || id == talk.recoveringThreadId }
        state = state.copy(threads = threads, selectedThreadId = selected,
            pinnedThreads = preferences.getStringSet(sessionPinsKey(), emptySet()).orEmpty().toSet(),
            recentThreadIds = preferences.getString(sessionRecentKey(), "").orEmpty().lines().filter { it.isNotBlank() },
            updatedThreads = (state.updatedThreads + changed) - setOfNotNull(selected),
            snapshot = if (selected == null) null else state.snapshot)
    }

    private val sessionCounts = mutableMapOf<String, Pair<Long, NativeThread>>()
    private fun sessionPinsKey() = "sessionPins." + listOf(state.profile?.gatewayId, state.targetId).joinToString("\n")
    private fun sessionRecentKey() = "sessionRecent." + listOf(state.profile?.gatewayId, state.targetId).joinToString("\n")
    fun toggleSessionPin(id: String) {
        val pins = if (id in state.pinnedThreads) state.pinnedThreads - id else state.pinnedThreads + id
        preferences.edit().putStringSet(sessionPinsKey(), pins).apply()
        state = state.copy(pinnedThreads = pins)
    }

    private var lastAuxiliaryRefresh = 0L
    private var auxiliaryDue = false

    private suspend fun loadSnapshot(id: String, refreshAuxiliary: Boolean = true) {
        val transport = client ?: return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        fun current() = scope == listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (!current()) return
        val params = JSONObject().put("thread_id", id)
        if (state.snapshot?.threadId == id) params.put("tail_entry_count", 16)
        val result = transport.rpc("thread.snapshot", params)
        if (!current()) return
        checkIdentity(result)
        if (state.selectedThreadId != id) return
        val pageEntries = result.optJSONArray("entries_markdown").strings()
        val pageMeta = NativeEntryMeta.page(result.optJSONArray("entries_meta"), pageEntries.size)
        val pageStart = result.optInt("entry_start_index", 0)
        val pageEnd = result.optInt("entry_end_index", pageStart + pageEntries.size)
        val totalEntries = result.optInt("total_entries", pageEnd)
        if (pageStart < 0 || pageEnd != pageStart + pageEntries.size || totalEntries < pageEnd) {
            throw GatewayException("Invalid transcript page from desktop Zed.")
        }
        val old = state.snapshot
        if (old?.threadId == id && old.instanceId == state.instanceId && old.epoch == state.epoch && result.optInt("last_sequence") < old.lastSequence) return
        val canMerge = old?.instanceId == state.instanceId && old?.epoch == state.epoch && old?.threadId == id && pageStart >= old.entryStartIndex
            && pageStart <= old.entryStartIndex + old.entries.size
        val mergedStart = if (canMerge) old!!.entryStartIndex else pageStart
        val mergedEntries = if (canMerge) old!!.entries.take(pageStart - old.entryStartIndex) + pageEntries else pageEntries
        val mergedMeta = if (canMerge) {
            val prefixCount = pageStart - old!!.entryStartIndex
            val previous = old.entryMeta.takeIf { it.size == old.entries.size } ?: List(old.entries.size) { null }
            previous.take(prefixCount) + pageMeta
        } else pageMeta
        val approvalRows = result.optJSONArray("pending_approvals").objects() +
            result.optJSONArray("subagents").objects().flatMap { child ->
                child.optJSONArray("pending_approvals").objects()
            }
        val approvals = approvalRows.mapNotNull { row ->
            val approvalId = row.optString("approval_id"); if (approvalId.isBlank()) null else NativeApproval(
                approvalId, row.optIntOrNull("turn_id"), row.optString("tool_name", "Zed tool"),
                row.optString("display", "Permission requested"), row.opt("raw_input")?.takeUnless { it == JSONObject.NULL }?.toString(),
                row.optBoolean("details_truncated", true), row.optString("subagent_id").takeIf { it.isNotBlank() },
                row.optString("authorization_kind", "permission_grant"),
                row.optJSONObject("permission_options")?.optJSONArray("decisions").objects().mapNotNull { decision ->
                    val optionId = decision.optString("option_id")
                    if (optionId.isBlank()) null else NativeApprovalDecision(
                        optionId, decision.optString("label", "Choose"), decision.optString("option_kind", "unknown"),
                        decision.optIntOrNull("choice_index"),
                        decision.optJSONArray("selected_pattern_indices").integers(),
                        if (decision.isNull("action")) null else decision.optString("action").takeIf { it.isNotBlank() })
                })
        }
        state = state.copy(snapshot = ThreadSnapshot(
            id, result.optString("title").takeIf { it.isNotBlank() && it != "null" }
                ?: state.snapshot?.takeIf { it.threadId == id }?.title ?: state.threads.firstOrNull { it.id == id }?.title ?: "Untitled Agent thread", result.optString("status", "Unknown"),
            result.optIntOrNull("current_turn_id"), state.instanceId.orEmpty(), state.epoch.orEmpty(),
            result.optInt("last_sequence"), mergedEntries,
            mergedStart, totalEntries, mergedStart > 0,
            result.optJSONArray("activity_entries_markdown").strings(), result.optBoolean("truncated"),
            result.optBoolean("activity_truncated"), approvals,
            result.optJSONArray("rewind_points").objects().mapNotNull { row ->
                val clientId = row.optString("client_user_message_id")
                if (clientId.isBlank()) null else NativeRewindPoint(clientId, row.optInt("entry_index"), row.optInt("entries_removed"))
            }, result.optJSONArray("subagents").objects().mapNotNull { row ->
                val sessionId = row.optString("session_id")
                if (sessionId.isBlank()) null else NativeSubagent(sessionId, row.optString("title", row.optString("label", "Parallel agent")),
                    row.optString("status", "Unknown"), row.optIntOrNull("current_turn_id"), row.optJSONArray("entries_markdown").strings(), row.optInt("entry_start_index"), row.optInt("total_entries"), row.optBoolean("entries_truncated"))
            }.associateBy { it.id }.values.map { child ->
                val history = childHistory[child.id]
                val merged = if (history != null && history.scope == childScope() && history.start <= child.entryStartIndex && history.end >= child.entryStartIndex && history.end <= child.totalEntries)
                    child.copy(entries = history.entries.take(child.entryStartIndex - history.start) + child.entries, entryStartIndex = history.start, entriesTruncated = history.start > 0)
                else child
                childHistory[child.id] = ChildHistory(childScope(), merged.entryStartIndex, merged.entryStartIndex + merged.entries.size, merged.entries)
                merged
            }, agentError = NativeAgentError.decode(result), entryMeta = mergedMeta,
            // Times are keyed by absolute entry index, so older pages keep theirs.
            entryTimes = (if (canMerge) old!!.entryTimes else emptyMap()) + NativeEntryTime.page(result.optJSONArray("entry_times")),
            activity = NativeAgentActivity.decode(result.opt("activity"), result.optString("status", "Unknown"), result.optIntOrNull("current_turn_id")),
            supportsSteering = result.optBoolean("supports_steering", false)))
        lastChildSnapshot = System.currentTimeMillis()
        val shown = state.snapshot
        val profile = state.profile; val target = state.targetId
        snapshotShown(old?.threadId != shown?.threadId || old?.lastSequence != shown?.lastSequence || old?.entries?.size != shown?.entries?.size)
        if (shown != null && profile != null && target != null && lastMarkedSequence != (shown.threadId to shown.lastSequence)) {
            lastMarkedSequence = shown.threadId to shown.lastSequence
            extras.markRead(profile, target, shown.threadId)
        }
        approvalNotifications.update(state)
        approvalNotifications.notifyCompaction(state, id, state.snapshot?.currentTurnId,
            result.optJSONObject("activity")?.optString("phase").orEmpty())
        if (!refreshAuxiliary) return
        // Approvals, queue and settings failing must not take the conversation down with them.
        try {
            auxiliaryDue = false
            lastAuxiliaryRefresh = System.currentTimeMillis()
            loadAuxiliaryState(id)
            if (state.selectedThreadId == id) talk.controlsIssue = ""
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { if (state.selectedThreadId == id) talk.controlsIssue = failureText(error) }
    }

    /**
     * Settings, commands, inputs, queue and edit review of the open thread. Each control loads on its
     * own (iOS `loadAuxiliaryState`), settings first, so one failing method no longer hides the
     * others; an agent without Zed edit review or Zed settings (`UNSUPPORTED_CAPABILITY`, e.g. Claude
     * Code) is not a failure. Failures are joined into one exception after every part ran.
     */
    private suspend fun loadAuxiliaryState(id: String) {
        val activeClient = client ?: return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        fun current() = scope == listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (!current()) return
        val base = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", id)
        fun unsupported(error: Exception) = (error as? GatewayException)?.code == "UNSUPPORTED_CAPABILITY"
        val failures = mutableListOf<String>()
        suspend fun part(method: String, load: suspend () -> Unit) {
            try { load() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { failures += "$method: ${error.message.orEmpty()}" }
        }
        part("thread.settings") {
            if ("thread.settings" !in state.capabilities) { if (current()) state = state.copy(threadSettings = null); return@part }
            val result = try { activeClient.rpc("thread.settings", JSONObject(base.toString())) }
            catch (error: Exception) {
                if (!unsupported(error)) throw error
                if (current()) state = state.copy(threadSettings = ThreadSettingsDecoder.managedByAgent)
                return@part
            }
            if (current()) state = state.copy(threadSettings = ThreadSettingsDecoder.decode(result),
                supportsImages = ThreadSettingsDecoder.supportsImages(result))
        }
        if (!current()) return
        part("thread.commands") { if (System.currentTimeMillis() - lastCommandsRefresh >= 5000) loadCommands(id) }
        if (!current()) return
        part("thread.elicitations") {
            var elicitations = emptyList<NativeElicitation>()
            if ("thread.elicitations" in state.capabilities) {
                val result = activeClient.rpc("thread.elicitations", JSONObject(base.toString()))
                if (!current()) return@part
                elicitations = result.optJSONArray("elicitations").objects().mapNotNull { row ->
                    if (row.optString("status") != "pending") return@mapNotNull null
                    val request = row.optJSONObject("request") ?: return@mapNotNull null
                    val schema = request.optJSONObject("requestedSchema")
                    val required = schema?.optJSONArray("required").strings().toSet()
                    val properties = schema?.optJSONObject("properties")
                    val fields = properties?.keys()?.asSequence()?.mapNotNull { name ->
                        val field = properties.optJSONObject(name) ?: return@mapNotNull null
                        val items = field.optJSONObject("items")
                        val choices = listOf(
                            field.optJSONArray("enum").strings(),
                            field.optJSONArray("oneOf").objects().mapNotNull { it.opt("const")?.toString() },
                            (items?.optJSONArray("enum")).strings(),
                            (items?.optJSONArray("oneOf")).objects().mapNotNull { it.opt("const")?.toString() },
                            (items?.optJSONArray("anyOf")).objects().mapNotNull { it.opt("const")?.toString() },
                        ).flatten()
                        NativeElicitationField(name, field.optString("title", name), field.optString("type", "string"),
                            name in required, choices,
                            field.opt("default")?.takeIf { it != JSONObject.NULL && it !is JSONArray }?.toString(),
                            field.optJSONArray("default")?.strings(),
                            field.opt("minimum")?.let { (it as? Number)?.toDouble() }, field.opt("maximum")?.let { (it as? Number)?.toDouble() },
                            field.opt("minLength")?.let { (it as? Number)?.toInt() }, field.opt("maxLength")?.let { (it as? Number)?.toInt() },
                            field.optString("description").takeIf { it.isNotBlank() })
                    }?.sortedBy { it.id }?.toList().orEmpty()
                    NativeElicitation(row.optString("elicitation_id"), request.optString("message", "Agent needs more information"),
                        request.optString("url").takeIf { it.isNotBlank() }, fields)
                }
            }
            if (current()) {
                state = state.copy(elicitations = elicitations)
                approvalNotifications.notifyInputs(state, id, elicitations.map { it.id })
            }
        }
        if (!current()) return
        part("thread.queue") {
            if ("thread.queue" !in state.capabilities) { if (current()) state = state.copy(queuedMessages = emptyList()); return@part }
            val result = activeClient.rpc("thread.queue", JSONObject(base.toString()))
            if (current()) state = state.copy(queuedMessages = result.optJSONArray("entries").objects().map { row ->
                NativeQueueEntry(row.optInt("index"), row.optString("preview", "Attachment"), row.optBoolean("steer"),
                    ExtrasJson.int(row.opt("id")), row.opt("text") as? String)
            })
        }
        if (!current()) return
        part("thread.edit_review") {
            if ("thread.edit_review" !in state.capabilities) { if (current()) state = state.copy(editReview = null); return@part }
            val result = try { activeClient.rpc("thread.edit_review", JSONObject(base.toString())) }
            catch (error: Exception) {
                // External agents have no Zed edit review; that is not a failure.
                if (!unsupported(error)) throw error
                if (current()) state = state.copy(editReview = null)
                return@part
            }
            if (current()) state = state.copy(editReview = if (result.optBoolean("pending"))
                NativeEditReview(result.optInt("changed_files"), result.optInt("lines_added"), result.optInt("lines_removed")) else null)
        }
        if (failures.isNotEmpty() && current()) throw GatewayException(failures.joinToString("; "))
    }

    fun respondElicitation(item: NativeElicitation, action: String, content: JSONObject = JSONObject()) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, threadId)
        val key = (scope + item.id).joinToString("\n")
        if (!state.live || "elicitation.respond" !in state.capabilities || key in state.resolvingElicitations || state.elicitations.none { it.id == item.id }) return@launch
        val rpcClient = client ?: return@launch
        state = state.copy(resolvingElicitations = state.resolvingElicitations + key)
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        try {
            val result = rpcClient.rpc("elicitation.respond", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("elicitation_id", item.id).put("action", action).put("content", content))
            if (current()) {
                require(result.optString("outcome") == "resolved") { "Zed did not confirm this response." }
                loadAuxiliaryState(threadId)
            }
        } catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty()) }
        finally { state = state.copy(resolvingElicitations = state.resolvingElicitations - key) }
    }

    fun clearQueue() = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        try { client?.rpc("thread.queue.clear", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", threadId)); loadAuxiliaryState(threadId) }
        catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun resolveEditReview(action: String) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        try { client?.rpc("thread.edit_review.respond", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", threadId).put("action", action).put("expected_last_sequence", state.snapshot?.lastSequence ?: 0)); loadAuxiliaryState(threadId) }
        catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun rewind(point: NativeRewindPoint) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        try {
            client?.rpc("thread.rewind", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("client_user_message_id", point.id)
                .put("expected_last_sequence", state.snapshot?.lastSequence ?: 0))
            state = state.copy(snapshot = null)
            loadSnapshot(threadId)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    private data class ChildHistory(val scope: List<Any?>, val start: Int, val end: Int, val entries: List<String>)
    private var lastChildSnapshot = 0L
    private val childHistory = mutableMapOf<String, ChildHistory>()
    var loadingChildHistory by mutableStateOf(false)
        private set
    private fun childScope(): List<Any?> = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)

    fun loadEarlierSubagent(childId: String) = viewModelScope.launch {
        val child = state.snapshot?.subagents?.firstOrNull { it.id == childId } ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val activeClient = client ?: return@launch
        if (loadingChildHistory || child.entryStartIndex <= 0) return@launch
        val scope = childScope(); loadingChildHistory = true
        try {
            val result = activeClient.rpc("thread.history", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("subagent_id", childId).put("before_entry_index", child.entryStartIndex))
            if (scope != childScope() || result.optString("thread_id") != threadId || result.optString("subagent_id") != childId) return@launch
            val start = result.optInt("entry_start_index", -1); val end = result.optInt("entry_end_index", -1)
            val entries = result.optJSONArray("entries_markdown").strings()
            if (start < 0 || end != child.entryStartIndex || start + entries.size != end) return@launch
            childHistory[childId] = ChildHistory(scope, start, child.entryStartIndex + child.entries.size, entries + child.entries)
            loadSnapshot(threadId)
        } catch (error: Exception) { if (scope == childScope()) state = state.copy(issue = error.message.orEmpty()) }
        finally { loadingChildHistory = false }
    }

    fun cancelSubagent(subagent: NativeSubagent) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val turnId = subagent.currentTurnId ?: return@launch
        try { client?.rpc("subagent.cancel", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
            .put("thread_id", threadId).put("subagent_id", subagent.id).put("turn_id", turnId)); loadSnapshot(threadId) }
        catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }

    fun selectModel(option: NativeModelOption) = updateAgentSettings(modelOption = option)

    fun updateAgentSettings(modelOption: NativeModelOption? = null, profileId: String? = null, thinking: Boolean? = null,
                            modeId: String? = null, configOption: Pair<String, String>? = null) = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val frozenClient = client ?: return@launch
        if (!state.live || state.snapshot?.threadId != threadId || state.snapshot?.status != "Idle" || state.updatingModel ||
            "thread.settings.update" !in state.capabilities) return@launch
        val settings = state.threadSettings ?: return@launch
        if (modelOption != null && modelOption !in settings.models) return@launch
        if (profileId != null && settings.profiles.none { it.id == profileId }) return@launch
        if (thinking != null && (!settings.thinkingSupported || (!thinking && !settings.thinkingCanDisable))) return@launch
        if (modeId != null && (settings.modes?.available?.none { it.id == modeId } != false || settings.modes.currentId == modeId)) return@launch
        if (configOption != null) {
            val option = settings.configOptions.firstOrNull { it.id == configOption.first } ?: return@launch
            if (option.options.none { it.value == configOption.second } || option.currentValue == configOption.second) return@launch
        }
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, threadId)
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        state = state.copy(updatingModel = true)
        try {
            frozenClient.rpc("thread.settings.update", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3])
                .put("thread_id", threadId).apply {
                    modelOption?.let { put("provider_id", it.providerId); put("model_id", it.modelId) }
                    profileId?.let { put("profile_id", it) }; thinking?.let { put("thinking_enabled", it) }
                    modeId?.let { put("mode_id", it) }
                    configOption?.let { put("config_option", JSONObject().put("id", it.first).put("value", it.second)) }
                })
            if (current()) loadAuxiliaryState(threadId)
        } catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty()) }
        finally { state = state.copy(updatingModel = false) }
    }

    fun loadProjectContext() = viewModelScope.launch {
        val threadId = state.selectedThreadId ?: return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, threadId)
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        state = state.copy(projectFilesLoading = true, projectFilesError = "")
        try {
            val info = client!!.rpc("instance.info")
            if (!current()) return@launch
            checkIdentity(info)
            state = state.copy(capabilities = info.optJSONArray("capabilities").strings().toSet())
            val base = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", threadId)
            var files = state.projectFiles; var entries = state.changes; var revision = state.changesRevision
            var terminals = emptyList<NativeTerminal>(); var configuredTasks = state.configuredTasks; var debuggerCatalog = state.debuggerCatalog; var debuggerSessions = state.debuggerSessions
            if ("project.files" in state.capabilities) {
                val result = client!!.rpc("project.files", JSONObject(base.toString()))
                if (!current()) return@launch
                files = result.optJSONArray("entries").objects().mapNotNull { row ->
                    val path = row.optString("path"); if (path.isBlank()) null else NativeProjectFile(path, row.optString("kind", "file"), row.optIntOrNull("size")) }
                state = state.copy(projectFiles = files, projectFilesTruncated = result.optBoolean("truncated"), projectFilesLoading = false)
            }
            if ("changes.snapshot" in state.capabilities) {
                val result = client!!.rpc("changes.snapshot", JSONObject(base.toString()))
                revision = result.optJSONObject("repository")?.optString("revision")
                entries = result.optJSONArray("entries").objects().mapNotNull { row -> val path = row.optString("path"); if (path.isBlank()) null else NativeChange(path, row.optString("status", "changed"), row.optString("staging", "unstaged")) }
            }
            if ("terminal.list" in state.capabilities) {
                terminals = client!!.rpc("terminal.list", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("terminals").objects().mapNotNull(::decodeTerminal)
            }
            configuredTasks = if ("task.catalog" in state.capabilities) {
                client!!.rpc("task.catalog", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("tasks").objects().mapNotNull { row ->
                        val id = row.optString("task_id"); val label = row.optString("label")
                        if (id.isBlank() || label.isBlank()) null else NativeConfiguredTask(id, label, row.optString("source", "project"))
                    }
            } else emptyList()
            debuggerCatalog = if ("debugger.catalog" in state.capabilities) {
                client!!.rpc("debugger.catalog", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("scenarios").objects().mapNotNull { row ->
                        val id = row.optString("scenario_id"); val label = row.optString("label")
                        if (id.isBlank() || label.isBlank()) null else NativeDebugScenario(id, label, row.optString("adapter", "DAP"), row.optString("source", "project"))
                    }
            } else emptyList()
            debuggerSessions = if ("debugger.snapshot" in state.capabilities) {
                client!!.rpc("debugger.snapshot", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch))
                    .optJSONArray("sessions").objects().mapNotNull(::decodeDebuggerSession)
            } else emptyList()
            if (!current()) return@launch
            val staleDiff = revision != state.changesRevision && state.previewTitle == "Working tree diff"
            state = state.copy(projectFiles = files, changes = entries, changesRevision = revision, terminals = terminals,
                previewTitle = if (staleDiff) "" else state.previewTitle,
                previewContent = if (staleDiff) "" else state.previewContent,
                previewLoading = if (staleDiff) false else state.previewLoading,
                previewTruncated = if (staleDiff) false else state.previewTruncated,
                terminalSnapshot = state.terminalSnapshot?.takeIf { snapshot -> terminals.any { it.id == snapshot.terminal.id } },
                configuredTasks = configuredTasks, debuggerCatalog = debuggerCatalog, debuggerSessions = debuggerSessions)
            if (state.terminalSnapshot == null) {
                val remembered = preferences.getString(terminalRecoveryKey(), null)
                terminals.firstOrNull { it.id == remembered }?.let { loadTerminal(it) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty(),
            projectFilesError = if (state.projectFilesLoading) error.message ?: "Project catalog unavailable." else state.projectFilesError) }
        finally { if (current()) state = state.copy(projectFilesLoading = false) }
    }
    suspend fun transferClipboard(text: String? = null): String? {
        val method = if (text == null) "clipboard.read" else "clipboard.write"
        val transport = client ?: return null
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (method !in state.capabilities || state.selectedThreadId == null) { state = state.copy(issue = "Enable Remote Clipboard in desktop ZedLink settings."); return null }
        if (text != null && (text.toByteArray().size > 65536 || text.contains('\u0000'))) { state = state.copy(issue = "Clipboard exceeds 64 KiB or contains a null character."); return null }
        return try {
            val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", state.selectedThreadId)
            if (text != null) params.put("text", text)
            val result = transport.rpc(method, params)
            if (transport !== client || scope != listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) return null
            if (text != null) text else result.getString("text").also { require(it.toByteArray().size <= 65536) }
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()); null }
    }
    private fun terminalRecoveryKey() = "terminal.${state.profile?.gatewayId}.${state.targetId}.${state.instanceId}.${state.epoch}"
    private var requestedTerminalId: String? = null
    private var requestedTerminalSize: Triple<String, Int, Int>? = null
    fun createTerminal() = viewModelScope.launch {
        val transport = client ?: return@launch
        val thread = state.selectedThreadId ?: return@launch
        if (!state.live || state.creatingTerminal || "terminal.create" !in state.capabilities) return@launch
        val scope = projectAccessScope(state)
        val receiptKey = "terminal-create.${scope.joinToString(".")}"
        val requestId = preferences.getString(receiptKey, null) ?: UUID.randomUUID().toString()
        state = state.copy(creatingTerminal = true)
        try {
            val saved = withContext(Dispatchers.IO) { preferences.edit().putString(receiptKey, requestId).commit() }
            if (!saved) throw GatewayException("Cannot save terminal creation receipt. Nothing was sent.")
            val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", thread)
            repeat(10) {
                if (scope != projectAccessScope(state) || transport !== client || !state.live || "terminal.create" !in state.capabilities) return@launch
                val result = transport.rpc("terminal.create", params, requestId)
                if (scope != projectAccessScope(state) || transport !== client) return@launch
                if (result.optString("outcome") == "ready") {
                    val terminal = result.optJSONObject("terminal")?.let(::decodeTerminal)
                        ?: throw GatewayException("Invalid terminal creation response. Check desktop Zed.")
                    state = state.copy(terminals = state.terminals.filterNot { it.id == terminal.id } + terminal)
                    loadTerminal(terminal).join()
                    preferences.edit().remove(receiptKey).apply()
                    return@launch
                }
                if (result.optString("outcome") != "pending") throw GatewayException("Terminal creation result is unknown. Check desktop Zed.")
                delay(500)
            }
            state = state.copy(issue = "Terminal is still starting. Tap New terminal again to check the same request.")
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (scope == projectAccessScope(state)) state = state.copy(issue = "${error.message.orEmpty()} New terminal will check the same request; it will not create a duplicate.")
        } finally { state = state.copy(creatingTerminal = false) }
    }

    fun loadTerminal(terminal: NativeTerminal, refresh: Boolean = false): Job = viewModelScope.launch {
        if (refresh && requestedTerminalId != terminal.id) return@launch
        if (!refresh) {
            requestedTerminalId = terminal.id
            if (state.terminalSnapshot?.terminal?.id != terminal.id) state = state.copy(terminalSnapshot = null,
                terminalInputPending = false, terminalInputUncertain = false, terminalDelivery = "", terminalAcceptedDraft = null)
        }
        val transport = client ?: return@launch
        val recoveryKey = terminalRecoveryKey()
        try {
        val result = transport.rpc("terminal.snapshot", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("terminal_id", terminal.id))
        if (requestedTerminalId != terminal.id || transport !== client || recoveryKey != terminalRecoveryKey() || state.terminals.none { it.id == terminal.id }) return@launch
        val decoded = result.optJSONObject("terminal")?.let(::decodeTerminal) ?: throw GatewayException("Zed returned an invalid terminal snapshot.")
        val runs = result.optJSONArray("styled_runs") ?: JSONArray()
        val styles = (0 until minOf(runs.length(), 2048)).mapNotNull { index ->
            val row = runs.optJSONObject(index) ?: return@mapNotNull null
            NativeTerminalRun(row.optString("text"), row.optString("foreground"), row.optString("background"), row.optBoolean("bold"), row.optBoolean("italic"), row.optBoolean("underline"), row.optBoolean("dim"))
        }
        preferences.edit().putString(recoveryKey, terminal.id).apply()
        val next = state.copy(terminalSnapshot = NativeTerminalSnapshot(decoded, result.optString("content"), result.optBoolean("truncated"), styles))
        val uncertain = terminalPreferences.getString("delivery.${terminalDraftKey(next)}", null) != null
        state = next.copy(terminalInputUncertain = uncertain && !next.terminalInputPending,
            terminalDelivery = if (uncertain && !next.terminalInputPending) "Delivery unknown. Check desktop Zed before sending more input." else next.terminalDelivery)
    } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) } }
    private val terminalInputMutex = Mutex()
    private var terminalInputGeneration = 0
    fun sendTerminalInput(input: String, appendReturn: Boolean = true, draft: String? = null): kotlinx.coroutines.Deferred<Boolean> {
        val terminal = state.terminalSnapshot?.terminal
        val instance = state.instanceId
        val epoch = state.epoch
        val transport = client
        val generation = terminalInputGeneration
        val draftKey = terminalDraftKey(state)
        return viewModelScope.async {
            terminalInputMutex.withLock {
                if (generation != terminalInputGeneration || state.terminalInputUncertain || state.terminalInputPending || terminal == null || transport == null || !state.live || input.isEmpty() || "terminal.input" !in state.capabilities ||
                    instance != state.instanceId || epoch != state.epoch || transport !== client || terminal.id != state.terminalSnapshot?.terminal?.id) return@withLock false
                state = state.copy(terminalInputPending = true, terminalDelivery = "Sending terminal input…", terminalAcceptedDraft = null)
                try {
                    val recorded = withContext(Dispatchers.IO) { terminalPreferences.edit().putString("delivery.$draftKey", "pending").commit() }
                    if (!recorded || instance != state.instanceId || epoch != state.epoch || transport !== client ||
                        terminal.id != state.terminalSnapshot?.terminal?.id || !state.live || "terminal.input" !in state.capabilities) {
                        terminalPreferences.edit().remove("delivery.$draftKey").apply()
                        if (terminalDraftKey(state) == draftKey) state = state.copy(terminalDelivery = "Input not sent. Reconnect or check device storage.", issue = "Input not sent. Your draft is retained.")
                        return@withLock false
                    }
                    val params = JSONObject().put("instance_id", instance).put("epoch", epoch)
                        .put("terminal_id", terminal.id).put("input", if (appendReturn) "$input\r" else input)
                    requestedTerminalSize?.takeIf { it.first == terminal.id }?.let { size ->
                        params.put("columns", size.second).put("rows", size.third)
                    }
                    val accepted = transport.rpc("terminal.input", params, UUID.randomUUID().toString())
                    if (accepted.optString("outcome") != "accepted") throw GatewayException("Zed did not confirm terminal input.")
                    val savedDraft = terminalPreferences.getString(draftKey, "")
                    terminalPreferences.edit().remove("delivery.$draftKey").apply {
                        if (draft != null && savedDraft == draft) remove(draftKey)
                    }.apply()
                    if (instance != state.instanceId || epoch != state.epoch || transport !== client || terminal.id != state.terminalSnapshot?.terminal?.id) return@withLock false
                    state = state.copy(terminalDelivery = "Input accepted by Zed", terminalAcceptedDraft = draft, terminalInputUncertain = false,
                        issue = if (state.issue.startsWith("Terminal input rejected.") || state.issue.startsWith("Terminal delivery unknown.")) "" else state.issue)
                    loadTerminal(terminal, refresh = true)
                    true
                } catch (cancelled: CancellationException) {
                    if (terminalDraftKey(state) == draftKey) state = state.copy(terminalInputUncertain = true, terminalDelivery = "Delivery unknown. Check desktop Zed before sending more input.")
                    throw cancelled
                }
                catch (error: Exception) {
                    terminalInputGeneration += 1
                    val rejected = terminalInputRejected((error as? GatewayException)?.code)
                    if (rejected) terminalPreferences.edit().remove("delivery.$draftKey").apply()
                    else terminalPreferences.edit().putString("delivery.$draftKey", "unknown").apply()
                    if (instance == state.instanceId && epoch == state.epoch && transport === client && terminal.id == state.terminalSnapshot?.terminal?.id) {
                        val message = if (rejected) "Terminal input rejected. Your draft is retained: ${error.message.orEmpty()}"
                            else "Terminal delivery unknown. Your draft is retained. Check desktop Zed before resending; the command may have run: ${error.message.orEmpty()}"
                        state = state.copy(issue = message, terminalDelivery = message, terminalInputUncertain = !rejected,
                            capabilities = if ((error as? GatewayException)?.code == "UNSUPPORTED_CAPABILITY") state.capabilities - "terminal.input" else state.capabilities)
                    }
                    false
                } finally {
                    if (terminalDraftKey(state) == draftKey) state = state.copy(terminalInputPending = false)
                }
            }
        }
    }
    fun acknowledgeTerminalDelivery() {
        if (state.terminalInputPending || !state.terminalInputUncertain) return
        terminalPreferences.edit().remove("delivery.${terminalDraftKey(state)}").apply()
        state = state.copy(terminalInputUncertain = false, terminalDelivery = "Previous input reviewed. Nothing was resent.",
            issue = if (state.issue.startsWith("Terminal delivery unknown.")) "" else state.issue)
    }
    fun resizeTerminal(columns: Int, rows: Int) = viewModelScope.launch {
        val terminal = state.terminalSnapshot?.terminal ?: return@launch
        val transport = client ?: return@launch
        val safeColumns = columns.coerceIn(24, 120)
        val safeRows = rows.coerceIn(8, 80)
        val requested = Triple(terminal.id, safeColumns, safeRows)
        if (!state.live || "terminal.resize" !in state.capabilities || requestedTerminalSize == requested) return@launch
        requestedTerminalSize = requested
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, terminal.id)
        try {
            transport.rpc("terminal.resize", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("terminal_id", terminal.id).put("columns", safeColumns).put("rows", safeRows), UUID.randomUUID().toString())
            if (transport === client && scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.terminalSnapshot?.terminal?.id)) {
                delay(100)
                loadTerminal(terminal, refresh = true)
            }
        } catch (error: Exception) {
            if ((error as? GatewayException)?.code == "UNSUPPORTED_CAPABILITY") {
                state = state.copy(capabilities = state.capabilities - "terminal.resize")
            } else if (transport === client) state = state.copy(issue = "Could not fit the terminal to this screen: ${error.message.orEmpty()}")
        }
    }
    fun stopTerminalTask() = viewModelScope.launch {
        val terminal = state.terminalSnapshot?.terminal ?: return@launch
        if ("task.stop" !in state.capabilities) return@launch
        try {
            client!!.rpc("task.stop", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("terminal_id", terminal.id), UUID.randomUUID().toString())
            delay(150); loadProjectContext(); loadTerminal(terminal, refresh = true)
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    private fun decodeTerminal(row: JSONObject): NativeTerminal? {
        val id = row.optString("terminal_id"); if (id.isBlank()) return null
        val task = row.optJSONObject("task")
        return NativeTerminal(id, row.optString("title", "Terminal"), row.optString("working_directory").takeIf { it.isNotBlank() },
            task?.optString("label")?.takeIf { it.isNotBlank() }, task?.optJSONObject("status")?.optString("state")?.takeIf { it.isNotBlank() })
    }
    fun runConfiguredTask(task: NativeConfiguredTask) = viewModelScope.launch {
        if ("task.run" !in state.capabilities) return@launch
        try {
            client!!.rpc("task.run", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("task_id", task.id), UUID.randomUUID().toString())
            delay(250); loadProjectContext()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    fun controlDebugger(session: NativeDebuggerSession, action: String, thread: NativeDebuggerThread? = null) = viewModelScope.launch {
        if ("debugger.control" !in state.capabilities) return@launch
        val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
            .put("session_id", session.id).put("action", action)
        if (thread != null) params.put("thread_id", thread.id)
        try {
            client!!.rpc("debugger.control", params, UUID.randomUUID().toString())
            delay(180); loadProjectContext()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    fun launchDebugger(scenario: NativeDebugScenario) = viewModelScope.launch {
        if ("debugger.launch" !in state.capabilities) return@launch
        try {
            client!!.rpc("debugger.launch", JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("scenario_id", scenario.id), UUID.randomUUID().toString())
            delay(350); loadProjectContext()
        } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) }
    }
    private fun decodeDebuggerSession(row: JSONObject): NativeDebuggerSession? {
        val id = row.optString("session_id"); if (id.isBlank()) return null
        val capabilities = row.optJSONObject("capabilities")
        val threads = row.optJSONArray("threads").objects().mapNotNull { thread ->
            if (!thread.has("thread_id")) null else NativeDebuggerThread(thread.optLong("thread_id"),
                thread.optString("name", "Thread ${thread.optLong("thread_id")}"), thread.optString("status", "unknown"))
        }
        return NativeDebuggerSession(id, row.optString("label", "Debugger"), row.optString("adapter", "DAP"),
            row.optBoolean("terminated"), capabilities?.optBoolean("restart") ?: false,
            capabilities?.optBoolean("step_back") ?: false, threads)
    }
    fun loadDirectory(path: String) = viewModelScope.launch {
        val request = ++directoryRequest
        val scope = projectAccessScope(state)
        fun current() = request == directoryRequest && scope == projectAccessScope(state)
        state = state.copy(projectFolderEntries = null, projectFolderPath = path, projectFolderTruncated = false,
            projectFolderLoading = true, projectFolderError = "")
        val transport = client
        val unavailable = when {
            !state.live || transport == null -> "Reconnect to browse this workspace."
            state.selectedThreadId == null -> "Open an exposed session to browse its project."
            "project.directory" !in state.capabilities && "project.files" !in state.capabilities -> "Enable project file access in desktop ZedLink settings."
            else -> null
        }
        if (unavailable != null) {
            state = state.copy(projectFolderLoading = false, projectFolderError = unavailable)
            return@launch
        }
        if ("project.directory" !in state.capabilities) {
            val prefix = if (path.isEmpty()) "" else "$path/"
            state = state.copy(projectFolderLoading = false, projectFolderEntries = state.projectFiles.filter {
                it.id.startsWith(prefix) && !it.id.removePrefix(prefix).contains('/')
            }, projectFolderTruncated = state.projectFilesTruncated)
            return@launch
        }
        try {
            val result = transport!!.rpc("project.directory", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3]).put("thread_id", scope[4]).put("path", path))
            if (!current()) return@launch
            if (result.optString("directory") != path || result.optJSONArray("entries") == null) throw GatewayException("Invalid directory listing")
            val files = result.optJSONArray("entries").objects().mapNotNull { row ->
                val name = row.optString("path"); if (name.isBlank()) null else NativeProjectFile(name, row.optString("kind", "file"), row.optIntOrNull("size")) }
            state = state.copy(projectFolderEntries = files, projectFolderLoading = false, projectFolderTruncated = result.optBoolean("truncated"))
        } catch (cancelled: CancellationException) {
            if (current()) state = state.copy(projectFolderLoading = false)
            throw cancelled
        } catch (error: Exception) {
            if (current()) state = state.copy(projectFolderLoading = false, projectFolderError = error.message ?: "Folder unavailable.")
        }
    }
    fun previewFile(path: String) = viewModelScope.launch {
        val scope = projectAccessScope(state)
        val request = ++previewRequest
        state = state.copy(previewTitle = path, previewContent = "", previewReadable = false, previewLoading = true, previewTruncated = false, previewError = "")
        fun current() = request == previewRequest && scope == projectAccessScope(state)
        val transport = client
        val unavailable = when {
            !state.live || transport == null -> "Reconnect to read this file."
            state.selectedThreadId == null -> "Open an exposed session first."
            "project.file" !in state.capabilities -> "File reading is unavailable. Enable project file access in desktop ZedLink settings."
            else -> null
        }
        if (unavailable != null) {
            state = state.copy(previewLoading = false, previewError = unavailable)
            return@launch
        }
        try {
            val result = transport!!.rpc("project.file", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3]).put("thread_id", scope[4]).put("path", path))
            if (!current()) return@launch
            if (result.optString("path") != path || result.opt("content") !is String) throw GatewayException("Invalid file preview")
            state = state.copy(previewContent = result.getString("content"), previewReadable = true, previewLoading = false, previewTruncated = result.optBoolean("truncated"))
        } catch (cancelled: CancellationException) {
            if (current()) state = state.copy(previewLoading = false)
            throw cancelled
        } catch (error: Exception) {
            if (current()) state = state.copy(previewLoading = false, previewError = error.message ?: "File unavailable.")
        }
    }
    fun toggleContextPath(path: String) {
        if (path in state.contextPaths) {
            state = state.copy(contextPaths = state.contextPaths - path)
        } else if (state.live && state.selectedThreadId != null && "project.file" in state.capabilities && "thread.attachments" in state.capabilities &&
            path == state.previewTitle && state.previewReadable && !state.previewTruncated && state.previewError.isBlank()) {
            state = state.copy(contextPaths = state.contextPaths + path, contextScope = projectAccessScope(state))
        }
    }
    fun loadDiff() = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val revision = state.changesRevision ?: return@launch
        val scope = listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)
        if (!state.live || "changes.diff" !in state.capabilities) return@launch
        fun current() = scope == listOf(state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId) && revision == state.changesRevision && activeClient === client
        state = state.copy(previewTitle = "Working tree diff", previewContent = "", previewLoading = true, previewTruncated = false)
        try {
            repeat(40) {
                val result = activeClient.rpc("changes.diff", JSONObject().put("instance_id", scope[2]).put("epoch", scope[3])
                    .put("thread_id", scope[4]).put("revision", revision))
                if (!current()) return@launch
                if (result.optString("revision") != revision) throw GatewayException("Diff revision changed. Refresh Changes.")
                when (result.optString("outcome")) {
                    "ready" -> {
                        state = state.copy(previewContent = result.optString("diff").ifEmpty { "No textual diff at this revision." },
                            previewLoading = false, previewTruncated = result.optBoolean("truncated"))
                        return@launch
                    }
                    "loading" -> delay(250)
                    else -> throw GatewayException("Diff is unavailable at this revision.")
                }
            }
            throw GatewayException("Diff is still loading. Refresh again to check its status.")
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { if (current()) state = state.copy(issue = error.message.orEmpty(), previewLoading = false) }
    }
    fun mutateChange(change: NativeChange) = viewModelScope.launch { try {
        val method = if (change.staging == "staged") "changes.unstage" else "changes.stage"
        client!!.rpc(method, JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch).put("thread_id", state.selectedThreadId)
            .put("revision", state.changesRevision).put("paths", JSONArray(listOf(change.id))), UUID.randomUUID().toString())
        loadProjectContext()
    } catch (error: Exception) { state = state.copy(issue = error.message.orEmpty()) } }

    fun refreshCommands() = viewModelScope.launch {
        val id = state.selectedThreadId ?: return@launch
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        runCatching { loadCommands(id) }.onFailure {
            if (scope == listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) state = state.copy(issue = it.message.orEmpty())
        }
    }

    private suspend fun loadCommands(id: String) {
        if ("thread.commands" !in state.capabilities) return
        val scope = listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, id)
        val result = client!!.rpc("thread.commands", JSONObject().put("instance_id", state.instanceId)
            .put("epoch", state.epoch).put("thread_id", id))
        if (scope != listOf(connectionGeneration, state.profile?.gatewayId, state.targetId, state.instanceId, state.epoch, state.selectedThreadId)) return
        lastCommandsRefresh = System.currentTimeMillis()
        state = state.copy(commands = result.optJSONArray("commands").objects().mapNotNull { row ->
            val name = row.optString("name"); if (name.isBlank()) null else NativeCommand(name,
                row.optString("description", "Zed Agent command"), row.optString("category", "agent"),
                row.optBoolean("requires_argument"), row.optString("input_hint").takeIf { it.isNotBlank() && it != "null" },
                row.optString("execution", "prompt"), row.optString("confirmation").takeIf { it.isNotBlank() }, row.optString("warning").takeIf { it.isNotBlank() && it != "null" })
        }.sortedBy { it.name })
    }

    private fun checkIdentity(result: JSONObject) {
        if (result.optString("instance_id") != state.instanceId || result.optString("epoch") != state.epoch) {
            throw GatewayException("Desktop Zed restarted. Reconnect before sending.")
        }
    }

    fun expiredNotification() {
        state = state.copy(issue = "This notification expired or was already opened. Open the session to review current requests.")
    }
    fun handleApprovalNotification(data: Map<String, String>, action: String) = viewModelScope.launch {
        fun matches() = data["gateway"] == state.profile?.gatewayId && data["target"] == state.targetId &&
            data["instance"] == state.instanceId && data["epoch"] == state.epoch
        // A notification can cold-start the app before its saved connection has loaded.
        for (attempt in 0 until 80) {
            if (!state.connecting) break
            delay(250)
        }
        if (state.connecting) {
            state = state.copy(issue = "Connection is still restoring. Open the session to review current requests.")
            return@launch
        }
        val thread = data["thread"] ?: return@launch
        if (!matches() || state.threads.none { it.id == thread }) {
            state = state.copy(issue = "This notification belongs to an older or different connection. Open the session to review current requests.")
            return@launch
        }
        selectThread(thread).join()
        if (!matches() || !state.live || state.issue.isNotBlank() || state.selectedThreadId != thread || state.snapshot == null) return@launch
        if (action != "approve" && action != "deny") return@launch
        val approval = state.snapshot?.approvals?.firstOrNull { it.id == data["approval"] && it.turnId.toString() == data["turn"] && it.subagentId.orEmpty() == data["child"] }
        val kind = if (action == "approve") "allow_once" else "reject_once"
        val decision = approval?.decisions?.firstOrNull { it.optionId == data["option"] && it.optionKind == kind && it.choiceIndex == null && it.selectedPatternIndices.isEmpty() && it.action == null }
        if (approval == null || decision == null || approval.detailsTruncated || approval.authorizationKind != "permission_grant") {
            state = state.copy(issue = "This approval changed or was already resolved. Review the current session.")
            return@launch
        }
        respondApproval(approval, decision).join()
    }

    fun respondApproval(approval: NativeApproval, decision: NativeApprovalDecision) = viewModelScope.launch {
        val activeClient = client ?: return@launch
        val threadId = state.selectedThreadId ?: return@launch
        val turnId = approval.turnId ?: return@launch
        if ("approval.respond" !in state.capabilities) return@launch
        try {
            val params = JSONObject().put("instance_id", state.instanceId).put("epoch", state.epoch)
                .put("thread_id", threadId).put("turn_id", turnId)
                .put("approval_id", approval.id).put("option_id", decision.optionId)
            decision.choiceIndex?.let { params.put("choice_index", it) }
            if (decision.selectedPatternIndices.isNotEmpty()) {
                params.put("selected_pattern_indices", JSONArray(decision.selectedPatternIndices))
            }
            approval.subagentId?.let { params.put("subagent_id", it) }
            val result = activeClient.rpc("approval.respond", params)
            if (result.optString("outcome") != "resolved") throw GatewayException("Zed returned an invalid approval state.")
            state = state.copy(delivery = "Sent “${decision.displayLabel}” to desktop Zed.", issue = "")
            loadSnapshot(threadId)
        } catch (error: Exception) {
            state = state.copy(issue = error.message.orEmpty())
            runCatching { loadSnapshot(threadId) }
        }
    }

    private fun rememberWorkingEndpoint(profileId: String, endpoint: String) {
        val profiles = loadProfiles()
        val profile = profiles.firstOrNull { it.id == profileId } ?: return
        val saved = profile.endpoints.firstOrNull { it.trimEnd('/') == endpoint } ?: return
        if (profile.lastWorkingEndpoint == saved) return
        val updated = profile.copy(lastWorkingEndpoint = saved)
        persistProfiles(profiles.map { if (it.id == profileId) updated else it })
        state = state.copy(profiles = loadProfiles(), profile = if (state.profile?.id == profileId) state.profile?.copy(lastWorkingEndpoint = updated.lastWorkingEndpoint) else state.profile)
    }

    /** The address in use for the active profile and how it is reached ("через mesh"). */
    val activeRouteLabel: String? get() = state.profile?.let { it.routeLabel(EndpointSelection.active(it)) }

    private fun saveProfile(profile: ConnectionProfile): ConnectionProfile {
        val profiles = loadProfiles()
        val saved = ConnectionProfiles.profileForSave(profile, profiles)
        persistProfiles(profiles.filterNot { it.id == saved.id } + saved)
        return saved
    }

    private fun loadProfiles(): List<ConnectionProfile> {
        val saved = runCatching {
            preferences.getString("profiles", null)?.let(::JSONArray)?.objects()?.mapNotNull { row ->
                val endpoint = row.optString("endpoint")
                val gateway = row.optString("gateway_id")
                if (endpoint.isBlank() || gateway.isBlank()) null else ConnectionProfile(
                    row.optString("name", "Desktop"), endpoint, gateway,
                    row.optString("id").ifBlank { java.util.UUID.nameUUIDFromBytes("$gateway|$endpoint".toByteArray()).toString() }, row.optString("route", "Private HTTPS"),
                    row.optString("mesh_endpoint").takeIf { it.isNotBlank() }, row.optString("last_working_endpoint").takeIf { it.isNotBlank() })
            }
        }.getOrNull().orEmpty()
        if (saved.isNotEmpty()) return saved
        val endpoint = preferences.getString("endpoint", null) ?: return emptyList()
        val gateway = preferences.getString("gateway", null) ?: return emptyList()
        val migrated = listOf(ConnectionProfile(preferences.getString("name", "Desktop")!!, endpoint, gateway))
        // Scope the old credential while its legacy gateway identity still exists.
        TokenVault.read(getApplication(), gateway)
        persistProfiles(migrated)
        return migrated
    }

    override fun onCleared() {
        eventStreamGeneration++
        eventSocket?.cancel(); eventSocket = null
        pollJob?.cancel(); connectionJob?.cancel()
        super.onCleared()
    }

    private fun persistProfiles(profiles: List<ConnectionProfile>) {
        val rows = JSONArray()
        profiles.forEach { profile -> rows.put(JSONObject().put("name", profile.name)
            .put("endpoint", profile.endpoint).put("gateway_id", profile.gatewayId).put("id", profile.id).put("route", profile.route)
            .apply { profile.meshEndpoint?.takeIf { it.isNotBlank() }?.let { put("mesh_endpoint", it) } }
            .apply { profile.lastWorkingEndpoint?.let { put("last_working_endpoint", it) } }) }
        // Empty saved profiles must not resurrect a removed legacy connection.
        preferences.edit().putString("profiles", rows.toString())
            .remove("endpoint").remove("gateway").remove("name").apply()
    }

    private fun loadProfile(profiles: List<ConnectionProfile>): ConnectionProfile? {
        val active = preferences.getString("active_gateway", null)
        return profiles.firstOrNull { it.id == preferences.getString("active_profile", null) }
            ?: profiles.firstOrNull { it.gatewayId == active } ?: profiles.firstOrNull()
    }

    /** Telemetry for state changes: the connected gateway's tags, status breadcrumbs, and new error texts. */
    private fun reportStateChange(previous: AppState, next: AppState) {
        if (previous.profile?.gatewayId != next.profile?.gatewayId) Telemetry.selectGateway(next.profile?.gatewayId)
        if (previous.status != next.status) Telemetry.breadcrumb("ui.status", next.status)
        if (previous.selectedThreadId != next.selectedThreadId) Telemetry.breadcrumb("navigation", "thread ${next.selectedThreadId ?: "closed"}")
        listOf<Pair<String, (AppState) -> String>>(
            "issue" to { it.issue }, "connectionIssue" to { it.connectionIssue }, "projectFilesError" to { it.projectFilesError },
            "projectFolderError" to { it.projectFolderError }, "previewError" to { it.previewError },
        ).forEach { (field, text) ->
            val value = text(next)
            if (value.isNotBlank() && value != text(previous)) reportNotice(field, value, next)
        }
    }

    private fun reportNotice(field: String, text: String, at: AppState = state) =
        Telemetry.notice(field, text, at.profile?.gatewayId, at.targetId, at.selectedThreadId)
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }
private fun JSONArray?.integers(): List<Int> = if (this == null) emptyList() else (0 until length()).mapNotNull { index ->
    if (isNull(index)) null else optInt(index)
}
private fun JSONObject.optIntOrNull(key: String): Int? = if (!has(key) || isNull(key)) null else optInt(key)
