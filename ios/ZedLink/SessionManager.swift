import Foundation
import Combine
import Network

@MainActor final class SessionManager: ObservableObject {
    @Published private(set) var profile: ConnectionProfile? {
        didSet { if profile?.gatewayID != oldValue?.gatewayID { Telemetry.setActiveGateway(profile?.gatewayID) } }
    }
    @Published private(set) var targets: [ZedTarget] = []
    @Published private(set) var targetID: String?
    @Published private(set) var state: LinkState = .offline
    @Published private(set) var threads: [NativeThread] = []
    @Published private(set) var snapshot: ThreadSnapshot?
    @Published private(set) var lastSnapshotAt: Date?
    @Published private(set) var cachedConversations: [CachedConversation] = []
    @Published private(set) var instanceID: String?
    @Published private(set) var epoch: String?
    @Published private(set) var capabilities: Set<String> = []
    @Published private(set) var commands: [NativeCommand] = []
    @Published private(set) var createAgents: [AgentOption] = []
    @Published private(set) var elicitations: [NativeElicitation] = []
    @Published private(set) var queuedMessages: [NativeQueueEntry] = []
    @Published private(set) var editReview: NativeEditReview?
    @Published private(set) var threadSettings: NativeThreadSettings?
    @Published private(set) var projectFiles: [NativeProjectFile] = []
    @Published private(set) var changes: [NativeChange] = []
    @Published private(set) var changesRevision: String?
    @Published private(set) var terminals: [NativeTerminal] = []
    @Published private(set) var terminalSnapshot: NativeTerminalSnapshot?
    @Published private(set) var creatingTerminal = false
    @Published private(set) var configuredTasks: [NativeConfiguredTask] = []
    @Published private(set) var debuggerCatalog: [NativeDebugScenario] = []
    @Published private(set) var debuggerSessions: [NativeDebuggerSession] = []
    @Published private(set) var projectFolderEntries: [NativeProjectFile]?
    @Published private(set) var projectFolderTruncated = false
    private var directoryRequest = UUID()
    @Published private(set) var projectFilesTruncated = false
    @Published private(set) var previewReadable = false
    @Published private(set) var previewLoading = false
    @Published private(set) var previewTruncated = false
    private var previewRequest = UUID()
    @Published private(set) var previewTitle = ""
    @Published private(set) var previewContent = ""
    @Published var contextPaths: Set<String> = []
    @Published var attachments: [PromptAttachment] = []
    /// Files uploaded into the thread's project (`project.upload.*`), sent as `upload_refs`.
    @Published private(set) var uploads: [ComposerUpload] = []
    private var uploadTasks: [UUID: Task<Void, Never>] = [:]
    /// The thread `thread.open` is reloading; `loadThreads` keeps it selected meanwhile.
    @Published private(set) var recoveringThreadID: String?
    @Published private(set) var supportsImages: Bool?
    @Published private(set) var liveActivity = NativeAgentActivity.ready
    @Published private(set) var diffContent = ""
    @Published private(set) var diffLoading = false
    @Published private(set) var diffTruncated = false
    @Published private(set) var workspaceLoading = false
    @Published private(set) var resolvingApprovals: Set<String> = []
    @Published private(set) var resolvingElicitations: Set<String> = []
    @Published var showConnections = false
    @Published private(set) var demoPreview = false
    private var summaryCache: [String: (Date, NativeThread)] = [:]
    func isRespondingToElicitation(_ id: String) -> Bool { resolvingElicitations.contains((operationScope + [id]).joined(separator: "\n")) }
    private var diffRequest = UUID()
    @Published private var storedWorkspaceHosts: [WorkspaceHost] = []
    private var storedWorkspaceScope: [String] = []
    @Published private(set) var workspaceLoaded = false
    @Published private(set) var workspaceProgress: String?
    @Published private(set) var workspaceIssue = "" {
        didSet { if workspaceIssue != oldValue { ErrorLog.shared.recordNotice("проект", workspaceIssue) } }
    }
    /// Breadcrumb filter for the sessions list; persisted per connection profile.
    @Published private(set) var workspaceFilter: WorkspaceFilter?
    private var workspaceRequest = UUID()
    private var searchRequest = UUID()
    var operationScope: [String] { [generation.uuidString, profile?.id.uuidString ?? "", targetID ?? "", instanceID ?? "", epoch ?? "", selectedThreadID ?? ""] }
    func clearIssue() { issue = ""; notificationNeedsWorkspace = false }
    func reportIssue(_ message: String) { issue = message }
    var supportsUploads: Bool { capabilities.contains(ProjectUploader.capability) }

    func addImage(_ data: Data) {
        if supportsUploads {
            guard supportsImages != false else { issue = "The selected model does not support images."; return }
            let formatter = DateFormatter()
            formatter.locale = Locale(identifier: "en_US_POSIX")
            formatter.dateFormat = "yyyyMMdd-HHmmss"
            let stamp: String = formatter.string(from: Date())
            addUpload(fileName: "photo-\(stamp).jpg", mimeType: "image/jpeg", data: data)
            return
        }
        guard capabilities.contains("thread.attachments"), supportsImages != false else { issue = "This thread or model does not support image attachments."; return }
        guard attachments.count + contextPaths.count < 8, data.count <= 1024 * 1024 else { issue = "Use at most eight attachments, each image up to 1 MiB."; return }
        attachments.append(PromptAttachment(name: "image-\(attachments.count + 1).jpg", mimeType: "image/jpeg", data: data))
    }
    /// A text file from the phone. The bridge embeds `text/*`, JSON and XML uploads as text resources (256 KiB).
    func addTextFile(name: String, mimeType: String, data: Data) {
        guard capabilities.contains("thread.attachments") else { issue = "This Zed version does not accept attachments from the phone."; return }
        guard attachments.count + contextPaths.count < 8 else { issue = "A prompt can include at most eight attachments."; return }
        guard data.count <= 256 * 1024 else { issue = "Text files can be up to 256 KiB."; return }
        attachments.append(PromptAttachment(name: name, mimeType: mimeType, data: data))
    }
    /// An answer carried into a new thread. It travels as a file: Zed takes at most 3000 bytes
    /// of message text. Without any way to attach, a short answer becomes the draft.
    private func attachForkedAnswer(_ answer: String) {
        let data = Data(answer.utf8)
        if capabilities.contains("thread.attachments") && data.count <= 256 * 1024 {
            addTextFile(name: ForkedAnswer.fileName, mimeType: "text/markdown", data: data)
        } else if supportsUploads {
            addUpload(fileName: ForkedAnswer.fileName, mimeType: "text/markdown", data: data)
        } else if data.count <= ForkedAnswer.maxDraftBytes {
            draft = answer
        } else {
            issue = "The new session is open, but this Zed version cannot attach the answer. Copy it and paste it in parts."
        }
    }

    /// Uploads a phone file into the selected thread's project; the chip shows progress and the
    /// committed `upload_ref` goes into the next `thread.send`.
    func addUpload(fileName: String, mimeType: String?, data: Data) {
        guard supportsUploads, let client, let instanceID, let epoch, let threadID = selectedThreadID else {
            issue = "This Zed version does not accept file uploads from the phone."; return
        }
        guard uploads.count < ProjectUploader.maxRefsPerMessage else { issue = "A message can carry at most ten uploaded files."; return }
        let file: PreparedUpload = ProjectUploader.prepare(fileName: fileName, mimeType: mimeType, data: data)
        guard !file.data.isEmpty else { issue = "This file is empty."; return }
        guard file.data.count <= ProjectUploader.maxBytes else { issue = "Files can be up to 25 MiB."; return }
        let id = UUID()
        uploads.append(ComposerUpload(id: id, name: file.fileName, mimeType: file.mimeType, size: file.data.count))
        let projectID: String? = threads.first(where: { $0.id == threadID })?.projectID ?? historyThread(threadID)?.projectID
        uploadTasks[id] = Task { [weak self] in
            do {
                let committed: CommittedUpload = try await ProjectUploader.upload(
                    client: client, instanceID: instanceID, epoch: epoch, threadID: threadID, projectID: projectID, file: file
                ) { fraction in
                    guard let self, let index = self.uploads.firstIndex(where: { $0.id == id }) else { return }
                    self.uploads[index].progress = fraction
                }
                guard let self, let index = self.uploads.firstIndex(where: { $0.id == id }) else { return }
                self.uploads[index].ref = committed.ref
                self.uploads[index].progress = 1
                self.uploadTasks[id] = nil
            } catch {
                guard let self else { return }
                self.uploadTasks[id] = nil
                guard !(error is CancellationError), let index = self.uploads.firstIndex(where: { $0.id == id }) else { return }
                self.uploads[index].failure = ProjectUploader.describe(error)
            }
        }
    }

    /// Removes a chip; an upload still in progress is cancelled and aborted on the desktop.
    func removeUpload(_ id: UUID) {
        uploadTasks[id]?.cancel()
        uploadTasks[id] = nil
        uploads.removeAll { $0.id == id }
    }

    private func dropUploads() {
        for task in uploadTasks.values { task.cancel() }
        uploadTasks = [:]
        uploads = []
    }

    /// Adds a project file (project-relative path) to the next prompt.
    func addContextPath(_ path: String) {
        guard !contextPaths.contains(path) else { return }
        guard attachments.count + contextPaths.count < 8 else { issue = "A prompt can include at most eight attachments."; return }
        contextPaths.insert(path)
    }
    @Published private(set) var creatingThread = false
    @Published private(set) var selectedThreadID: String?
    @Published var notificationThreadID: String?
    /// A thread to push on the Summary tab's stack (Summary rows and push taps, §6.7).
    @Published var summaryThreadID: String?
    /// The message a conversation opened from a notification should scroll to.
    @Published var threadFocus: ThreadFocus?
    /// A notification without a thread: Summary shows its text.
    @Published var openedAlert: FeedItem?
    /// Changes when "go to workspace" narrowed the Sessions list; the app shows that list.
    @Published private(set) var workspaceRevealID: UUID?
    /// The tab the user is on; a thread created from a conversation opens on that tab's stack.
    var visibleStack: ThreadDestination = .sessions
    /// The selected thread's project is not open in Zed (`PROJECT_NOT_OPEN`, closed SSH project):
    /// the file browser offers "Открыть в Zed".
    @Published private(set) var projectNotOpen = false
    @Published private(set) var delivery = ""
    // Errors shown to the user are reported in one place (wiki/Telemetry.md, `["notice", template]`)
    // and kept in the error journal.
    @Published private(set) var issue = "" {
        didSet {
            if issue != oldValue {
                Telemetry.notice(issue, source: "session")
                ErrorLog.shared.recordNotice("экран", issue)
            }
        }
    }
    @Published private(set) var controlsIssue = "" {
        didSet {
            if controlsIssue != oldValue {
                Telemetry.notice(controlsIssue, source: "controls")
                ErrorLog.shared.recordNotice("управление тредом", controlsIssue)
            }
        }
    }
    @Published private(set) var notificationNeedsWorkspace = false
    /// The last `openThread` was dropped with ✕ on the activity banner: callers show no error.
    private(set) var openCancelled = false
    @Published private(set) var pending: PendingSend?
    /// The gateway's answer to an intercepted `/auto …` command (`result.intercepted == "autopilot"`).
    @Published private(set) var autopilotNote: String?
    private var autopilotNoteTask: Task<Void, Never>?
    /// Bumped when `EndpointSelection` switches the active address, so route labels redraw.
    @Published private(set) var routeRevision = 0
    @Published var draft = "" {
        didSet {
            guard let profile, let selectedThreadID else { return }
            let key = draftKey(profileID: profile.id, targetID: targetID, threadID: selectedThreadID)
            if draft.isEmpty { UserDefaults.standard.removeObject(forKey: key) }
            else { UserDefaults.standard.set(draft, forKey: key) }
        }
    }

    private var client: GatewayClient?
    /// Zed control (`zed.*`) for the current gateway + target; see the "Zed control" extension.
    @Published private var zedState = ZedControlState(scope: "") {
        didSet { if zedState.issue != oldValue.issue { Telemetry.notice(zedState.issue, source: "zed") } }
    }
    /// The restart confirmation shown at the app root (also after `TURNS_RUNNING`).
    @Published var zedRestartPrompt: ZedRestartPrompt?
    /// A `zed_hung` alert was tapped: show the Zed status and restart control.
    @Published var showZedControl = false
    private var zedMonitorTask: Task<Void, Never>?
    private var zedRecoveryTask: Task<Void, Never>?
    private var zedStatusRefreshing = false
    private var pollTask: Task<Void, Never>?
    private var eventTask: Task<Void, Never>?
    private var cacheTask: Task<Void, Never>?
    private var eventStreamLive = false
    private var lastFastSnapshot = Date.distantPast
    private var lastAuxiliaryRefresh = Date.distantPast
    private var generation = UUID()
    private var resumeTrace: ResumeTrace?
    private var pathMonitor: NWPathMonitor?
    private var pathRetryTask: Task<Void, Never>?
    private var pathMonitorGeneration = UUID()
    private var foregroundActive = true
    private var sawInitialPath = false
    private var refreshingLive = false
    private let threadExposureIssue = "The selected thread is no longer exposed in desktop Zed."

    private func isCancelledRequest(_ error: Error) -> Bool {
        error is CancellationError || (error as? URLError)?.code == .cancelled
    }

    var canSend: Bool { state == .live && capabilities.contains("thread.send") && selectedThreadID != nil && snapshot?.threadID == selectedThreadID && pending == nil }
    var canSteer: Bool {
        canSend && capabilities.contains("thread.send.steer") && snapshot?.supportsSteering == true
            && snapshot?.status == "Generating" && snapshot?.currentTurnID != nil
            && !draft.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("/")
    }
    func savedTargetID(for profile: ConnectionProfile) -> String? {
        UserDefaults.standard.string(forKey: targetKey(profile))
    }
    var visibleThreads: [NativeThread] {
        guard profile != nil else { return [] }
        let exposed = Set(threads.map(\.id))
        return threads + cachedConversations.filter { !exposed.contains($0.threadID) }
            .map { cached -> NativeThread in
                var thread = NativeThread(id: cached.threadID, title: cached.title, status: "Saved copy", currentTurnID: nil)
                if let history = historyThread(cached.threadID) {
                    thread.agentName = agentDisplayName(history.thread.agent)
                    thread.hostID = history.hostID
                    thread.projectID = history.projectID
                    thread.hostLabel = history.hostLabel
                    thread.workspaceLabel = history.project
                } else { thread.agentName = "Agent" }
                return thread
            }
    }

    /// A history `agent` id such as `claude-acp` as the name `thread.create.options` gives it.
    func agentDisplayName(_ raw: String) -> String {
        createAgents.first(where: { $0.id == raw })?.name ?? raw
    }

    /// `host · workspace` for a thread: bridge labels first, then `workspace.list`, then the project name.
    func placeLabel(for threadID: String) -> String? {
        let thread: NativeThread? = threads.first(where: { $0.id == threadID })
        let location: WorkspaceLocation? = thread.flatMap { workspaceLocation(for: $0) }
        let history: RecentHistoryThread? = historyThread(threadID)
        let host: String? = thread?.hostLabel ?? location?.host.label ?? history?.hostLabel
        let workspace: String? = thread?.workspaceLabel ?? location?.project.name ?? history?.project ?? thread?.project
        let parts: [String] = [host, workspace].compactMap { $0 }.filter { !$0.isEmpty }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    // MARK: Last-used agent (per connection and host)

    private func lastAgentKey(hostID: String?) -> String? {
        guard let profile else { return nil }
        return "zedlink.lastAgent.\(profile.gatewayID.lowercased()).\(hostID ?? targetID ?? "default")"
    }

    func lastUsedAgent(hostID: String?) -> String? {
        guard let key = lastAgentKey(hostID: hostID) else { return nil }
        return UserDefaults.standard.string(forKey: key)
    }

    func rememberAgent(_ agentID: String, hostID: String?) {
        guard let key = lastAgentKey(hostID: hostID) else { return }
        UserDefaults.standard.set(agentID, forKey: key)
    }
    func cachedConversation(_ id: String) -> CachedConversation? {
        cachedConversations.first { $0.threadID == id }
    }
    func markConversationVisible() { resumeTrace?.mark("Conversation visible") }
    var canCancel: Bool {
        state == .live && capabilities.contains("thread.cancel") && snapshot?.threadID == selectedThreadID
            && snapshot?.currentTurnID != nil
    }

    func disconnect() {
        pathRetryTask?.cancel(); pathRetryTask = nil
        refreshingLive = false
        summaryCache = [:]
        attachments = []; diffContent = ""; diffLoading = false; workspaceLoading = false; supportsImages = nil
        dropUploads(); recoveringThreadID = nil
        diffRequest = UUID(); workspaceRequest = UUID(); searchRequest = UUID()
        requestedTerminalID = nil
        generation = UUID()
        resumeTrace?.finish(); resumeTrace = nil
        pollTask?.cancel()
        eventTask?.cancel()
        cacheTask?.cancel()
        pollTask = nil
        eventTask = nil
        cacheTask = nil
        eventStreamLive = false
        lastFastSnapshot = .distantPast
        lastAuxiliaryRefresh = .distantPast
        lastCommandsRefresh = .distantPast
        liveActivity = .ready
        client = nil
        profile = nil
        targets = []
        targetID = nil
        state = .offline
        threads = []
        snapshot = nil
        lastSnapshotAt = nil
        cachedConversations = []
        selectedThreadID = nil
        instanceID = nil
        epoch = nil
        capabilities = []
        commands = []
        createAgents = []
        elicitations = []
        queuedMessages = []
        editReview = nil
        threadSettings = nil
        ApprovalNotifications.shared.clear()
        previewRequest = UUID(); previewReadable = false; previewLoading = false; previewTruncated = false; projectFilesTruncated = false
        projectFolderEntries = nil; directoryRequest = UUID(); projectNotOpen = false
        projectFiles = []; changes = []; changesRevision = nil; terminals = []; terminalSnapshot = nil; configuredTasks = []; debuggerCatalog = []; debuggerSessions = []; previewTitle = ""; previewContent = ""; contextPaths = []
        creatingThread = false
        pending = nil
        delivery = ""
        issue = ""
        controlsIssue = ""
        notificationNeedsWorkspace = false
        workspaceFilter = nil
    }

    func connect(_ nextProfile: ConnectionProfile, target requestedTargetID: String? = nil,
                 routeRetryAttempt: Int = 0) async {
        let serverActivity = ServerActivity.shared.begin(routeRetryAttempt == 0 ? "Подключаюсь к gateway…" : nil)
        defer { serverActivity.end() }
        let sameProfile = profile?.gatewayID.caseInsensitiveCompare(nextProfile.gatewayID) == .orderedSame
        let sameTarget = requestedTargetID == nil || requestedTargetID == targetID
        let previousThread = sameProfile && sameTarget ? selectedThreadID : nil
        let previousSnapshot = sameProfile && (requestedTargetID == nil || requestedTargetID == targetID) ? snapshot : nil
        let previousSnapshotAt = previousSnapshot == nil ? nil : lastSnapshotAt
        let previousThreads = sameProfile && (requestedTargetID == nil || requestedTargetID == targetID) ? threads : []
        let previousTargets = sameProfile ? targets : []
        let previousActivity = liveActivity
        let previousInstance = instanceID
        let previousEpoch = epoch
        let previousPending = sameProfile ? pending : nil
        let previousTarget = sameProfile ? targetID : nil
        let previousScope = operationScope
        let previousAttachments = attachments
        let previousContextPaths = contextPaths
        // Committed uploads stay valid in the same project; unfinished ones are cancelled.
        let previousUploads: [ComposerUpload] = uploads.filter { $0.ref != nil }
        disconnect()
        if !sameProfile { draft = "" }
        let current = generation
        profile = nextProfile
        workspaceFilter = UserDefaults.standard.data(forKey: workspaceFilterKey(nextProfile))
            .flatMap { try? JSONDecoder().decode(WorkspaceFilter.self, from: $0) }
        state = .connecting
        ensureZedMonitor()
        resumeTrace = ResumeTrace()
        let savedTarget = UserDefaults.standard.string(forKey: targetKey(nextProfile))
        let initialTarget = requestedTargetID ?? previousTarget ?? savedTarget
        if let initialTarget {
            targetID = initialTarget
            if initialTarget == previousTarget {
                selectedThreadID = previousThread
                snapshot = previousSnapshot
                lastSnapshotAt = previousSnapshotAt
                threads = previousThreads
                targets = previousTargets
                liveActivity = previousActivity
            }
            cachedConversations = await ConversationCache.shared.list(gatewayID: nextProfile.gatewayID, targetID: initialTarget)
            guard current == generation else { return }
            resumeTrace?.mark("Saved conversation ready")
        }
        do {
            guard let token = await CredentialVault.shared.read(nextProfile) else {
                throw GatewayFailure.native("Pair this device first.")
            }
            guard current == generation else { return }
            let discoveryClient = GatewayClient(profile: nextProfile, token: token)
            if let initialTarget {
                let rememberedThread = previousThread ?? UserDefaults.standard.string(forKey: selectedThreadKey(nextProfile, targetID: initialTarget))
                var params: [String: Any] = [:]
                if let rememberedThread { params["thread_id"] = rememberedThread }
                if sameTarget, let previousInstance, let previousEpoch {
                    params["instance_id"] = previousInstance
                    params["epoch"] = previousEpoch
                }
                let persistedPending = UserDefaults.standard.data(forKey: pendingKey(nextProfile))
                    .flatMap { try? JSONDecoder().decode(PendingSend.self, from: $0) }
                if let pendingID = (previousPending ?? persistedPending)?.id { params["pending_request_id"] = pendingID }
                do {
                    let resumed = try await GatewayClient(profile: nextProfile, token: token, targetID: initialTarget)
                        .rpc("session.resume", params: params)
                    guard current == generation else { return }
                    try await applyResume(resumed, profile: nextProfile, token: token, targetID: initialTarget,
                                          rememberedThread: rememberedThread, previousPending: previousPending,
                                          previousTarget: previousTarget, previousScope: previousScope,
                                          previousAttachments: previousAttachments, previousContextPaths: previousContextPaths,
                                          previousUploads: previousUploads, current: current)
                    return
                } catch GatewayFailure.native("UNSUPPORTED_CAPABILITY"), GatewayFailure.native("UNKNOWN_TARGET") {
                    // Older gateways use the established discovery and snapshot flow.
                }
            }
            try await discoveryClient.verifyIdentity()
            guard current == generation else { return }
            resumeTrace?.mark("Gateway identity verified")
            let registry = try await discoveryClient.rpc("instance.list")
            guard current == generation else { return }
            guard let rows = registry["targets"] as? [[String: Any]], !rows.isEmpty else {
                throw GatewayFailure.native("This gateway has no configured Zed targets.")
            }
            targets = rows.compactMap { row in
                guard let id = row["target_id"] as? String, let label = row["label"] as? String else { return nil }
                return ZedTarget(id: id, label: label, available: row["available"] as? Bool ?? false)
            }
            let preferredTarget = requestedTargetID ?? previousTarget ?? savedTarget
                ?? registry["default_target_id"] as? String
            let selectedTarget: ZedTarget
            if let preferredTarget {
                guard let configured = targets.first(where: { $0.id == preferredTarget }) else {
                    throw GatewayFailure.native("The saved workspace is no longer configured. Choose a workspace in Connections.")
                }
                selectedTarget = configured
            } else {
                guard let configured = targets.first(where: { $0.available }) ?? targets.first else {
                    throw GatewayFailure.native("This gateway has no configured Zed targets.")
                }
                selectedTarget = configured
            }
            targetID = selectedTarget.id
            if selectedTarget.id != initialTarget {
                selectedThreadID = nil
                snapshot = nil
                lastSnapshotAt = nil
                threads = []
                cachedConversations = await ConversationCache.shared.list(gatewayID: nextProfile.gatewayID, targetID: selectedTarget.id)
                guard current == generation else { return }
            }
            UserDefaults.standard.set(selectedTarget.id, forKey: targetKey(nextProfile))
            let nextClient = GatewayClient(profile: nextProfile, token: token, targetID: selectedTarget.id)
            let info = try await nextClient.rpc("instance.info")
            guard current == generation,
                  let instance = info["instance_id"] as? String,
                  let nextEpoch = info["epoch"] as? String else { return }
            client = nextClient
            instanceID = instance
            epoch = nextEpoch
            resumeTrace?.mark("Native instance verified")
            if previousInstance != instance || previousEpoch != nextEpoch { snapshot = nil; lastSnapshotAt = nil }
            capabilities = Set(info["capabilities"] as? [String] ?? [])
            restorePending(for: nextProfile)
            if let previousPending, selectedTarget.id == previousTarget,
               let restored = pending, restored.id == previousPending.id,
               restored.instanceID == previousPending.instanceID,
               restored.epoch == previousPending.epoch,
               restored.threadID == previousPending.threadID {
                // Keep the exact in-memory retry payload, including uploads and context.
                // Persisted identity alone intentionally cannot reconstruct that payload.
                pending = previousPending
            }
            if let previousPending, selectedTarget.id == previousTarget {
                pending = previousPending
                persistPending(for: nextProfile)
                delivery = "Delivery unknown. Reconcile before retrying; the request was not resent."
            }
            let rememberedThread = previousThread ?? UserDefaults.standard.string(forKey: selectedThreadKey(nextProfile, targetID: selectedTarget.id))
            selectedThreadID = rememberedThread
            try await loadThreads(includeSummaries: false)
            guard current == generation else { return }
            resumeTrace?.mark("Thread list ready")
            if let rememberedThread, threads.contains(where: { $0.id == rememberedThread }) {
                selectedThreadID = rememberedThread
                if Array(operationScope.dropFirst(2)) == Array(previousScope.dropFirst(2)) {
                    attachments = previousAttachments
                    contextPaths = previousContextPaths
                    uploads = previousUploads
                }
                do {
                    try await loadSnapshot(rememberedThread, refreshAuxiliary: false)
                    resumeTrace?.mark("Native snapshot ready")
                } catch let failure as GatewayFailure where failure.isThreadNotLoaded {
                    // Zed restarted: the thread is in history but not loaded. Recovered once live.
                }
            }
            guard current == generation else { return }
            state = .live
            pathRetryTask?.cancel(); pathRetryTask = nil
            resumeTrace?.mark("Live ready")
            resumeTrace?.finish(); resumeTrace = nil
            lastAuxiliaryRefresh = Date()
            issue = ""
            pollTask = Task { [weak self] in
                guard let self else { return }
                await self.pollLoop(current)
            }
            startEventStream(current)
            if let rememberedThread { Task { [weak self] in await self?.restoreRememberedThread(rememberedThread, current: current) } }
            Task { [weak self] in await self?.syncAPNs() }
            Task { [weak self] in _ = await self?.refreshZedStatus() }
        } catch {
            guard current == generation else { return }
            if isCancelledRequest(error) {
                state = .reconnecting
                issue = ""
                pathRetryTask?.cancel()
                pathRetryTask = Task { [weak self] in
                    try? await Task.sleep(for: .milliseconds(500))
                    guard let self, !Task.isCancelled, current == self.generation else { return }
                    self.pathRetryTask = nil
                    await self.refresh()
                }
                return
            }
            let transientRouteFailure = (error as? GatewayFailure)?.isTransientRouteFailure == true
            state = transientRouteFailure && foregroundActive ? .reconnecting : .offline
            issue = error.localizedDescription
            resumeTrace?.finish(); resumeTrace = nil
            // The gateway may be reachable while Zed is closed or hung; `zed.status` tells which.
            Task { [weak self] in _ = await self?.refreshZedStatus() }
            if transientRouteFailure && foregroundActive {
                let delaySeconds = min(60, 5 << min(routeRetryAttempt, 4))
                pathRetryTask?.cancel()
                pathRetryTask = Task { [weak self] in
                    try? await Task.sleep(for: .seconds(Int64(delaySeconds)))
                    guard let self, !Task.isCancelled, self.foregroundActive,
                          current == self.generation else { return }
                    self.pathRetryTask = nil
                    await self.connect(nextProfile, target: requestedTargetID,
                                       routeRetryAttempt: min(routeRetryAttempt + 1, 4))
                }
            }
        }
    }

    private func applyResume(_ result: [String: Any], profile: ConnectionProfile, token: String, targetID resumedTarget: String,
                             rememberedThread: String?, previousPending: PendingSend?, previousTarget: String?,
                             previousScope: [String], previousAttachments: [PromptAttachment],
                             previousContextPaths: Set<String>, previousUploads: [ComposerUpload] = [],
                             current: UUID) async throws {
        guard let instance = result["instance_id"] as? String,
              let nextEpoch = result["epoch"] as? String,
              let target = result["target"] as? [String: Any],
              target["target_id"] as? String == resumedTarget,
              let label = target["label"] as? String,
              let rows = result["threads"] as? [[String: Any]] else { throw GatewayFailure.invalidResponse }
        targetID = resumedTarget
        targets = [ZedTarget(id: resumedTarget, label: label, available: true)]
        UserDefaults.standard.set(resumedTarget, forKey: targetKey(profile))
        client = GatewayClient(profile: profile, token: token, targetID: resumedTarget)
        guard current == generation else { return }
        if snapshot?.instanceID != instance || snapshot?.epoch != nextEpoch { snapshot = nil; lastSnapshotAt = nil }
        instanceID = instance
        epoch = nextEpoch
        capabilities = Set(result["capabilities"] as? [String] ?? [])
        resumeTrace?.mark("Gateway and native instance verified")
        restorePending(for: profile)
        if let previousPending, resumedTarget == previousTarget {
            pending = previousPending
            persistPending(for: profile)
            delivery = "Delivery unknown. Reconcile before retrying; the request was not resent."
        }
        if let pending, pending.instanceID == instance, pending.epoch == nextEpoch,
           let status = result["pending_status"] as? [String: Any], status["known"] as? Bool == true {
            delivery = "Zed knows this request (\(status["outcome"] as? String ?? "unknown")); native acceptance remains provisional."
        }
        selectedThreadID = rememberedThread
        try await loadThreads(prefetched: ["instance_id": instance, "epoch": nextEpoch, "threads": rows], includeSummaries: false)
        guard current == generation else { return }
        resumeTrace?.mark("Thread list ready")
        if let rememberedThread, threads.contains(where: { $0.id == rememberedThread }) {
            if Array(operationScope.dropFirst(2)) == Array(previousScope.dropFirst(2)) {
                attachments = previousAttachments
                contextPaths = previousContextPaths
                uploads = previousUploads
            }
            do {
                try await loadSnapshot(rememberedThread, refreshAuxiliary: false,
                                       prefetched: result["snapshot"] as? [String: Any])
                resumeTrace?.mark("Native snapshot ready")
            } catch let failure as GatewayFailure where failure.isThreadNotLoaded {
                // Zed restarted: the thread is in history but not loaded. Recovered once live.
            }
        }
        guard current == generation else { return }
        state = .live
        issue = ""
        resumeTrace?.mark("Live ready")
        resumeTrace?.finish(); resumeTrace = nil
        lastAuxiliaryRefresh = Date()
        pollTask = Task { [weak self] in
            guard let self else { return }
            await self.pollLoop(current)
        }
        startEventStream(current)
        if let rememberedThread { Task { [weak self] in await self?.restoreRememberedThread(rememberedThread, current: current) } }
        Task { [weak self] in await self?.refreshTargets(current: current) }
        Task { [weak self] in await self?.syncAPNs() }
        Task { [weak self] in _ = await self?.refreshZedStatus() }
    }

    func syncAPNs() async {
        guard state == .live, let client, !demoPreview else { return }
        let current = generation
        let notifications = ApprovalNotifications.shared
        await notifications.refreshStatus()
        do {
            let status = try await client.apnsStatus()
            guard current == generation else { return }
            if !notifications.enabled {
                if status.enabled { try await client.unregisterAPNs() }
                if current == generation { notifications.setNativePushStatus("Disabled") }
                return
            }
            guard status.supported else {
                notifications.setNativePushStatus("Gateway APNs provider is not configured")
                return
            }
            guard notifications.permitted else {
                notifications.setNativePushStatus("Allow iPhone notifications first")
                return
            }
            guard let token = notifications.remoteToken else {
                notifications.requestRemoteRegistration()
                return
            }
            #if DEBUG
            let environment = "sandbox"
            #else
            let environment = "production"
            #endif
            try await client.registerAPNs(token: token, environment: environment)
            if current == generation { notifications.setNativePushStatus("Registered with gateway; delivery unverified") }
        } catch {
            if current == generation { notifications.setNativePushStatus("Native push unavailable: \(error.localizedDescription)") }
        }
    }

    func testAPNs() async throws {
        let serverActivity = ServerActivity.shared.begin("Отправляю тестовый пуш…")
        defer { serverActivity.end() }
        guard state == .live, let client else { throw GatewayFailure.native("Reconnect to test native push.") }
        try await client.testAPNs()
    }

    /// After a resume: refreshes controls for a loaded thread, or reopens a thread that Zed knows
    /// from history but has not loaded (for example after a Zed restart) and selects it again.
    private func restoreRememberedThread(_ id: String, current: UUID) async {
        guard current == generation, state == .live else { return }
        let listed: Bool = threads.contains(where: { $0.id == id })
        if listed && snapshot?.threadID == id {
            await refreshAuxiliaryAfterResume(id, current: current)
            return
        }
        guard capabilities.contains("thread.open") else { return }
        if !listed {
            if supportsWorkspaces && workspaceHosts.isEmpty { await loadWorkspaces() }
            guard current == generation, historyThread(id) != nil || cachedConversation(id) != nil else { return }
        }
        guard await recoverThread(id), current == generation else { return }
        if issue == threadExposureIssue { issue = "" }
        await select(id)
    }

    /// The `workspace.list` history row for a thread id, when desktop Zed reported one.
    func historyThread(_ id: String) -> RecentHistoryThread? {
        for host in workspaceHosts {
            for project in host.projects {
                if let thread = project.threads.first(where: { $0.id == id }) {
                    return RecentHistoryThread(thread: thread, project: project.name, host: host.isSSH ? host.label : nil,
                                               hostID: host.id, projectID: project.id, hostLabel: host.label)
                }
            }
        }
        return nil
    }

    /// Error text with the native code, so a failure the app cannot recover from is identifiable.
    static func failureText(_ error: Error) -> String {
        let text: String = error.localizedDescription
        if case GatewayFailure.native(let code) = error, !text.contains(code),
           code.allSatisfy({ $0.isUppercase || $0 == "_" }) {
            return text + " (" + code + ")"
        }
        return text
    }

    /// `thread.open` for a thread Zed knows but has not loaded (`THREAD_NOT_LOADED`, or
    /// `THREAD_NOT_EXPOSED` after a restart), then waits until `thread.list` lists it.
    /// A second caller for the same thread waits for the first instead of reopening it.
    @discardableResult
    func recoverThread(_ id: String) async -> Bool {
        let serverActivity = ServerActivity.shared.begin("Открываю тред в Zed…")
        defer { serverActivity.end() }
        if recoveringThreadID == id {
            for _ in 0..<120 where recoveringThreadID == id {
                try? await Task.sleep(for: .milliseconds(500))
            }
            return threads.contains(where: { $0.id == id })
        }
        guard capabilities.contains("thread.open"), let client, recoveringThreadID == nil else { return false }
        let scope = workspaceScope
        recoveringThreadID = id
        defer { if recoveringThreadID == id { recoveringThreadID = nil } }
        do {
            let result = try await client.rpc("thread.open", params: workspaceParams(["thread_id": id]))
            guard let outcome = result["outcome"] as? String, outcome == "loading" || outcome == "loaded" else {
                throw GatewayFailure.invalidResponse
            }
            for attempt in 0..<60 {
                if attempt > 0 { try await Task.sleep(for: .seconds(1)) }
                guard scope == workspaceScope else { return false }
                try await loadThreads(includeSummaries: false)
                guard scope == workspaceScope else { return false }
                if threads.contains(where: { $0.id == id }) {
                    // A reloaded thread restarts its event sequence; the old page must not block it.
                    if selectedThreadID == id { snapshot = nil; lastSnapshotAt = nil }
                    return true
                }
            }
            throw GatewayFailure.native("Zed has not loaded this thread yet. Check desktop Zed, then try again. (THREAD_NOT_LOADED)")
        } catch {
            if scope == workspaceScope && !isCancelledRequest(error) {
                issue = "Could not reopen the thread in Zed: " + Self.failureText(error)
            }
            return false
        }
    }

    /// `loadSnapshot`, reopening the thread once when Zed reports it is not loaded.
    private func loadSnapshotRecovering(_ id: String) async throws {
        do {
            try await loadSnapshot(id, refreshAuxiliary: false)
        } catch let failure as GatewayFailure where failure.isThreadNotLoaded {
            guard capabilities.contains("thread.open"), await recoverThread(id) else { throw failure }
            var last: Error = failure
            for attempt in 0..<15 {
                if attempt > 0 { try await Task.sleep(for: .seconds(1)) }
                do {
                    try await loadSnapshot(id, refreshAuxiliary: false)
                    return
                } catch let next as GatewayFailure where next.isThreadNotLoaded {
                    last = next
                }
            }
            throw last
        }
    }

    private func refreshAuxiliaryAfterResume(_ id: String, current: UUID) async {
        guard current == generation, selectedThreadID == id else { return }
        do {
            try await loadAuxiliaryState(id)
            if current == generation && selectedThreadID == id { lastAuxiliaryRefresh = Date(); controlsIssue = "" }
        } catch {
            if current == generation && selectedThreadID == id && !isCancelledRequest(error) {
                controlsIssue = error.localizedDescription
            }
        }
    }

    func refreshSessionControls() async {
        let serverActivity = ServerActivity.shared.begin("Обновляю управление тредом…")
        defer { serverActivity.end() }
        guard state == .live, let id = selectedThreadID else { return }
        let scope = operationScope
        do {
            try await loadAuxiliaryState(id)
            guard scope == operationScope else { return }
            lastAuxiliaryRefresh = Date()
            controlsIssue = ""
        } catch {
            if scope == operationScope && !isCancelledRequest(error) { controlsIssue = error.localizedDescription }
        }
    }

    private func refreshTargets(current: UUID) async {
        guard let client, let profile else { return }
        do {
            let result = try await GatewayClient(profile: profile, token: client.token).rpc("instance.list")
            guard current == generation, let rows = result["targets"] as? [[String: Any]] else { return }
            targets = rows.compactMap { row in
                guard let id = row["target_id"] as? String, let label = row["label"] as? String else { return nil }
                return ZedTarget(id: id, label: label, available: row["available"] as? Bool ?? false)
            }
        } catch { /* The selected, verified target stays usable. */ }
    }

    func refresh() async {
        let serverActivity = ServerActivity.shared.begin(demoPreview || !foregroundActive || state != .live ? nil : "Обновляю данные…")
        defer { serverActivity.end() }
        guard !demoPreview else { return }
        guard foregroundActive else { return }
        guard state != .connecting else { return }
        guard let profile else { return }
        if state == .live, client != nil {
            guard !refreshingLive else { return }
            refreshingLive = true
            defer { refreshingLive = false }
            let current = generation
            do {
                try await loadThreads(includeSummaries: false)
                guard current == generation else { return }
                if let id = selectedThreadID, threads.contains(where: { $0.id == id }) {
                    try await loadSnapshot(id, refreshAuxiliary: false)
                }
                guard current == generation else { return }
                if issue != threadExposureIssue { issue = "" }
            } catch {
                // The poll loop keeps the authenticated route under observation.
                // A canceled foreground refresh is not evidence that Zed went offline.
            }
            return
        }
        await connect(profile)
    }

    func enterForeground() {
        foregroundActive = true
        guard pathMonitor == nil else { return }
        let monitor = NWPathMonitor()
        let monitorGeneration = UUID()
        pathMonitorGeneration = monitorGeneration
        sawInitialPath = false
        monitor.pathUpdateHandler = { [weak self] path in
            let reachable = path.status == .satisfied
            Task { @MainActor in
                guard self?.pathMonitorGeneration == monitorGeneration else { return }
                self?.networkPathChanged(reachable: reachable)
            }
        }
        pathMonitor = monitor
        monitor.start(queue: DispatchQueue(label: "dev.zedlink.network-path"))
    }

    func enterBackground() {
        foregroundActive = false
        resumeTrace?.finish(); resumeTrace = nil
        pathRetryTask?.cancel(); pathRetryTask = nil
        pathMonitorGeneration = UUID()
        pathMonitor?.cancel(); pathMonitor = nil
        generation = UUID()
        pollTask?.cancel(); pollTask = nil
        eventTask?.cancel(); eventTask = nil
        eventStreamLive = false
        if state == .live || state == .connecting || state == .reconnecting { state = .stale }
    }

    private func networkPathChanged(reachable: Bool) {
        guard foregroundActive, profile != nil, !demoPreview else { return }
        let initial = !sawInitialPath
        sawInitialPath = true
        if !reachable {
            pathRetryTask?.cancel(); pathRetryTask = nil
            // NWPath is a reachability hint, not proof that the paired gateway is down.
            // Existing authenticated polling decides whether to change the visible state.
            return
        }
        if initial { return }
        pathRetryTask?.cancel()
        let wasConnecting = state == .connecting
        pathRetryTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(350))
            guard let self, !Task.isCancelled else { return }
            if wasConnecting {
                for _ in 0..<24 where self.state == .connecting {
                    try? await Task.sleep(for: .milliseconds(250))
                    if Task.isCancelled { return }
                }
                if self.state == .live { return }
            }
            self.pathRetryTask = nil
            await self.refresh()
        }
    }

    func selectTarget(_ id: String) async {
        guard let profile, targets.contains(where: { $0.id == id && $0.available }) else { return }
        await connect(profile, target: id)
    }

    #if DEBUG
    func loadDemoPreview() {
        disconnect(); demoPreview = true
        profile = ConnectionProfile(id: UUID(uuidString: "00000000-0000-0000-0000-000000000001")!, name: "Demo workstation", route: .local, endpoint: "https://demo.invalid", gatewayID: "demo")
        targetID = "demo-workspace"; targets = [ZedTarget(id: "demo-workspace", label: "Orbit Notes", available: false)]
        state = .live
        threads = [
            NativeThread(id: "demo-review", title: "Review deployment changes", status: "Generating", currentTurnID: 1, agentName: "Claude Code", approvalCount: 2, inputCount: 0),
            NativeThread(id: "demo-nav", title: "Improve project navigation", status: "Generating", currentTurnID: 2, agentName: "Zed Agent", approvalCount: 0, inputCount: 0),
            NativeThread(id: "demo-retry", title: "Check the integration tests", status: "Generating", currentTurnID: 3, agentName: "Codex", retrying: true, approvalCount: 0, inputCount: 0),
            NativeThread(id: "demo-docs", title: "Update the project documentation", status: "Idle", currentTurnID: nil, agentName: "Codex", approvalCount: 0, inputCount: 0),
            NativeThread(id: "demo-failed", title: "Investigate a failed test run", status: "Idle", currentTurnID: nil, agentName: "Zed Agent", failed: true, approvalCount: 0, inputCount: 0),
        ]
    }
    #endif

    func loadCreateOptions() async {
        guard capabilities.contains("thread.create.options"), let client, let instanceID, let epoch else {
            createAgents = [AgentOption(id: "zed-agent", name: "Zed Agent", kind: "zed")]
            return
        }
        do {
            let result = try await client.rpc("thread.create.options", params: [
                "instance_id": instanceID,
                "epoch": epoch,
            ])
            try checkIdentity(result)
            createAgents = (result["agents"] as? [[String: Any]] ?? []).compactMap { row in
                guard let id = row["id"] as? String, let name = row["name"] as? String else { return nil }
                return AgentOption(id: id, name: name, kind: row["kind"] as? String ?? "external_acp")
            }
        } catch { issue = error.localizedDescription }
    }

    /// Creates a native thread and selects it. With `workspace`, a closed workspace is opened first
    /// and its identity is sent as `host_id`/`project_id`/`workspace_paths` (older bridges ignore
    /// these and create the thread in the target's project). `contextPaths` and `forkedAnswer` are
    /// attached to the draft. `settingsFrom` names a thread whose model, profile, thinking, mode and
    /// agent options the new thread takes over.
    func createThread(title: String, agentID: String, workspace: WorkspaceLocation? = nil,
                      contextPaths initialPaths: [String] = [], forkedAnswer: String? = nil,
                      settingsFrom source: String? = nil) async -> String? {
        let serverActivity = ServerActivity.shared.begin("Создаю тред…")
        defer { serverActivity.end() }
        guard capabilities.contains("thread.create"), client != nil, instanceID != nil, epoch != nil,
              !creatingThread else { return nil }
        var location: WorkspaceLocation? = workspace
        if let target = workspace, !target.project.open {
            guard capabilities.contains("workspace.open") else {
                issue = "Open \(target.project.name) in desktop Zed first."; return nil
            }
            guard await openWorkspace(host: target.host, paths: target.project.paths, name: target.project.name) else {
                issue = workspaceIssue.isEmpty ? "Zed could not open \(target.project.name)." : workspaceIssue
                return nil
            }
            if let opened = workspaceProject(hostID: target.host.id, paths: target.project.paths) {
                let host: WorkspaceHost = workspaceHosts.first(where: { $0.id == target.host.id }) ?? target.host
                location = WorkspaceLocation(host: host, project: opened)
            }
        }
        guard let client, let instanceID, let epoch else { return nil }
        creatingThread = true
        defer { creatingThread = false }
        let requestID = UUID().uuidString
        var params: [String: Any] = [
            "instance_id": instanceID,
            "epoch": epoch,
            "title": title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                ? NSNull() : title.trimmingCharacters(in: .whitespacesAndNewlines),
            "agent_id": agentID,
        ]
        if let location {
            params["host_id"] = location.host.id
            params["project_id"] = location.project.id
            params["workspace_paths"] = location.project.paths
        }
        do {
            for _ in 0..<40 {
                let result = try await client.rpc("thread.create", params: params, requestID: requestID)
                if result["outcome"] as? String == "ready", let id = result["thread_id"] as? String {
                    rememberAgent(agentID, hostID: location?.host.id)
                    try await loadThreads()
                    if let source, source != id { await carrySettings(from: source, to: id) }
                    await select(id)
                    if selectedThreadID == id {
                        for path in initialPaths.prefix(8) { contextPaths.insert(path) }
                        if let forkedAnswer { attachForkedAnswer(forkedAnswer) }
                    }
                    return id
                }
                guard result["outcome"] as? String == "creating" else {
                    throw GatewayFailure.invalidResponse
                }
                try await Task.sleep(for: .milliseconds(250))
            }
            throw GatewayFailure.native("Zed is still creating the session. Refresh to check its status.")
        } catch {
            issue = error.localizedDescription
            return nil
        }
    }

    /// A loaded thread with `agentID` in `workspace` (or anywhere without one) whose settings a new
    /// thread there starts from.
    func settingsSource(agentID: String, workspace: WorkspaceLocation?) -> String? {
        threads.first { thread in
            thread.agentID == agentID && thread.status != "Saved copy"
                && (workspace == nil || workspaceLocation(for: thread)?.project.id == workspace?.project.id)
        }?.id
    }

    /// Gives `threadID` the model, profile, thinking, mode and agent options of `source`, one change
    /// at a time and only where the new thread offers the same choice.
    private func carrySettings(from source: String, to threadID: String) async {
        guard capabilities.contains("thread.settings"), capabilities.contains("thread.settings.update"),
              let client, let instanceID, let epoch else { return }
        let base: [String: Any] = ["instance_id": instanceID, "epoch": epoch, "thread_id": threadID]
        func settings(_ id: String) async -> [String: Any]? {
            var params: [String: Any] = base
            params["thread_id"] = id
            return try? await client.rpc("thread.settings", params: params)
        }
        guard let from = await settings(source), var to = await settings(threadID) else { return }
        var failed = false
        func update(_ change: [String: Any]) async {
            do { to = try await client.rpc("thread.settings.update", params: base.merging(change) { $1 }) }
            catch { failed = true }
        }
        if let model = from["model"] as? [String: Any],
           let provider = model["provider_id"] as? String, let modelID = model["id"] as? String {
            let current = to["model"] as? [String: Any]
            let offered = (to["models"] as? [[String: Any]] ?? []).contains {
                $0["provider_id"] as? String == provider && $0["id"] as? String == modelID
            }
            if offered && (current?["provider_id"] as? String != provider || current?["id"] as? String != modelID) {
                await update(["provider_id": provider, "model_id": modelID])
            }
        }
        if let profile = from["profile_id"] as? String, profile != to["profile_id"] as? String,
           (to["profiles"] as? [[String: Any]] ?? []).contains(where: { $0["id"] as? String == profile }) {
            await update(["profile_id": profile])
        }
        if let thinking = from["thinking_enabled"] as? Bool, let now = to["thinking_enabled"] as? Bool, thinking != now,
           to["thinking_supported"] as? Bool == true, thinking || to["thinking_can_disable"] as? Bool == true {
            await update(["thinking_enabled": thinking])
        }
        if let mode = NativeThreadSettings.decodeModes(from["modes"])?.currentID,
           let modes = NativeThreadSettings.decodeModes(to["modes"]), modes.currentID != mode,
           modes.available.contains(where: { $0.id == mode }) {
            await update(["mode_id": mode])
        }
        for option in NativeThreadSettings.decodeConfigOptions(from["config_options"]) {
            guard let value = option.currentValue,
                  let target = NativeThreadSettings.decodeConfigOptions(to["config_options"]).first(where: { $0.id == option.id }),
                  target.currentValue != value, target.options.contains(where: { $0.value == value }) else { continue }
            await update(["config_option": ["id": option.id, "value": value]])
        }
        if failed { issue = "The new thread was created, but some settings of the original thread could not be applied." }
    }

    /// Opens a thread on the navigation stack of the tab in use (Sessions or Summary).
    func navigate(toThread id: String) {
        switch visibleStack {
        case .sessions: notificationThreadID = id
        case .summary: summaryThreadID = id
        }
    }

    /// The workspace that owns `thread`, from `workspace.list`.
    func workspaceLocation(for thread: NativeThread) -> WorkspaceLocation? {
        for host in workspaceHosts {
            if let threadHost = thread.hostID, threadHost != host.id { continue }
            if let projectID = thread.projectID, let project = host.projects.first(where: { $0.id == projectID }) {
                return WorkspaceLocation(host: host, project: project)
            }
        }
        for host in workspaceHosts {
            if let threadHost = thread.hostID, threadHost != host.id { continue }
            if let project = host.projects.first(where: { WorkspaceFilter.thread(thread, belongsTo: $0) }) {
                return WorkspaceLocation(host: host, project: project)
            }
        }
        return nil
    }

    /// The workspace selected in the breadcrumb, when it names one project.
    var filteredWorkspaceLocation: WorkspaceLocation? {
        guard let filter = workspaceFilter, let projectID = filter.projectID,
              let host = workspaceHosts.first(where: { $0.id == filter.hostID }),
              let project = host.projects.first(where: { $0.id == projectID }) else { return nil }
        return WorkspaceLocation(host: host, project: project)
    }

    /// Starts a new session in the same workspace and with the same agent as `threadID`, then opens it.
    @discardableResult
    func createSiblingThread(of threadID: String, contextPaths paths: [String] = [],
                             forkedAnswer: String? = nil) async -> String? {
        guard let thread = threads.first(where: { $0.id == threadID }) else {
            issue = threadExposureIssue; return nil
        }
        if supportsWorkspaces && workspaceHosts.isEmpty { await loadWorkspaces() }
        var agentID: String? = thread.agentID
        if agentID == nil {
            if createAgents.isEmpty { await loadCreateOptions() }
            agentID = createAgents.first(where: { $0.name == thread.agentName })?.id
        }
        let location: WorkspaceLocation? = workspaceLocation(for: thread)
        guard let id = await createThread(title: "", agentID: agentID ?? createAgents.first?.id ?? "zed-agent", workspace: location, contextPaths: paths, forkedAnswer: forkedAnswer, settingsFrom: threadID) else { return nil }
        navigate(toThread: id)
        return id
    }

    /// Long press on a project header: connects to the thread's gateway and target if needed,
    /// starts a new session in the thread's project with the thread's agent and opens it.
    @discardableResult
    func createThread(nextTo ref: ThreadRef, profiles: [ConnectionProfile]) async -> Bool {
        let sameGateway: Bool = profile?.gatewayID.caseInsensitiveCompare(ref.gatewayID) == .orderedSame
        if !sameGateway || ref.targetID != targetID || state != .live {
            let candidate: ConnectionProfile? = sameGateway ? profile
                : profiles.first(where: { $0.gatewayID.caseInsensitiveCompare(ref.gatewayID) == .orderedSame })
            guard let candidate else {
                issue = "This project belongs to a connection that is not saved on this iPhone."
                return false
            }
            if sameGateway && ref.targetID == targetID { await refresh() }
            else { await connect(candidate, target: ref.targetID) }
        }
        guard state == .live else {
            if issue.isEmpty { issue = "Reconnect before starting a session." }
            return false
        }
        if threads.contains(where: { $0.id == ref.threadID }) {
            return await createSiblingThread(of: ref.threadID) != nil
        }
        if supportsWorkspaces { await loadWorkspaces() }
        let host: WorkspaceHost? = workspaceHosts.first(where: { host in
            host.projects.contains(where: { project in
                project.id == ref.projectID || project.threads.contains(where: { $0.id == ref.threadID })
            })
        })
        let project: WorkspaceProject? = host?.projects.first(where: { $0.id == ref.projectID })
            ?? host?.projects.first(where: { project in project.threads.contains(where: { $0.id == ref.threadID }) })
        guard let host, let project else {
            issue = "The project of this thread is unknown to desktop Zed."
            return false
        }
        if createAgents.isEmpty { await loadCreateOptions() }
        let agentID: String = createAgents.first(where: { $0.id == ref.agent || $0.name == ref.agent })?.id
            ?? createAgents.first?.id ?? "zed-agent"
        let location = WorkspaceLocation(host: host, project: project)
        guard let id = await createThread(title: "", agentID: agentID, workspace: location,
                                          settingsFrom: settingsSource(agentID: agentID, workspace: location)) else { return false }
        navigate(toThread: id)
        return true
    }

    func handoffAgents(for ref: ThreadRef, profiles: [ConnectionProfile]) async throws -> [AgentOption] {
        let sameGateway = profile?.gatewayID.caseInsensitiveCompare(ref.gatewayID) == .orderedSame
        if !sameGateway || targetID != ref.targetID || state != .live {
            guard let candidate = sameGateway ? profile : profiles.first(where: {
                $0.gatewayID.caseInsensitiveCompare(ref.gatewayID) == .orderedSame
            }) else { throw GatewayFailure.native("Не найдено подключение для этого треда.") }
            await connect(candidate, target: ref.targetID)
        }
        guard let client, targetID == ref.targetID, state == .live else {
            throw GatewayFailure.native("Подключитесь к Zed, чтобы перенести тред.")
        }
        for _ in 0..<45 {
            let result = try await client.rpc("thread.handoff.options", params: ["thread_id": ref.threadID])
            if let agents = result["agents"] as? [[String: Any]] {
                return agents.compactMap { row in
                    guard let id = row["id"] as? String, let name = row["name"] as? String else { return nil }
                    return AgentOption(id: id, name: name, kind: row["kind"] as? String ?? "")
                }
            }
            try await Task.sleep(for: .milliseconds(700))
        }
        throw GatewayFailure.native("Zed всё ещё открывает исходный тред.")
    }

    func handoff(_ ref: ThreadRef, to agent: AgentOption, progress: (String) -> Void) async throws {
        guard let client, targetID == ref.targetID,
              profile?.gatewayID.caseInsensitiveCompare(ref.gatewayID) == .orderedSame else {
            throw GatewayFailure.native("Подключитесь к Zed, чтобы перенести тред.")
        }
        let params = ["thread_id": ref.threadID, "agent_id": agent.id]
        for _ in 0..<90 {
            let result = try await client.rpc("thread.handoff", params: params)
            switch result["phase"] as? String {
            case "saving": progress("Останавливаю тред и сохраняю контекст…")
            case "creating": progress("Открываю нового агента…")
            case "sending": progress("Передаю контекст…")
            case "ready":
                guard let id = result["thread_id"] as? String else { throw GatewayFailure.invalidResponse }
                try await loadThreads()
                await select(id)
                navigate(toThread: id)
                return
            case "waiting", "loading": break
            default: throw GatewayFailure.invalidResponse
            }
            try await Task.sleep(for: .milliseconds(700))
        }
        throw GatewayFailure.native("Перенос занимает больше времени. Нажмите «Повторить», чтобы продолжить.")
    }

    func setWorkspaceFilter(_ filter: WorkspaceFilter?) {
        workspaceFilter = filter
        workspaceIssue = ""
        guard let profile else { return }
        if let filter, let data = try? JSONEncoder().encode(filter) {
            UserDefaults.standard.set(data, forKey: workspaceFilterKey(profile))
        } else {
            UserDefaults.standard.removeObject(forKey: workspaceFilterKey(profile))
        }
    }

    func matchesWorkspaceFilter(_ thread: NativeThread) -> Bool {
        guard let workspaceFilter else { return true }
        return workspaceFilter.matches(thread, in: workspaceHosts)
    }

    /// Hosts narrowed to the breadcrumb selection.
    var filteredWorkspaceHosts: [WorkspaceHost] {
        guard let workspaceFilter else { return workspaceHosts }
        return workspaceFilter.narrow(workspaceHosts)
    }

    private func loadThreads(prefetched: [String: Any]? = nil, includeSummaries: Bool = true) async throws {
        guard let client else { return }
        let scope = operationScope
        let result: [String: Any]
        if let prefetched { result = prefetched }
        else { result = try await client.rpc("thread.list") }
        guard scope == operationScope else { return }
        try checkIdentity(result)
        guard let rows = result["threads"] as? [[String: Any]] else { throw GatewayFailure.invalidResponse }
        var loaded = rows.compactMap { row -> NativeThread? in
            guard let id = row["thread_id"] as? String else { return nil }
            var thread = NativeThread(id: id, title: row["title"] as? String ?? "Untitled Agent thread",
                                status: row["status"] as? String ?? "Unknown",
                                currentTurnID: row["current_turn_id"] as? Int)
            thread.activity = NativeAgentActivity(row["activity"], status: thread.status, currentTurnID: thread.currentTurnID)
            let agent: [String: Any]? = row["agent"] as? [String: Any]
            // Older bridges omit `agent`; the history row names the real one (e.g. Claude Code).
            let reportedAgent: String? = (agent?["name"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let historyAgent: String? = reportedAgent == nil ? historyThread(id).map { agentDisplayName($0.thread.agent) } : nil
            thread.agentName = reportedAgent ?? historyAgent ?? "Zed Agent"
            thread.agentID = (agent?["id"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            thread.hostID = (row["host_id"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            thread.projectID = (row["project_id"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            thread.workspacePaths = (row["workspace_paths"] as? [String] ?? []).filter { !$0.isEmpty }
            thread.hostLabel = (row["host_label"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            thread.workspaceLabel = (row["workspace_label"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            thread.retrying = row["retry_status"] is [String: Any]
            thread.failed = row["had_error"] as? Bool == true || row["agent_error"] is [String: Any]
            let project: String = (row["project"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            thread.project = project.isEmpty ? nil : project
            return thread
        }
        if selectedThreadID == nil && includeSummaries {
            // Read-only counts, cached for five seconds; no new adapter operation.
            for index in loaded.indices {
                guard scope == operationScope else { return }
                var thread = loaded[index]
                if let cached = summaryCache[thread.id], Date().timeIntervalSince(cached.0) < 5,
                   cached.1.currentTurnID == thread.currentTurnID, cached.1.status == thread.status {
                    thread.approvalCount = cached.1.approvalCount; thread.inputCount = cached.1.inputCount
                } else {
                    let params: [String: Any] = ["thread_id": thread.id, "instance_id": instanceID ?? "", "epoch": epoch ?? ""]
                    if capabilities.contains("thread.approvals") {
                        let result = try await client.rpc("thread.approvals", params: params)
                        guard scope == operationScope else { return }
                        thread.approvalCount = (result["approvals"] as? [[String: Any]])?.count
                    }
                    if capabilities.contains("thread.elicitations") {
                        let result = try await client.rpc("thread.elicitations", params: params)
                        thread.inputCount = (result["elicitations"] as? [[String: Any]])?.filter { $0["status"] as? String == "pending" }.count
                    }
                    guard scope == operationScope else { return }
                    summaryCache[thread.id] = (Date(), thread)
                }
                loaded[index] = thread
            }
        }
        guard scope == operationScope else { return }
        threads = loaded
        if let selectedThreadID, selectedThreadID != recoveringThreadID, !threads.contains(where: { $0.id == selectedThreadID }) {
            self.selectedThreadID = nil
            snapshot = nil
            lastSnapshotAt = nil
            controlsIssue = ""
            liveActivity = .ready
            commands = []
            lastCommandsRefresh = .distantPast
            issue = threadExposureIssue
        }
    }

    func select(_ id: String) async {
        let serverActivity = ServerActivity.shared.begin("Загружаю переписку…")
        defer { serverActivity.end() }
        localExposureStopped = false
        if !threads.contains(where: { $0.id == id }) {
            // Known from history or a saved copy, but not loaded in Zed: load it first.
            guard state == .live, await recoverThread(id) else { return }
        }
        if selectedThreadID != id {
            childHistory.removeAll()
            dropUploads()
            selectedThreadID = id
            if let profile, let targetID {
                UserDefaults.standard.set(id, forKey: selectedThreadKey(profile, targetID: targetID))
            }
            attachments = []; contextPaths = []; supportsImages = nil; threadSettings = nil
            elicitations = []; queuedMessages = []; editReview = nil
            diffContent = ""; diffLoading = false; diffRequest = UUID()
            previewRequest = UUID(); previewReadable = false; previewLoading = false; previewContent = ""; previewTitle = ""
            projectFolderEntries = nil; directoryRequest = UUID()
            projectFiles = []; projectFilesTruncated = false; projectNotOpen = false
            snapshot = nil
            lastSnapshotAt = nil
            controlsIssue = ""
            liveActivity = threads.first(where: { $0.id == id })?.activity ?? .ready
            commands = []
            lastCommandsRefresh = .distantPast
            if let profile {
                draft = UserDefaults.standard.string(forKey: draftKey(profileID: profile.id, targetID: targetID, threadID: id)) ?? ""
            }
        }
        let scope = operationScope
        do {
            try await loadSnapshotRecovering(id)
            guard scope == operationScope else { return }
            issue = ""
            startEventStream(generation)
            let current = generation
            Task { [weak self] in await self?.refreshAuxiliaryAfterResume(id, current: current) }
        }
        catch {
            guard scope == operationScope else { return }
            if !isCancelledRequest(error) { issue = "Conversation could not refresh: " + Self.failureText(error) }
        }
    }

    private func startEventStream(_ current: UUID) {
        eventTask?.cancel()
        eventStreamLive = false
        guard let client, let threadID = selectedThreadID else { return }
        eventTask = Task { [weak self] in
            guard let self else { return }
            var delay = 1
            while !Task.isCancelled && current == generation && selectedThreadID == threadID {
                do {
                    let stream = try client.eventStream(threadID: threadID, afterSequence: snapshot?.lastSequence ?? 0)
                    for try await result in stream {
                        guard current == generation, selectedThreadID == threadID else { return }
                        try checkIdentity(result)
                        guard result["thread_id"] as? String == threadID else { throw GatewayFailure.invalidResponse }
                        if !eventStreamLive { eventStreamLive = true; ResumeTrace.streamReady() }
                        delay = 1
                        let events = result["events"] as? [[String: Any]] ?? []
                        notifyTurnEvents(events, threadID: threadID)
                        applyEventActivity(events)
                        if events.contains(where: { $0["kind"] as? String == "entry.removed" }) { snapshot = nil }
                        let heartbeatDue = snapshot?.isBusy == true && Date().timeIntervalSince(lastFastSnapshot) >= 1
                        if !events.isEmpty || snapshot == nil || heartbeatDue {
                            try await loadSnapshot(threadID, refreshAuxiliary: false)
                        }
                        if !events.isEmpty && Date().timeIntervalSince(lastAuxiliaryRefresh) >= 2 {
                            do {
                                try await loadAuxiliaryState(threadID)
                                lastAuxiliaryRefresh = Date()
                                controlsIssue = ""
                            } catch is CancellationError { return }
                            catch { controlsIssue = error.localizedDescription }
                        }
                    }
                    eventStreamLive = false
                    if Task.isCancelled || current != generation || selectedThreadID != threadID { return }
                    try? await Task.sleep(for: .seconds(delay))
                    delay = min(10, delay * 2)
                } catch {
                    eventStreamLive = false
                    if Task.isCancelled || current != generation || selectedThreadID != threadID { return }
                    if case GatewayFailure.native("RESYNC_REQUIRED") = error {
                        snapshot = nil
                        do { try await loadSnapshot(threadID) }
                        catch { if current == generation { issue = error.localizedDescription; state = .stale } }
                    } else if let failure = error as? GatewayFailure, failure.isThreadNotLoaded,
                              capabilities.contains("thread.open") {
                        // Zed unloaded the thread (restart, or exposed but not loaded): reopen it,
                        // then the next stream starts from a fresh snapshot.
                        if await recoverThread(threadID) { delay = 1; continue }
                    }
                    try? await Task.sleep(for: .seconds(delay))
                    delay = min(10, delay * 2)
                }
            }
        }
    }

    func renameSelectedThread(to proposedTitle: String) async -> Bool {
        let serverActivity = ServerActivity.shared.begin("Переименовываю тред…")
        defer { serverActivity.end() }
        let title = proposedTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard capabilities.contains("thread.rename"), !title.isEmpty,
              let client, let instanceID, let epoch, let threadID = selectedThreadID else { return false }
        do {
            let result = try await client.rpc("thread.rename", params: [
                "instance_id": instanceID, "epoch": epoch,
                "thread_id": threadID, "title": title,
            ])
            guard result["outcome"] as? String == "requested" else { throw GatewayFailure.invalidResponse }
            try await loadThreads()
            delivery = "Session renamed in desktop Zed."
            return true
        } catch {
            issue = error.localizedDescription
            return false
        }
    }

    func unexposeSelectedThread() async -> Bool {
        let serverActivity = ServerActivity.shared.begin("Закрываю доступ к треду…")
        defer { serverActivity.end() }
        guard capabilities.contains("thread.unexpose"), let client, let instanceID, let epoch,
              let threadID = selectedThreadID else { return false }
        do {
            let result = try await client.rpc("thread.unexpose", params: [
                "instance_id": instanceID, "epoch": epoch, "thread_id": threadID,
            ])
            guard result["outcome"] as? String == "unexposed" else { throw GatewayFailure.invalidResponse }
            cacheTask?.cancel(); cacheTask = nil
            if let profile, let targetID {
                await ConversationCache.shared.remove(gatewayID: profile.gatewayID, targetID: targetID, threadID: threadID)
                cachedConversations.removeAll { $0.threadID == threadID }
                UserDefaults.standard.removeObject(forKey: selectedThreadKey(profile, targetID: targetID))
            }
            selectedThreadID = nil
            snapshot = nil
            lastSnapshotAt = nil
            controlsIssue = ""
            liveActivity = .ready
            commands = []
            try await loadThreads()
            delivery = "Remote exposure stopped. The Agent thread remains open in desktop Zed."
            issue = ""
            return true
        } catch {
            issue = error.localizedDescription
            return false
        }
    }

    private func loadSnapshot(_ id: String, refreshAuxiliary: Bool = true,
                              prefetched: [String: Any]? = nil) async throws {
        guard let client else { return }
        let scope = operationScope
        var params: [String: Any] = ["thread_id": id, "tail_entry_count": 24]
        if let old = snapshot, old.threadID == id {
            params["tail_entry_count"] = 16
            if capabilities.contains("thread.snapshot.delta"),
               old.instanceID == instanceID, old.epoch == epoch {
                params["instance_id"] = old.instanceID
                params["epoch"] = old.epoch
                params["after_sequence"] = old.lastSequence
                params["entry_start_index"] = old.entryStartIndex
                params["entry_end_index"] = old.entryStartIndex + old.entries.count
            }
        }
        let result: [String: Any]
        if let prefetched { result = prefetched }
        else { result = try await client.rpc("thread.snapshot", params: params) }
        guard scope == operationScope else { return }
        try checkIdentity(result)
        guard result["thread_id"] as? String == id,
              let entries = result["entries_markdown"] as? [String],
              let sequence = result["last_sequence"] as? Int else { throw GatewayFailure.invalidResponse }
        guard selectedThreadID == id else { return }
        // A slower poll must not overwrite a newer streamed snapshot.
        if let old = snapshot, old.threadID == id, sequence < old.lastSequence { return }
        let pageStart = result["entry_start_index"] as? Int ?? 0
        let pageEnd = result["entry_end_index"] as? Int ?? pageStart + entries.count
        let totalEntries = result["total_entries"] as? Int ?? pageEnd
        guard pageStart >= 0, pageEnd == pageStart + entries.count, totalEntries >= pageEnd else {
            throw GatewayFailure.invalidResponse
        }
        if entries.isEmpty && totalEntries > 0 && result["delta"] as? Bool != true {
            throw GatewayFailure.invalidResponse
        }
        var mergedEntries = entries
        let pageMeta = NativeEntryMeta.page(result["entries_meta"], count: entries.count)
        var mergedMeta = pageMeta
        var mergedStart = pageStart
        let delta = result["delta"] as? Bool == true
        if delta, snapshot?.threadID != id { throw GatewayFailure.invalidResponse }
        if delta, let old = snapshot, old.threadID == id,
           pageStart >= old.entryStartIndex,
           pageStart <= old.entryStartIndex + old.entries.count {
            if entries.isEmpty && pageStart == old.entryStartIndex + old.entries.count {
                mergedEntries = old.entries
                mergedMeta = old.entryMeta.count == old.entries.count ? old.entryMeta : Array(repeating: nil, count: old.entries.count)
            } else {
                mergedEntries = Array(old.entries.prefix(pageStart - old.entryStartIndex)) + entries
                let previous = old.entryMeta.count == old.entries.count ? old.entryMeta : Array(repeating: nil, count: old.entries.count)
                mergedMeta = Array(previous.prefix(pageStart - old.entryStartIndex)) + pageMeta
            }
            mergedStart = old.entryStartIndex
        } else if delta {
            throw GatewayFailure.native("RESYNC_REQUIRED")
        }
        if snapshot?.threadID != id && mergedEntries.count > 24 {
            mergedStart += mergedEntries.count - 24
            mergedMeta = Array(mergedMeta.suffix(24))
            mergedEntries = Array(mergedEntries.suffix(24))
        }
        let childApprovalRows = (result["subagents"] as? [[String: Any]] ?? []).flatMap { child in
            child["pending_approvals"] as? [[String: Any]] ?? []
        }
        let approvalRows = (result["pending_approvals"] as? [[String: Any]] ?? []) + childApprovalRows
        let approvals = approvalRows.compactMap { row -> NativeApproval? in
            guard let approvalID = row["approval_id"] as? String else { return nil }
            let permissionOptions = row["permission_options"] as? [String: Any]
            let decisions = (permissionOptions?["decisions"] as? [[String: Any]] ?? []).compactMap { decision -> NativeApprovalDecision? in
                guard let optionID = decision["option_id"] as? String else { return nil }
                return NativeApprovalDecision(
                    optionID: optionID,
                    label: decision["label"] as? String ?? "Choose",
                    optionKind: decision["option_kind"] as? String ?? "unknown",
                    choiceIndex: decision["choice_index"] as? Int,
                    selectedPatternIndices: decision["selected_pattern_indices"] as? [Int] ?? [],
                    action: decision["action"] as? String
                )
            }
            return NativeApproval(id: approvalID,
                                  turnID: row["turn_id"] as? Int,
                                  toolName: row["tool_name"] as? String ?? "Zed tool",
                                  display: row["display"] as? String ?? "Permission requested",
                                  rawInput: Self.jsonText(row["raw_input"]),
                                  detailsTruncated: row["details_truncated"] as? Bool ?? true,
                                  canApproveOnce: row["can_approve_once"] as? Bool ?? false,
                                  canDenyOnce: row["can_deny_once"] as? Bool ?? false,
                                  subagentID: row["subagent_id"] as? String,
                                  authorizationKind: row["authorization_kind"] as? String ?? "permission_grant",
                                  decisions: decisions)
        }
        let rewindPoints = (result["rewind_points"] as? [[String: Any]] ?? []).compactMap { row -> NativeRewindPoint? in
            guard let clientID = row["client_user_message_id"] as? String,
                  let entryIndex = row["entry_index"] as? Int else { return nil }
            return NativeRewindPoint(id: clientID, entryIndex: entryIndex,
                                     entriesRemoved: row["entries_removed"] as? Int ?? 0)
        }
        let subagents = (result["subagents"] as? [[String: Any]] ?? []).compactMap { row -> NativeSubagent? in
            guard let id = row["session_id"] as? String else { return nil }
            return NativeSubagent(id: id, title: row["title"] as? String ?? row["label"] as? String ?? "Parallel agent",
                                  status: row["status"] as? String ?? "Unknown",
                                  currentTurnID: row["current_turn_id"] as? Int,
                                  entries: row["entries_markdown"] as? [String] ?? [], entryStartIndex: row["entry_start_index"] as? Int ?? 0, totalEntries: row["total_entries"] as? Int ?? 0, entriesTruncated: row["entries_truncated"] as? Bool ?? false)
        }
        lastChildSnapshot = Date()
        var seenChildren = Set<String>()
        let uniqueSubagents = subagents.reversed().filter { seenChildren.insert($0.id).inserted }.reversed().map { child -> NativeSubagent in
            var child = child
            if let history = childHistory[child.id], history.scope == operationScope, history.end >= child.entryStartIndex && history.start <= child.entryStartIndex && history.end <= child.totalEntries {
                child = NativeSubagent(id: child.id, title: child.title, status: child.status, currentTurnID: child.currentTurnID, entries: Array(history.entries.prefix(child.entryStartIndex - history.start)) + child.entries, entryStartIndex: history.start, totalEntries: child.totalEntries, entriesTruncated: history.start > 0)
            }
            childHistory[child.id] = (operationScope, child.entryStartIndex, child.entryStartIndex + child.entries.count, child.entries)
            return child
        }
        let nativeTitle = result["title"] as? String
        let title = nativeTitle.flatMap { $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : $0 }
            ?? (snapshot?.threadID == id ? snapshot?.title : nil)
            ?? threads.first(where: { $0.id == id })?.title ?? "Untitled Agent thread"
        let nativeStatus = result["status"] as? String ?? "Unknown"
        let nativeTurnID = result["current_turn_id"] as? Int
        if let index = threads.firstIndex(where: { $0.id == id }) {
            let hostLabel: String? = (result["host_label"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let workspaceLabel: String? = (result["workspace_label"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            if let hostLabel, threads[index].hostLabel != hostLabel { threads[index].hostLabel = hostLabel }
            if let workspaceLabel, threads[index].workspaceLabel != workspaceLabel { threads[index].workspaceLabel = workspaceLabel }
        }
        let nextActivity = NativeAgentActivity(result["activity"], status: nativeStatus, currentTurnID: nativeTurnID)
        if liveActivity != nextActivity { liveActivity = nextActivity }
        if let index = threads.firstIndex(where: { $0.id == id }), threads[index].activity != nextActivity {
            threads[index].activity = nextActivity
        }
        // The gateway sends the times it knows for the whole loaded range.
        var entryTimes: [Int: NativeEntryTime] = [:]
        if let old = snapshot, old.threadID == id, old.epoch == (epoch ?? "") { entryTimes = old.entryTimes }
        entryTimes.merge(NativeEntryTime.page(result["entry_times"])) { _, next in next }
        entryTimes = entryTimes.filter { $0.key < totalEntries }
        let nextSnapshot = ThreadSnapshot(threadID: id,
                                  title: title,
                                  status: nativeStatus,
                                  currentTurnID: nativeTurnID,
                                  instanceID: instanceID ?? "", epoch: epoch ?? "",
                                  lastSequence: sequence, entries: mergedEntries,
                                  entryStartIndex: mergedStart, totalEntries: totalEntries,
                                  hasOlderEntries: mergedStart > 0,
                                  activityEntries: delta ? mergedEntries : (result["activity_entries_markdown"] as? [String] ?? entries),
                                  truncated: result["truncated"] as? Bool ?? false,
                                  activityTruncated: delta ? mergedStart > 0 : (result["activity_truncated"] as? Bool ?? false),
                                  pendingApprovals: approvals, rewindPoints: rewindPoints, subagents: uniqueSubagents,
                                  agentError: NativeAgentError(snapshot: result), entryMeta: mergedMeta,
                                  entryTimes: entryTimes,
                                  supportsSteering: result["supports_steering"] as? Bool ?? false)
        let turnEnded = snapshot?.threadID == id && snapshot?.isBusy == true && !nextSnapshot.isBusy
        let snapshotChanged = snapshot != nextSnapshot
        if snapshotChanged {
            snapshot = nextSnapshot
            scheduleCacheSave()
        }
        if snapshotChanged || Date().timeIntervalSince(lastSnapshotAt ?? .distantPast) >= 5 {
            lastSnapshotAt = Date()
        }
        if let profile, let targetID, let instanceID, let epoch {
            ApprovalNotifications.shared.update(gateway: profile.gatewayID, target: targetID,
                instance: instanceID, epoch: epoch, thread: id, approvals: approvals, allowActions: capabilities.contains("approval.respond"),
                activity: liveActivity, turnID: nativeTurnID, agentError: snapshot?.agentError)
        }
        lastFastSnapshot = Date()
        if turnEnded {
            // The gateway notes the answer's final time on its own poll, a moment later.
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(4))
                guard let self, scope == self.operationScope else { return }
                try? await self.loadSnapshot(id, refreshAuxiliary: false)
            }
        }
        if refreshAuxiliary {
            do {
                try await loadAuxiliaryState(id)
                guard scope == operationScope else { return }
                lastAuxiliaryRefresh = Date()
                controlsIssue = ""
            } catch let error as CancellationError { throw error }
            catch {
                if scope == operationScope { controlsIssue = error.localizedDescription }
            }
        }
    }

    private func notifyTurnEvents(_ events: [[String: Any]], threadID: String) {
        guard let profile, let targetID, let instanceID, let epoch else { return }
        ApprovalNotifications.shared.notifyTurnEvents(gateway: profile.gatewayID, target: targetID,
            instance: instanceID, epoch: epoch, thread: threadID, events: events)
    }

    private func applyEventActivity(_ events: [[String: Any]]) {
        guard let row = events.reversed().compactMap({ $0["activity"] as? [String: Any] }).first else { return }
        let nextActivity = NativeAgentActivity(row, status: snapshot?.status ?? "Unknown", currentTurnID: snapshot?.currentTurnID)
        if liveActivity != nextActivity { liveActivity = nextActivity }
        if let id = selectedThreadID, let index = threads.firstIndex(where: { $0.id == id }),
           threads[index].activity != nextActivity {
            threads[index].activity = nextActivity
        }
    }

    /// Each control loads on its own, so one failing method (for example the command list
    /// of a fresh thread) no longer hides the model/effort controls. Settings load first.
    private func loadAuxiliaryState(_ id: String) async throws {
        guard client != nil, id == selectedThreadID else { return }
        let scope = operationScope
        let base: [String: Any] = ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": id]
        var failures: [String] = []
        let parts: [(String, () async throws -> Void)] = [
            ("thread.settings", { try await self.loadThreadSettings(id, base: base, scope: scope) }),
            ("thread.commands", { if Date().timeIntervalSince(self.lastCommandsRefresh) >= 5 { try await self.loadCommands(id) } }),
            ("thread.elicitations", { try await self.loadElicitations(id, base: base, scope: scope) }),
            ("thread.queue", { try await self.loadQueue(id, base: base, scope: scope) }),
            ("thread.edit_review", { try await self.loadEditReview(id, base: base, scope: scope) }),
        ]
        for (method, load) in parts {
            do { try await load() } catch {
                if isCancelledRequest(error) { throw error }
                failures.append("\(method): \(error.localizedDescription)")
            }
            guard scope == operationScope else { return }
        }
        if !failures.isEmpty { throw GatewayFailure.native(failures.joined(separator: "; ")) }
    }

    private func loadElicitations(_ id: String, base: [String: Any], scope: [String]) async throws {
        guard let client else { return }
        if capabilities.contains("thread.elicitations") {
            let result = try await client.rpc("thread.elicitations", params: base)
            guard scope == operationScope else { return }
            let rows = result["elicitations"] as? [[String: Any]] ?? []
            elicitations = rows.compactMap(Self.decodeElicitation)
            if let profile, let targetID, let instanceID, let epoch {
                ApprovalNotifications.shared.notifyInputs(gateway: profile.gatewayID, target: targetID,
                    instance: instanceID, epoch: epoch, thread: id, inputIDs: elicitations.map(\.id))
            }
        } else { elicitations = [] }
    }

    private func loadQueue(_ id: String, base: [String: Any], scope: [String]) async throws {
        guard let client else { return }
        if capabilities.contains("thread.queue") {
            let result = try await client.rpc("thread.queue", params: base)
            guard scope == operationScope else { return }
            queuedMessages = (result["entries"] as? [[String: Any]] ?? []).compactMap { row in
                guard let index = row["index"] as? Int else { return nil }
                return NativeQueueEntry(id: index, preview: row["preview"] as? String ?? "Attachment",
                                        steer: row["steer"] as? Bool ?? false,
                                        entryID: row["id"] as? Int, text: row["text"] as? String)
            }
        } else { queuedMessages = [] }
    }

    private func loadEditReview(_ id: String, base: [String: Any], scope: [String]) async throws {
        guard let client else { return }
        if capabilities.contains("thread.edit_review") {
            let result: [String: Any]
            do {
                result = try await client.rpc("thread.edit_review", params: base)
            } catch let failure as GatewayFailure {
                // External agents have no Zed edit review; that is not a failure.
                guard case .native(let code) = failure, code == "UNSUPPORTED_CAPABILITY" else { throw failure }
                if scope == operationScope { editReview = nil }
                return
            }
            guard scope == operationScope else { return }
            editReview = result["pending"] as? Bool == true
                ? NativeEditReview(changedFiles: result["changed_files"] as? Int ?? 0,
                                   linesAdded: result["lines_added"] as? Int ?? 0,
                                   linesRemoved: result["lines_removed"] as? Int ?? 0) : nil
        } else { editReview = nil }
    }

    private func loadThreadSettings(_ id: String, base: [String: Any], scope: [String]) async throws {
        guard let client else { return }
        if capabilities.contains("thread.settings") {
            let result: [String: Any]
            do {
                result = try await client.rpc("thread.settings", params: base)
            } catch let failure as GatewayFailure {
                // Agents that own their configuration are not an error for the phone.
                guard case .native(let code) = failure, code == "UNSUPPORTED_CAPABILITY" else { throw failure }
                guard scope == operationScope else { return }
                threadSettings = NativeThreadSettings(modelID: nil, providerID: nil, models: [], usedTokens: nil,
                                                      maxTokens: nil, inputTokens: nil, outputTokens: nil,
                                                      remainingTokens: nil, editable: false)
                return
            }
            guard scope == operationScope else { return }
            let selected = result["model"] as? [String: Any]
            let usage = result["context_usage"] as? [String: Any]
            let models = (result["models"] as? [[String: Any]] ?? []).compactMap { row -> NativeModelOption? in
                guard let modelID = row["id"] as? String, let providerID = row["provider_id"] as? String else { return nil }
                return NativeModelOption(id: "\(providerID)\n\(modelID)", providerID: providerID,
                                         name: row["name"] as? String ?? modelID)
            }
            supportsImages = result["supports_images"] as? Bool
            threadSettings = NativeThreadSettings(modelID: selected?["id"] as? String,
                                                  providerID: selected?["provider_id"] as? String,
                                                  models: models, usedTokens: usage?["used_tokens"] as? Int,
                                                  maxTokens: usage?["max_tokens"] as? Int,
                                                  inputTokens: usage?["input_tokens"] as? Int,
                                                  outputTokens: usage?["output_tokens"] as? Int,
                                                  remainingTokens: usage?["remaining_tokens"] as? Int,
                                                  profileID: result["profile_id"] as? String,
                                                  profiles: (result["profiles"] as? [[String: Any]] ?? []).compactMap { row in
                                                      guard let id = row["id"] as? String, let name = row["name"] as? String else { return nil }; return NativeAgentProfile(id: id, name: name)
                                                  }, thinkingEnabled: result["thinking_enabled"] as? Bool, thinkingSupported: result["thinking_supported"] as? Bool ?? false, thinkingCanDisable: result["thinking_can_disable"] as? Bool ?? false,
                                                  editable: result["editable"] as? Bool,
                                                  configurationOwner: result["configuration_owner"] as? String,
                                                  modes: NativeThreadSettings.decodeModes(result["modes"]),
                                                  configOptions: NativeThreadSettings.decodeConfigOptions(result["config_options"]))
        } else { threadSettings = nil }
    }


    private static func decodeElicitation(_ row: [String: Any]) -> NativeElicitation? {
        guard row["status"] as? String == "pending",
              let elicitationID = row["elicitation_id"] as? String,
              let request = row["request"] as? [String: Any] else { return nil }
        let schema = request["requestedSchema"] as? [String: Any]
        let required = Set(schema?["required"] as? [String] ?? [])
        let properties = schema?["properties"] as? [String: [String: Any]] ?? [:]
        var fields: [NativeElicitationField] = []
        for (name, value) in properties {
            let oneOfRows = value["oneOf"] as? [[String: Any]] ?? []
            let oneOf = oneOfRows.compactMap { $0["const"].map(String.init(describing:)) }
            let items = value["items"] as? [String: Any]
            let itemRows = (items?["oneOf"] as? [[String: Any]] ?? []) + (items?["anyOf"] as? [[String: Any]] ?? [])
            let itemOneOf = itemRows.compactMap { $0["const"].map(String.init(describing:)) }
            let directChoices = (value["enum"] as? [Any] ?? []).map(String.init(describing:))
            let itemChoices = (items?["enum"] as? [Any] ?? []).map(String.init(describing:))
            fields.append(NativeElicitationField(id: name, title: value["title"] as? String ?? name,
                                                  type: value["type"] as? String ?? "string",
                                                  required: required.contains(name),
                                                  choices: directChoices + oneOf + itemChoices + itemOneOf,
                                                  defaultValue: Self.formDefault(value["default"], type: value["type"] as? String),
                                                  minimum: value["minimum"] as? Double, maximum: value["maximum"] as? Double,
                                                  minLength: value["minLength"] as? Int, maxLength: value["maxLength"] as? Int,
                                                  description: (value["description"] as? String).flatMap { $0.isEmpty ? nil : $0 }))
        }
        fields.sort { $0.id < $1.id }
        return NativeElicitation(id: elicitationID,
                                 message: request["message"] as? String ?? "Agent needs more information",
                                 url: request["url"] as? String, fields: fields)
    }

    private static func formDefault(_ value: Any?, type: String?) -> String? {
        guard let value, !(value is NSNull) else { return nil }
        if type == "array", let data = try? JSONSerialization.data(withJSONObject: value), let text = String(data: data, encoding: .utf8) { return text }
        if type == "boolean", let bool = value as? Bool { return bool ? "true" : "false" }
        return String(describing: value)
    }

    func respondToElicitation(_ elicitation: NativeElicitation, action: String, content: [String: Any] = [:]) async {
        let serverActivity = ServerActivity.shared.begin("Отправляю ответ…")
        defer { serverActivity.end() }
        guard state == .live, capabilities.contains("elicitation.respond"), !isRespondingToElicitation(elicitation.id),
              let client, let threadID = selectedThreadID, elicitations.contains(where: { $0.id == elicitation.id }) else { return }
        let scope = operationScope
        let key = (scope + [elicitation.id]).joined(separator: "\n")
        resolvingElicitations.insert(key)
        defer { resolvingElicitations.remove(key) }
        do {
            let result = try await client.rpc("elicitation.respond", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID,
                "elicitation_id": elicitation.id, "action": action, "content": content,
            ])
            guard scope == operationScope else { return }
            guard result["outcome"] as? String == "resolved" else { throw GatewayFailure.invalidResponse }
            try await loadAuxiliaryState(threadID)
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    func clearQueue() async {
        let serverActivity = ServerActivity.shared.begin("Очищаю очередь…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID else { return }
        do {
            _ = try await client.rpc("thread.queue.clear", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID])
            try await loadAuxiliaryState(threadID)
        } catch { issue = error.localizedDescription }
    }

    func sendQueuedNow(_ entry: NativeQueueEntry) async {
        _ = await queueAction("thread.queue.send_now", entry, expecting: "sent")
    }

    func deleteQueued(_ entry: NativeQueueEntry) async {
        _ = await queueAction("thread.queue.delete", entry, expecting: "removed")
    }

    /// As in Zed: the message leaves the queue and goes back to the composer.
    func editQueued(_ entry: NativeQueueEntry) async {
        guard let text = entry.text, let threadID = selectedThreadID,
              await queueAction("thread.queue.delete", entry, expecting: "removed"),
              selectedThreadID == threadID else { return }
        draft = draft.isEmpty ? text : draft + "\n\n" + text
    }

    private func queueAction(_ method: String, _ entry: NativeQueueEntry, expecting: String) async -> Bool {
        let serverActivity = ServerActivity.shared.begin("Меняю очередь…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID, let entryID = entry.entryID else { return false }
        let scope = operationScope
        do {
            let result = try await client.rpc(method, params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "",
                                                               "thread_id": threadID, "queue_entry_id": entryID])
            guard scope == operationScope else { return false }
            let outcome = result["outcome"] as? String
            if outcome == "not_queued" { issue = "Этого сообщения в очереди уже нет." }
            else if outcome == "desktop_review_required" { issue = "Zed не смог отправить это сообщение. Проверьте тред на компьютере." }
            try await loadAuxiliaryState(threadID)
            return outcome == expecting
        } catch {
            if scope == operationScope { issue = error.localizedDescription }
            return false
        }
    }

    func resolveEditReview(_ action: String) async {
        let serverActivity = ServerActivity.shared.begin("Передаю решение по правкам…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID else { return }
        do {
            _ = try await client.rpc("thread.edit_review.respond", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID, "action": action, "expected_last_sequence": snapshot?.lastSequence ?? 0])
            try await loadAuxiliaryState(threadID)
        } catch { issue = error.localizedDescription }
    }

    func rewind(to point: NativeRewindPoint) async {
        let serverActivity = ServerActivity.shared.begin("Откатываю тред…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID else { return }
        do {
            _ = try await client.rpc("thread.rewind", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID,
                "client_user_message_id": point.id, "expected_last_sequence": snapshot?.lastSequence ?? 0,
            ])
            snapshot = nil
            try await loadSnapshot(threadID)
        } catch { issue = error.localizedDescription }
    }

    private var lastChildSnapshot = Date.distantPast
    private var childHistory: [String: (scope: [String], start: Int, end: Int, entries: [String])] = [:]
    @Published private(set) var loadingChildHistory = false

    func loadEarlierSubagent(_ childID: String) async {
        let serverActivity = ServerActivity.shared.begin("Загружаю историю агента…")
        defer { serverActivity.end() }
        guard !loadingChildHistory, let client, let threadID = selectedThreadID,
              let child = snapshot?.subagents.first(where: { $0.id == childID }), child.entryStartIndex > 0 else { return }
        let scope = operationScope
        loadingChildHistory = true
        defer { loadingChildHistory = false }
        do {
            let result = try await client.rpc("thread.history", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID, "subagent_id": childID, "before_entry_index": child.entryStartIndex])
            guard scope == operationScope, result["thread_id"] as? String == threadID, result["subagent_id"] as? String == childID,
                  let start = result["entry_start_index"] as? Int, let end = result["entry_end_index"] as? Int,
                  let entries = result["entries_markdown"] as? [String], start >= 0, end == child.entryStartIndex, start + entries.count == end else { return }
            childHistory[childID] = (scope, start, child.entryStartIndex + child.entries.count, entries + child.entries)
            try await loadSnapshot(threadID)
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    func cancelSubagent(_ subagent: NativeSubagent) async {
        let serverActivity = ServerActivity.shared.begin("Останавливаю агента…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID, let turnID = subagent.currentTurnID else { return }
        do {
            _ = try await client.rpc("subagent.cancel", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID,
                "subagent_id": subagent.id, "turn_id": turnID,
            ])
            try await loadSnapshot(threadID)
        } catch { issue = error.localizedDescription }
    }

    @Published private(set) var updatingModel = false

    func selectModel(_ option: NativeModelOption) async { await updateAgentSettings(model: option) }

    func selectMode(_ id: String) async { await updateAgentSettings(modeID: id) }

    func selectConfigOption(_ option: NativeConfigOption, value: String) async {
        await updateAgentSettings(configOption: (option.id, value))
    }

    func updateAgentSettings(model: NativeModelOption? = nil, profileID: String? = nil, thinking: Bool? = nil,
                             modeID: String? = nil, configOption: (id: String, value: String)? = nil) async {
        let serverActivity = ServerActivity.shared.begin("Меняю настройки агента…")
        defer { serverActivity.end() }
        guard state == .live, snapshot?.status == "Idle", !updatingModel, capabilities.contains("thread.settings.update"), let client, let threadID = selectedThreadID, snapshot?.threadID == threadID,
              let settings = threadSettings else { return }
        if let model, !settings.models.contains(where: { $0.id == model.id }) { return }
        if let profileID, !settings.profiles.contains(where: { $0.id == profileID }) { return }
        if let thinking, !settings.thinkingSupported || (!thinking && !settings.thinkingCanDisable) { return }
        if let modeID, settings.modes?.available.contains(where: { $0.id == modeID }) != true { return }
        if let modeID, settings.modes?.currentID == modeID { return }
        if let configOption {
            guard let option = settings.configOptions.first(where: { $0.id == configOption.id }),
                  option.options.contains(where: { $0.value == configOption.value }),
                  option.currentValue != configOption.value else { return }
        }
        updatingModel = true
        defer { updatingModel = false }
        let scope = operationScope
        do {
            var params: [String: Any] = ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID]
            if let model { params["provider_id"] = model.providerID; params["model_id"] = model.id.split(separator: "\n").last.map(String.init) ?? "" }
            if let profileID { params["profile_id"] = profileID }
            if let thinking { params["thinking_enabled"] = thinking }
            if let modeID { params["mode_id"] = modeID }
            if let configOption { params["config_option"] = ["id": configOption.id, "value": configOption.value] }
            _ = try await client.rpc("thread.settings.update", params: params)
            guard scope == operationScope else { return }
            try await loadAuxiliaryState(threadID)
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    func loadProjectContext(page: WorkspacePage? = nil) async {
        let serverActivity = ServerActivity.shared.begin("Загружаю проект…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID else { return }
        let request = UUID(); workspaceRequest = request; workspaceLoading = true
        defer { if workspaceRequest == request { workspaceLoading = false } }
        let scope = (profile?.id, targetID, instanceID, epoch, threadID)
        func current() -> Bool {
            !Task.isCancelled && scope.0 == profile?.id && scope.1 == targetID && scope.2 == instanceID && scope.3 == epoch && scope.4 == selectedThreadID
        }
        do {
            let info = try await client.rpc("instance.info")
            guard current() else { return }
            try checkIdentity(info)
            capabilities = Set(info["capabilities"] as? [String] ?? [])
            let base: [String: Any] = ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID]
            let fileBase: [String: Any] = ["instance_id": instanceID ?? "", "epoch": epoch ?? ""]
            if page == nil || page == .files {
                if capabilities.contains("project.files") {
                    do {
                        let result = try await projectRPC(client, "project.files", threadID: threadID, params: fileBase)
                        guard current() else { return }
                        projectNotOpen = false
                        projectFilesTruncated = result["truncated"] as? Bool ?? false
                        projectFiles = (result["entries"] as? [[String: Any]] ?? []).compactMap { row in
                            guard let path = row["path"] as? String else { return nil }
                            return NativeProjectFile(id: path, kind: row["kind"] as? String ?? "file", size: row["size"] as? Int)
                        }
                    } catch let error as GatewayFailure where error.isProjectNotOpen {
                        guard current() else { return }
                        projectNotOpen = true
                        projectFiles = []
                        projectFilesTruncated = false
                    }
                }
            }
            if page == nil || page == .changes {
                if capabilities.contains("changes.snapshot") {
                    let result = try await client.rpc("changes.snapshot", params: base)
                    guard current() else { return }
                    let revision = (result["repository"] as? [String: Any])?["revision"] as? String
                    if revision != changesRevision { diffContent = "" }
                    changesRevision = revision
                    changes = (result["entries"] as? [[String: Any]] ?? []).compactMap { row in
                        guard let path = row["path"] as? String else { return nil }
                        return NativeChange(id: path, status: row["status"] as? String ?? "changed", staging: row["staging"] as? String ?? "unstaged")
                    }
                }
            }
            if page == nil || page == .terminal {
                if capabilities.contains("terminal.list") {
                    let result = try await client.rpc("terminal.list", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? ""])
                    guard current() else { return }
                    terminals = (result["terminals"] as? [[String: Any]] ?? []).compactMap(Self.decodeTerminal)
                    if terminalSnapshot == nil {
                        let key = "zedlink.terminal.\([profile?.id.uuidString ?? "", targetID ?? "", instanceID ?? "", epoch ?? ""].joined(separator: "."))"
                        if let saved = UserDefaults.standard.string(forKey: key), let terminal = terminals.first(where: { $0.id == saved }) { await loadTerminal(terminal) }
                    }
                    if let selected = terminalSnapshot?.terminal.id, !terminals.contains(where: { $0.id == selected }) {
                        terminalSnapshot = nil
                    }
                } else {
                    terminals = []
                    terminalSnapshot = nil
                }
            }
            if page == nil || page == .terminal {
                if capabilities.contains("task.catalog") {
                    let result = try await client.rpc("task.catalog", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? ""])
                    guard current() else { return }
                    configuredTasks = (result["tasks"] as? [[String: Any]] ?? []).compactMap { row in
                        guard let id = row["task_id"] as? String, let label = row["label"] as? String else { return nil }
                        return NativeConfiguredTask(id: id, label: label, source: row["source"] as? String ?? "project")
                    }
                } else { configuredTasks = [] }
            }
            if page == nil || page == .debug {
                if capabilities.contains("debugger.catalog") {
                    let result = try await client.rpc("debugger.catalog", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? ""])
                    guard current() else { return }
                    debuggerCatalog = (result["scenarios"] as? [[String: Any]] ?? []).compactMap { row in
                        guard let id = row["scenario_id"] as? String, let label = row["label"] as? String else { return nil }
                        return NativeDebugScenario(id: id, label: label, adapter: row["adapter"] as? String ?? "DAP", source: row["source"] as? String ?? "project")
                    }
                } else { debuggerCatalog = [] }
            }
            if page == nil || page == .debug {
                if capabilities.contains("debugger.snapshot") {
                    let result = try await client.rpc("debugger.snapshot", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? ""])
                    guard current() else { return }
                    debuggerSessions = (result["sessions"] as? [[String: Any]] ?? []).compactMap(Self.decodeDebuggerSession)
                } else { debuggerSessions = [] }
            }
        } catch { if current() { issue = error.localizedDescription } }
    }

    func runConfiguredTask(_ task: NativeConfiguredTask) async {
        let serverActivity = ServerActivity.shared.begin("Запускаю задачу…")
        defer { serverActivity.end() }
        guard state == .live, let client, capabilities.contains("task.run") else { return }
        let scope = operationScope
        do {
            _ = try await client.rpc("task.run", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "task_id": task.id,
            ], requestID: UUID().uuidString)
            try? await Task.sleep(for: .milliseconds(250))
            guard scope == operationScope else { return }
            await loadProjectContext(page: .terminal)
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    func controlDebugger(_ session: NativeDebuggerSession, action: String, thread: NativeDebuggerThread? = nil) async {
        let serverActivity = ServerActivity.shared.begin("Отправляю команду отладчику…")
        defer { serverActivity.end() }
        guard state == .live, let client, capabilities.contains("debugger.control") else { return }
        var params: [String: Any] = [
            "instance_id": instanceID ?? "", "epoch": epoch ?? "", "session_id": session.id, "action": action,
        ]
        if let thread { params["thread_id"] = thread.id }
        let scope = operationScope
        do {
            _ = try await client.rpc("debugger.control", params: params, requestID: UUID().uuidString)
            try? await Task.sleep(for: .milliseconds(180))
            guard scope == operationScope else { return }
            await loadProjectContext(page: .debug)
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    func launchDebugger(_ scenario: NativeDebugScenario) async {
        let serverActivity = ServerActivity.shared.begin("Запускаю отладчик…")
        defer { serverActivity.end() }
        guard state == .live, let client, capabilities.contains("debugger.launch") else { return }
        let scope = operationScope
        do {
            _ = try await client.rpc("debugger.launch", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "scenario_id": scenario.id,
            ], requestID: UUID().uuidString)
            try? await Task.sleep(for: .milliseconds(350))
            guard scope == operationScope else { return }
            await loadProjectContext(page: .debug)
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    private static func decodeDebuggerSession(_ row: [String: Any]) -> NativeDebuggerSession? {
        guard let id = row["session_id"] as? String else { return nil }
        let capabilities = row["capabilities"] as? [String: Any]
        let threads = (row["threads"] as? [[String: Any]] ?? []).compactMap { thread -> NativeDebuggerThread? in
            guard let id = thread["thread_id"] as? Int else { return nil }
            return NativeDebuggerThread(id: id, name: thread["name"] as? String ?? "Thread \(id)", status: thread["status"] as? String ?? "unknown")
        }
        return NativeDebuggerSession(id: id, label: row["label"] as? String ?? "Debugger",
                                     adapter: row["adapter"] as? String ?? "DAP",
                                     terminated: row["terminated"] as? Bool ?? false,
                                     canRestart: capabilities?["restart"] as? Bool ?? false,
                                     canStepBack: capabilities?["step_back"] as? Bool ?? false, threads: threads)
    }

    func transferClipboard(_ text: String? = nil) async -> String? {
        let serverActivity = ServerActivity.shared.begin("Обмениваюсь буфером…")
        defer { serverActivity.end() }
        let method = text == nil ? "clipboard.read" : "clipboard.write"
        guard let client, capabilities.contains(method), let selectedThreadID else {
            issue = "Enable Remote Clipboard in desktop ZedLink settings."; return nil
        }
        let scope = operationScope
        var params: [String: Any] = ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": selectedThreadID]
        if let text { guard text.utf8.count <= 65536, !text.contains("\0") else { issue = "Clipboard exceeds 64 KiB or contains a null character."; return nil }; params["text"] = text }
        do {
            let result = try await client.rpc(method, params: params)
            guard scope == operationScope else { return nil }
            if text != nil { return text }
            guard let value = result["text"] as? String, value.utf8.count <= 65536 else { throw GatewayFailure.invalidResponse }
            return value
        } catch { issue = error.localizedDescription; return nil }
    }

    private var requestedTerminalID: String?
    private var requestedTerminalSize: (id: String, columns: Int, rows: Int)?
    // Explicitly typed so Swift 6.1 does not time out inferring the array of optional fallbacks.
    private func terminalScope(threadID: String?) -> [String] {
        let profileID: String = profile?.id.uuidString ?? ""
        let target: String = targetID ?? ""
        let instance: String = instanceID ?? ""
        let currentEpoch: String = epoch ?? ""
        return [profileID, target, instance, currentEpoch, threadID ?? ""]
    }

    func createTerminal() async {
        let serverActivity = ServerActivity.shared.begin("Создаю терминал…")
        defer { serverActivity.end() }
        guard state == .live, !creatingTerminal, capabilities.contains("terminal.create"),
              let client, let threadID = selectedThreadID else { return }
        let scope = terminalScope(threadID: threadID)
        let receiptKey = "zedlink.terminalCreate.\(scope.joined(separator: "."))"
        let requestID = UserDefaults.standard.string(forKey: receiptKey) ?? UUID().uuidString
        UserDefaults.standard.set(requestID, forKey: receiptKey)
        creatingTerminal = true
        defer { creatingTerminal = false }
        do {
            let params: [String: Any] = ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID]
            for _ in 0..<10 {
                guard scope == terminalScope(threadID: selectedThreadID),
                      state == .live, capabilities.contains("terminal.create") else { return }
                let result = try await client.rpc("terminal.create", params: params, requestID: requestID)
                guard scope == terminalScope(threadID: selectedThreadID) else { return }
                if result["outcome"] as? String == "ready" {
                    guard let row = result["terminal"] as? [String: Any], let terminal = Self.decodeTerminal(row) else { throw GatewayFailure.invalidResponse }
                    terminals.removeAll { $0.id == terminal.id }; terminals.append(terminal)
                    await loadTerminal(terminal)
                    UserDefaults.standard.removeObject(forKey: receiptKey)
                    return
                }
                guard result["outcome"] as? String == "pending" else { throw GatewayFailure.invalidResponse }
                try await Task.sleep(nanoseconds: 500_000_000)
            }
            issue = "Terminal is still starting. Tap New terminal again to check the same request."
        } catch is CancellationError { return }
        catch {
            if scope == terminalScope(threadID: selectedThreadID) {
                issue = "\(error.localizedDescription) New terminal checks the same request without creating a duplicate."
            }
        }
    }

    func loadTerminal(_ terminal: NativeTerminal, refresh: Bool = false) async {
        let serverActivity = ServerActivity.shared.begin(refresh ? nil : "Загружаю терминал…")
        defer { serverActivity.end() }
        if refresh && requestedTerminalID != terminal.id { return }
        if !refresh { requestedTerminalID = terminal.id }
        guard let client, capabilities.contains("terminal.snapshot") else { return }
        let scope = [profile?.id.uuidString ?? "", targetID ?? "", instanceID ?? "", epoch ?? ""]
        do {
            let result = try await client.rpc("terminal.snapshot", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "terminal_id": terminal.id,
            ])
            guard requestedTerminalID == terminal.id, scope == [profile?.id.uuidString ?? "", targetID ?? "", instanceID ?? "", epoch ?? ""], terminals.contains(where: { $0.id == terminal.id }) else { return }
            guard let row = result["terminal"] as? [String: Any], let decoded = Self.decodeTerminal(row) else { throw GatewayFailure.invalidResponse }
            let runs = (result["styled_runs"] as? [[String: Any]] ?? []).prefix(2048).compactMap { row -> NativeTerminalRun? in
                guard let text = row["text"] as? String else { return nil }
                return NativeTerminalRun(text: text, foreground: row["foreground"] as? String ?? "", background: row["background"] as? String ?? "", bold: row["bold"] as? Bool ?? false, italic: row["italic"] as? Bool ?? false, underline: row["underline"] as? Bool ?? false, dim: row["dim"] as? Bool ?? false)
            }
            UserDefaults.standard.set(terminal.id, forKey: "zedlink.terminal.\(scope.joined(separator: "."))")
            terminalSnapshot = NativeTerminalSnapshot(terminal: decoded, content: result["content"] as? String ?? "", truncated: result["truncated"] as? Bool ?? false, styledRuns: Array(runs))
        } catch { issue = error.localizedDescription }
    }

    func resizeTerminal(columns: Int, rows: Int) async {
        guard state == .live, let client, let terminal = terminalSnapshot?.terminal,
              capabilities.contains("terminal.resize") else { return }
        let columns = min(max(columns, 24), 120), rows = min(max(rows, 8), 80)
        if let prior = requestedTerminalSize,
           prior.id == terminal.id, prior.columns == columns, prior.rows == rows { return }
        requestedTerminalSize = (terminal.id, columns, rows)
        let scope = operationScope
        do {
            _ = try await client.rpc("terminal.resize", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "terminal_id": terminal.id,
                "columns": columns, "rows": rows,
            ], requestID: UUID().uuidString)
            guard scope == operationScope, terminalSnapshot?.terminal.id == terminal.id else { return }
            try? await Task.sleep(for: .milliseconds(100))
            await loadTerminal(terminal, refresh: true)
        } catch let failure as GatewayFailure {
            if case .native(let code) = failure, code == "UNSUPPORTED_CAPABILITY" {
                capabilities.remove("terminal.resize")
            } else if scope == operationScope { issue = "Could not fit the terminal to this screen: " + failure.localizedDescription }
        } catch { if scope == operationScope { issue = "Could not fit the terminal to this screen: " + error.localizedDescription } }
    }

    @discardableResult
    func sendTerminalInput(_ input: String, appendReturn: Bool = true) async -> Bool {
        guard state == .live, let client, let terminal = terminalSnapshot?.terminal, !input.isEmpty,
              capabilities.contains("terminal.input") else { return false }
        let scope = operationScope
        do {
            var params: [String: Any] = [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "terminal_id": terminal.id,
                "input": appendReturn ? input + "\n" : input,
            ]
            if let size = requestedTerminalSize, size.id == terminal.id {
                params["columns"] = size.columns; params["rows"] = size.rows
            }
            _ = try await client.rpc("terminal.input", params: params, requestID: UUID().uuidString)
            guard scope == operationScope, terminalSnapshot?.terminal.id == terminal.id else { return false }
            await loadTerminal(terminal, refresh: true)
            return true
        } catch {
            guard scope == operationScope else { return false }
            issue = "Terminal input failed. Check the terminal before retrying: " + error.localizedDescription
            return false
        }
    }

    func stopTerminalTask() async {
        let serverActivity = ServerActivity.shared.begin("Останавливаю задачу…")
        defer { serverActivity.end() }
        guard let client, let terminal = terminalSnapshot?.terminal,
              capabilities.contains("task.stop") else { return }
        let scope = operationScope
        do {
            _ = try await client.rpc("task.stop", params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "terminal_id": terminal.id,
            ], requestID: UUID().uuidString)
            try? await Task.sleep(for: .milliseconds(150))
            guard scope == operationScope else { return }
            await loadProjectContext()
            await loadTerminal(terminal, refresh: true)
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    private static func decodeTerminal(_ row: [String: Any]) -> NativeTerminal? {
        guard let id = row["terminal_id"] as? String else { return nil }
        let task = row["task"] as? [String: Any]
        let status = task?["status"] as? [String: Any]
        return NativeTerminal(id: id, title: row["title"] as? String ?? "Terminal",
                              workingDirectory: row["working_directory"] as? String,
                              taskLabel: task?["label"] as? String, taskState: status?["state"] as? String)
    }

    // MARK: Workspaces (workspace.list / workspace.open / thread.open / host.directory / host.add)

    /// Hosts from the last `workspace.list`, only while the same gateway, target and Zed instance are current.
    var workspaceHosts: [WorkspaceHost] { storedWorkspaceScope == workspaceScope ? storedWorkspaceHosts : [] }
    var supportsWorkspaces: Bool { capabilities.contains("workspace.list") }
    /// Hosts worth showing: SSH connections Zed saved without any project (bare IPs) are hidden.
    var visibleWorkspaceHosts: [WorkspaceHost] { workspaceHosts.filter { !$0.isSSH || !$0.projects.isEmpty } }
    var supportsRecentHistory: Bool { supportsWorkspaces && capabilities.contains("thread.open") }

    private var workspaceScope: [String] {
        [generation.uuidString, profile?.id.uuidString ?? "", targetID ?? "", instanceID ?? "", epoch ?? ""]
    }

    private func workspaceParams(_ extra: [String: Any] = [:]) -> [String: Any] {
        var params: [String: Any] = ["instance_id": instanceID ?? "", "epoch": epoch ?? ""]
        params.merge(extra) { _, new in new }
        return params
    }

    /// `import.*`, `history.list` and `thread.reload` for the current Zed instance.
    func importRPC(_ method: String, _ extra: [String: Any] = [:]) async throws -> [String: Any] {
        guard let client else { throw GatewayFailure.native("Нет подключения к серверу.") }
        return try await client.rpc(method, params: workspaceParams(extra))
    }

    /// Reads a thread again from its agent: one driven in a terminal does not stream here.
    func reloadFromAgent(_ id: String) async {
        let serverActivity = ServerActivity.shared.begin("Перечитываю сессию…")
        defer { serverActivity.end() }
        let scope = workspaceScope
        do {
            _ = try await importRPC("thread.reload", ["thread_id": id])
            for _ in 0..<60 {
                try await Task.sleep(for: .milliseconds(1500))
                guard scope == workspaceScope else { return }
                try await loadThreads(includeSummaries: false)
                if threads.contains(where: { $0.id == id }) { break }
            }
            guard scope == workspaceScope, selectedThreadID == id else { return }
            // A reloaded thread restarts its event sequence; the old page must not block it.
            snapshot = nil
            lastSnapshotAt = nil
            await select(id)
        } catch {
            guard scope == workspaceScope, !isCancelledRequest(error) else { return }
            if case GatewayFailure.native(let code) = error, code == "THREAD_BUSY" {
                issue = "Тред сейчас занят: дождитесь конца ответа и очереди."
            } else {
                issue = Self.failureText(error)
            }
        }
    }

    func workspaceProject(hostID: String, paths: [String]) -> WorkspaceProject? {
        workspaceHosts.first(where: { $0.id == hostID })?.projects.first(where: { $0.paths == paths })
    }

    func clearWorkspaceIssue() { workspaceIssue = "" }

    func loadWorkspaces() async {
        let serverActivity = ServerActivity.shared.begin(workspaceLoaded ? nil : "Загружаю проекты…")
        defer { serverActivity.end() }
        guard capabilities.contains("workspace.list"), let client else { return }
        let scope = workspaceScope
        do {
            let result = try await client.rpc("workspace.list", params: workspaceParams())
            guard scope == workspaceScope else { return }
            guard let rows = result["hosts"] as? [[String: Any]] else { throw GatewayFailure.invalidResponse }
            storedWorkspaceHosts = rows.compactMap { WorkspaceHost(row: $0) }
            storedWorkspaceScope = scope
            workspaceLoaded = true
        } catch {
            guard scope == workspaceScope, !isCancelledRequest(error) else { return }
            workspaceIssue = error.localizedDescription
        }
    }

    /// Asks Zed to open a project the way its sidebar does (connecting over SSH itself), then polls
    /// `workspace.list` until the project reports `open`.
    func openWorkspace(host: WorkspaceHost, paths: [String], name: String) async -> Bool {
        let serverActivity = ServerActivity.shared.begin("Открываю проект в Zed…")
        defer { serverActivity.end() }
        guard capabilities.contains("workspace.open"), let client, workspaceProgress == nil, !paths.isEmpty else { return false }
        let scope = workspaceScope
        workspaceIssue = ""
        workspaceProgress = host.isSSH
            ? "Opening \(name) on \(host.label). Zed may ask for a password on the desktop…"
            : "Opening \(name)…"
        defer { workspaceProgress = nil }
        do {
            let result = try await client.rpc("workspace.open", params: workspaceParams(["host_id": host.id, "paths": paths]))
            guard let outcome = result["outcome"] as? String, outcome == "open" || outcome == "opening" else {
                throw GatewayFailure.invalidResponse
            }
            for attempt in 0..<40 {
                if attempt > 0 || outcome == "opening" { try await Task.sleep(for: .milliseconds(1500)) }
                await loadWorkspaces()
                guard scope == workspaceScope else { return false }
                if workspaceProject(hostID: host.id, paths: paths)?.open == true {
                    try? await loadThreads(includeSummaries: false)
                    return true
                }
            }
            throw GatewayFailure.native("Zed is still opening \(name). Check desktop Zed, then refresh.")
        } catch {
            if scope == workspaceScope && !isCancelledRequest(error) { workspaceIssue = error.localizedDescription }
            return false
        }
    }

    /// Loads an old thread in Zed if needed and returns its id once `thread.list` exposes it.
    func openHistoryThread(_ thread: WorkspaceHistoryThread) async -> String? {
        let serverActivity = ServerActivity.shared.begin("Открываю тред из истории…")
        defer { serverActivity.end() }
        if thread.loaded && threads.contains(where: { $0.id == thread.id }) { return thread.id }
        guard capabilities.contains("thread.open"), let client, workspaceProgress == nil else { return nil }
        let scope = workspaceScope
        workspaceIssue = ""
        workspaceProgress = "Loading \(thread.title ?? "thread") in Zed…"
        defer { workspaceProgress = nil }
        do {
            let result = try await client.rpc("thread.open", params: workspaceParams(["thread_id": thread.id]))
            guard let outcome = result["outcome"] as? String, outcome == "loading" || outcome == "loaded" else {
                throw GatewayFailure.invalidResponse
            }
            for attempt in 0..<60 {
                if attempt > 0 { try await Task.sleep(for: .seconds(1)) }
                try await loadThreads(includeSummaries: false)
                guard scope == workspaceScope else { return nil }
                if threads.contains(where: { $0.id == thread.id }) { return thread.id }
            }
            throw GatewayFailure.native("Zed has not exposed this thread yet. Check desktop Zed, then try again.")
        } catch {
            if scope == workspaceScope && !isCancelledRequest(error) { workspaceIssue = error.localizedDescription }
            return nil
        }
    }

    /// One `host.directory` request. The caller repeats it (about every 700 ms) until `.ready`.
    func hostDirectory(hostID: String, path: String) async throws -> HostDirectoryState {
        let serverActivity = ServerActivity.shared.begin("Читаю папку на хосте…")
        defer { serverActivity.end() }
        guard capabilities.contains("host.directory"), let client else { throw GatewayFailure.native("UNSUPPORTED_CAPABILITY") }
        let result = try await client.rpc("host.directory", params: workspaceParams(["host_id": hostID, "path": path]))
        let phase: String = result["state"] as? String ?? ""
        switch phase {
        case "connecting": return .connecting
        case "loading": return .loading
        case "ready":
            guard let resolved = result["path"] as? String, let rows = result["entries"] as? [[String: Any]] else {
                throw GatewayFailure.invalidResponse
            }
            let entries: [HostDirectoryEntry] = rows.compactMap { row -> HostDirectoryEntry? in
                guard let name = row["name"] as? String, !name.isEmpty, name != ".", name != ".." else { return nil }
                return HostDirectoryEntry(name: name, isDirectory: row["is_dir"] as? Bool ?? false)
            }.sorted { left, right in
                if left.isDirectory != right.isDirectory { return left.isDirectory }
                return left.name.localizedStandardCompare(right.name) == .orderedAscending
            }
            return .ready(HostDirectoryListing(path: resolved, entries: entries))
        default:
            throw GatewayFailure.invalidResponse
        }
    }

    /// Saves an SSH server in Zed from an `ssh user@host -p 2222` command and returns its host id.
    func addHost(command: String) async throws -> String {
        let serverActivity = ServerActivity.shared.begin("Добавляю сервер…")
        defer { serverActivity.end() }
        guard capabilities.contains("host.add"), let client else { throw GatewayFailure.native("UNSUPPORTED_CAPABILITY") }
        let result = try await client.rpc("host.add", params: workspaceParams(["command": command]))
        guard let hostID = result["host_id"] as? String, !hostID.isEmpty else { throw GatewayFailure.invalidResponse }
        await loadWorkspaces()
        return hostID
    }

    /// Project file requests name the thread. A saved thread of a project that is closed in Zed is
    /// not loaded (`THREAD_NOT_LOADED`), so the request is retried by `project_id`, which the
    /// bridge serves from disk for closed local projects (wave 3 §6.3).
    private func projectRPC(_ client: GatewayClient, _ method: String, threadID: String, params: [String: Any]) async throws -> [String: Any] {
        var withThread = params
        withThread["thread_id"] = threadID
        do {
            return try await client.rpc(method, params: withThread)
        } catch let error as GatewayFailure where error.isThreadNotLoaded {
            let projectID = threads.first(where: { $0.id == threadID })?.projectID ?? historyThread(threadID)?.projectID
            guard let projectID, !projectID.isEmpty else { throw error }
            var withProject = params
            withProject["project_id"] = projectID
            return try await client.rpc(method, params: withProject)
        }
    }

    func loadDirectory(_ path: String) async {
        let serverActivity = ServerActivity.shared.begin("Читаю папку…")
        defer { serverActivity.end() }
        projectFolderEntries = nil; projectFolderTruncated = false
        guard capabilities.contains("project.directory"), let client, let thread = selectedThreadID else { return }
        let request = UUID(); directoryRequest = request
        let scope = (profile?.id, targetID, instanceID, epoch)
        do {
            let result = try await projectRPC(client, "project.directory", threadID: thread, params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "path": path])
            guard request == directoryRequest, thread == selectedThreadID, scope.0 == profile?.id,
                  scope.1 == targetID, scope.2 == instanceID, scope.3 == epoch else { return }
            guard result["directory"] as? String == path, let rows = result["entries"] as? [[String: Any]] else { throw GatewayFailure.invalidResponse }
            projectFolderEntries = rows.compactMap { row in
                guard let path = row["path"] as? String else { return nil }
                return NativeProjectFile(id: path, kind: row["kind"] as? String ?? "file", size: row["size"] as? Int)
            }
            projectFolderTruncated = result["truncated"] as? Bool ?? false
            projectNotOpen = false
        } catch {
            guard request == directoryRequest else { return }
            if (error as? GatewayFailure)?.isProjectNotOpen == true { projectNotOpen = true }
            else { issue = error.localizedDescription }
        }
    }

    /// The whole file, read in chunks. Files of SSH projects answer `pending` while Zed downloads them.
    func fetchProjectFile(_ path: String) async throws -> Data {
        let serverActivity = ServerActivity.shared.begin("Загружаю файл…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID else { throw GatewayFailure.native("INSTANCE_UNAVAILABLE") }
        var data = Data()
        var size: Int?
        var waits = 0
        while true {
            try Task.checkCancellation()
            let result = try await projectRPC(client, "project.file", threadID: threadID, params: [
                "instance_id": instanceID ?? "", "epoch": epoch ?? "", "path": path,
                "encoding": "base64", "offset": data.count])
            if result["outcome"] as? String == "pending" {
                waits += 1
                guard waits < 40 else { throw GatewayFailure.native("FILE_UNAVAILABLE") }
                try await Task.sleep(for: .seconds(1))
                continue
            }
            guard let encoded = result["data"] as? String else {
                // A bridge without binary reads ignores `encoding` and still serves whole text files.
                guard data.isEmpty, let content = result["content"] as? String,
                      result["truncated"] as? Bool != true else { throw GatewayFailure.native("UNSUPPORTED_FILE") }
                return Data(content.utf8)
            }
            guard let chunk = Data(base64Encoded: encoded), let total = result["size"] as? Int,
                  size == nil || size == total else { throw GatewayFailure.invalidResponse }
            size = total
            data.append(chunk)
            if result["eof"] as? Bool == true {
                guard data.count == total else { throw GatewayFailure.invalidResponse }
                return data
            }
            guard !chunk.isEmpty, data.count < total else { throw GatewayFailure.invalidResponse }
        }
    }

    func previewFile(_ path: String) async {
        let serverActivity = ServerActivity.shared.begin("Открываю файл…")
        defer { serverActivity.end() }
        guard let client, let threadID = selectedThreadID else { return }
        let request = UUID(); previewRequest = request
        let scope = (profile?.id, targetID, instanceID, epoch, threadID)
        previewTitle = path; previewContent = ""; previewReadable = false; previewLoading = true; previewTruncated = false
        do {
            var result = try await projectRPC(client, "project.file", threadID: threadID, params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "path": path])
            for _ in 0..<40 where result["outcome"] as? String == "pending" {
                try await Task.sleep(for: .seconds(1))
                guard request == previewRequest else { return }
                result = try await projectRPC(client, "project.file", threadID: threadID, params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "path": path])
            }
            guard request == previewRequest, scope.0 == profile?.id, scope.1 == targetID,
                  scope.2 == instanceID, scope.3 == epoch, scope.4 == selectedThreadID else { return }
            guard result["path"] as? String == path, let content = result["content"] as? String else {
                throw NSError(domain: "ZedLink", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid file preview"])
            }
            previewReadable = true; previewContent = content; previewTruncated = result["truncated"] as? Bool ?? false
            previewLoading = false
        } catch {
            guard request == previewRequest, scope.0 == profile?.id, scope.1 == targetID,
                  scope.2 == instanceID, scope.3 == epoch, scope.4 == selectedThreadID else { return }
            previewLoading = false; previewContent = "File unavailable: " + error.localizedDescription
            if (error as? GatewayFailure)?.isProjectNotOpen == true { projectNotOpen = true }
            else if case GatewayFailure.native("UNSUPPORTED_CAPABILITY") = error {
                // Older bridges list files of remote (SSH) projects but cannot read them.
                previewContent = "Эта сборка Zed ещё не отдаёт файлы удалённых проектов. Обновите ZLink-сборку Zed на компьютере."
            }
        }
    }

    func loadDiff() async {
        let serverActivity = ServerActivity.shared.begin("Загружаю изменения…")
        defer { serverActivity.end() }
        guard state == .live, capabilities.contains("changes.diff"), let client, let threadID = selectedThreadID, let revision = changesRevision else { return }
        let scope = operationScope; let request = UUID(); diffRequest = request
        diffLoading = true; diffContent = ""; diffTruncated = false
        defer { if request == diffRequest { diffLoading = false } }
        do {
            for _ in 0..<40 {
                try Task.checkCancellation()
                guard scope == operationScope, request == diffRequest, revision == changesRevision else { return }
                let result = try await client.rpc("changes.diff", params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID, "revision": revision])
                guard scope == operationScope, request == diffRequest, revision == changesRevision else { return }
                guard result["revision"] as? String == revision else { throw GatewayFailure.invalidResponse }
                if result["outcome"] as? String == "ready", let content = result["diff"] as? String {
                    diffContent = content.isEmpty ? "No textual diff at this revision." : content
                    diffTruncated = result["truncated"] as? Bool ?? false
                    return
                }
                guard result["outcome"] as? String == "loading" else { throw GatewayFailure.invalidResponse }
                try await Task.sleep(for: .milliseconds(250))
            }
            throw GatewayFailure.native("Diff is still loading. Refresh again to check its status.")
        } catch is CancellationError {} catch { if scope == operationScope, request == diffRequest { issue = error.localizedDescription } }
    }

    func searchProject(_ query: String) async throws -> (matches: [ProjectSearchMatch], truncated: Bool) {
        let serverActivity = ServerActivity.shared.begin("Ищу по проекту…")
        defer { serverActivity.end() }
        guard state == .live, capabilities.contains("project.search"), let client, let thread = selectedThreadID else { throw GatewayFailure.native("Project search is unavailable.") }
        let scope = operationScope; let request = UUID(); searchRequest = request
        for _ in 0..<40 {
            try Task.checkCancellation()
            let result = try await projectRPC(client, "project.search", threadID: thread, params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "query": query, "case_sensitive": false])
            guard scope == operationScope, searchRequest == request else { throw CancellationError() }
            if result["outcome"] as? String == "ready" {
                let matches = (result["matches"] as? [[String: Any]] ?? []).compactMap { row -> ProjectSearchMatch? in
                    guard let path = row["path"] as? String, let line = row["line"] as? Int, let column = row["column"] as? Int, let preview = row["preview"] as? String else { return nil }
                    return ProjectSearchMatch(path: path, line: line, column: column, preview: preview)
                }
                return (matches, result["truncated"] as? Bool ?? false)
            }
            try await Task.sleep(for: .milliseconds(250))
        }
        throw GatewayFailure.native("Project search timed out. Try again.")
    }

    func mutateChange(_ change: NativeChange) async {
        let serverActivity = ServerActivity.shared.begin("Применяю изменение…")
        defer { serverActivity.end() }
        guard state == .live, let client, let threadID = selectedThreadID, let revision = changesRevision else { return }
        let method = change.staging == "staged" ? "changes.unstage" : "changes.stage"
        let requestID = UUID().uuidString
        let scope = operationScope
        do {
            _ = try await client.rpc(method, params: ["instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": threadID,
                "revision": revision, "paths": [change.id]], requestID: requestID)
            guard scope == operationScope else { return }
            await loadProjectContext()
        } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    func loadEarlierHistory() async {
        let serverActivity = ServerActivity.shared.begin("Загружаю ранние сообщения…")
        defer { serverActivity.end() }
        guard capabilities.contains("thread.history"), let client, let old = snapshot,
              old.threadID == selectedThreadID, old.entryStartIndex > 0 else { return }
        let scope = operationScope
        do {
            let result = try await client.rpc("thread.history", params: [
                "thread_id": old.threadID, "before_entry_index": old.entryStartIndex
            ])
            guard scope == operationScope else { return }
            try checkIdentity(result)
            guard selectedThreadID == old.threadID, let current = snapshot,
                  current.instanceID == old.instanceID, current.epoch == old.epoch,
                  current.threadID == old.threadID,
                  current.entryStartIndex == old.entryStartIndex,
                  result["thread_id"] as? String == old.threadID,
                  result["entry_end_index"] as? Int == old.entryStartIndex,
                  let start = result["entry_start_index"] as? Int,
                  let entries = result["entries_markdown"] as? [String] else {
                throw GatewayFailure.invalidResponse
            }
            let pageMeta = NativeEntryMeta.page(result["entries_meta"], count: entries.count)
            let currentMeta = current.entryMeta.count == current.entries.count ? current.entryMeta : Array(repeating: nil, count: current.entries.count)
            snapshot = ThreadSnapshot(threadID: current.threadID, title: current.title, status: current.status,
                                      currentTurnID: current.currentTurnID,
                                      instanceID: current.instanceID, epoch: current.epoch,
                                      lastSequence: current.lastSequence,
                                      entries: entries + current.entries,
                                      entryStartIndex: start,
                                      totalEntries: max(current.totalEntries, result["total_entries"] as? Int ?? 0),
                                      hasOlderEntries: start > 0,
                                      activityEntries: current.activityEntries,
                                      truncated: start > 0, activityTruncated: current.activityTruncated,
                                      pendingApprovals: current.pendingApprovals, rewindPoints: current.rewindPoints,
                                      subagents: current.subagents, agentError: current.agentError,
                                      entryMeta: pageMeta + currentMeta,
                                      entryTimes: current.entryTimes.merging(NativeEntryTime.page(result["entry_times"])) { known, _ in known },
                                      supportsSteering: current.supportsSteering)
            scheduleCacheSave()
        } catch {
            if scope == operationScope { issue = error.localizedDescription }
        }
    }

    @Published var localCommandConfirmation: NativeCommand?
    /// Set when the draft is longer than Zed accepts; the composer offers to send it as a file.
    @Published var longTextOffer: String?
    @Published private(set) var localExposureStopped = false
    private var localCommandScope: [String] = []
    private var localCommandText = ""
    private var lastCommandsRefresh = Date.distantPast

    func refreshCommands() async {
        guard let id = selectedThreadID else { return }
        let scope = operationScope
        do { try await loadCommands(id) } catch { if scope == operationScope { issue = error.localizedDescription } }
    }

    private func loadCommands(_ id: String) async throws {
        guard capabilities.contains("thread.commands"), let client else { return }
        let scope = operationScope
        let result = try await client.rpc("thread.commands", params: [
            "instance_id": instanceID ?? "", "epoch": epoch ?? "", "thread_id": id
        ])
        guard scope == operationScope, selectedThreadID == id, result["thread_id"] as? String == id,
              let rows = result["commands"] as? [[String: Any]] else { return }
        commands = rows.compactMap { row in
            guard let name = row["name"] as? String else { return nil }
            return NativeCommand(name: name,
                                 description: row["description"] as? String ?? "Zed Agent command",
                                 category: row["category"] as? String ?? "agent",
                                 requiresArgument: row["requires_argument"] as? Bool ?? false, inputHint: row["input_hint"] as? String,
                                 execution: row["execution"] as? String ?? "prompt", confirmation: row["confirmation"] as? String, warning: row["warning"] as? String)
        }.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
        lastCommandsRefresh = Date()
    }

    private func checkIdentity(_ result: [String: Any]) throws {
        guard result["instance_id"] as? String == instanceID,
              result["epoch"] as? String == epoch else { throw GatewayFailure.native("Zed restarted. Reconnect before sending.") }
    }

    private func pollLoop(_ current: UUID) async {
        var consecutiveFailures = 0
        while !Task.isCancelled && current == generation {
            do {
                if let id = selectedThreadID, let client {
                    let result = try await client.rpc("thread.events", params: [
                        "thread_id": id, "after_sequence": snapshot?.lastSequence ?? 0
                    ])
                    guard current == generation, selectedThreadID == id else { continue }
                    try checkIdentity(result)
                    guard result["thread_id"] as? String == id else { throw GatewayFailure.invalidResponse }
                    if let events = result["events"] as? [[String: Any]], !events.isEmpty {
                        notifyTurnEvents(events, threadID: id)
                        applyEventActivity(events)
                        if events.contains(where: { $0["kind"] as? String == "entry.removed" }) {
                            snapshot = nil
                        }
                        try await loadSnapshot(id, refreshAuxiliary: false)
                    } else if snapshot == nil || snapshot?.isBusy == true || (snapshot?.subagents.isEmpty == false && Date().timeIntervalSince(lastChildSnapshot) > 3) {
                        try await loadSnapshot(id, refreshAuxiliary: false)
                    } else if let sequence = result["last_sequence"] as? Int,
                              var old = snapshot, sequence > old.lastSequence {
                        old = ThreadSnapshot(threadID: old.threadID, title: old.title, status: old.status,
                                             currentTurnID: old.currentTurnID,
                                             instanceID: old.instanceID, epoch: old.epoch,
                                             lastSequence: sequence, entries: old.entries,
                                             entryStartIndex: old.entryStartIndex,
                                             totalEntries: old.totalEntries,
                                             hasOlderEntries: old.hasOlderEntries,
                                             activityEntries: old.activityEntries,
                                             truncated: old.truncated, activityTruncated: old.activityTruncated,
                                             pendingApprovals: old.pendingApprovals, rewindPoints: old.rewindPoints,
                                             subagents: old.subagents, agentError: old.agentError,
                                             entryMeta: old.entryMeta, entryTimes: old.entryTimes,
                                             supportsSteering: old.supportsSteering)
                        snapshot = old
                    }
                } else {
                    try await loadThreads()
                }
                if let id = selectedThreadID, Date().timeIntervalSince(lastAuxiliaryRefresh) >= 2 {
                    do {
                        try await loadAuxiliaryState(id)
                        lastAuxiliaryRefresh = Date()
                        controlsIssue = ""
                    } catch is CancellationError { break }
                    catch { controlsIssue = error.localizedDescription }
                }
                if pending != nil { await reconcilePending() }
                if current == generation {
                    consecutiveFailures = 0
                    state = .live
                    if issue != threadExposureIssue { issue = "" }
                }
            } catch {
                if case GatewayFailure.native("RESYNC_REQUIRED") = error, let id = selectedThreadID {
                    snapshot = nil
                    do { try await loadSnapshot(id); state = .live }
                    catch { state = .stale; issue = error.localizedDescription }
                } else if let failure = error as? GatewayFailure, failure.isThreadNotLoaded,
                          let id = selectedThreadID, capabilities.contains("thread.open"),
                          await recoverThread(id) {
                    guard current == generation else { break }
                    do {
                        try await loadSnapshotRecovering(id)
                        state = .live
                        if issue != threadExposureIssue { issue = "" }
                    } catch {
                        if current == generation { issue = "Conversation could not refresh: " + Self.failureText(error) }
                    }
                } else if case GatewayFailure.native("THREAD_NOT_EXPOSED") = error {
                    guard current == generation else { break }
                    selectedThreadID = nil
                    snapshot = nil
                    lastSnapshotAt = nil
                    controlsIssue = ""
                    liveActivity = .ready
                    commands = []
                    do {
                        try await loadThreads()
                        guard current == generation else { break }
                        state = .live
                        issue = threadExposureIssue
                    } catch {
                        guard current == generation else { break }
                        state = .reconnecting
                        issue = error.localizedDescription
                    }
                } else if current == generation && !isCancelledRequest(error) {
                    consecutiveFailures += 1
                    if consecutiveFailures >= 2 {
                        state = .reconnecting
                        issue = error.localizedDescription
                        if consecutiveFailures == 2 { Task { [weak self] in _ = await self?.refreshZedStatus() } }
                    }
                }
            }
            do { try await Task.sleep(for: .seconds(state == .live ? (eventStreamLive ? 10 : 1) : 3)) }
            catch { break }
        }
    }

    func cancelCurrentTurn() async {
        let serverActivity = ServerActivity.shared.begin("Останавливаю ход…")
        defer { serverActivity.end() }
        guard canCancel, let client, let instanceID, let epoch,
              let threadID = selectedThreadID, let turnID = snapshot?.currentTurnID else { return }
        do {
            let result = try await client.rpc("thread.cancel", params: [
                "instance_id": instanceID, "epoch": epoch,
                "thread_id": threadID, "turn_id": turnID
            ])
            guard result["outcome"] as? String == "requested",
                  result["turn_id"] as? Int == turnID else { throw GatewayFailure.invalidResponse }
            delivery = "Stop requested for this desktop Zed turn. Completed tool effects remain."
            try await loadSnapshot(threadID)
        } catch {
            issue = error.localizedDescription
            try? await loadSnapshot(threadID)
        }
    }

    func handleApprovalNotification(_ data: [String: String], action: String, profiles: [ConnectionProfile] = []) async {
        // Foreground refresh can overlap an alert opened during connection restoration.
        for _ in 0..<80 {
            guard state == .connecting else { break }
            do { try await Task.sleep(nanoseconds: 250_000_000) } catch { return }
        }
        // Alerts that belong to no thread open as text in Summary; "restart" still restarts.
        if data["thread"]?.isEmpty != false, action != "restart_zed", let alert = FeedItem(alert: data) {
            openedAlert = alert
            return
        }
        if data["type"] == "zed_hung", let gateway = data["gateway"] {
            await handleZedNotification(gatewayID: gateway, targetID: data["target"],
                                        restart: action == "restart_zed", profiles: profiles)
            return
        }
        guard state != .connecting else { issue = "Connection is still restoring. Open the session to review current requests."; return }
        if ["push_test", "zed_update"].contains(data["type"] ?? "") { return }
        if data["type"] == "push" || data["type"] == "autopilot", let gateway = data["gateway"], let thread = data["thread"] {
            // Gateway pushes name the connection, workspace and thread; open it wherever it lives.
            _ = await openThread(gatewayID: gateway, targetID: data["target"], threadID: thread,
                                 hostID: data["host_id"], projectID: data["project_id"], profiles: profiles,
                                 destination: .summary,
                                 focus: ThreadFocus(threadID: thread, entryIndex: data["entry_index"].flatMap { Int($0) },
                                                    event: data["event"]))
            return
        }
        if state != .live { await refresh() }
        guard state == .live else { issue = "Reconnect before reviewing this notification."; return }
        guard data["gateway"] == profile?.gatewayID, data["target"] == targetID,
              data["instance"] == instanceID, data["epoch"] == epoch,
              let thread = data["thread"], threads.contains(where: { $0.id == thread }) else {
            issue = "This notification belongs to an older or different connection. Open the session to review current requests."
            notificationNeedsWorkspace = true
            return
        }
        if notificationNeedsWorkspace { clearIssue() }
        await select(thread)
        guard state == .live, issue.isEmpty, data["gateway"] == profile?.gatewayID, data["target"] == targetID,
              data["instance"] == instanceID, data["epoch"] == epoch, thread == selectedThreadID else { return }
        // Push taps open the thread on the Summary tab's stack (§6.7).
        summaryThreadID = thread
        guard action == "approve" || action == "deny" else { return }
        guard let approval = snapshot?.pendingApprovals.first(where: {
            $0.id == data["approval"] && String($0.turnID ?? -1) == data["turn"] && ($0.subagentID ?? "") == data["child"]
        }), approval.authorizationKind == "permission_grant", !approval.detailsTruncated,
        let decision = approval.decisions.first(where: {
            $0.optionID == data[action] && $0.optionKind == (action == "approve" ? "allow_once" : "reject_once")
                && $0.choiceIndex == nil && $0.selectedPatternIndices.isEmpty && $0.action == nil
        }) else {
            issue = "This approval changed or was already resolved. Review the current session."
            return
        }
        await respond(to: approval, with: decision)
    }

    /// Switches to the saved connection for `gatewayID` (and Zed target), narrows the sessions list
    /// to the thread's workspace, loads the thread in Zed if needed and opens its conversation.
    /// Used by push taps and the Summary tab.
    func openThread(gatewayID: String, targetID requestedTarget: String?, threadID: String,
                    hostID: String?, projectID: String?, profiles: [ConnectionProfile],
                    destination: ThreadDestination = .sessions, focus: ThreadFocus? = nil) async -> Bool {
        let serverActivity = ServerActivity.shared.begin("Открываю тред…", cancellable: true)
        defer { serverActivity.end() }
        openCancelled = false
        // ✕ on the banner: stay where the user is and report nothing.
        func cancelled() -> Bool {
            guard serverActivity.isCancelled else { return false }
            openCancelled = true
            return true
        }
        let target: String? = requestedTarget.flatMap { $0.isEmpty ? nil : $0 }
        let sameGateway: Bool = profile?.gatewayID.caseInsensitiveCompare(gatewayID) == .orderedSame
        if !sameGateway || (target != nil && target != targetID) || state != .live {
            let candidate: ConnectionProfile? = sameGateway ? profile
                : profiles.first(where: { $0.gatewayID.caseInsensitiveCompare(gatewayID) == .orderedSame })
            guard let candidate else {
                issue = "This thread belongs to a connection that is not saved on this iPhone."
                notificationNeedsWorkspace = true
                return false
            }
            if sameGateway && (target == nil || target == targetID) { await refresh() }
            else { await connect(candidate, target: target) }
        }
        if cancelled() { return false }
        guard state == .live else {
            if issue.isEmpty { issue = "Reconnect before opening this thread." }
            return false
        }
        if supportsWorkspaces && workspaceHosts.isEmpty { await loadWorkspaces() }
        if cancelled() { return false }
        var hostRow: WorkspaceHost? = nil
        if let hostID { hostRow = workspaceHosts.first(where: { $0.id == hostID }) }
        if hostRow == nil, let projectID {
            hostRow = workspaceHosts.first(where: { host in host.projects.contains(where: { $0.id == projectID }) })
        }
        if let hostRow {
            let project: WorkspaceProject? = projectID.flatMap { id in hostRow.projects.first(where: { $0.id == id }) }
            setWorkspaceFilter(WorkspaceFilter(hostID: hostRow.id, hostLabel: hostRow.label,
                                               projectID: project?.id, projectName: project?.name))
        } else if let filter = workspaceFilter, let thread = threads.first(where: { $0.id == threadID }),
                  !filter.matches(thread, in: workspaceHosts) {
            setWorkspaceFilter(nil)
        }
        if !threads.contains(where: { $0.id == threadID }) {
            let recovered: Bool = await recoverThread(threadID)
            if cancelled() { return false }
            guard recovered else { notificationNeedsWorkspace = true; return false }
        }
        if cancelled() { return false }
        if notificationNeedsWorkspace { clearIssue() }
        threadFocus = focus
        switch destination {
        case .sessions: notificationThreadID = threadID
        case .summary: summaryThreadID = threadID
        }
        return true
    }

    /// Connects to the thread's gateway and target if needed, narrows the Sessions list to the
    /// thread's workspace and shows it.
    func showWorkspace(of ref: ThreadRef, profiles: [ConnectionProfile]) async {
        let serverActivity = ServerActivity.shared.begin("Перехожу в воркспейс…")
        defer { serverActivity.end() }
        let sameGateway: Bool = profile?.gatewayID.caseInsensitiveCompare(ref.gatewayID) == .orderedSame
        if !sameGateway || ref.targetID != targetID || state != .live {
            let candidate: ConnectionProfile? = sameGateway ? profile
                : profiles.first(where: { $0.gatewayID.caseInsensitiveCompare(ref.gatewayID) == .orderedSame })
            guard let candidate else {
                issue = "This thread belongs to a connection that is not saved on this iPhone."
                workspaceRevealID = UUID()
                return
            }
            if sameGateway && ref.targetID == targetID { await refresh() }
            else { await connect(candidate, target: ref.targetID) }
        }
        if state == .live && supportsWorkspaces { await loadWorkspaces() }
        let host: WorkspaceHost? = workspaceHosts.first(where: { host in
            host.projects.contains(where: { project in
                project.id == ref.projectID || project.threads.contains(where: { $0.id == ref.threadID })
            })
        }) ?? workspaceHosts.first(where: { $0.id == ref.hostID })
        if let host {
            let project: WorkspaceProject? = host.projects.first(where: { $0.id == ref.projectID })
                ?? host.projects.first(where: { project in project.threads.contains(where: { $0.id == ref.threadID }) })
            setWorkspaceFilter(WorkspaceFilter(hostID: host.id, hostLabel: host.label,
                                               projectID: project?.id, projectName: project?.name))
        } else if let hostID = ref.hostID, let projectID = ref.projectID {
            // Without `workspace.list` the bridge's own ids still narrow the list.
            setWorkspaceFilter(WorkspaceFilter(hostID: hostID, hostLabel: ref.hostLabel ?? hostID,
                                               projectID: projectID, projectName: ref.workspaceLabel))
        } else {
            setWorkspaceFilter(nil)
            issue = "The workspace of this thread is unknown to desktop Zed."
        }
        workspaceRevealID = UUID()
    }

    func respond(to approval: NativeApproval, with decision: NativeApprovalDecision) async {
        let serverActivity = ServerActivity.shared.begin("Передаю решение…")
        defer { serverActivity.end() }
        guard state == .live, capabilities.contains("approval.respond"), !resolvingApprovals.contains(approval.id), let client, let instanceID, let epoch,
              let threadID = selectedThreadID, let turnID = approval.turnID,
              snapshot?.pendingApprovals.contains(where: { $0.id == approval.id }) == true else { return }
        let scope = operationScope
        resolvingApprovals.insert(approval.id)
        defer { resolvingApprovals.remove(approval.id) }
        var params: [String: Any] = [
            "instance_id": instanceID, "epoch": epoch, "thread_id": threadID,
            "turn_id": turnID, "approval_id": approval.id, "option_id": decision.optionID
        ]
        if let choiceIndex = decision.choiceIndex { params["choice_index"] = choiceIndex }
        if !decision.selectedPatternIndices.isEmpty {
            params["selected_pattern_indices"] = decision.selectedPatternIndices
        }
        if let subagentID = approval.subagentID { params["subagent_id"] = subagentID }
        do {
            let result = try await client.rpc("approval.respond", params: params)
            guard scope == operationScope else { return }
            guard result["outcome"] as? String == "resolved" else { throw GatewayFailure.invalidResponse }
            delivery = "Sent “\(decision.displayLabel)” to desktop Zed."
            try await loadSnapshot(threadID)
        } catch {
            guard scope == operationScope else { return }
            issue = error.localizedDescription
            try? await loadSnapshot(threadID)
        }
    }

    func confirmLocalCommand() async {
        guard localCommandConfirmation != nil, localCommandScope == operationScope, draft.trimmingCharacters(in: .whitespacesAndNewlines) == localCommandText else { localCommandConfirmation = nil; return }
        localCommandConfirmation = nil
        await send(localConfirmed: true)
    }

    /// `interrupting`: if Zed queues the message, "Send Now" it, which stops the running turn.
    /// Moves an over-long draft into a text file attached to the same message, then sends it.
    func sendLongTextAsFile() async {
        longTextOffer = nil
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        let data = Data(text.utf8)
        if capabilities.contains("thread.attachments") && data.count <= 256 * 1024 {
            let before = attachments.count
            addTextFile(name: MessageText.fileName, mimeType: "text/markdown", data: data)
            guard attachments.count > before else { return }
        } else if supportsUploads {
            addUpload(fileName: MessageText.fileName, mimeType: "text/markdown", data: data)
            draft = ""
            issue = "Текст загружается файлом; отправьте сообщение, когда загрузка закончится."
            return
        } else {
            issue = "Эта версия Zed не принимает файлы с телефона. Сократите текст или разбейте его на части."
            return
        }
        draft = ""
        await send()
    }

    func send(localConfirmed: Bool = false, interrupting: Bool = false, steering: Bool = false) async {
        guard canSend, let client, let profile, let instanceID, let epoch,
              let threadID = selectedThreadID else { return }
        guard !steering || canSteer else { issue = "Steer недоступен для текущего хода."; return }
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !uploads.contains(where: \.isUploading) else { issue = "Wait for the uploads to finish, or remove them."; return }
        let uploadRefs: [String] = uploads.compactMap(\.ref)
        guard !text.isEmpty || !attachments.isEmpty || !contextPaths.isEmpty || !uploadRefs.isEmpty else { return }
        if let command = commands.first(where: { "/" + $0.name == text && $0.execution == "local" }) {
            guard attachments.isEmpty, contextPaths.isEmpty, uploadRefs.isEmpty else { issue = "Run local commands without attachments."; return }
            if !localConfirmed { localCommandScope = operationScope; localCommandText = text; localCommandConfirmation = command; return }
        }
        guard MessageText.fits(text, capabilities) else { longTextOffer = MessageText.tooLongMessage(text, capabilities); return }
        guard attachments.count + contextPaths.count <= 8 else { issue = "A prompt can include at most eight attachments."; return }
        guard !attachments.contains(where: \.isImage) || supportsImages != false else { issue = "The selected model does not support images. Remove the image or select a supported model."; return }
        if !attachments.isEmpty || !contextPaths.isEmpty || !uploadRefs.isEmpty {
            let command = text.split(whereSeparator: \.isWhitespace).first.map(String.init) ?? ""
            if commands.contains(where: { "/" + $0.name == command && $0.category == "native" }) {
                issue = "Send attachments with a normal prompt; run the native slash command separately."; return
            }
        }
        let attachmentNames = attachments.map(\.name) + contextPaths.sorted().map { ($0 as NSString).lastPathComponent }
            + uploads.filter { $0.ref != nil }.map(\.name)
        let sentText = MessageText.text(text, attachmentNames: attachmentNames, capabilities)
        pending = PendingSend(id: UUID().uuidString, instanceID: instanceID,
                              epoch: epoch, threadID: threadID, text: sentText, contextPaths: Array(contextPaths), attachments: attachments)
        pending?.localConfirmed = localConfirmed ? true : nil
        pending?.uploadRefs = uploadRefs
        pending?.steerTurnID = steering ? snapshot?.currentTurnID : nil
        persistPending(for: profile)
        delivery = "Sending to native Zed…"
        await retryPending(interrupting: interrupting)
    }

    func retryPending(interrupting: Bool = false) async {
        let serverActivity = ServerActivity.shared.begin("Отправляю сообщение…")
        defer { serverActivity.end() }
        guard state == .live, let client, let pending, pending.text != nil, pending.threadID == selectedThreadID,
              pending.instanceID == instanceID, pending.epoch == epoch else { return }
        let scope = operationScope
        do {
            let result = try await client.rpc("thread.send", params: pending.submissionParams, requestID: pending.id)
            guard scope == operationScope, self.pending?.id == pending.id else { return }
            if let note = AutopilotInterception.message(in: result) {
                // `/auto …` was handled by the gateway and never reached the agent: no receipt to
                // wait for, no pending bubble, the draft is done.
                if draft.trimmingCharacters(in: .whitespacesAndNewlines) == pending.text { draft = "" }
                settlePending()
                delivery = ""
                showAutopilotNote(note)
                return
            }
            let outcome = result["outcome"] as? String ?? "received"
            if pending.steerTurnID != nil {
                if outcome == "pending" || outcome == "unknown" {
                    delivery = "Steer отправлен, ожидается подтверждение агента."
                    return
                }
                await reconcilePending()
                return
            }
            if draft.trimmingCharacters(in: .whitespacesAndNewlines) == pending.text { draft = "" }
            contextPaths.subtract(pending.contextPaths)
            let sentImages = Set(pending.attachments.map(\.id))
            attachments.removeAll { sentImages.contains($0.id) }
            let sentRefs = Set(pending.uploadRefs)
            uploads.removeAll { upload in upload.ref.map { sentRefs.contains($0) } ?? false }
            settlePending()
            delivery = outcome == "queued"
                ? "Queued in desktop Zed. Native execution is being observed."
                : "Received by desktop Zed. Watching the native conversation for progress."
            if outcome == "local_completed" || outcome == "desktop_review_required" {
                delivery = outcome == "desktop_review_required" ? "Complete the feedback form in desktop Zed." : "Desktop action completed."
                if pending.text == "/remote-control" { localExposureStopped = true; selectedThreadID = nil; try await loadThreads(); return }
            }
            if outcome == "queued" {
                if interrupting, let entryID = result["queue_entry_id"] as? Int {
                    let entry = NativeQueueEntry(id: -1, preview: "", steer: false, entryID: entryID)
                    await sendQueuedNow(entry)
                    guard scope == operationScope else { return }
                } else {
                    showAutopilotNote("Агент занят: сообщение добавлено в очередь Zed.")
                }
            }
            try await loadSnapshot(pending.threadID)
        } catch {
            guard scope == operationScope, self.pending?.id == pending.id else { return }
            if let refusal = MessageText.refusal(error) {
                // Zed checked the message and refused it: nothing was delivered, and the same
                // request would be refused again. The draft and attachments stay for editing.
                settlePending()
                delivery = ""
                issue = refusal
                return
            }
            delivery = "Delivery unknown: \(error.localizedDescription) No new request ID was sent."
        }
    }

    func reconcilePending() async {
        guard let client, let pending else { return }
        guard pending.instanceID == instanceID, pending.epoch == epoch else {
            delivery = "Zed restarted. Delivery remains unknown; inspect the desktop thread."
            return
        }
        let scope = operationScope
        do {
            let result = try await client.rpc("request.status", params: [
                "instance_id": pending.instanceID, "epoch": pending.epoch,
                "original_request_id": pending.id
            ])
            guard scope == operationScope, self.pending?.id == pending.id else { return }
            if result["known"] as? Bool == true {
                if pending.steerTurnID != nil {
                    let outcome = result["outcome"] as? String ?? "unknown"
                    if outcome == "steered" {
                        if draft.trimmingCharacters(in: .whitespacesAndNewlines) == pending.text { draft = "" }
                        contextPaths.subtract(pending.contextPaths)
                        let sentImages = Set(pending.attachments.map(\.id))
                        attachments.removeAll { sentImages.contains($0.id) }
                        let sentRefs = Set(pending.uploadRefs)
                        uploads.removeAll { upload in upload.ref.map { sentRefs.contains($0) } ?? false }
                        settlePending()
                        delivery = "Сообщение передано в текущий ход агента."
                    } else if outcome == "not_sent" {
                        settlePending()
                        delivery = pending.text == nil ? "Ход завершился до steer. Сообщение не было отправлено." : "Ход завершился до steer. Сообщение осталось в черновике."
                    } else {
                        delivery = outcome == "pending" ? "Steer отправлен, ожидается подтверждение агента." : "Доставка steer не подтверждена. Проверьте разговор в Zed."
                    }
                    return
                }
                delivery = "Zed knows this request (\(result["outcome"] as? String ?? "unknown")); native acceptance remains provisional."
            } else {
                delivery = "Request status is unknown. It was not resent."
            }
        } catch {
            guard scope == operationScope, self.pending?.id == pending.id else { return }
            delivery = "Request status unavailable: \(error.localizedDescription)"
        }
    }

    func clearPending() {
        pending = nil
        if let profile { UserDefaults.standard.removeObject(forKey: pendingKey(profile)) }
        delivery = "Uncertain delivery cleared locally. Check desktop Zed before sending similar text."
    }

    func insertCommand(_ command: NativeCommand) {
        draft = "/\(command.name)\(command.requiresArgument ? " " : "")"
    }

    func prepareSubagentTask() {
        draft = "Use the native spawn_agent tool to delegate the following task to a child Zed Agent. Keep the child scoped to this project and return its result in this conversation:\n\nTask: "
    }

    private func settlePending() {
        pending = nil
        if let profile { UserDefaults.standard.removeObject(forKey: pendingKey(profile)) }
    }

    private static func jsonText(_ value: Any?) -> String? {
        guard let value, !(value is NSNull) else { return nil }
        if let value = value as? String { return value }
        guard JSONSerialization.isValidJSONObject(value),
              let data = try? JSONSerialization.data(withJSONObject: value, options: [.prettyPrinted, .sortedKeys]) else {
            return String(describing: value)
        }
        return String(data: data, encoding: .utf8)
    }

    private func targetKey(_ profile: ConnectionProfile) -> String { "zedlink.target.\(profile.id)" }
    private func workspaceFilterKey(_ profile: ConnectionProfile) -> String { "zedlink.workspaceFilter.\(profile.id)" }

    private func selectedThreadKey(_ profile: ConnectionProfile, targetID: String) -> String {
        "zedlink.selected.\(profile.gatewayID.lowercased()).\(targetID)"
    }

    private func scheduleCacheSave() {
        guard cacheTask == nil else { return }
        cacheTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard let self, !Task.isCancelled else { return }
            await self.persistConversation()
            self.cacheTask = nil
        }
    }

    func persistConversation() async {
        guard let profile, let targetID, let snapshot,
              let cached = CachedConversation(gatewayID: profile.gatewayID, targetID: targetID, snapshot: snapshot) else { return }
        let scope = operationScope
        await ConversationCache.shared.save(cached)
        let saved = await ConversationCache.shared.list(gatewayID: profile.gatewayID, targetID: targetID)
        guard scope == operationScope else { return }
        cachedConversations = saved
    }

    private func pendingKey(_ profile: ConnectionProfile) -> String {
        "zedlink.pending.\(profile.id).\(targetID ?? "default")"
    }

    private func draftKey(profileID: UUID, targetID: String?, threadID: String) -> String {
        "zedlink.draft.\(profileID.uuidString).\(targetID ?? "default").\(threadID)"
    }

    private func persistPending(for profile: ConnectionProfile) {
        if let pending, let data = try? JSONEncoder().encode(pending) {
            UserDefaults.standard.set(data, forKey: pendingKey(profile))
        }
    }

    private func restorePending(for profile: ConnectionProfile) {
        if let data = UserDefaults.standard.data(forKey: pendingKey(profile)) {
            pending = try? JSONDecoder().decode(PendingSend.self, from: data)
            if pending != nil { delivery = "Previous send has uncertain delivery. Check its status before another send." }
        }
    }
}

// MARK: Wave 3: autopilot notes, the active gateway address, closed projects

/// Which tab's navigation stack a programmatically opened thread is pushed on (§6.7).
enum ThreadDestination {
    case sessions
    case summary
}

extension SessionManager {
    /// "Открыть в Zed" after `PROJECT_NOT_OPEN`: opens the selected thread's workspace the way
    /// Zed's sidebar does (`workspace.open`), then reloads the file listing.
    @discardableResult
    func openSelectedThreadProject() async -> Bool {
        let serverActivity = ServerActivity.shared.begin("Открываю проект в Zed…")
        defer { serverActivity.end() }
        guard let threadID = selectedThreadID, let thread = threads.first(where: { $0.id == threadID }) else { return false }
        if supportsWorkspaces && workspaceHosts.isEmpty { await loadWorkspaces() }
        guard let location = workspaceLocation(for: thread) else {
            issue = "Не удалось определить проект этого треда. Откройте его в Zed на компьютере."
            return false
        }
        guard capabilities.contains("workspace.open") else {
            issue = "Откройте \(location.project.name) в Zed на компьютере."
            return false
        }
        guard await openWorkspace(host: location.host, paths: location.project.paths, name: location.project.name) else {
            if workspaceIssue.isEmpty { issue = "Zed не смог открыть \(location.project.name)." }
            return false
        }
        projectNotOpen = false
        await loadProjectContext(page: .files)
        return true
    }

    func showAutopilotNote(_ message: String) {
        autopilotNote = message
        autopilotNoteTask?.cancel()
        autopilotNoteTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(8))
            guard !Task.isCancelled, let self, self.autopilotNote == message else { return }
            self.autopilotNote = nil
        }
    }

    func dismissAutopilotNote() {
        autopilotNoteTask?.cancel(); autopilotNoteTask = nil
        autopilotNote = nil
    }

    /// The configured address (main or mesh) requests of the current connection go to.
    var activeEndpoint: String? {
        _ = routeRevision
        guard let profile else { return nil }
        return EndpointSelection.shared.active(for: profile)
    }

    /// "через локалку" / "через mesh" for the current connection.
    var activeRouteLabel: String? {
        guard let profile, let endpoint = activeEndpoint else { return nil }
        return profile.routeLabel(for: endpoint)
    }

    func endpointSelectionChanged() { routeRevision &+= 1 }
}

// MARK: Zed control (gateway-level `zed.status` / `zed.start` / `zed.restart`)

extension SessionManager {
    private var zedScope: String { [profile?.gatewayID.lowercased() ?? "", targetID ?? ""].joined(separator: "\n") }
    /// State for the current gateway + target; another scope's state reads as empty.
    private var zed: ZedControlState { zedState.scope == zedScope ? zedState : ZedControlState(scope: zedScope) }
    private func updateZed(_ change: (inout ZedControlState) -> Void) {
        var next = zed
        change(&next)
        zedState = next
    }

    var zedStatus: ZedControlStatus? { zed.status }
    var zedIssue: String { zed.issue }
    var zedOperation: ZedOperation { zed.operation }
    /// The gateway runs this Zed as a unit and can start or restart it.
    var canControlZed: Bool { !demoPreview && zed.status?.control == true }
    /// Known Zed state; a gateway without `zed.*` hides the whole control.
    var showsZedControl: Bool { !demoPreview && !zed.unsupported && (zed.status != nil || zed.operation != .idle) }
    var zedHealth: ZedHealth {
        let current: ZedControlState = zed
        if current.operation == .restarting || current.status?.restarting == true { return .restarting }
        if current.operation == .starting { return .starting }
        if state == .live { return .running }
        switch current.status?.bridge ?? "" {
        case "up": return .running
        case "hung": return .hung
        case "down": return .down
        default: return .unknown
        }
    }
    func clearZedIssue() { updateZed { $0.issue = "" } }

    private func zedClient() async -> GatewayClient? {
        guard !demoPreview, let profile else { return nil }
        if let client, client.targetID == targetID { return client }
        guard let token = await CredentialVault.shared.read(profile),
              profile.id == self.profile?.id else { return nil }
        return GatewayClient(profile: profile, token: token, targetID: targetID)
    }

    /// `zed.status`. A gateway without Zed control (HTTP 403 `UNSUPPORTED_CAPABILITY`) is
    /// remembered for this gateway + target; an unreachable gateway leaves Zed's state unknown.
    @discardableResult
    func refreshZedStatus() async -> ZedControlStatus? {
        guard !zed.unsupported, let client = await zedClient() else { return nil }
        let scope = zedScope
        do {
            let result = try await client.rpc("zed.status")
            guard scope == zedScope else { return nil }
            guard let status = ZedControlStatus(result) else { throw GatewayFailure.invalidResponse }
            updateZed { $0.status = status }
            return status
        } catch GatewayFailure.native("UNSUPPORTED_CAPABILITY") {
            if scope == zedScope { updateZed { $0.unsupported = true; $0.status = nil } }
        } catch {
            if scope == zedScope && !isCancelledRequest(error) { updateZed { $0.status = nil } }
        }
        return nil
    }

    /// Polls `zed.status` while the connection is not Live, so a closed or hung Zed is shown
    /// as such, and reconnects when Zed comes back on its own.
    private func ensureZedMonitor() {
        guard zedMonitorTask == nil else { return }
        zedMonitorTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(5))
                guard let self else { return }
                await self.zedMonitorTick()
            }
        }
    }

    private func zedMonitorTick() async {
        guard foregroundActive, profile != nil, !demoPreview, !zed.unsupported, zedRecoveryTask == nil,
              !zedStatusRefreshing, state != .live, state != .connecting else { return }
        let before: String? = zed.status?.bridge
        zedStatusRefreshing = true
        let status = await refreshZedStatus()
        zedStatusRefreshing = false
        if let status, status.bridge == "up", let before, before != "up", state == .offline {
            await refresh()
        }
    }

    func startZed() async {
        let serverActivity = ServerActivity.shared.begin("Запускаю Zed…")
        defer { serverActivity.end() }
        guard canControlZed, zed.operation == .idle else { return }
        let scope = zedScope
        updateZed { $0.issue = ""; $0.operation = .starting }
        guard let client = await zedClient(), scope == zedScope else {
            if scope == zedScope { updateZed { $0.operation = .idle; $0.issue = "Нет соединения с gateway." } }
            return
        }
        do {
            let result = try await client.rpc("zed.start")
            guard scope == zedScope else { return }
            guard result["started"] as? Bool == true || result["already_running"] as? Bool == true else {
                throw GatewayFailure.invalidResponse
            }
            awaitZedReady(previousEpoch: nil, operation: .starting, scope: scope)
        } catch {
            guard scope == zedScope else { return }
            updateZed { $0.operation = .idle; $0.issue = ZedControlText.failure(error) }
            _ = await refreshZedStatus()
        }
    }

    /// `zed.update {"now": true}`: the gateway installs the staged release as soon as every
    /// thread has stopped, skipping its settle time. It never interrupts a running turn.
    func updateZedNow() async {
        let serverActivity = ServerActivity.shared.begin("Обновляю Zed…")
        defer { serverActivity.end() }
        guard canControlZed, let client = await zedClient() else { return }
        let scope = zedScope
        do {
            _ = try await client.rpc("zed.update", params: ["now": true])
        } catch {
            if scope == zedScope { updateZed { $0.issue = ZedControlText.failure(error) } }
        }
        _ = await refreshZedStatus()
    }

    /// Opens the restart confirmation; its button calls `restartZed(force:)`.
    func requestZedRestart() {
        guard canControlZed, zed.operation == .idle else { return }
        zedRestartPrompt = ZedRestartPrompt(generating: nil)
    }

    /// `zed.restart`. `TURNS_RUNNING` reopens the confirmation with the running-agent count;
    /// after `accepted` the app waits for a fresh bridge, then resumes the session.
    func restartZed(force: Bool) async {
        let serverActivity = ServerActivity.shared.begin("Перезапускаю Zed…")
        defer { serverActivity.end() }
        guard zed.operation == .idle else { return }
        let scope = zedScope
        let previousEpoch: String? = zed.status?.epoch ?? epoch
        updateZed { $0.issue = ""; $0.operation = .restarting }
        guard let client = await zedClient(), scope == zedScope else {
            if scope == zedScope { updateZed { $0.operation = .idle; $0.issue = "Нет соединения с gateway." } }
            return
        }
        do {
            let result = try await client.rpc("zed.restart", params: force ? ["force": true] : [:])
            guard scope == zedScope else { return }
            guard result["accepted"] as? Bool == true else { throw GatewayFailure.invalidResponse }
            awaitZedReady(previousEpoch: previousEpoch, operation: .restarting, scope: scope)
        } catch GatewayFailure.turnsRunning(let count) {
            guard scope == zedScope else { return }
            updateZed { $0.operation = .idle }
            zedRestartPrompt = ZedRestartPrompt(generating: max(count, 1))
        } catch {
            guard scope == zedScope else { return }
            // A lost reply (or BUSY) can still mean a restart is running; the gateway reports it.
            if let status = await refreshZedStatus(), status.restarting, scope == zedScope {
                awaitZedReady(previousEpoch: previousEpoch, operation: .restarting, scope: scope)
                return
            }
            guard scope == zedScope else { return }
            updateZed { $0.operation = .idle; $0.issue = ZedControlText.failure(error) }
        }
    }

    /// Polls `zed.status` until `restarting == false` and the bridge is up with a new epoch
    /// (any epoch after a start), for up to 90 seconds.
    private func awaitZedReady(previousEpoch: String?, operation: ZedOperation, scope: String) {
        updateZed { $0.operation = operation }
        zedRecoveryTask?.cancel()
        zedRecoveryTask = Task { [weak self] in
            let deadline = Date().addingTimeInterval(90)
            var sawRestarting = false
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(2))
                guard let self, !Task.isCancelled else { return }
                guard scope == self.zedScope else { self.zedRecoveryTask = nil; return }
                if let status = await self.refreshZedStatus(), scope == self.zedScope {
                    if status.restarting {
                        sawRestarting = true
                    } else if status.bridge == "up",
                              operation == .starting || previousEpoch == nil || status.epoch != previousEpoch {
                        await self.finishZedRecovery(scope: scope, failure: nil)
                        return
                    } else if operation == .restarting && sawRestarting {
                        await self.finishZedRecovery(scope: scope, failure: "Zed не перезапустился. Проверьте Zed на компьютере.")
                        return
                    }
                }
                if Date() >= deadline {
                    await self.finishZedRecovery(scope: scope, failure: operation == .starting
                        ? "Zed не запустился за 90 секунд." : "Zed не перезапустился за 90 секунд.")
                    return
                }
            }
        }
    }

    private func finishZedRecovery(scope: String, failure: String?) async {
        zedRecoveryTask = nil
        guard scope == zedScope else { return }
        updateZed { $0.operation = .idle; $0.issue = failure ?? "" }
        guard failure == nil, let profile else { return }
        // The normal resume: session.resume with the new epoch, then the THREAD_NOT_LOADED →
        // thread.open recovery reopens the current thread.
        await connect(profile, target: targetID)
    }

    /// A `zed_hung` alert: switch to its connection and target, then restart Zed (the alert's
    /// action, with the in-app TURNS_RUNNING confirmation) or show Zed's status (a plain tap).
    func handleZedNotification(gatewayID: String, targetID requestedTarget: String?, restart: Bool,
                               profiles: [ConnectionProfile]) async {
        let target: String? = requestedTarget.flatMap { $0.isEmpty ? nil : $0 }
        let sameGateway: Bool = profile?.gatewayID.caseInsensitiveCompare(gatewayID) == .orderedSame
        if !sameGateway || (target != nil && target != targetID) {
            let candidate: ConnectionProfile? = sameGateway ? profile
                : profiles.first(where: { $0.gatewayID.caseInsensitiveCompare(gatewayID) == .orderedSame })
            guard let candidate else {
                issue = "This alert belongs to a connection that is not saved on this iPhone."
                notificationNeedsWorkspace = true
                return
            }
            await connect(candidate, target: target)
        }
        let status = await refreshZedStatus()
        guard restart else { showZedControl = true; return }
        guard status?.control == true else {
            showZedControl = true
            if status == nil { issue = "Zed control is unavailable on this gateway or the gateway is unreachable." }
            return
        }
        await restartZed(force: false)
    }
}
