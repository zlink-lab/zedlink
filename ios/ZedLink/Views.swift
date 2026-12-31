import AVFoundation
import SwiftUI
import CoreText
import UIKit
import VisionKit
import PhotosUI
import UniformTypeIdentifiers
import Combine

struct SessionsView: View {
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var library: SessionLibrary
    @EnvironmentObject private var profiles: ProfileStore
    @ObservedObject private var inbox = SharedInboxProcessor.shared
    @State private var search = ""
    @State private var filter = "All"
    @State private var showingNewSession = false
    @State private var showingWorkspaces = false
    @State private var workspaceThreadID: String?
    @State private var createdThreadID: String?
    @State private var historyLimit = 30
    @State private var infoThread: ThreadRef?
    @AppStorage(ThreadGrouping.key) private var grouping = ThreadGrouping.time
    @State private var accordion = ProjectAccordion()
    @Binding var navigationPath: [String]
    private func key(_ thread: NativeThread) -> String { key(thread.id) }
    private func key(_ threadID: String) -> String {
        SessionLibrary.key(profile: session.profile?.gatewayID ?? "", target: session.targetID ?? "", thread: threadID)
    }
    /// Exposed and saved threads in the selected workspace that match the search (any tab).
    private var baseThreads: [NativeThread] {
        session.visibleThreads.filter { thread in
            session.matchesWorkspaceFilter(thread) &&
                (search.isEmpty || thread.searchText.localizedCaseInsensitiveContains(search))
        }
    }
    var body: some View {
        NavigationStack(path: $navigationPath) {
            sessionsList
                .sheet(item: $infoThread) { ThreadInfoSheet(ref: $0) }
                .onChange(of: session.workspaceRevealID) { _, _ in filter = "All"; search = "" }
                .sheet(isPresented: $showingWorkspaces, onDismiss: { openWorkspaceThread() }) {
                    WorkspacesView(openedThreadID: $workspaceThreadID)
                }
        }
    }

    private func openWorkspaceThread() {
        guard let thread = workspaceThreadID else { return }
        workspaceThreadID = nil
        dismissZedLinkKeyboard()
        navigationPath = [thread]
    }

    private func openCreatedThread() {
        guard let thread = createdThreadID else { return }
        createdThreadID = nil
        dismissZedLinkKeyboard()
        navigationPath = [thread]
    }

    private var sessionsList: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    connectionHeader
                    sessionNotices
                    filterBar
                    Hairline()
                    ThreadGroupingPicker(grouping: $grouping).padding(.horizontal, 16).padding(.vertical, 8)
                    emptyState
                    threadList
                }.padding(.bottom, 16)
            }
            // The projects above an expanded one collapse; keep the expanded header in view.
            .onChange(of: accordion) { _, accordion in
                if let open = accordion.open { proxy.scrollTo("header/" + open, anchor: .top) }
            }
        }.background(ZLTheme.background).scrollDismissesKeyboard(.interactively)
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search sessions, agents and history")
            .onSubmit(of: .search) { dismissZedLinkKeyboard() }
            .onChange(of: search) { _, _ in historyLimit = 30 }
            .onChange(of: session.workspaceFilter) { _, _ in historyLimit = 30 }
            .toolbar(.visible, for: .navigationBar).navigationTitle("Sessions").navigationBarTitleDisplayMode(.inline)
            .toolbar { sessionsToolbar }
            .sheet(isPresented: $showingNewSession, onDismiss: { openCreatedThread() }) {
                NewSessionView(workspace: session.filteredWorkspaceLocation) { createdThreadID = $0 }
            }
            .navigationDestination(for: String.self) { ConversationView(threadID: $0) }
            .onChange(of: session.threads, initial: true) { _, threads in
                library.observe(threads, profile: session.profile?.gatewayID ?? "", target: session.targetID ?? "", selected: session.selectedThreadID)
            }
            .onChange(of: session.notificationThreadID, initial: true) { _, thread in
                if let thread { dismissZedLinkKeyboard(); navigationPath = [thread]; session.notificationThreadID = nil }
            }
            .task(id: session.supportsWorkspaces && session.state == .live) {
                // The header breadcrumb and the thread list both read workspace.list.
                while !Task.isCancelled && session.supportsWorkspaces && session.state == .live {
                    await session.loadWorkspaces()
                    try? await Task.sleep(for: .seconds(30))
                }
            }
            .refreshable { await session.refresh(); await session.loadWorkspaces() }
    }

    // Split out of `body` because Swift 6.1 cannot type-check the combined expression in time.
    private var hasSavedOnlySessions: Bool {
        session.visibleThreads.contains(where: { thread in !session.threads.contains(where: { $0.id == thread.id }) })
    }

    private var savedSessionsText: String {
        session.state == .connecting ? "Saved sessions · reconciling with desktop Zed" : "Saved sessions · reconnect to update"
    }

    @ViewBuilder private var sessionNotices: some View {
        if session.demoPreview { Text("DEMO PREVIEW · Sample sessions, no live connection").font(.caption).foregroundStyle(ZLTheme.warning).padding(.horizontal, 16).padding(.vertical, 8) }
        ZedControlBanner()
        if !session.issue.isEmpty { SessionIssueBanner() }
        if !inbox.message.isEmpty {
            Button { inbox.dismissMessage() } label: {
                Label(inbox.message, systemImage: "square.and.arrow.down").font(.caption).foregroundStyle(ZLTheme.muted)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }.buttonStyle(.plain).padding(.horizontal, 16).padding(.vertical, 8)
                .accessibilityHint("Dismisses this message")
        }
        if let progress = session.workspaceProgress {
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Text(progress).font(.caption).foregroundStyle(ZLTheme.muted)
            }.padding(.horizontal, 16).padding(.vertical, 8)
        } else if !session.workspaceIssue.isEmpty {
            Text(session.workspaceIssue).font(.caption).foregroundStyle(ZLTheme.warning)
                .padding(.horizontal, 16).padding(.vertical, 8)
        }
        // Live, saved copies are threads Zed has not loaded; opening one loads it (thread.open).
        if hasSavedOnlySessions && session.state != .live {
            Text(savedSessionsText)
                .font(.caption).foregroundStyle(ZLTheme.warning).padding(.horizontal, 16).padding(.vertical, 8)
        }
    }

    private var filterLabels: [String] { ["All", "Needs attention", "Running", "Pinned", "Archive"] }

    // MARK: Thread list

    /// Every thread of the selected workspace under the selected tab (exposed, saved and
    /// history-only alike) in one list, latest message first.
    private var rows: [SessionRowItem] {
        let base: [NativeThread] = baseThreads
        let byID: [String: NativeThread] = Dictionary(base.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        var seen: Set<String> = []
        var rows: [SessionRowItem] = []
        if session.supportsWorkspaces {
            for item in RecentHistoryThread.recent(in: session.filteredWorkspaceHosts) where !seen.contains(item.id) {
                let thread: NativeThread? = byID[item.id]
                guard thread != nil || search.isEmpty || item.searchText.localizedCaseInsensitiveContains(search) else { continue }
                seen.insert(item.id)
                rows.append(SessionRowItem(id: item.id, date: item.thread.activityAt, thread: thread, history: item))
            }
        }
        for thread in base where !seen.contains(thread.id) {
            seen.insert(thread.id)
            // A thread hidden from the narrowed history by the workspace filter keeps its date.
            let date: Date? = session.historyThread(thread.id)?.thread.activityAt ?? session.cachedConversation(thread.id)?.lastMessageAt
            rows.append(SessionRowItem(id: thread.id, date: date, thread: thread, history: nil))
        }
        return rows.filter { matchesTab($0) }
            .sorted { ThreadOrder.precedes($0.date, $0.id, $1.date, $1.id) }
    }

    /// Archived threads show only under "Archive", the rest under every other tab.
    private func matchesTab(_ row: SessionRowItem) -> Bool {
        let archived: Bool = library.archived.contains(key(row.id))
        if filter == "Archive" || archived { return filter == "Archive" && archived }
        if filter == "All" { return true }
        guard let thread = row.thread else { return false }
        if filter == "Pinned" { return library.pins.contains(key(thread)) }
        let activity = SessionActivity(thread)
        return filter == "Needs attention" ? activity.attention : activity.running
    }

    @ViewBuilder private var threadList: some View {
        let rows: [SessionRowItem] = self.rows
        // A search looks into collapsed projects too.
        let searching: Bool = !search.isEmpty
        let accordion: ProjectAccordion = accordion
        let items: [ThreadListItem<SessionRowItem>] = ThreadListItem.list(
            rows, grouping: grouping, expanded: { accordion.expanded($0, searching: searching) },
            limit: historyLimit) { projectKey($0) }
        ForEach(items) { item in
            switch item {
            case .header(let project, let count, let expanded):
                ProjectGroupHeader(project: project, count: count, expanded: expanded,
                                   toggle: { withAnimation(.easeInOut(duration: 0.16)) { self.accordion.toggle(project.id) } },
                                   newChat: newChat(in: project, rows: rows))
                    .padding(.horizontal, 16).background(ZLTheme.surface)
            case .thread(let row, _):
                historyRow(row)
            }
        }
        if grouping == .time && rows.count > historyLimit {
            // Pages in as the list scrolls; the button states what is still below.
            Button("Show more · \(rows.count - historyLimit) remaining") { historyLimit += 30 }
                .font(.footnote).padding(.horizontal, 16).frame(minHeight: 44)
                .onAppear { historyLimit += 30 }
                .accessibilityIdentifier("history-show-more")
        }
    }

    /// A new chat in the project of its latest thread, with that thread's agent.
    private func newChat(in project: ProjectKey, rows: [SessionRowItem]) -> (() -> Void)? {
        guard session.capabilities.contains("thread.create"),
              let latest = rows.first(where: { projectKey($0).id == project.id }),
              let ref = latest.history.flatMap({ historyRef($0) }) ?? session.threadRef(latest.id) else { return nil }
        return {
            dismissZedLinkKeyboard()
            Task { await session.createThread(nextTo: ref, profiles: profiles.profiles) }
        }
    }

    private func projectKey(_ row: SessionRowItem) -> ProjectKey {
        if let item = row.history {
            return ProjectKey(host: item.hostLabel.isEmpty ? item.host : item.hostLabel, project: item.project)
        }
        let spot: (host: String?, workspace: String?) = row.thread.map { place($0) } ?? (nil, nil)
        return ProjectKey(host: spot.host, project: spot.workspace)
    }

    @ViewBuilder private func historyRow(_ row: SessionRowItem) -> some View {
        if let thread = row.thread {
            HStack(spacing: 0) {
                sessionLink(thread, lastMessageAt: row.date)
                pinButton(thread)
            }
        } else if let item = row.history {
            Button { openHistory(item.thread) } label: {
                HistoryThreadRow(item: item, agent: session.agentDisplayName(item.thread.agent))
            }.buttonStyle(.plain).disabled(session.workspaceProgress != nil || session.recoveringThreadID != nil)
                .accessibilityIdentifier("recent-thread-" + item.id)
                .threadActions(historyRef(item), info: $infoThread)
        }
        Hairline().padding(.leading, 16)
    }

    private func openHistory(_ thread: WorkspaceHistoryThread) {
        dismissZedLinkKeyboard()
        session.clearWorkspaceIssue()
        Task {
            guard let id = await session.openHistoryThread(thread) else { return }
            navigationPath = [id]
        }
    }

    private var filterBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 16) {
                ForEach(filterLabels, id: \.self) { label in
                    filterButton(label)
                }
            }.padding(.horizontal, 16)
        }
    }

    private func filterButton(_ label: String) -> some View {
        let selected: Bool = filter == label
        return Button { filter = label; historyLimit = 30; dismissZedLinkKeyboard() } label: {
            Text(label).font(.subheadline).foregroundStyle(selected ? ZLTheme.ink : ZLTheme.muted)
                .frame(minHeight: 44).overlay(alignment: .bottom) { if selected { Rectangle().fill(ZLTheme.ink).frame(height: 2) } }
        }.buttonStyle(.plain).accessibilityIdentifier("session-filter-" + label)
    }

    private func isLive(_ thread: NativeThread) -> Bool {
        session.state == .live && session.threads.contains(where: { $0.id == thread.id })
    }

    private func place(_ thread: NativeThread) -> (host: String?, workspace: String?) {
        let location: WorkspaceLocation? = session.workspaceLocation(for: thread)
        let history: RecentHistoryThread? = (thread.hostLabel == nil || thread.workspaceLabel == nil) ? session.historyThread(thread.id) : nil
        let host: String? = thread.hostLabel ?? location?.host.label ?? history?.hostLabel
        let workspace: String? = thread.workspaceLabel ?? location?.project.name ?? history?.project ?? thread.project
        return (host, workspace)
    }

    private func sessionLink(_ thread: NativeThread, lastMessageAt: Date?) -> some View {
        let spot: (host: String?, workspace: String?) = place(thread)
        return NavigationLink(value: thread.id) {
            SessionRow(thread: thread, live: isLive(thread), updated: library.updated.contains(key(thread)),
                       host: spot.host, workspace: spot.workspace, lastMessageAt: lastMessageAt)
        }.buttonStyle(.plain).accessibilityIdentifier("thread-" + thread.id)
            .allowsHitTesting(!session.demoPreview)
            .simultaneousGesture(TapGesture().onEnded { dismissZedLinkKeyboard(); library.opened(key(thread)) })
            .threadActions(session.threadRef(thread.id), info: $infoThread)
    }

    private func historyRef(_ item: RecentHistoryThread) -> ThreadRef? {
        guard let profile = session.profile, let targetID = session.targetID else { return nil }
        return ThreadRef(gatewayID: profile.gatewayID, targetID: targetID, threadID: item.id,
                         title: item.thread.title ?? "Untitled thread", connectionName: profile.name,
                         hostID: item.hostID, hostLabel: item.hostLabel, projectID: item.projectID,
                         workspaceLabel: item.project, agent: session.agentDisplayName(item.thread.agent),
                         updated: item.thread.activityAt)
    }

    private var emptyTitle: String {
        if session.profile == nil { return "Choose a connection" }
        if let filter = session.workspaceFilter, search.isEmpty {
            return "No sessions in " + (filter.projectName ?? filter.hostLabel)
        }
        if !session.visibleThreads.isEmpty { return "No matching sessions" }
        return session.state == .live ? "No exposed sessions" : "Sessions unavailable"
    }

    private var emptyDetail: String {
        if session.profile == nil { return "Pair a private gateway in Settings › Connections." }
        if session.workspaceFilter != nil && search.isEmpty {
            return "Create a session with +, or choose All workspaces in the header."
        }
        if !session.visibleThreads.isEmpty { return "Try another search or filter." }
        return session.state == .live
            ? "Expose a conversation with /remote-control in desktop Zed, or create a session using +."
            : "Reconnect to refresh your sessions."
    }

    @ViewBuilder private var emptyState: some View {
        if rows.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
                Text(emptyTitle).font(.headline)
                Text(emptyDetail).font(.subheadline).foregroundStyle(ZLTheme.muted)
                if session.profile == nil {
                    Button("Open Connections") { session.showConnections = true }
                        .buttonStyle(ZLPrimaryButtonStyle())
                } else if session.state != .live {
                    Button("Reconnect") { Task { await session.refresh() } }
                        .buttonStyle(.bordered).disabled(session.state == .connecting || session.state == .reconnecting)
                } else if session.visibleThreads.isEmpty && session.capabilities.contains("thread.create") {
                    Button("Create Agent session") { showingNewSession = true }
                        .buttonStyle(.bordered)
                } else if session.workspaceFilter != nil {
                    Button("Show all workspaces") { session.setWorkspaceFilter(nil) }
                        .buttonStyle(.bordered)
                }
            }.padding(20)
        }
    }

    private func pinButton(_ thread: NativeThread) -> some View {
        let pinned: Bool = library.pins.contains(key(thread))
        return Button { library.toggle(key(thread)) } label: {
            Image(systemName: pinned ? "pin.fill" : "pin")
                .foregroundStyle(pinned ? ZLTheme.focus : ZLTheme.muted).frame(width: 44, height: 44)
        }.accessibilityLabel(pinned ? "Unpin session" : "Pin session").accessibilityIdentifier("pin-" + thread.id)
    }

    @ToolbarContentBuilder private var sessionsToolbar: some ToolbarContent {
        ToolbarItem(placement: .topBarLeading) {
            connectionPicker
        }
        ToolbarItem(placement: .topBarTrailing) {
            Button { showingNewSession = true } label: { Image(systemName: "plus") }
                .disabled(session.state != .live || !session.capabilities.contains("thread.create")).accessibilityLabel("Create Agent session")
                .accessibilityIdentifier("new-agent-session")
        }
        ToolbarItem(placement: .topBarTrailing) {
            Button { Task { await session.refresh() } } label: { Image(systemName: "arrow.clockwise") }
                .disabled(session.profile == nil).accessibilityLabel("Refresh sessions").accessibilityIdentifier("reconnect")
        }
    }

    /// Top-left: switch between saved connections; also opens projects/history and connection management.
    private var connectionPicker: some View {
        Menu {
            Section("Connections") {
                ForEach(profiles.profiles) { profile in
                    Button { switchConnection(profile) } label: {
                        Label(profile.name + " · " + profile.route.rawValue,
                              systemImage: session.profile?.id == profile.id ? "checkmark" : "desktopcomputer")
                    }
                    .disabled(session.demoPreview)
                }
                if profiles.profiles.isEmpty { Text("No saved connections") }
            }
            if session.supportsWorkspaces {
                Button("Projects & thread history", systemImage: "folder") { showingWorkspaces = true }
                    .disabled(session.state != .live)
                    .accessibilityIdentifier("open-workspaces")
            }
            Button("Manage connections", systemImage: "link") { session.showConnections = true }
        } label: { Image(systemName: "square.stack.3d.up") }
            .accessibilityLabel("Connections")
            .accessibilityIdentifier("connection-picker")
    }

    private func switchConnection(_ profile: ConnectionProfile) {
        guard session.profile?.id != profile.id || session.state != .live else { return }
        profiles.markUsed(profile)
        navigationPath = []
        Task { await session.connect(profile) }
    }

    private var connectionHeader: some View {
        HStack(spacing: 8) {
            WorkspaceBreadcrumbMenu()
            Spacer(minLength: 0)
            if !session.demoPreview { ConnectionStatusView(state: session.state) }
        }.padding(.horizontal, 16).background(ZLTheme.surface)
    }
}

/// A row of the Sessions list: an exposed or saved thread, or a history-only thread.
private struct SessionRowItem: Identifiable {
    let id: String
    /// Last message; nil for a live thread Zed has not saved to history yet.
    let date: Date?
    let thread: NativeThread?
    let history: RecentHistoryThread?
}

/// A thread Zed knows from history but has not loaded; tapping loads it in Zed (thread.open).
private struct HistoryThreadRow: View {
    let item: RecentHistoryThread
    let agent: String

    private var meta: String {
        var parts: [String] = [agent]
        if let date = item.thread.activityAt { parts.append(ExtrasFormat.ago(date)) }
        if !item.thread.loaded { parts.append("Not loaded") }
        return parts.joined(separator: " · ")
    }

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: "clock.arrow.circlepath").foregroundStyle(ZLTheme.muted).frame(width: 20)
            VStack(alignment: .leading, spacing: 4) {
                PlaceBadge(host: item.hostLabel.isEmpty ? item.host : item.hostLabel, workspace: item.project)
                Text(item.thread.title ?? "Untitled thread").font(.body.weight(.medium)).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text(meta).font(.caption).foregroundStyle(ZLTheme.muted).lineLimit(2)
            }.frame(maxWidth: .infinity, alignment: .leading)
            Image(systemName: "chevron.right").font(.caption).foregroundStyle(ZLTheme.muted)
        }.padding(.leading, 16).padding(.trailing, 16).padding(.vertical, 14).contentShape(Rectangle())
    }
}

/// New-thread sheet. With `workspace`, the thread is created in that workspace (opening it in
/// Zed first when closed). `onCreated` receives the new thread id before the sheet dismisses.
struct NewSessionView: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    var workspace: WorkspaceLocation? = nil
    var contextPaths: [String] = []
    var onCreated: ((String) -> Void)? = nil
    @State private var title = ""
    @State private var agentID = "zed-agent"
    @State private var creating = false

    var body: some View {
        NavigationStack {
            Form {
                SessionIssueBanner()
                Section("Session") {
                    TextField("Optional title", text: $title)
                    Picker("Agent", selection: $agentID) {
                        ForEach(session.createAgents) { agent in
                            Text("\(agent.name)\(agent.kind == "external_acp" ? " · ACP" : "")").tag(agent.id)
                        }
                    }
                }
                workspaceSection
                Section {
                    Text("The model and mode are taken from the latest thread of this agent here; tools, permissions, and project remain configured in desktop Zed.")
                        .font(.footnote).foregroundStyle(ZLTheme.muted)
                }
            }
            .navigationTitle("New Agent session")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(creating ? "Creating…" : "Create") { create() }
                        .disabled(creating || session.creatingThread || session.workspaceProgress != nil || session.createAgents.isEmpty)
                }
            }
            .task {
                await session.loadCreateOptions()
                // The agent used last on this connection and host, not always Zed Agent.
                if let last = session.lastUsedAgent(hostID: workspace?.host.id),
                   session.createAgents.contains(where: { $0.id == last }) {
                    agentID = last
                } else if !session.createAgents.contains(where: { $0.id == agentID }) {
                    agentID = session.createAgents.first?.id ?? "zed-agent"
                }
            }
        }
    }

    @ViewBuilder private var workspaceSection: some View {
        if let workspace {
            Section {
                LabeledContent("Workspace", value: workspace.project.name)
                LabeledContent("Host", value: workspace.host.label)
                if !contextPaths.isEmpty {
                    LabeledContent("Attached", value: contextPaths.joined(separator: ", "))
                }
                if let progress = session.workspaceProgress {
                    HStack(spacing: 8) {
                        ProgressView().controlSize(.small)
                        Text(progress).font(.caption)
                    }
                } else if !workspace.project.open {
                    Text("This workspace is closed. Zed opens it before creating the session.")
                        .font(.caption).foregroundStyle(ZLTheme.muted)
                }
            }
        }
    }

    private func create() {
        creating = true
        Task {
            let id: String? = await session.createThread(title: title, agentID: agentID, workspace: workspace, contextPaths: contextPaths,
                                                               settingsFrom: session.settingsSource(agentID: agentID, workspace: workspace))
            creating = false
            guard let id else { return }
            onCreated?(id)
            dismiss()
        }
    }
}

private struct SessionRow: View {
    let thread: NativeThread
    let live: Bool
    let updated: Bool
    var host: String? = nil
    var workspace: String? = nil
    var lastMessageAt: Date? = nil
    private var activity: SessionActivity { SessionActivity(thread) }
    private var tint: Color { activity.attention ? ZLTheme.warning : activity.running ? ZLTheme.focus : ZLTheme.muted }
    private var projectLabel: some View {
        PlaceBadge(host: host, workspace: workspace ?? thread.project)
    }
    private var activityLabel: String {
        thread.status == "Saved copy" ? "Saved conversation · not loaded" : activity.running && thread.activity.isWorking ? thread.activity.displayText : activity.rawValue
    }
    var body: some View {
        HStack(spacing: 10) {
            Group {
                if !activity.attention, !thread.activity.isCompacting, activity.running {
                    if live { BlinkingDot(color: tint) } else { Circle().fill(tint).frame(width: 10, height: 10) }
                } else {
                    Image(systemName: activity.attention ? "exclamationmark.circle" : thread.activity.isCompacting ? "arrow.triangle.2.circlepath" : "bubble.left")
                        .foregroundStyle(tint)
                }
            }.frame(width: 20)
            VStack(alignment: .leading, spacing: 5) {
                projectLabel
                Text(thread.title).font(.body.weight(.medium)).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text(thread.agentName + " · " + (live || thread.status == "Saved copy" ? "" : "Last known: ") + activityLabel +
                     (activity == .approval ? " (\(thread.approvalCount ?? 0))" : activity == .input ? " (\(thread.inputCount ?? 0))" : ""))
                    .font(.caption).foregroundStyle(tint)
                if let lastMessageAt {
                    Text(ExtrasFormat.ago(lastMessageAt)).font(.caption).foregroundStyle(ZLTheme.muted)
                }
                if updated { Text("New activity").font(.caption2).foregroundStyle(ZLTheme.focus) }
            }.frame(maxWidth: .infinity, alignment: .leading)
            Image(systemName: "chevron.right").font(.caption).foregroundStyle(ZLTheme.muted)
        }.padding(.leading, 16).padding(.vertical, 14).contentShape(Rectangle())
    }
}

@MainActor struct ConversationView: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var library: SessionLibrary
    @EnvironmentObject private var extras: GatewayExtrasStore
    /// Set after the first appearance: coming back to this tab re-selects the thread if another
    /// tab's stack selected a different one meanwhile.
    @State private var appearedOnce = false
    @ObservedObject private var composerLibrary = ComposerLibrary.shared
    let threadID: String
    @State private var showingClearConfirmation = false
    @State private var showingCommands = false
    @State private var focusComposerAfterCommand = false
    @State private var pendingCommandReplacement: NativeCommand?
    @State private var showingCommandReplacement = false
    @State private var showingRemoteClipboard = false
    @State private var promptScope: ComposerScope?
    @State private var focusComposerAfterInputSheet = false
    @State private var showingDelegateReplacement = false
    @State private var showingRename = false
    @State private var showingUnexposeConfirmation = false
    @State private var showingContext = false
    @State private var contextInitialTab: WorkspaceTab = .files
    @State private var reviewExpanded = false
    @State private var selectedChildID: String?
    @State private var showingAgentHistory = false
    @State private var lastKnownTitle = ""
    @State private var showingModelControls = false
    @State private var handoffThread: ThreadRef?
    @State private var showingSendLater = false
    @State private var sendLaterAsSeries = false
    @State private var infoThread: ThreadRef?
    @EnvironmentObject private var profiles: ProfileStore
    @State private var selectedElicitationID: String?
    @State private var showingConversationSearch = false
    @State private var showingAgentErrorDetails = false
    @State private var searchJumpIndex: Int?
    @State private var unreadEntries = 0
    @State private var newActivityWhileReading = false
    @State private var dismissedSlashDraft = ""
    @StateObject private var scroll = TranscriptScrollController()
    /// Oldest entry the reader asked to see; nil shows the tail (`TranscriptWindow`).
    @State private var windowFloor: Int?
    /// The row that was first when earlier messages were requested; it keeps its place.
    @State private var anchorIndex: Int?
    /// Runs of tool calls the reader unfolded, by the entry index that opens the run; the rest stay folded.
    @State private var expandedToolRuns: Set<Int> = []
    @State private var scrollHeight: CGFloat = 0
    @State private var pendingReviewVisible = false
    @State private var proposedTitle = ""
    @State private var rewindPoint: NativeRewindPoint?
    @State private var composerPhoto: PhotosPickerItem?
    @State private var showingPhotoPicker = false
    @State private var showingFileImporter = false
    @State private var clipboardHasImage = false
    @State private var imageToReview: UIImage?
    @State private var editingAttachmentID: UUID?
    @FocusState private var composerFocused: Bool

    private var composerScope: ComposerScope? {
        guard let profile = session.profile, let targetID = session.targetID else { return nil }
        return ComposerScope(gatewayID: profile.gatewayID, targetID: targetID)
    }

    private var availablePinnedCommands: [NativeCommand] {
        guard let composerScope else { return [] }
        return composerLibrary.pinned(in: composerScope).compactMap { name in
            session.commands.first(where: { $0.name == name })
        }
    }

    var body: some View {
        withDialogs(withInputSheets(withSheets(withAttachmentInputs(withLifecycle(conversationContent)))))
    }

    // `body` is split into these pieces because Swift 6.1 cannot type-check it as one expression in time.
    private var conversationContent: some View {
        VStack(spacing: 0) {
            ZedControlBanner()
            SessionIssueBanner()
            if let shown = shownConversation {
                if let banner = shown.banner { savedConversationBanner(banner) }
                // One call site for live and saved transcripts: switching between them must not
                // rebuild the scroll view and lose the reader's place.
                conversation(shown.snapshot)
                    .task(id: shown.isSaved) { session.markConversationVisible() }
                if !shown.isSaved {
                    if session.state == .live, let error = shown.snapshot.agentError {
                        agentErrorBanner(error)
                    }
                    if session.state == .live && session.editReview != nil { nativeControls }
                    if session.state == .live { ThreadOutboxBar(threadID: threadID) }
                }
            } else {
                unavailableState
            }
        }
    }

    private var shownConversation: (snapshot: ThreadSnapshot, isSaved: Bool, banner: String?)? {
        if let snapshot = session.snapshot, snapshot.threadID == threadID {
            guard session.state != .live else { return (snapshot, false, nil) }
            let message = session.lastSnapshotAt.map {
                "Last known conversation · updated \($0.formatted(date: .abbreviated, time: .shortened))"
            } ?? "Last known conversation · update time unknown"
            return (snapshot, false, message)
        }
        guard let cached = session.cachedConversation(threadID) else { return nil }
        return (cached.displaySnapshot(visibleCount: cached.entries.count), true,
                "Saved copy from \(cached.updatedAt.formatted(date: .abbreviated, time: .shortened)). \(cachedConversationDetail)")
    }

    private var isExposed: Bool { session.threads.contains(where: { $0.id == threadID }) }

    private var cachedConversationDetail: String {
        if session.state != .live { return "Reconnect for current state and earlier messages." }
        if session.recoveringThreadID == threadID { return "Opening it in desktop Zed…" }
        return isExposed ? "Loading current state from desktop Zed." : "Desktop Zed has not loaded this thread."
    }

    private var unavailableTitle: String {
        if session.recoveringThreadID == threadID { return "Opening in desktop Zed…" }
        return session.state == .live && !isExposed ? "Session is not loaded" : "Loading native thread"
    }

    private func agentErrorBanner(_ error: NativeAgentError) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Label(error.title, systemImage: "exclamationmark.triangle")
                .font(.footnote.weight(.semibold))
            if error.message.count > 240 {
                Text(error.message).font(.footnote).lineLimit(2)
                DisclosureGroup("Full error details", isExpanded: $showingAgentErrorDetails) {
                    ScrollView {
                        Text(error.message).font(.footnote).textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }.frame(maxHeight: 120)
                }.font(.footnote)
            } else {
                Text(error.message)
                    .font(.footnote)
                    .fixedSize(horizontal: false, vertical: true)
                    .textSelection(.enabled)
            }
            if error.retrying { Text("Desktop Zed is retrying this request.").font(.footnote) }
        }.foregroundStyle(ZLTheme.warning).padding(.horizontal, 12).padding(.vertical, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(ZLTheme.surface).accessibilityIdentifier("native-agent-error")
    }

    private var unavailableState: some View {
        VStack(spacing: 12) {
            ContentUnavailableView(unavailableTitle, systemImage: "bubble.left", description: Text("Keep this conversation exposed with /remote-control in desktop Zed. Its contents will reload when it becomes available."))
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            if session.state != .live { recoveryAction.padding(.bottom, 16) }
            else if isExposed || session.capabilities.contains("thread.open") {
                Button(isExposed ? "Reload conversation" : "Open in desktop Zed") { Task { await session.select(threadID) } }
                    .buttonStyle(.bordered).padding(.bottom, 16)
                    .disabled(session.recoveringThreadID != nil)
            } else { Button("Back to sessions") { dismiss() }.buttonStyle(.bordered).padding(.bottom, 16) }
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var conversationTaskID: [String] {
        let profileID: String = session.profile?.id.uuidString ?? ""
        let targetID: String = session.targetID ?? ""
        let instanceID: String = session.instanceID ?? ""
        let epoch: String = session.epoch ?? ""
        return [threadID, profileID, targetID, instanceID, epoch, String(session.state == .live), String(isExposed)]
    }

    /// Changes when this thread shows new events, so they are marked read (`summary.mark_read`).
    private var readMarkKey: String {
        guard let snapshot = session.snapshot, snapshot.threadID == threadID, session.state == .live else { return "" }
        return [threadID, snapshot.instanceID, snapshot.epoch, String(snapshot.lastSequence)].joined(separator: "|")
    }

    private func markRead() {
        guard !readMarkKey.isEmpty, !session.demoPreview, let profile = session.profile, let targetID = session.targetID else { return }
        extras.markRead(profile: profile, targetID: targetID, threadID: threadID)
    }

    private func loadConversation() async {
        guard session.state == .live else { return }
        if !session.threads.contains(where: { $0.id == threadID }) {
            // A history or saved thread Zed has not loaded: load it so the conversation goes live.
            guard session.capabilities.contains("thread.open"), await session.recoverThread(threadID) else { return }
        }
        if let profile = session.profile, let targetID = session.targetID {
            let recentKey = SessionLibrary.key(profile: profile.gatewayID, target: targetID, thread: threadID)
            if library.recent.first != recentKey { library.opened(recentKey) }
        }
        lastKnownTitle = session.threads.first { $0.id == threadID }?.title ?? "Agent thread"
        if session.selectedThreadID != threadID || session.snapshot == nil { await session.select(threadID) }
        if let snapshot = session.snapshot, snapshot.threadID == threadID, !snapshot.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { lastKnownTitle = snapshot.title }
    }

    private func withLifecycle<Content: View>(_ content: Content) -> some View {
        content
        .background(ZLTheme.background)
        .safeAreaInset(edge: .bottom, spacing: 0) { composer }
        .safeAreaInset(edge: .top, spacing: 0) { conversationHeader }
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        .task(id: conversationTaskID) { await loadConversation() }
        .onAppear {
            // Only a thread of the current connection (never `thread.open` on another gateway).
            if appearedOnce, session.state == .live, session.selectedThreadID != threadID, isExposed {
                Task { await loadConversation() }
            }
            appearedOnce = true
        }
        .task(id: readMarkKey) { markRead() }
        .onChange(of: session.autopilotNote) { _, note in
            // A `/auto …` command changed the autopilot: load the new state.
            guard note != nil, let profile = session.profile, !session.demoPreview else { return }
            Task { await extras.refreshAutopilot(profile) }
        }
        .task(id: session.profile?.gatewayID ?? "") {
            // The autopilot strip needs `autopilot.status`; Summary usually loaded it already.
            guard let profile = session.profile, !session.demoPreview,
                  extras.autopilotStatus(gatewayID: profile.gatewayID) == nil else { return }
            await extras.refreshAutopilot(profile)
        }
        .onChange(of: session.snapshot?.title) { _, title in
            if session.snapshot?.threadID == threadID, let title, !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { lastKnownTitle = title }
        }
        .onChange(of: session.cachedConversations.count, initial: true) { _, _ in
            if let title = session.cachedConversation(threadID)?.title, lastKnownTitle.isEmpty { lastKnownTitle = title }
        }
        .task(id: composerPhoto) {
            guard let composerPhoto else { return }
            let scope = session.operationScope
            do {
                guard let raw = try await composerPhoto.loadTransferable(type: Data.self),
                      let image = UIImage(data: raw), scope == session.operationScope else { return }
                imageToReview = image
            } catch { if scope == session.operationScope { session.reportIssue("Image unavailable: " + error.localizedDescription) } }
            self.composerPhoto = nil
        }
    }

    private func withAttachmentInputs<Content: View>(_ content: Content) -> some View {
        content
        .photosPicker(isPresented: $showingPhotoPicker, selection: $composerPhoto, matching: .images)
        .fileImporter(isPresented: $showingFileImporter, allowedContentTypes: [.item]) { result in
            importPromptFile(result)
        }
        .onAppear { clipboardHasImage = UIPasteboard.general.hasImages }
        .onReceive(NotificationCenter.default.publisher(for: UIPasteboard.changedNotification)) { _ in
            clipboardHasImage = UIPasteboard.general.hasImages
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
            clipboardHasImage = UIPasteboard.general.hasImages
        }
    }

    private func withSheets<Content: View>(_ content: Content) -> some View {
        content
        .sheet(isPresented: $showingAgentHistory) { SubagentHistoryView() }
        .sheet(isPresented: $showingConversationSearch) {
            ConversationSearchSheet(threadID: threadID) { index in
                scroll.stopFollowing()
                searchJumpIndex = index
                showingConversationSearch = false
            }
        }
        .onDisappear { composerFocused = false }
        .sheet(isPresented: Binding(get: { selectedChildID != nil }, set: { if !$0 { selectedChildID = nil } })) {
            if let id = selectedChildID { SubagentReader(childID: id) }
        }
        .sheet(isPresented: Binding(get: { imageToReview != nil }, set: { if !$0 { imageToReview = nil; editingAttachmentID = nil } })) {
            if let imageToReview {
                ImageAnnotationView(image: imageToReview, cancel: { self.imageToReview = nil; editingAttachmentID = nil }) { data in
                    if let editingAttachmentID, let index = session.attachments.firstIndex(where: { $0.id == editingAttachmentID }) {
                        session.attachments[index] = PromptAttachment(name: session.attachments[index].name, mimeType: "image/jpeg", data: data)
                    } else { session.addImage(data) }
                    self.imageToReview = nil; editingAttachmentID = nil
                }
            }
        }
        .sheet(isPresented: $showingModelControls) { SessionModelControls() }
        .sheet(item: $handoffThread) { AgentHandoffSheet(ref: $0) }
        .sheet(isPresented: $showingSendLater) { sendLaterSheet }
        .sheet(item: $infoThread) { ThreadInfoSheet(ref: $0) }
        .sheet(isPresented: Binding(get: { selectedElicitationID != nil }, set: { if !$0 { selectedElicitationID = nil } })) {
            NavigationStack {
                ScrollView {
                    if let elicitation = session.elicitations.first(where: { $0.id == selectedElicitationID }) {
                        NativeElicitationView(elicitation: elicitation)
                            .id((session.operationScope + [elicitation.id]).joined(separator: "\n"))
                            .padding(16)
                    } else {
                        ContentUnavailableView("Request completed", systemImage: "checkmark.circle")
                    }
                }
                .background(ZLTheme.background)
                .navigationTitle("Input requested")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Close") { selectedElicitationID = nil } } }
            }
        }
        .confirmationDialog("Run desktop action?", isPresented: Binding(get: { session.localCommandConfirmation != nil }, set: { if !$0 { session.localCommandConfirmation = nil } })) {
            Button("Run /" + (session.localCommandConfirmation?.name ?? "")) { Task { await session.confirmLocalCommand() } }
        } message: { Text(session.localCommandConfirmation?.confirmation ?? "Confirm this desktop action.") }
        .confirmationDialog("Слишком длинный текст", isPresented: Binding(get: { session.longTextOffer != nil }, set: { if !$0 { session.longTextOffer = nil } })) {
            Button("Отправить файлом") { Task { await session.sendLongTextAsFile() } }
            Button("Править текст", role: .cancel) { session.longTextOffer = nil }
        } message: { Text((session.longTextOffer ?? "") + " Отправить его файлом message.md?") }
        .onChange(of: session.localExposureStopped) { _, stopped in if stopped { dismiss() } }
        .sheet(isPresented: $showingContext) { NativeContextSheet(initialTab: contextInitialTab) }
    }

    private func withInputSheets<Content: View>(_ content: Content) -> some View {
        content
        .sheet(isPresented: $showingCommands, onDismiss: {
            if pendingCommandReplacement != nil { showingCommandReplacement = true }
            else if focusComposerAfterCommand { composerFocused = true; focusComposerAfterCommand = false }
        }) {
            SlashCommandPicker(library: composerLibrary, scope: composerScope) { command in
                chooseSlashCommand(command, fromSheet: true)
            }
        }
        .sheet(isPresented: $showingRemoteClipboard, onDismiss: {
            if focusComposerAfterInputSheet { composerFocused = true; focusComposerAfterInputSheet = false }
        }) {
            RemoteClipboardView(destination: "prompt") { text in
                if appendToDraft(text) { focusComposerAfterInputSheet = true }
            }
        }
        .sheet(item: $promptScope, onDismiss: {
            if focusComposerAfterInputSheet { composerFocused = true; focusComposerAfterInputSheet = false }
        }) { scope in
            PromptSnippetsView(library: composerLibrary, scope: scope, currentDraft: session.draft) { text in
                guard scope == composerScope else {
                    session.reportIssue("The Zed workspace changed. Open Saved prompts again.")
                    return false
                }
                let inserted = appendToDraft(text)
                if inserted { focusComposerAfterInputSheet = true }
                return inserted
            }
        }
        .onChange(of: composerScope) { _, scope in
            if promptScope != scope { promptScope = nil }
            showingCommands = false
            pendingCommandReplacement = nil
            showingCommandReplacement = false
            focusComposerAfterCommand = false
            focusComposerAfterInputSheet = false
        }
    }

    private func withDialogs<Content: View>(_ content: Content) -> some View {
        content
        .confirmationDialog("Clear uncertain delivery?", isPresented: $showingClearConfirmation) {
            Button("Clear locally", role: .destructive) { session.clearPending() }
        } message: {
            Text("Inspect the desktop transcript first. Clearing this record does not cancel a native turn.")
        }
        .confirmationDialog("Replace your draft?", isPresented: $showingDelegateReplacement) {
            Button("Replace with delegated task draft", role: .destructive) {
                session.prepareSubagentTask(); composerFocused = true
            }
        } message: {
            Text("Your current message has not been sent. Replacing it will discard that draft.")
        }
        .confirmationDialog("Replace your draft with a slash command?", isPresented: $showingCommandReplacement) {
            if let command = pendingCommandReplacement {
                Button("Use /\(command.name)", role: .destructive) {
                    session.insertCommand(command)
                    dismissedSlashDraft = session.draft
                    if let composerScope { composerLibrary.recordChoice(command.name, in: composerScope) }
                    pendingCommandReplacement = nil
                    composerFocused = true
                }
            }
        } message: {
            Text("Your current message has not been sent. Choosing a slash command will replace that draft.")
        }
        .onChange(of: showingCommandReplacement) { _, isPresented in
            if !isPresented { pendingCommandReplacement = nil }
        }
        .alert("Rename session", isPresented: $showingRename) {
            TextField("Session title", text: $proposedTitle)
            Button("Cancel", role: .cancel) {}
            Button("Rename") { Task { _ = await session.renameSelectedThread(to: proposedTitle) } }
                .disabled(proposedTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        } message: { Text("The title also changes in desktop Zed.") }
        .confirmationDialog("Stop exposing this session?", isPresented: $showingUnexposeConfirmation) {
            Button("Stop exposing", role: .destructive) {
                Task { if await session.unexposeSelectedThread() { dismiss() } }
            }
        } message: { Text("The Agent keeps running in desktop Zed. Remote access to this session stops.") }
        .confirmationDialog("Rewind this conversation?", isPresented: Binding(
            get: { rewindPoint != nil }, set: { if !$0 { rewindPoint = nil } }
        )) {
            Button("Rewind", role: .destructive) {
                if let point = rewindPoint { Task { await session.rewind(to: point) } }
                rewindPoint = nil
            }
        } message: { Text("Messages and Agent edits after this point may be removed.") }
    }

    private func savedConversationBanner(_ message: String) -> some View {
        HStack(spacing: 8) {
            Label(message, systemImage: "clock.arrow.circlepath")
                .font(.caption).foregroundStyle(ZLTheme.warning)
                .frame(maxWidth: .infinity, alignment: .leading)
            if session.state != .live && session.issue.isEmpty {
                Button {
                    if session.profile == nil { session.showConnections = true }
                    else { Task { await session.refresh() } }
                } label: {
                    Image(systemName: session.profile == nil ? "network" : "arrow.clockwise")
                        .frame(width: 44, height: 44)
                }
                .disabled(session.profile != nil && (session.state == .connecting || session.state == .reconnecting))
                .accessibilityLabel(session.profile == nil ? "Choose connection" : "Reconnect to desktop Zed")
                .accessibilityIdentifier("conversation-reconnect")
            }
        }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16).padding(.vertical, 6)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("saved-conversation-banner")
    }

    private var recoveryAction: some View {
        Group {
            if session.profile == nil {
                Button("Choose connection") { session.showConnections = true }
            } else {
                Button("Reconnect to desktop Zed") { Task { await session.refresh() } }
                    .disabled(session.state == .connecting || session.state == .reconnecting)
            }
        }.buttonStyle(.bordered).frame(minHeight: 44)
            .accessibilityIdentifier("conversation-reconnect")
    }

    private var conversationHeader: some View {
        VStack(spacing: 0) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) {
                    backButton
                    headerTitle.frame(minWidth: 180, maxWidth: .infinity, alignment: .leading)
                    changesButton
                    workspaceButton
                    headerActions
                }
                VStack(alignment: .leading, spacing: 0) {
                    HStack(spacing: 8) {
                        backButton
                        Spacer(minLength: 0)
                        changesButton
                        workspaceButton
                        headerActions
                    }
                    headerTitle.padding(.horizontal, 12).padding(.bottom, 8)
                }
            }.padding(.horizontal, 8).padding(.vertical, 4).buttonStyle(.plain)
            AutopilotThreadStrip(threadID: threadID, threadTitle: lastKnownTitle.isEmpty ? "Agent thread" : lastKnownTitle)
            Hairline()
        }.background(ZLTheme.background).foregroundStyle(ZLTheme.ink)
    }

    private var backButton: some View {
        Button { composerFocused = false; dismiss() } label: {
            Image(systemName: "arrow.left").frame(width: 44, height: 44)
        }.accessibilityLabel("Back to sessions").accessibilityIdentifier("back-to-sessions")
    }

    private var headerTitle: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(lastKnownTitle.isEmpty ? "Agent thread" : lastKnownTitle)
                .font(.headline).lineLimit(2)
            if let place = session.placeLabel(for: threadID) {
                Button { showThreadWorkspace() } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "folder")
                        Text(place).lineLimit(1)
                    }
                    .font(.caption).foregroundStyle(ZLTheme.muted)
                }
                .buttonStyle(.plain).disabled(session.demoPreview)
                .accessibilityHint("Перейти в воркспейс")
                .accessibilityIdentifier("conversation-place")
            }
            if session.state != .live { ConnectionStatusView(state: session.state) }
            if session.state == .live && !session.controlsIssue.isEmpty {
                Button { Task { await session.refreshSessionControls() } } label: {
                    Label("Retry · \(session.controlsIssue)", systemImage: "arrow.clockwise")
                        .font(.caption2).foregroundStyle(ZLTheme.muted).lineLimit(2)
                        .multilineTextAlignment(.leading)
                }
                .accessibilityHint("Retries loading approvals, queue and agent settings; the conversation is live")
                .contextMenu {
                    Button { UIPasteboard.general.string = session.controlsIssue } label: { Label("Копировать", systemImage: "doc.on.doc") }
                    Button { ErrorLog.shared.showing = true } label: { Label("Все ошибки", systemImage: "list.bullet.rectangle") }
                }
            }
            if let snapshot = session.snapshot, snapshot.threadID == threadID, snapshot.isBusy {
                agentProgress
            }
            if let settings = session.threadSettings, session.selectedThreadID == threadID,
               let used = settings.usedTokens, let maximum = settings.maxTokens, maximum > 0 {
                Button { showingModelControls = true } label: {
                    HStack(spacing: 8) {
                        Label("\(used.formatted()) / \(maximum.formatted())", systemImage: "circle.lefthalf.filled")
                        if let input = settings.inputTokens {
                            Label(input.formatted(), systemImage: "arrow.down")
                        }
                        if let output = settings.outputTokens {
                            Label(output.formatted(), systemImage: "arrow.up")
                        }
                    }
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(Double(used) / Double(maximum) >= 0.8 ? ZLTheme.warning : ZLTheme.muted)
                    .lineLimit(1)
                }
                .accessibilityLabel("Context used \(used) of \(maximum) tokens. Input \(settings.inputTokens ?? 0), output \(settings.outputTokens ?? 0). Open Agent settings")
                .accessibilityIdentifier("context-usage")
            }
        }.accessibilityIdentifier("conversation-title")
    }

    private func showThreadWorkspace() {
        guard let ref = session.threadRef(threadID) else { return }
        composerFocused = false
        Task { await session.showWorkspace(of: ref, profiles: profiles.profiles) }
    }

    private var workspaceButton: some View {
        Button { composerFocused = false; contextInitialTab = .files; showingContext = true } label: {
            Image(systemName: "square.grid.2x2").frame(width: 44, height: 44)
        }.accessibilityLabel("Workspace").accessibilityIdentifier("open-workspace")
    }

    private var changesButton: some View {
        Button { composerFocused = false; contextInitialTab = .changes; showingContext = true } label: {
            Image(systemName: "square.stack.3d.up").frame(width: 44, height: 44)
        }.accessibilityLabel("Project changes").accessibilityIdentifier("open-changes")
    }

    @ViewBuilder private var reloadAction: some View {
        if session.capabilities.contains("thread.reload") {
            Button("Перечитать из сессии", systemImage: "arrow.triangle.2.circlepath") {
                composerFocused = false
                Task { await session.reloadFromAgent(threadID) }
            }.disabled(session.state != .live || !isExposed)
        }
    }

    private var headerActions: some View {
        Menu {
            Text("Connection: \(session.state.label)")
            if session.state == .live && !session.controlsIssue.isEmpty {
                Text("Some session controls didn't load (\(session.controlsIssue)). The conversation is live.")
                Button("Retry session controls", systemImage: "arrow.clockwise") {
                    Task { await session.refreshSessionControls() }
                }
            }
            Button("Перейти в воркспейс", systemImage: "folder") { showThreadWorkspace() }
                .disabled(session.demoPreview || session.profile == nil)
            if let ref = session.threadRef(threadID) {
                Button(library.pins.contains(ref.pinKey) ? "Открепить" : "Закрепить", systemImage: "pin") {
                    library.toggle(ref.pinKey)
                }
                Button("Параметры треда", systemImage: "info.circle") { composerFocused = false; infoThread = ref }
            }
            Button("Find in conversation", systemImage: "magnifyingglass") { showingConversationSearch = true }
            if !session.delivery.isEmpty { Menu("Recent delivery status") { Text(session.delivery) } }
            Button("Reconnect and refresh", systemImage: "arrow.clockwise") {
                Task { await session.refresh() }
            }.disabled(session.profile == nil)
            reloadAction
            Button("Agent history", systemImage: "person.2") { composerFocused = false; showingAgentHistory = true }
            Button("Agent settings", systemImage: "slider.horizontal.3") { composerFocused = false; showingModelControls = true }
            Button("Новый тред как этот", systemImage: "plus.bubble") {
                composerFocused = false
                Task { await session.createSiblingThread(of: threadID) }
            }.disabled(session.state != .live || !session.capabilities.contains("thread.create") || session.creatingThread || session.workspaceProgress != nil || !isExposed)
                .accessibilityIdentifier("new-sibling-session")
            if let ref = session.threadRef(threadID), session.capabilities.contains("thread.handoff") {
                Button("Продолжить у другого агента…", systemImage: "arrow.right.circle") {
                    composerFocused = false
                    handoffThread = ref
                }
                .disabled(session.state != .live)
            }
            Button("Draft delegated task", systemImage: "arrow.triangle.branch") {
                if session.draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    session.prepareSubagentTask(); composerFocused = true
                }
                else { showingDelegateReplacement = true }
            }.disabled(session.state != .live)
                .accessibilityIdentifier("delegate-subagent-task")
            Button("Rename session", systemImage: "pencil") {
                proposedTitle = session.snapshot?.title ?? ""; showingRename = true
            }.disabled(!session.capabilities.contains("thread.rename"))
            Button("Stop exposing", systemImage: "eye.slash", role: .destructive) { showingUnexposeConfirmation = true }
                .disabled(!session.capabilities.contains("thread.unexpose"))
        } label: { Image(systemName: "ellipsis").frame(width: 44, height: 44) }
            .accessibilityLabel("Session actions")
    }

    private func conversation(_ snapshot: ThreadSnapshot) -> some View {
        let live = session.state == .live && session.snapshot?.threadID == snapshot.threadID
        let linkedCalls = Set(snapshot.entryMeta.compactMap { $0?.callID })
        let linkedQuestions = Set(snapshot.entryMeta.compactMap { $0?.elicitationID })
        let fallbackApprovals = live ? snapshot.pendingApprovals.filter { $0.subagentID != nil || !linkedCalls.contains($0.id) } : []
        let fallbackQuestions = live ? session.elicitations.filter { !linkedQuestions.contains($0.id) } : []
        var matchingReviewIndex: Int? = nil
        if let approval = snapshot.pendingApprovals.first, approval.subagentID == nil {
            matchingReviewIndex = snapshot.entryMeta.firstIndex { $0?.callID == approval.id }
        } else if snapshot.pendingApprovals.isEmpty, let question = session.elicitations.first {
            matchingReviewIndex = snapshot.entryMeta.firstIndex { $0?.elicitationID == question.id }
        }
        let reviewIndex = live ? matchingReviewIndex.map { snapshot.entryStartIndex + $0 } : nil
        let loaded = snapshot.entryStartIndex..<(snapshot.entryStartIndex + snapshot.entries.count)
        let start = TranscriptWindow.start(loaded: loaded, floor: windowFloor)
        let canShowEarlier = start > loaded.lowerBound || (snapshot.hasOlderEntries && live)
        return ScrollViewReader { proxy in
            ScrollView {
                // Not lazy: a lazy stack guesses the height of rows it has not laid out, and rows
                // here differ by thousands of points.
                VStack(alignment: .leading, spacing: 0) {
                    if snapshot.entries.isEmpty {
                        ContentUnavailableView(snapshot.totalEntries == 0 ? "No messages yet" : "Conversation is loading", systemImage: "bubble.left", description: Text(snapshot.totalEntries == 0 ? "Send a message to begin this native Zed session." : "The latest messages will appear here when desktop Zed returns them."))
                            .frame(maxWidth: .infinity, minHeight: 260)
                            .accessibilityIdentifier("conversation-empty-state")
                    }
                    let activeChildren = snapshot.subagents.filter { child in child.isActive || snapshot.pendingApprovals.contains { $0.subagentID == child.id } }
                    if !activeChildren.isEmpty {
                        Text("PARALLEL AGENTS · \(snapshot.subagents.filter(\.isActive).count) ACTIVE")
                            .font(.caption.monospaced()).foregroundStyle(ZLTheme.muted).padding(.horizontal, 16).padding(.top, 8)
                        ForEach(activeChildren) { child in
                            let needsApproval = snapshot.pendingApprovals.contains { $0.subagentID == child.id }
                            Button { composerFocused = false; selectedChildID = child.id } label: {
                                HStack(spacing: 10) {
                                    if needsApproval { Image(systemName: "hand.raised").foregroundStyle(ZLTheme.warning) }
                                    else if child.isActive { ProgressView().controlSize(.small) }
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(child.title).font(.subheadline).lineLimit(2)
                                        Text("\(needsApproval ? "Approval needed" : child.status) · \(child.totalEntries > 0 ? child.totalEntries : child.entries.count) entries").font(.caption).foregroundStyle(ZLTheme.muted)
                                    }.frame(maxWidth: .infinity, alignment: .leading)
                                    Image(systemName: "chevron.right")
                                }.padding(.horizontal, 16).padding(.vertical, 10)
                            }.buttonStyle(.plain)
                            Hairline()
                        }
                    }
                    if canShowEarlier {
                        Button("Load earlier conversation · \(start) remaining") {
                            showEarlier(loaded: loaded, start: start)
                        }
                        .font(.footnote).foregroundStyle(ZLTheme.muted)
                        .padding(.horizontal, 16).padding(.vertical, 12)
                    }
                    ForEach(start..<loaded.upperBound, id: \.self) { entryIndex in
                        let run = NativeToolRun.containing(entryIndex, in: snapshot.entries, start: snapshot.entryStartIndex)
                        let unfolded = run.map { toolRunUnfolded($0, snapshot) } ?? true
                        let opensRun = run.map { max($0.first, start) == entryIndex } ?? false
                        if run != nil, !unfolded, !opensRun {
                            // Folded: the row stays (scrolling and focus address it by index) but takes no room.
                            Color.clear.frame(height: 0).id(entryIndex)
                        } else {
                            VStack(alignment: .leading, spacing: 0) {
                                if let run, opensRun { toolRunHeader(run, snapshot, unfolded: unfolded) }
                                if unfolded {
                                    transcriptRow(snapshot, index: entryIndex, live: live)
                                        .background { if entryIndex == reviewIndex { reviewPosition } }
                                }
                                Hairline().padding(.horizontal, 14)
                            }
                            .background { if entryIndex == anchorIndex { anchorPosition } }
                            .id(entryIndex)
                        }
                    }
                    // The agent is still working on the desktop (not waiting for the user): three dots at the end.
                    if live && snapshot.isBusy && snapshot.pendingApprovals.isEmpty && session.elicitations.isEmpty {
                        TypingDots().padding(.horizontal, 16).padding(.vertical, 10)
                    }
                    AutopilotThreadNotes(threadID: snapshot.threadID,
                                         trigger: [snapshot.status, String(snapshot.currentTurnID ?? -1), String(snapshot.totalEntries)].joined(separator: "|"))
                    if !fallbackApprovals.isEmpty {
                        approvalStack(fallbackApprovals).id("pending-review")
                            .background { if reviewIndex == nil { reviewPosition } }
                    }
                    if !fallbackQuestions.isEmpty {
                        elicitationStack(fallbackQuestions).id("pending-input")
                            .background { if reviewIndex == nil && fallbackApprovals.isEmpty { reviewPosition } }
                    }
                }
                .coordinateSpace(name: "conversation-content")
                .background { TranscriptScrollAttachment(controller: scroll) }
                .environment(\.transcriptScroll, scroll)
                .environment(\.forkSourceThreadID, threadID)
            }
            .coordinateSpace(name: "conversation-scroll")
            .background(GeometryReader { geometry in
                Color.clear.preference(key: ConversationScrollMetrics.self, value: ["height": geometry.size.height])
                    // The keyboard and the composer resize the transcript.
                    .onChange(of: geometry.size) { _, _ in scroll.layoutChanged() }
                    .onChange(of: geometry.safeAreaInsets) { _, _ in scroll.layoutChanged() }
            })
            .onPreferenceChange(ConversationScrollMetrics.self) { metrics in
                if let height = metrics["height"] { scrollHeight = height }
                if let top = metrics["reviewTop"], let bottom = metrics["reviewBottom"], scrollHeight > 0 {
                    pendingReviewVisible = min(bottom, scrollHeight) - max(top, 0) >= 44
                } else { pendingReviewVisible = false }
            }
            .scrollDismissesKeyboard(.interactively)
            // An overlay, so that these buttons never resize the transcript.
            .overlay(alignment: .bottom) {
                VStack(spacing: 8) {
                    if !scroll.follows {
                        HStack {
                            Spacer()
                            Button {
                                dismissZedLinkKeyboard()
                                windowFloor = nil; anchorIndex = nil
                                scroll.jumpToLatest()
                            } label: {
                                Label(unreadEntries > 0 ? "Latest · \(unreadEntries) new" : newActivityWhileReading ? "Latest · new activity" : "Latest", systemImage: "arrow.down")
                                    .font(.caption).padding(.horizontal, 14).frame(minHeight: 44)
                                    .background(ZLTheme.raised, in: Capsule())
                                    .overlay(Capsule().stroke(ZLTheme.line, lineWidth: 1))
                            }
                                .buttonStyle(.plain).accessibilityIdentifier("jump-to-latest")
                                .accessibilityHint("Scrolls to the newest Agent message")
                        }.padding(.horizontal, 16)
                    }
                    if live && !pendingReviewVisible && (reviewIndex != nil || !fallbackApprovals.isEmpty || !fallbackQuestions.isEmpty) {
                        Button {
                            composerFocused = false
                            scroll.stopFollowing()
                            if let reviewIndex {
                                reveal(reviewIndex, loaded: loaded)
                                Task { @MainActor in proxy.scrollTo(reviewIndex, anchor: .center) }
                            } else { proxy.scrollTo(fallbackApprovals.isEmpty ? "pending-input" : "pending-review", anchor: .center) }
                        } label: {
                            Label("Review pending action", systemImage: "hand.raised")
                                .font(.caption).frame(maxWidth: .infinity, minHeight: 44)
                        }.buttonStyle(.plain).background(ZLTheme.warning.opacity(0.1)).background(ZLTheme.background)
                    }
                }.padding(.bottom, scroll.follows ? 0 : 8)
            }
            // Opened from a notification: go to its message once the live transcript is here.
            .task(id: live ? pendingFocus(snapshot.threadID)?.id : nil) {
                guard live, let focus = pendingFocus(snapshot.threadID) else { return }
                await show(focus, with: proxy)
            }
            .onChange(of: snapshot.totalEntries) { old, new in
                // At the end the window slides with new messages; a reader's window stays put.
                if scroll.follows { windowFloor = nil; anchorIndex = nil }
                else { unreadEntries += max(0, new - old) }
            }
            .onChange(of: snapshot.entries.last) { _, _ in
                if !scroll.follows { newActivityWhileReading = true }
            }
            .onChange(of: scroll.follows) { _, follows in
                if follows { unreadEntries = 0; newActivityWhileReading = false }
                // Hold the first row on screen while new messages arrive below.
                else if windowFloor == nil { windowFloor = start }
            }
            .onChange(of: searchJumpIndex) { _, index in
                guard let index else { return }
                reveal(index, loaded: loaded)
                searchJumpIndex = nil
                // The row may only exist after the window has widened.
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(60))
                    proxy.scrollTo(index, anchor: .center)
                }
            }
        }
    }

    /// Widens the window by one page, first over loaded entries, then by loading more.
    private func showEarlier(loaded: Range<Int>, start: Int) {
        scroll.stopFollowing()
        anchorIndex = start
        windowFloor = max(0, start - TranscriptWindow.page)
        if start == loaded.lowerBound { Task { await session.loadEarlierHistory() } }
    }

    private func reveal(_ index: Int, loaded: Range<Int>) {
        if index < TranscriptWindow.start(loaded: loaded, floor: windowFloor) { windowFloor = index }
        // A folded run would hide the wanted row.
        if let snapshot = session.snapshot,
           let run = NativeToolRun.containing(index, in: snapshot.entries, start: snapshot.entryStartIndex) {
            expandedToolRuns.insert(run.first)
        }
    }

    private var anchorPosition: some View {
        GeometryReader { geometry in
            Color.clear.onChange(of: geometry.frame(in: .named("conversation-content")).minY) { old, new in
                scroll.shift(by: new - old)
            }
        }
    }

    private func pendingFocus(_ threadID: String) -> ThreadFocus? {
        guard let focus = session.threadFocus, focus.threadID == threadID, focus.isCurrent else { return nil }
        return focus
    }

    private func show(_ focus: ThreadFocus, with proxy: ScrollViewProxy) async {
        // Older messages are paged in until the wanted one is loaded.
        if let index = focus.entryIndex {
            for _ in 0..<10 {
                guard let current = session.snapshot, current.threadID == focus.threadID,
                      current.hasOlderEntries, index < current.entryStartIndex else { break }
                await session.loadEarlierHistory()
                if Task.isCancelled { return }
            }
        }
        guard let page = session.snapshot, page.threadID == focus.threadID else { return }
        let pageRange = page.entryStartIndex..<(page.entryStartIndex + page.entries.count)
        // Lay out the wanted row before scrolling to it.
        if focus.review, let approval = page.pendingApprovals.first, approval.subagentID == nil,
           let offset = page.entryMeta.firstIndex(where: { $0?.callID == approval.id }) {
            scroll.stopFollowing()
            reveal(page.entryStartIndex + offset, loaded: pageRange)
        } else if let index = focus.entryIndex, pageRange.contains(index) {
            scroll.stopFollowing()
            reveal(index, loaded: pageRange)
        }
        try? await Task.sleep(for: .milliseconds(250))
        guard !Task.isCancelled, let current = session.snapshot, current.threadID == focus.threadID else { return }
        let loaded = current.entryStartIndex..<(current.entryStartIndex + current.entries.count)
        if focus.review, let approval = current.pendingApprovals.first {
            scroll.stopFollowing()
            if approval.subagentID == nil,
               let offset = current.entryMeta.firstIndex(where: { $0?.callID == approval.id }) {
                proxy.scrollTo(current.entryStartIndex + offset, anchor: .center)
            } else {
                proxy.scrollTo("pending-review", anchor: .center)
            }
        } else if focus.review, !session.elicitations.isEmpty {
            scroll.stopFollowing()
            proxy.scrollTo("pending-input", anchor: .center)
        } else if let index = focus.entryIndex, loaded.contains(index) {
            scroll.stopFollowing()
            proxy.scrollTo(index, anchor: .top)
        } else {
            scroll.jumpToLatest()
        }
        session.threadFocus = nil
    }

    private var reviewPosition: some View {
        GeometryReader { geometry in
            Color.clear.preference(key: ConversationScrollMetrics.self, value: [
                "reviewTop": geometry.frame(in: .named("conversation-scroll")).minY,
                "reviewBottom": geometry.frame(in: .named("conversation-scroll")).maxY,
            ])
        }
    }

    /// A run is open when the reader opened it, or when something in it needs an answer (approval or question).
    private func toolRunUnfolded(_ run: NativeToolRun, _ snapshot: ThreadSnapshot) -> Bool {
        if expandedToolRuns.contains(run.first) { return true }
        let approvalCalls = Set(snapshot.pendingApprovals.filter { $0.subagentID == nil }.map(\.id))
        let questionIDs = Set(session.elicitations.map(\.id))
        return run.indices.contains { index in
            let offset = index - snapshot.entryStartIndex
            guard snapshot.entryMeta.indices.contains(offset), let meta = snapshot.entryMeta[offset] else { return false }
            let asksApproval = meta.callID.map { approvalCalls.contains($0) } ?? false
            let asksQuestion = meta.elicitationID.map { questionIDs.contains($0) } ?? false
            return asksApproval || asksQuestion
        }
    }

    private func toolRunHeader(_ run: NativeToolRun, _ snapshot: ThreadSnapshot, unfolded: Bool) -> some View {
        let running = run.running(in: snapshot.entries, start: snapshot.entryStartIndex)
        return Button {
            scroll.holdForExpansion()
            if expandedToolRuns.contains(run.first) { expandedToolRuns.remove(run.first) } else { expandedToolRuns.insert(run.first) }
        } label: {
            HStack(spacing: 9) {
                if running {
                    ProgressView().controlSize(.mini).tint(ZLTheme.focus)
                } else {
                    Image(systemName: "terminal").font(.caption).foregroundStyle(ZLTheme.muted)
                }
                Text(run.title(running: running)).font(.footnote.weight(.medium))
                Spacer()
                Image(systemName: unfolded ? "chevron.up" : "chevron.down").font(.caption)
            }
            .foregroundStyle(running ? ZLTheme.focus : ZLTheme.muted)
            .padding(.horizontal, 16)
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(run.title(running: running)), \(unfolded ? "развёрнуто" : "свёрнуто")")
        .accessibilityIdentifier("tool-run-\(run.first)")
    }

    private func transcriptRow(_ snapshot: ThreadSnapshot, index: Int, live: Bool) -> some View {
        let offset = index - snapshot.entryStartIndex
        let meta = snapshot.entryMeta.indices.contains(offset) ? snapshot.entryMeta[offset] : nil
        let question = live ? session.elicitations.first { $0.id == meta?.elicitationID } : nil
        return VStack(alignment: .leading, spacing: 0) {
            if question == nil {
                NativeEntryView(markdown: snapshot.entries[offset], index: index,
                                thinkingLive: snapshot.isBusy && index == snapshot.totalEntries - 1,
                                time: snapshot.entryTimes[index])
                    .equatable()
            }
            if let question { elicitationRow(question) }
            if live, let approval = snapshot.pendingApprovals.first(where: { $0.subagentID == nil && $0.id == meta?.callID }) {
                NativeApprovalView(approval: approval).padding(12)
            }
            if live, !snapshot.isBusy, session.capabilities.contains("thread.rewind"),
               let point = snapshot.rewindPoints.first(where: { $0.entryIndex == index }) {
                Button("Rewind conversation here", role: .destructive) { rewindPoint = point }
                    .font(.caption).padding(.horizontal, 16).padding(.bottom, 8)
            }
        }
    }

    private func approvalStack(_ approvals: [NativeApproval]) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            if approvals.count == 1 {
                NativeApprovalView(approval: approvals[0])
                    .padding(.horizontal, 12).padding(.vertical, 9)
            } else {
                Text("\(approvals.count) requests need your decision")
                    .font(.footnote.weight(.semibold)).padding(.horizontal, 16).padding(.top, 9)
                ScrollView {
                    LazyVStack(spacing: 8) {
                        ForEach(approvals, id: \.viewIdentity) { NativeApprovalView(approval: $0) }
                    }.padding(.horizontal, 12).padding(.vertical, 9)
                }.frame(maxHeight: 320)
            }
        }
        .background(ZLTheme.background)
        .overlay(alignment: .top) { Hairline() }
    }

    private func elicitationStack(_ elicitations: [NativeElicitation]) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            if elicitations.count > 2 {
                Text("\(elicitations.count) input requests")
                    .font(.footnote.weight(.semibold)).padding(.horizontal, 16).padding(.top, 8)
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(elicitations) { elicitation in elicitationRow(elicitation) }
                    }
                }.frame(maxHeight: 180)
            } else {
                ForEach(elicitations) { elicitation in elicitationRow(elicitation) }
            }
        }
        .background(ZLTheme.warning.opacity(0.07))
        .overlay(alignment: .top) { Hairline() }
    }

    private func elicitationRow(_ elicitation: NativeElicitation) -> some View {
        VStack(spacing: 0) {
            Button { composerFocused = false; selectedElicitationID = elicitation.id } label: {
                HStack(spacing: 10) {
                    Image(systemName: "hand.raised").foregroundStyle(ZLTheme.warning)
                    VStack(alignment: .leading, spacing: 3) {
                        Text("Input requested").font(.footnote.weight(.semibold))
                        Text(elicitation.message).font(.footnote).lineLimit(2)
                    }.frame(maxWidth: .infinity, alignment: .leading)
                    Image(systemName: "chevron.right")
                }
                .frame(minHeight: 44)
                .padding(.horizontal, 16).padding(.vertical, 7)
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("input-request-" + elicitation.id)
            Hairline()
        }
    }

    private var nativeControls: some View {
        VStack(spacing: 8) {
            if let review = session.editReview {
                DisclosureGroup(isExpanded: $reviewExpanded) {
                    HStack {
                    VStack(alignment: .leading) {
                        Text("Review Agent edits").font(.subheadline.weight(.semibold))
                        Text("\(review.changedFiles) \(review.changedFiles == 1 ? "file" : "files") · +\(review.linesAdded) −\(review.linesRemoved)")
                            .font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                    }
                    Spacer()
                    Button("Reject all", role: .destructive) { Task { await session.resolveEditReview("reject_all") } }
                    Button("Keep all") { Task { await session.resolveEditReview("keep_all") } }
                    }.disabled(session.state != .live)
                } label: {
                    Label("Edits · \(review.changedFiles) \(review.changedFiles == 1 ? "file" : "files") · +\(review.linesAdded) −\(review.linesRemoved)", systemImage: "square.and.pencil")
                        .font(.footnote).frame(minHeight: 44, alignment: .leading)
                }
            }
        }
        .padding(.horizontal, 12).padding(.vertical, 4)
        .background(ZLTheme.surface).overlay(alignment: .top) { Hairline() }
        .disabled(session.state != .live)
    }

    private var composer: some View {
        VStack(alignment: .leading, spacing: 8) {
            if session.state == .live, session.selectedThreadID == threadID,
               let settings = session.threadSettings {
                let agent = session.threads.first { $0.id == threadID }?.agentName ?? "Zed Agent"
                let selectedModel = settings.models.first { $0.id == "\(settings.providerID ?? "")\n\(settings.modelID ?? "")" }?.name ?? settings.modelID
                let model: String? = selectedModel ?? (settings.managedByAgent ? "Managed by the agent" : nil)
                Button { showingModelControls = true } label: {
                    Label(agent + (model.map { " · \($0)" } ?? ""), systemImage: "slider.horizontal.3")
                        .font(.caption).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                }.buttonStyle(.plain).accessibilityLabel("Agent settings: " + agent + (model.map { ", model \($0)" } ?? ""))
                    .padding(.horizontal, 12)
            }
            if !session.uploads.isEmpty { uploadChips }
            if !session.attachments.isEmpty || !session.contextPaths.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack {
                        ForEach(session.attachments) { image in
                            Menu {
                                if image.isImage {
                                    Button("Annotate") { editingAttachmentID = image.id; imageToReview = UIImage(data: image.data) }
                                }
                                Button("Remove", role: .destructive) { session.attachments.removeAll { $0.id == image.id } }
                            } label: { Label(image.name, systemImage: image.isImage ? "photo" : "doc.text") }
                        }
                        ForEach(Array(session.contextPaths).sorted(), id: \.self) { path in
                            Button { session.contextPaths.remove(path) } label: { Label(path, systemImage: "xmark.circle") }
                        }
                    }.font(.caption).padding(4)
                }.accessibilityIdentifier("prompt-attachments")
            }
            if !session.delivery.isEmpty && (session.pending != nil || session.state != .live) {
                Text(session.delivery).font(.caption).foregroundStyle(ZLTheme.muted)
                    .lineLimit(2).accessibilityIdentifier("delivery-status")
            }
            if session.pending != nil { uncertainDelivery }
            if let note = session.autopilotNote { autopilotNoteRow(note) }
            if session.draft.hasPrefix("/"), session.draft != dismissedSlashDraft, !session.draft.contains(where: { $0.isWhitespace }) {
                NativeSlashSuggestions(commands: session.commands, query: String(session.draft.dropFirst())) { command in
                    session.insertCommand(command); dismissedSlashDraft = session.draft
                    if let composerScope { composerLibrary.recordChoice(command.name, in: composerScope) }
                }.task { await session.refreshCommands() }
            }
            clipboardImageRow
            VStack(alignment: .leading, spacing: 0) {
                composerTextField.frame(maxWidth: .infinity, alignment: .leading)
                HStack(spacing: 8) {
                    Menu {
                        Section("Add to message") {
                            // A PhotosPicker inside a Menu never presents; the menu item raises a flag instead.
                            Button("Add image", systemImage: "photo.badge.plus") {
                                composerFocused = false; showingPhotoPicker = true
                            }
                            .disabled(!canAttachFiles || session.supportsImages == false)
                            .accessibilityIdentifier("composer-add-image")
                            Button(session.supportsUploads ? "File… (up to 25 MiB)" : "File…", systemImage: "doc.badge.plus") {
                                composerFocused = false; showingFileImporter = true
                            }
                            .disabled(!canAttachFiles)
                            .accessibilityIdentifier("composer-add-file")
                            Menu("Paste", systemImage: "doc.on.clipboard") {
                                Button("Image from phone", systemImage: "photo") { pasteImageFromPhone() }
                                    .disabled(!canAttachFiles || session.supportsImages == false)
                                Button("Text from phone", systemImage: "text.alignleft") {
                                    _ = appendToDraft(UIPasteboard.general.string ?? "")
                                }
                                .accessibilityIdentifier("paste-phone-text")
                                Button("Text from desktop", systemImage: "doc.on.doc") {
                                    composerFocused = false; showingRemoteClipboard = true
                                }
                            }
                            Button("Project context", systemImage: "folder.badge.plus") {
                                composerFocused = false; contextInitialTab = .files; showingContext = true
                            }
                        }
                        Menu("Commands and prompts", systemImage: "terminal") {
                            Button("Slash commands", systemImage: "terminal") {
                                composerFocused = false; showingCommands = true
                            }
                            Button("Saved prompts", systemImage: "bookmark") {
                                composerFocused = false; promptScope = composerScope
                            }
                            .disabled(composerScope == nil)
                            .accessibilityIdentifier("saved-prompts")
                            if !availablePinnedCommands.isEmpty {
                                Section("Pinned commands") {
                                    ForEach(availablePinnedCommands.prefix(4)) { command in
                                        Button("/\(command.name)", systemImage: "pin") {
                                            chooseSlashCommand(command, fromSheet: false)
                                        }
                                    }
                                }
                            }
                        }
                    } label: {
                        Image(systemName: "plus").font(.title3).frame(width: 44, height: 44)
                    }
                    .accessibilityLabel("Add to message or choose a slash command")
                    .accessibilityIdentifier("composer-add")
                    VoiceDraftButton(text: $session.draft, scope: "\(session.profile?.id.uuidString ?? "").\(session.targetID ?? "").\(session.instanceID ?? "").\(session.epoch ?? "").\(session.selectedThreadID ?? "")")
                    Spacer(minLength: 0)
                    sendOrStopButton
                }.padding(.horizontal, 4)
            }
            .padding(4)
            .background(ZLTheme.surface)
            .clipShape(RoundedRectangle(cornerRadius: 20))
            .overlay(RoundedRectangle(cornerRadius: 20).stroke(ZLTheme.line, lineWidth: 1))
        }
        .padding(.horizontal, 10).padding(.top, 6).padding(.bottom, 6)
        .background(ZLTheme.background)
        .overlay(alignment: .top) { Hairline() }
    }

    /// "📎 name" chips for files uploaded into the project: progress while uploading, tap to remove.
    private var uploadChips: some View {
        VStack(alignment: .leading, spacing: 4) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(session.uploads) { upload in uploadChip(upload) }
                }.padding(.horizontal, 4)
            }
            if let failure = session.uploads.compactMap(\.failure).last {
                Text(failure).font(.caption2).foregroundStyle(ZLTheme.warning).lineLimit(2).padding(.horizontal, 8)
            }
        }
        .accessibilityIdentifier("prompt-uploads")
    }

    private func uploadChip(_ upload: ComposerUpload) -> some View {
        Button { session.removeUpload(upload.id) } label: {
            HStack(spacing: 6) {
                Text("📎 " + upload.name).lineLimit(1).truncationMode(.middle)
                if upload.isUploading {
                    ProgressView(value: upload.progress).frame(width: 36)
                } else if upload.failure != nil {
                    Image(systemName: "exclamationmark.triangle").foregroundStyle(ZLTheme.warning)
                }
                Image(systemName: "xmark.circle.fill").foregroundStyle(ZLTheme.muted)
            }
            .font(.caption).padding(.horizontal, 10).frame(minHeight: 32)
            .background(ZLTheme.raised, in: Capsule())
            .frame(maxWidth: 240)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(uploadAccessibilityLabel(upload))
        .accessibilityHint("Removes this file from the message")
    }

    private func uploadAccessibilityLabel(_ upload: ComposerUpload) -> String {
        if let failure = upload.failure { return "\(upload.name), upload failed: \(failure)" }
        if upload.isUploading { return "\(upload.name), uploading \(Int(upload.progress * 100)) percent" }
        return "\(upload.name), attached"
    }

    /// System paste control, shown while the phone clipboard holds an image. It pastes without the
    /// "Allow Paste" prompt because the user taps the system button directly.
    @ViewBuilder private var clipboardImageRow: some View {
        if clipboardHasImage && canAttachFiles && session.supportsImages != false
            && session.state == .live && session.selectedThreadID == threadID {
            HStack(spacing: 8) {
                Label("Image on clipboard", systemImage: "photo.on.rectangle").font(.caption).foregroundStyle(ZLTheme.muted)
                Spacer(minLength: 0)
                PasteButton(supportedContentTypes: [.image]) { providers in
                    Task { @MainActor in
                        if let image = await loadPromptImage(from: providers) { imageToReview = image }
                        else { session.reportIssue("Clipboard does not contain a supported image.") }
                    }
                }
                .labelStyle(.titleAndIcon).buttonBorderShape(.capsule).controlSize(.small)
                Button { clipboardHasImage = false } label: {
                    Image(systemName: "xmark").font(.caption).frame(width: 32, height: 32)
                }.buttonStyle(.plain).accessibilityLabel("Hide clipboard image suggestion")
            }.padding(.horizontal, 12)
        }
    }

    private func pasteImageFromPhone() {
        let scope = session.operationScope
        Task { @MainActor in
            let image: UIImage? = await loadPhoneClipboardImage()
            guard scope == session.operationScope else { return }
            if let image { imageToReview = image }
            else { session.reportIssue("Clipboard does not contain a supported image (PNG, JPEG, HEIC or WebP).") }
        }
    }

    /// Text, attachments or finished uploads, and no upload still running.
    private var hasSendableContent: Bool {
        if session.uploads.contains(where: { $0.isUploading }) { return false }
        let hasText: Bool = !session.draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let hasUploads: Bool = session.uploads.contains(where: { $0.ref != nil })
        return hasText || !session.attachments.isEmpty || !session.contextPaths.isEmpty || hasUploads
    }

    /// New bridges take any file into the project (project.upload.*); older ones take small attachments.
    private var canAttachFiles: Bool {
        session.supportsUploads || session.capabilities.contains("thread.attachments")
    }

    private func importPromptFile(_ result: Result<URL, Error>) {
        switch result {
        case .failure(let error):
            session.reportIssue("File unavailable: " + error.localizedDescription)
        case .success(let url) where session.supportsUploads:
            switch readUploadFile(url) {
            case .success(let file): session.addUpload(fileName: file.name, mimeType: file.mimeType, data: file.data)
            case .failure(let message): session.reportIssue(message)
            }
        case .success(let url):
            switch readPromptFile(url) {
            case .image(let image): imageToReview = image
            case .text(let name, let mimeType, let data): session.addTextFile(name: name, mimeType: mimeType, data: data)
            case .failure(let message): session.reportIssue(message)
            }
        }
    }

    /// A scheduled message is plain text: the gateway sends it later through the autopilot.
    private var canScheduleDraft: Bool {
        guard session.state == .live, !session.demoPreview, let profile = session.profile,
              session.targetID != nil, session.selectedThreadID == threadID,
              extras.autopilotStatus(gatewayID: profile.gatewayID) != nil else { return false }
        return session.attachments.isEmpty && session.contextPaths.isEmpty && session.uploads.isEmpty
    }

    @ViewBuilder private var sendLaterSheet: some View {
        if let profile = session.profile, let targetID = session.targetID {
            let scheduled: String = threadID
            ContinueAtSheet(
                threadTitle: session.threads.first { $0.id == scheduled }?.title ?? "Тред",
                defaultText: "",
                heading: "Отправить позже",
                note: "Gateway отправит это сообщение в выбранное время. Если агент будет занят, оно встанет в очередь. Не дальше 7 дней.",
                initialText: session.draft,
                startsAsSeries: sendLaterAsSeries,
                fiveHourReset: {
                    await extras.fiveHourReset(profile: profile, agent: session.threads.first { $0.id == scheduled }?.agentName)
                },
                scheduleSeries: { date, series in
                    let failure: String? = await extras.scheduleSeriesFailure(profile: profile, targetID: targetID, threadID: scheduled, at: date, series: series)
                    if failure == nil {
                        if session.selectedThreadID == scheduled { session.draft = "" }
                        session.showAutopilotNote("Серия из \(series.total) сообщений запланирована на \(ExtrasFormat.time(date)). Отменить можно в Сводке.")
                    }
                    return failure
                }
            ) { date, text in
                guard let text else { return "Напишите текст сообщения." }
                do {
                    try await extras.schedule(profile: profile, targetID: targetID, threadID: scheduled, at: date, text: text)
                    if session.selectedThreadID == scheduled { session.draft = "" }
                    session.showAutopilotNote("Сообщение запланировано на \(ExtrasFormat.time(date)). Отменить можно в Сводке.")
                    await extras.loadThreadNotes(profile: profile, targetID: targetID, threadID: scheduled)
                    return nil
                } catch { return AutopilotText.failure(error) }
            }
        }
    }

    private var composerTextField: some View {
        TextField("Message Zed Agent…", text: $session.draft, axis: .vertical)
            .lineLimit(1...8).padding(.horizontal, 11).padding(.top, 6).padding(.bottom, 2)
            .focused($composerFocused)
            .submitLabel(.send)
            .onSubmit { sendAndDismissKeyboard() }
            .accessibilityLabel("Message to native Zed Agent")
            .accessibilityIdentifier("composer")
    }

    /// One button: tap does the usual thing (Send, or Stop while a turn runs and nothing is
    /// written), holding it opens every other way to send.
    private var sendOrStopButton: some View {
        Menu {
            sendMenuItems
        } label: {
            sendButtonLabel
        } primaryAction: {
            if showsStop { stopTurn() } else { sendAndDismissKeyboard() }
        }
        .accessibilityLabel(showsStop ? "Stop current turn" : session.canSteer ? "Steer" : session.canCancel ? "Добавить в очередь" : "Send")
        .accessibilityHint("Удерживайте, чтобы выбрать способ отправки")
        .accessibilityIdentifier(showsStop ? "stop-current-turn" : session.canSteer ? "steer-prompt" : session.canCancel ? "queue-prompt" : "send-prompt")
    }

    private var showsStop: Bool { session.canCancel && !hasSendableContent }

    @ViewBuilder private var sendButtonLabel: some View {
        if showsStop {
            Image(systemName: "stop.fill")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(ZLTheme.danger)
                .frame(width: 32, height: 32)
                .background(ZLTheme.danger.opacity(0.12), in: Circle())
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        } else {
            // Dimmed, not disabled: the menu stays reachable with an empty field.
            Image(systemName: "arrow.up").font(.headline)
                .foregroundStyle(ZLTheme.background)
                .frame(width: 44, height: 44)
                .background(ZLTheme.ink, in: Circle())
                .opacity(session.canSend && hasSendableContent ? 1 : 0.35)
        }
    }

    @ViewBuilder private var sendMenuItems: some View {
        if session.canSend && hasSendableContent {
            if session.canCancel {
                if session.canSteer {
                    Button("Steer", systemImage: "arrow.turn.up.right") { sendAndDismissKeyboard(steering: true) }
                }
                if session.capabilities.contains("thread.queue.send_now") {
                    Button("Прервать и отправить", systemImage: "bolt") { sendAndDismissKeyboard(interrupting: true, steering: false) }
                }
                Button("В очередь", systemImage: "text.badge.plus") { sendAndDismissKeyboard(steering: false) }
            } else {
                Button("Отправить", systemImage: "arrow.up") { sendAndDismissKeyboard() }
            }
        }
        if canScheduleDraft {
            Button("Отправить позже…", systemImage: "clock") { openSendLater(series: false) }
            Button("Серия по кругу…", systemImage: "repeat") { openSendLater(series: true) }
        }
        if session.canCancel {
            Button("Остановить агента", systemImage: "stop.fill", role: .destructive) { stopTurn() }
        }
    }

    private func openSendLater(series: Bool) {
        composerFocused = false
        sendLaterAsSeries = series
        showingSendLater = true
    }

    private func stopTurn() {
        composerFocused = false
        Task { await session.cancelCurrentTurn() }
    }

    private var agentProgress: some View {
        HStack(spacing: 5) {
            if session.state == .live, !session.liveActivity.isCompacting {
                BlinkingDot(color: ZLTheme.focus, size: 7)
            } else {
                Image(systemName: session.state != .live ? "pause.circle" : "arrow.triangle.2.circlepath")
                    .foregroundStyle(session.state == .live ? ZLTheme.focus : ZLTheme.warning)
            }
            Text(session.state == .live ? session.liveActivity.displayText : "Last known: " + session.liveActivity.displayText)
                .foregroundStyle(ZLTheme.muted).lineLimit(1)
        }
        .font(.caption2)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("agent-working-indicator")
    }

    private func sendAndDismissKeyboard(interrupting: Bool = false, steering: Bool? = nil) {
        guard session.canSend, hasSendableContent else { return }
        composerFocused = false
        let shouldSteer = steering ?? session.canSteer
        Task { await session.send(interrupting: interrupting, steering: shouldSteer) }
    }

    @discardableResult private func appendToDraft(_ text: String) -> Bool {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            session.reportIssue("No text is available to paste into this message.")
            return false
        }
        let separator = session.draft.isEmpty ? "" : "\n"
        guard (session.draft + separator + text).utf8.count <= 16_384,
              !text.unicodeScalars.contains(where: {
                  ($0.value < 32 && $0.value != 9 && $0.value != 10 && $0.value != 13) || $0.value == 127
              }) else {
            session.reportIssue("Use plain text up to 16 KiB without control characters.")
            return false
        }
        let current = session.draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !session.commands.contains(where: { $0.execution == "local" && current == "/" + $0.name }) else {
            session.reportIssue("Run the local slash command separately before adding prompt text.")
            return false
        }
        session.draft += separator + text
        composerFocused = true
        return true
    }

    private func chooseSlashCommand(_ command: NativeCommand, fromSheet: Bool) {
        guard let composerScope,
              session.commands.contains(where: { $0.name == command.name }) else {
            session.reportIssue("This command is no longer available in the selected Zed thread.")
            return
        }
        let current = session.draft.trimmingCharacters(in: .whitespacesAndNewlines)
        if current.isEmpty || current.hasPrefix("/") && !current.contains(where: \.isWhitespace) {
            session.insertCommand(command)
            dismissedSlashDraft = session.draft
            composerLibrary.recordChoice(command.name, in: composerScope)
            if fromSheet { focusComposerAfterCommand = true }
            else { composerFocused = true }
        } else {
            pendingCommandReplacement = command
            if !fromSheet { showingCommandReplacement = true }
        }
    }

    /// The gateway's reply to a `/auto …` command; the command never reached the agent.
    private func autopilotNoteRow(_ note: String) -> some View {
        HStack(spacing: 8) {
            Label(note, systemImage: "bolt.circle")
                .font(.caption).foregroundStyle(ZLTheme.ink)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button { session.dismissAutopilotNote() } label: { Image(systemName: "xmark").frame(width: 32, height: 32) }
                .accessibilityLabel("Скрыть")
        }
        .padding(.horizontal, 12)
        .accessibilityIdentifier("autopilot-command-note")
    }

    private var uncertainDelivery: some View {
        HStack(spacing: 14) {
            Text("Delivery needs review").font(.caption.monospaced()).foregroundStyle(ZLTheme.warning)
            Spacer()
            Button("Check") { Task { await session.reconcilePending() } }
                .accessibilityIdentifier("check-request-status")
            if session.pending?.text != nil {
                Button("Retry") { Task { await session.retryPending() } }
                    .accessibilityIdentifier("retry-same-request")
            }
            Button("Clear") { showingClearConfirmation = true }
        }
        .font(.caption)
    }
}

private struct ConversationSearchSheet: View {
    @EnvironmentObject private var session: SessionManager
    let threadID: String
    let onSelect: (Int) -> Void
    @State private var query = ""
    @State private var loadingHistory = false

    private var snapshot: ThreadSnapshot? {
        if let snapshot = session.snapshot, snapshot.threadID == threadID { return snapshot }
        return session.cachedConversation(threadID)?.displaySnapshot(visibleCount: 128)
    }

    private var matches: [Int] {
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let snapshot, needle.count >= 2 else { return [] }
        return Array(snapshot.entries.indices.filter {
            snapshot.entries[$0].localizedCaseInsensitiveContains(needle)
        }.prefix(100))
    }

    var body: some View {
        NavigationStack {
            List {
                if let snapshot {
                    Section {
                        Text("Searching messages \(snapshot.entries.isEmpty ? 0 : snapshot.entryStartIndex + 1)–\(snapshot.entryStartIndex + snapshot.entries.count) of \(snapshot.totalEntries). \(snapshot.hasOlderEntries ? "Load earlier messages below." : "All messages are loaded.")")
                            .font(.footnote).foregroundStyle(ZLTheme.muted)
                    }
                    if query.trimmingCharacters(in: .whitespacesAndNewlines).count < 2 {
                        Text("Enter at least two characters to search loaded messages.")
                            .foregroundStyle(ZLTheme.muted)
                    } else if matches.isEmpty {
                        ContentUnavailableView("No matches in loaded messages", systemImage: "magnifyingglass")
                    } else {
                        ForEach(matches, id: \.self) { offset in
                            Button {
                                onSelect(snapshot.entryStartIndex + offset)
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text("Message \(snapshot.entryStartIndex + offset + 1)")
                                        .font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                                    Text(snapshot.entries[offset]).lineLimit(3)
                                        .foregroundStyle(ZLTheme.ink)
                                }.frame(maxWidth: .infinity, alignment: .leading)
                            }.accessibilityIdentifier("conversation-search-result-\(snapshot.entryStartIndex + offset)")
                        }
                    }
                    if snapshot.hasOlderEntries && session.state == .live && session.selectedThreadID == threadID {
                        Button {
                            loadingHistory = true
                            Task {
                                await session.loadEarlierHistory()
                                loadingHistory = false
                            }
                        } label: {
                            if loadingHistory { ProgressView("Loading earlier messages…") }
                            else { Label("Load earlier messages", systemImage: "arrow.up.doc") }
                        }.disabled(loadingHistory).accessibilityIdentifier("search-earlier-messages")
                    }
                } else {
                    ContentUnavailableView("Conversation unavailable", systemImage: "bubble.left")
                }
            }
            .searchable(text: $query, prompt: "Search messages")
            .navigationTitle("Find in conversation")
            .navigationBarTitleDisplayMode(.inline)
            .accessibilityIdentifier("conversation-search")
        }
    }
}

private enum WorkspaceTab: String, CaseIterable, Identifiable {
    case files = "Files", changes = "Changes", terminal = "Terminal", debug = "Debug", activity = "Activity"
    var id: String { rawValue }
}

private struct NativeContextSheet: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @State private var tab: WorkspaceTab
    @State private var activityExpanded = true
    @State private var selectedDiffLine: Int? = nil

    init(initialTab: WorkspaceTab = .files) { _tab = State(initialValue: initialTab) }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                SessionIssueBanner()
                if session.workspaceLoading { ProgressView().controlSize(.small).accessibilityLabel("Loading workspace") }
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 4) {
                        ForEach(WorkspaceTab.allCases) { item in
                            Button {
                                dismissZedLinkKeyboard()
                                tab = item
                            } label: {
                                Text(item.rawValue).font(.caption.weight(tab == item ? .semibold : .regular))
                                    .padding(.horizontal, 8).frame(minWidth: 44, minHeight: 44)
                                    .overlay(alignment: .bottom) {
                                        if tab == item { Rectangle().fill(ZLTheme.ink).frame(height: 2) }
                                    }
                            }
                            .buttonStyle(.plain)
                            .accessibilityAddTraits(tab == item ? .isSelected : [])
                            .accessibilityIdentifier("workspace-" + item.rawValue.lowercased())
                        }
                    }.padding(.horizontal, 8)
                }
                Hairline()
                Group {
                    switch tab {
                    case .files:
                        if session.capabilities.contains("project.files") {
                            ProjectFileBrowser()
                        } else {
                            ContentUnavailableView("Files unavailable", systemImage: "folder", description: Text("Enable project file access in desktop ZedLink settings."))
                        }
                    case .changes:
                        changes
                    case .terminal:
                        NativeTerminalScreen(embedded: true)
                    case .debug:
                        debugger
                    case .activity:
                        ScrollView {
                            if let snapshot = session.snapshot {
                                ActivityPanel(snapshot: snapshot, expanded: $activityExpanded).padding(12)
                            } else {
                                ContentUnavailableView("No activity", systemImage: "clock")
                            }
                        }
                    }
                }.frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            .background(ZLTheme.background)
            .navigationTitle("Workspace").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { dismissZedLinkKeyboard(); dismiss() } label: { Image(systemName: "xmark") }
                        .accessibilityLabel("Close workspace").accessibilityIdentifier("close-workspace")
                }
            }
            .task(id: tab) { await session.loadProjectContext(page: WorkspacePage(rawValue: tab.rawValue.lowercased())) }
            .onChange(of: session.changesRevision) { _, _ in selectedDiffLine = nil }
        }
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
    }

    private var changes: some View {
        let diffIndex = ReviewIndex(session.diffContent)
        return VStack(spacing: 0) {
            HStack {
                Button("Refresh diff") { Task { await session.loadDiff() } }
                    .disabled(session.state != .live || !session.capabilities.contains("changes.diff") || session.changesRevision == nil || session.diffLoading)
                Spacer()
                Text("\(session.changes.count) files").font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
            }.padding(12)
            if !session.changes.isEmpty {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(session.changes) { change in
                            let section = diffIndex.sections.first { $0.title == change.id }
                            let nextStart = section.flatMap { match in diffIndex.sections.first { $0.id > match.id }?.id } ?? (diffIndex.lines.count + 1)
                            let loadedLines = section.map { match in diffIndex.lines.filter { $0.id >= match.id && $0.id < nextStart } } ?? []
                            let added = loadedLines.filter { $0.kind == .added }.count
                            let removed = loadedLines.filter { $0.kind == .removed }.count
                            HStack(spacing: 8) {
                                Button {
                                    selectedDiffLine = section?.id
                                } label: {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(change.id).font(.footnote.monospaced()).lineLimit(2)
                                        Text("\(change.status) · \(change.staging)" + (section == nil ? "" : " · +\(added) −\(removed) in loaded diff"))
                                            .font(.caption).foregroundStyle(ZLTheme.muted)
                                    }.frame(maxWidth: .infinity, alignment: .leading)
                                }.buttonStyle(.plain).disabled(section == nil)
                                Button(change.staging == "staged" ? "Unstage" : "Stage") { Task { await session.mutateChange(change) } }
                                    .font(.caption).disabled(session.state != .live || !session.capabilities.contains(change.staging == "staged" ? "changes.unstage" : "changes.stage"))
                            }.padding(.horizontal, 12).frame(minHeight: 52)
                            Hairline()
                        }
                    }
                }.frame(maxHeight: 188)
            }
            if session.diffLoading { ProgressView("Loading diff…").frame(maxHeight: .infinity) }
            else if !session.capabilities.contains("changes.snapshot") {
                ContentUnavailableView("Changes unavailable", systemImage: "lock")
            } else if session.changes.isEmpty {
                ContentUnavailableView("No working tree changes", systemImage: "checkmark.circle")
            } else if session.diffContent.isEmpty {
                ContentUnavailableView("Review changes", systemImage: "doc.text", description: Text("Choose Refresh diff to load the current native revision."))
            } else {
                CodeReviewView(content: session.diffContent, title: "Changes", diff: true, truncated: session.diffTruncated, initialLine: selectedDiffLine)
                    .id(selectedDiffLine)
            }
        }
    }

    private var debugger: some View {
        List {
                Section("Debugger") {
                    if !session.capabilities.contains("debugger.catalog") {
                        Text("Enable Start Configured Debuggers in desktop ZedLink settings.")
                            .font(.caption).foregroundStyle(.secondary)
                    } else if session.debuggerCatalog.isEmpty {
                        Text("No configured Zed debuggers are available for this project.").foregroundStyle(.secondary)
                    }
                    ForEach(session.debuggerCatalog) { scenario in
                        Button {
                            Task { await session.launchDebugger(scenario) }
                        } label: {
                            HStack { Text(scenario.label); Spacer(); Text(scenario.adapter.uppercased()).font(.caption.monospaced()).foregroundStyle(.secondary) }
                        }
                        .disabled(session.state != .live || !session.capabilities.contains("debugger.launch"))
                    }
                    if !session.capabilities.contains("debugger.snapshot") {
                        Text("Enable View Debugger Sessions in desktop ZedLink settings.")
                            .font(.caption).foregroundStyle(.secondary)
                    } else if session.debuggerSessions.isEmpty {
                        Text("No debugger session is running in this Zed project.").foregroundStyle(.secondary)
                    }
                    ForEach(session.debuggerSessions) { debugger in
                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                VStack(alignment: .leading) {
                                    Text(debugger.label)
                                    Text(debugger.adapter).font(.caption.monospaced()).foregroundStyle(.secondary)
                                }
                                Spacer()
                                if !debugger.terminated {
                                    Menu("Session") {
                                        if debugger.canRestart {
                                            Button("Restart") { Task { await session.controlDebugger(debugger, action: "restart") } }
                                        }
                                        Button("Stop", role: .destructive) { Task { await session.controlDebugger(debugger, action: "stop") } }
                                    }.disabled(session.state != .live || !session.capabilities.contains("debugger.control"))
                                }
                            }
                            ForEach(debugger.threads) { thread in
                                HStack {
                                    VStack(alignment: .leading) {
                                        Text(thread.name)
                                        Text(thread.status.uppercased()).font(.caption.monospaced()).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Menu("Controls") {
                                        if thread.status == "running" {
                                            Button("Pause") { Task { await session.controlDebugger(debugger, action: "pause", thread: thread) } }
                                        } else if thread.status == "stopped" {
                                            Button("Continue") { Task { await session.controlDebugger(debugger, action: "continue", thread: thread) } }
                                            Button("Step over") { Task { await session.controlDebugger(debugger, action: "step_over", thread: thread) } }
                                            Button("Step into") { Task { await session.controlDebugger(debugger, action: "step_in", thread: thread) } }
                                            Button("Step out") { Task { await session.controlDebugger(debugger, action: "step_out", thread: thread) } }
                                            if debugger.canStepBack {
                                                Button("Step back") { Task { await session.controlDebugger(debugger, action: "step_back", thread: thread) } }
                                            }
                                        }
                                    }.disabled(session.state != .live || !session.capabilities.contains("debugger.control"))
                                }
                            }
                        }
                    }
                }
        }.scrollContentBackground(.hidden)
            .refreshable { await session.loadProjectContext(page: .debug) }
    }
}

private struct ActivityPanel: View {
    @EnvironmentObject private var session: SessionManager
    let snapshot: ThreadSnapshot
    @Binding var expanded: Bool

    private var items: [NativeEntryPresentation] {
        snapshot.activityEntries.enumerated().map { NativeEntryPresentation($0.element, index: $0.offset) }
    }
    private var reasoning: [String] { items.flatMap(\.reasoning) }
    private var tools: [NativeEntryPresentation] { items.filter { $0.kind == .tool } }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button { withAnimation(.easeInOut(duration: 0.16)) { expanded.toggle() } } label: {
                HStack(spacing: 8) {
                    if snapshot.isBusy { BlinkingDot(color: ZLTheme.focus, size: 8) }
                    else { Image(systemName: "clock.arrow.circlepath").foregroundStyle(ZLTheme.muted) }
                    Text(snapshot.isBusy ? session.liveActivity.displayText : "Recent activity").font(.subheadline.weight(.semibold))
                    Spacer()
                    Text(snapshot.isBusy ? "LIVE" : "DONE").font(.caption2.monospaced())
                        .foregroundStyle(snapshot.isBusy ? ZLTheme.focus : ZLTheme.muted)
                    Image(systemName: expanded ? "chevron.up" : "chevron.down").font(.caption)
                }
                .padding(11).contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if expanded {
                Hairline()
                VStack(alignment: .leading, spacing: 12) {
                    if reasoning.isEmpty && tools.isEmpty {
                        Text("Waiting for reasoning or tool activity shared by native Zed…")
                            .font(.footnote).foregroundStyle(ZLTheme.muted)
                    }
                    ForEach(Array(reasoning.enumerated()), id: \.offset) { _, value in
                        VStack(alignment: .leading, spacing: 5) {
                            SectionLabel("Reasoning shared by Zed")
                            NativeMarkdownView(markdown: value)
                        }
                    }
                    ForEach(tools) { tool in
                        HStack {
                            Image(systemName: "wrench.and.screwdriver")
                            Text(tool.toolName ?? "Zed tool").lineLimit(1)
                            Spacer()
                            Text(tool.toolStatus ?? "Updated").font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                        }
                        .font(.footnote)
                    }
                    if snapshot.activityTruncated {
                        Text("Earlier activity is omitted from this live window.")
                            .font(.caption).foregroundStyle(ZLTheme.muted)
                    }
                }
                .padding(12)
            }
        }
        .background(ZLTheme.surface)
        .overlay(Rectangle().stroke(ZLTheme.line, lineWidth: 1))
        .accessibilityIdentifier("live-activity")
    }
}

/// Compare raw entries before parsing Markdown, so unchanged transcript rows stay idle while streaming.
struct NativeEntryView: View, Equatable {
    let markdown: String
    let index: Int
    let thinkingLive: Bool
    var time: NativeEntryTime? = nil

    static func == (left: Self, right: Self) -> Bool {
        left.index == right.index && left.thinkingLive == right.thinkingLive && left.markdown == right.markdown
            && left.time == right.time
    }

    var body: some View {
        NativeMessageView(message: NativeEntryPresentation(markdown, index: index), thinkingLive: thinkingLive,
                          time: time)
    }
}

struct NativeMessageView: View, Equatable {
    let message: NativeEntryPresentation
    let thinkingLive: Bool
    var time: NativeEntryTime? = nil

    static func == (left: Self, right: Self) -> Bool {
        left.message == right.message && left.thinkingLive == right.thinkingLive && left.time == right.time
    }

    /// The sender and the time: when a message was written, when an answer was last extended.
    private var heading: some View {
        HStack(spacing: 8) {
            SectionLabel(message.label)
            if let time {
                Text(ExtrasFormat.time(message.kind == .user ? time.at : time.updatedAt))
                    .font(.caption.monospacedDigit()).foregroundStyle(ZLTheme.muted)
                    .accessibilityIdentifier("message-time-\(message.id)")
            }
        }
    }

    private var selectableText: String {
        ([message.body] + message.reasoning).filter { !$0.isEmpty }.joined(separator: "\n\n")
    }

    /// Actions sit under the message, where reading ends.
    @ViewBuilder private var footer: some View {
        if !selectableText.isEmpty {
            HStack(spacing: 4) {
                if message.kind == .user { Spacer(minLength: 0) }
                CopyButton(text: selectableText, label: "Copy entire message")
                    .accessibilityIdentifier("copy-message-\(message.id)")
                if message.kind == .assistant && !message.body.isEmpty {
                    ForkAnswerButton(answer: message.body)
                        .accessibilityIdentifier("fork-message-\(message.id)")
                }
                if message.kind != .user { Spacer(minLength: 0) }
            }
        }
    }

    var body: some View { content }

    @ViewBuilder private var content: some View {
        switch message.kind {
        case .user:
            HStack {
                Spacer(minLength: 42)
                VStack(alignment: .leading, spacing: 7) {
                    heading
                    NativeMarkdownView(markdown: message.body)
                    footer
                }
                .padding(.horizontal, 14).padding(.vertical, 11)
                .background(ZLTheme.raised)
            }
            .padding(.horizontal, 14).padding(.vertical, 12)
        case .tool:
            ToolMessageView(message: message, copyText: selectableText).padding(.horizontal, 14).padding(.vertical, 10)
        default:
            VStack(alignment: .leading, spacing: 10) {
                heading
                    .frame(maxWidth: .infinity, alignment: .leading)
                ForEach(Array(message.reasoning.enumerated()), id: \.offset) { _, thought in
                    ThinkingDisclosure(thought: thought, live: thinkingLive)
                }
                if !message.body.isEmpty { NativeMarkdownView(markdown: message.body) }
                footer
            }
            .padding(.horizontal, 16).padding(.vertical, 14)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

private struct ThinkingDisclosure: View {
    let thought: String
    let live: Bool
    @State private var expanded: Bool
    @Environment(\.transcriptScroll) private var transcriptScroll

    init(thought: String, live: Bool) {
        self.thought = thought
        self.live = live
        // Thoughts are open by default, finished or not; the reader's own choice stays until the row goes away.
        _expanded = State(initialValue: true)
    }

    var body: some View {
        DisclosureGroup(isExpanded: Binding(get: { expanded }, set: { transcriptScroll?.holdForExpansion(); expanded = $0 })) {
            NativeMarkdownView(markdown: thought).padding(.top, 8)
        } label: {
            HStack(spacing: 7) {
                if live {
                    ProgressView().controlSize(.mini).tint(ZLTheme.focus)
                }
                Text(live ? "Thinking" : "Thinking · complete")
            }
        }
        .font(.footnote)
        .tint(ZLTheme.muted)
        .padding(.vertical, 8)
        .padding(.horizontal, 10)
        .background(ZLTheme.surface)
        .overlay(alignment: .leading) { Rectangle().fill(ZLTheme.line).frame(width: 2) }
        .onChange(of: live) { _, active in if active { expanded = true } }
    }
}

private struct ToolMessageView: View {
    let message: NativeEntryPresentation
    let copyText: String
    @State private var expanded = false
    @Environment(\.transcriptScroll) private var transcriptScroll

    var body: some View {
        VStack(alignment: .leading, spacing: 9) {
            HStack(spacing: 0) {
                Button { transcriptScroll?.holdForExpansion(); expanded.toggle() } label: {
                    HStack(spacing: 9) {
                        Image(systemName: "terminal").foregroundStyle(ZLTheme.muted)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(message.toolName ?? "Zed tool").font(.subheadline.weight(.medium)).lineLimit(2)
                            Text(message.toolStatus ?? "Native tool activity")
                                .font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                        }
                        Spacer()
                        Image(systemName: expanded ? "chevron.up" : "chevron.down").font(.caption)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain).frame(maxWidth: .infinity, minHeight: 44)
                .accessibilityLabel(expanded ? "Hide tool details" : "Show tool details")
            }
            if expanded {
                Hairline()
                NativeMarkdownView(markdown: message.body)
                if !copyText.isEmpty {
                    CopyButton(text: copyText, label: "Copy entire message")
                        .accessibilityIdentifier("copy-message-\(message.id)")
                }
            }
        }
        .padding(12).background(ZLTheme.surface)
        .overlay(Rectangle().stroke(ZLTheme.line, lineWidth: 1))
    }
}

struct NativeApprovalView: View {
    @EnvironmentObject private var session: SessionManager
    let approval: NativeApproval
    @State private var expanded = false
    @State private var showingOtherChoices = false

    private var oneTimeChoices: [NativeApprovalDecision] {
        guard approval.authorizationKind == "permission_grant" else { return [] }
        return approval.decisions.filter { $0.optionKind == "allow_once" || $0.optionKind == "reject_once" }
    }

    private var otherChoices: [NativeApprovalDecision] {
        approval.decisions.filter { !oneTimeChoices.contains($0) }
    }

    private var scopes: [String] {
        var seen = Set<String>()
        return otherChoices.compactMap { choice in
            guard choice.action != nil, seen.insert(choice.label).inserted else { return nil }
            return choice.label
        }
    }

    private var otherChoiceTitle: String {
        otherChoices.allSatisfy { $0.optionKind.hasSuffix("always") } ? "Remember a choice…" : "More choices…"
    }

    private func unavailable(_ choice: NativeApprovalDecision) -> Bool {
        session.state != .live || session.resolvingApprovals.contains(approval.id) ||
        !session.capabilities.contains("approval.respond") ||
        (approval.detailsTruncated && (!choice.isRejecting || approval.authorizationKind == "action_choice"))
    }

    private func decisionButton(_ choice: NativeApprovalDecision, title: String, primary: Bool = false) -> some View {
        Button {
            dismissZedLinkKeyboard()
            Task { await session.respond(to: approval, with: choice) }
        } label: {
            HStack(spacing: 7) {
                if approval.authorizationKind == "permission_grant" {
                    Image(systemName: choice.isRejecting ? "xmark" : "checkmark")
                        .font(.caption.weight(.bold))
                }
                Text(title).lineLimit(2).fixedSize(horizontal: false, vertical: true)
            }
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(primary ? ZLTheme.background : ZLTheme.ink)
            .frame(maxWidth: .infinity, minHeight: 44)
            .padding(.horizontal, 6)
            .background(primary ? ZLTheme.ink : ZLTheme.raised, in: RoundedRectangle(cornerRadius: 10))
            .overlay(RoundedRectangle(cornerRadius: 10).stroke(primary ? ZLTheme.ink : ZLTheme.line, lineWidth: 1))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(unavailable(choice))
        .accessibilityLabel(approval.authorizationKind == "permission_grant" && choice.optionKind == "allow_once" ? "Allow once" : approval.authorizationKind == "permission_grant" && choice.optionKind == "reject_once" ? "Deny once" : choice.displayLabel)
        .accessibilityHint(choice.optionKind.hasSuffix("always") ? "Saves this permission choice in desktop Zed" : choice.optionKind.hasSuffix("once") ? "Applies to this request only" : "Choose this native Zed action")
        .accessibilityIdentifier("approval-choice-" + choice.id)
    }

    private var remainingChoices: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(scopes, id: \.self) { scope in
                VStack(alignment: .leading, spacing: 5) {
                    Text(scope).font(.footnote).foregroundStyle(ZLTheme.muted)
                        .fixedSize(horizontal: false, vertical: true)
                    VStack(spacing: 8) {
                        ForEach(otherChoices.filter { $0.label == scope && $0.action != nil }) { choice in
                            decisionButton(choice, title: choice.action == "allow" ? "Allow" : choice.action == "deny" ? "Deny" : choice.displayLabel)
                        }
                    }
                }
            }
            ForEach(otherChoices.filter { $0.action == nil }) { choice in
                decisionButton(choice, title: choice.displayLabel)
            }
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label(approval.authorizationKind == "action_choice" ? "Action needed" : "Permission needed", systemImage: "hand.raised")
                .font(.footnote.weight(.semibold)).foregroundStyle(ZLTheme.warning)
            Text(approval.display)
                .font(.subheadline.weight(.medium))
                .lineLimit(expanded ? nil : 3)
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
            HStack(spacing: 10) {
                Text(approval.toolName).font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                    .lineLimit(1)
                Spacer(minLength: 0)
                Button(expanded ? "Hide details" : "Review details", systemImage: expanded ? "chevron.up" : "chevron.down") {
                    expanded.toggle()
                }.font(.caption).frame(minHeight: 44)
            }
            if let input = approval.rawInput, expanded {
                ScrollView([.horizontal, .vertical]) {
                    Text(input).font(.caption.monospaced()).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(maxHeight: 160)
                .padding(8).background(ZLTheme.raised, in: RoundedRectangle(cornerRadius: 8))
            }
            if approval.detailsTruncated {
                Label(approval.authorizationKind == "action_choice"
                      ? "Details are incomplete. Resolve this request in desktop Zed."
                      : "Details are incomplete. Allow is unavailable until the full request can be reviewed.",
                      systemImage: "exclamationmark.triangle")
                    .font(.caption).foregroundStyle(ZLTheme.warning)
            }
            if session.resolvingApprovals.contains(approval.id) { ProgressView("Sending decision…") }
            if approval.decisions.isEmpty {
                Text("Update patched Zed to resolve this request remotely.")
                    .font(.caption2).foregroundStyle(ZLTheme.muted)
            } else {
                if !oneTimeChoices.isEmpty {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 8) {
                            ForEach(oneTimeChoices) { choice in
                                decisionButton(choice,
                                               title: choice.isRejecting ? "Deny once" : "Allow once",
                                               primary: !choice.isRejecting)
                                    .frame(minWidth: 140)
                            }
                        }
                        VStack(spacing: 8) {
                            ForEach(oneTimeChoices) { choice in
                                decisionButton(choice,
                                               title: choice.isRejecting ? "Deny once" : "Allow once",
                                               primary: !choice.isRejecting)
                            }
                        }
                    }
                }
                if !otherChoices.isEmpty {
                    if oneTimeChoices.isEmpty {
                        remainingChoices
                    } else {
                        DisclosureGroup(isExpanded: $showingOtherChoices) {
                            remainingChoices.padding(.top, 7)
                        } label: {
                            Text(otherChoiceTitle)
                                .font(.footnote.weight(.medium))
                                .frame(minHeight: 44, alignment: .leading)
                        }
                        .tint(ZLTheme.ink)
                    }
                }
            }
        }
        .padding(14).frame(maxWidth: .infinity, alignment: .leading)
        .background(ZLTheme.surface, in: RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(ZLTheme.line, lineWidth: 1))
        .accessibilityIdentifier("native-approval")
    }
}

private struct NativeElicitationView: View {
    @EnvironmentObject private var session: SessionManager
    let elicitation: NativeElicitation
    @State private var values: [String: String] = [:]
    @State private var selections: [String: Set<String>] = [:]
    @State private var validation = ""
    private var submitting: Bool { session.isRespondingToElicitation(elicitation.id) }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("INPUT REQUESTED").font(.caption2.monospaced().weight(.semibold)).foregroundStyle(ZLTheme.warning)
            Text(elicitation.message).font(.subheadline.weight(.semibold))
            if let url = elicitation.url, let destination = URL(string: url) { Link("Open secure input page", destination: destination) }
            ForEach(elicitation.fields) { field in
                let title = field.title + (field.required ? " *" : "")
                if field.type == "boolean" {
                    Toggle(title, isOn: Binding(get: { ElicitationForm.value(field, values: values) == "true" }, set: { values[field.id] = $0 ? "true" : "false" }))
                } else if field.type == "array", !field.choices.isEmpty {
                    question(field, title: title)
                    ForEach(field.choices, id: \.self) { choice in
                        Toggle(choice, isOn: Binding(get: { (selections[field.id] ?? ElicitationForm.arrayDefault(field)).contains(choice) }, set: { enabled in
                            var selected = selections[field.id] ?? ElicitationForm.arrayDefault(field)
                            if enabled { selected.insert(choice) } else { selected.remove(choice) }; selections[field.id] = selected
                        }))
                    }
                } else if !field.choices.isEmpty {
                    question(field, title: title)
                    // A menu picker shows no label of its own, so the question is written above it.
                    Picker(title, selection: Binding(get: { ElicitationForm.value(field, values: values) }, set: { values[field.id] = $0 })) {
                        if !field.required { Text("Not chosen").tag("") }
                        ForEach(field.choices, id: \.self) { Text($0).tag($0) }
                    }
                    .pickerStyle(.menu).labelsHidden()
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 4).overlay(Rectangle().stroke(ZLTheme.line))
                } else {
                    if field.description != nil { Text(title).font(.caption.weight(.semibold)).foregroundStyle(ZLTheme.muted) }
                    TextField(field.description ?? title, text: Binding(get: { ElicitationForm.value(field, values: values) }, set: { values[field.id] = $0 }), axis: .vertical)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .padding(8).overlay(Rectangle().stroke(ZLTheme.line))
                    if field.type == "array" { Text("Separate values with commas.").font(.caption) }
                }
            }.disabled(submitting)
            if !validation.isEmpty { Text(validation).font(.caption).foregroundStyle(ZLTheme.danger) }
            if submitting { ProgressView("Submitting response…") }
            VStack(spacing: 8) {
                Button(role: .destructive) {
                    dismissZedLinkKeyboard()
                    Task { await session.respondToElicitation(elicitation, action: "decline") }
                } label: { Text("Decline").frame(maxWidth: .infinity, minHeight: 44) }
                    .buttonStyle(.bordered)
                Button {
                    do {
                        let content = try ElicitationForm.content(elicitation.fields, values: values, selections: selections)
                        validation = ""; dismissZedLinkKeyboard()
                        Task { await session.respondToElicitation(elicitation, action: "accept", content: content) }
                    } catch { validation = error.localizedDescription }
                } label: { Text("Submit").frame(maxWidth: .infinity, minHeight: 44) }
                    .buttonStyle(ZLPrimaryButtonStyle())
            }.disabled(session.state != .live || submitting || !session.capabilities.contains("elicitation.respond"))
        }.padding(14).frame(maxWidth: .infinity, alignment: .leading)
            .background(ZLTheme.surface).overlay(Rectangle().stroke(ZLTheme.warning.opacity(0.5)))
    }

    /// The header and the question text of a choice field, shown above its answers.
    @ViewBuilder private func question(_ field: NativeElicitationField, title: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            if field.description == nil || field.title != field.id {
                Text(title).font(field.description == nil ? .subheadline.weight(.semibold) : .caption.weight(.semibold))
                    .foregroundStyle(field.description == nil ? ZLTheme.ink : ZLTheme.muted)
            }
            if let description = field.description {
                Text(description).font(.subheadline.weight(.semibold)).foregroundStyle(ZLTheme.ink)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }.padding(.top, 6)
    }
}

@MainActor private struct SlashCommandPicker: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @ObservedObject var library: ComposerLibrary
    let scope: ComposerScope?
    let choose: (NativeCommand) -> Void
    @State private var search = ""
    @State private var category = "All"

    private var categories: [String] {
        ["All"] + Array(Set(session.commands.map(\.category))).sorted()
    }

    private var commands: [NativeCommand] {
        session.commands.filter { command in
            (category == "All" || command.category == category) &&
                (search.isEmpty || command.name.localizedCaseInsensitiveContains(search) ||
                 command.description.localizedCaseInsensitiveContains(search) ||
                 command.inputHint?.localizedCaseInsensitiveContains(search) == true)
        }
    }

    private var pinnedCommands: [NativeCommand] {
        guard let scope else { return [] }
        return library.pinned(in: scope).compactMap { name in commands.first(where: { $0.name == name }) }
    }

    private var recentCommands: [NativeCommand] {
        guard let scope else { return [] }
        let pinned = Set(pinnedCommands.map(\.name))
        return library.recent(in: scope).compactMap { name in
            pinned.contains(name) ? nil : commands.first(where: { $0.name == name })
        }
    }

    private var otherCommands: [NativeCommand] {
        let highlighted = Set((pinnedCommands + recentCommands).map(\.name))
        return commands.filter { !highlighted.contains($0.name) }
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text("These commands come from the selected Zed Agent thread. Choose one for your draft, or pin it for quick access in +.")
                        .font(.footnote).foregroundStyle(ZLTheme.muted)
                    if categories.count > 2 {
                        Picker("Category", selection: $category) {
                            ForEach(categories, id: \.self) { Text($0).tag($0) }
                        }
                        .pickerStyle(.menu)
                    }
                }
                if commands.isEmpty {
                    Section("Slash commands") {
                        Text(session.commands.isEmpty
                             ? "No slash commands are advertised by this thread. Reconnect or refresh to check again."
                             : "No commands match this search or category.")
                            .foregroundStyle(ZLTheme.muted)
                    }
                }
                if !pinnedCommands.isEmpty {
                    Section("Pinned") {
                        ForEach(pinnedCommands) { command in commandRow(command) }
                    }
                }
                if !recentCommands.isEmpty {
                    Section("Recently chosen") {
                        ForEach(recentCommands) { command in commandRow(command) }
                    }
                }
                if !otherCommands.isEmpty {
                    Section("All commands") {
                        ForEach(otherCommands) { command in commandRow(command) }
                    }
                }
            }
            .listStyle(.plain).scrollContentBackground(.hidden).background(ZLTheme.background)
            .searchable(text: $search, prompt: "Search slash commands")
            .task { await session.refreshCommands() }
            .navigationTitle("Slash commands")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button { Task { await session.refreshCommands() } } label: { Image(systemName: "arrow.clockwise") }
                        .accessibilityLabel("Refresh slash commands")
                }
                ToolbarItem(placement: .topBarTrailing) { Button("Done") { dismiss() } }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func commandRow(_ command: NativeCommand) -> some View {
        HStack(spacing: 8) {
            Button {
                choose(command)
                dismiss()
            } label: {
                VStack(alignment: .leading, spacing: 5) {
                    HStack {
                        Text("/\(command.name)").font(.body.monospaced().weight(.semibold))
                        Spacer()
                        Text(command.category.uppercased()).font(.caption2.monospaced())
                            .foregroundStyle(ZLTheme.muted)
                    }
                    Text(command.description).font(.footnote).foregroundStyle(.secondary)
                    if let hint = command.inputHint {
                        Text(hint).font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                    }
                    if let warning = command.warning {
                        Text(warning).font(.caption).foregroundStyle(ZLTheme.warning)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .frame(minHeight: 44)
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("slash-command-\(command.name)")
            if let scope {
                let isPinned = library.pinned(in: scope).contains(command.name)
                Button { library.togglePin(command.name, in: scope) } label: {
                    Image(systemName: isPinned ? "pin.fill" : "pin")
                        .frame(width: 44, height: 44)
                }
                .accessibilityLabel(isPinned ? "Unpin /\(command.name)" : "Pin /\(command.name)")
                .accessibilityIdentifier("slash-pin-\(command.name)")
            }
        }
    }
}

private struct NativeTerminalScreen: View {
    var embedded = false
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @State private var input = ""
    @State private var sending = false
    @State private var followOutput = true
    @AppStorage("zedlink.terminalWrap") private var wrapOutput = true
    @State private var showingClipboard = false
    @FocusState private var keyboardFocused: Bool
    private let keys: [(String, String)] = [("Esc", "\u{1b}"), ("Tab", "\t"), ("Ctrl C", "\u{03}"), ("↑", "\u{1b}[A"), ("↓", "\u{1b}[B"), ("←", "\u{1b}[D"), ("→", "\u{1b}[C")]

    private var recoveryKey: String { "zedlink.terminalDraft.\(session.profile?.id.uuidString ?? "").\(session.targetID ?? "").\(session.instanceID ?? "").\(session.epoch ?? "").\(session.terminalSnapshot?.terminal.id ?? "")" }

    var body: some View {
        Group {
            if embedded { content }
            else { NavigationStack { content } }
        }.presentationDetents([.large])
    }

    private var content: some View {
            VStack(spacing: 0) {
                if !embedded { SessionIssueBanner() }
                HStack {
                    Menu {
                        ForEach(Array(session.terminals.enumerated()), id: \.element.id) { index, terminal in
                            Button {
                                keyboardFocused = false
                                Task { await session.loadTerminal(terminal) }
                            } label: {
                                Label("\(index + 1). \(terminal.title)", systemImage: session.terminalSnapshot?.terminal.id == terminal.id ? "checkmark" : "terminal")
                            }
                        }
                    } label: { Text(session.terminalSnapshot?.terminal.title ?? "Choose terminal").lineLimit(1) }.disabled(sending || session.creatingTerminal)
                    Button {
                        keyboardFocused = false
                        Task { await session.createTerminal() }
                    } label: {
                        if session.creatingTerminal { ProgressView() }
                        else { Image(systemName: "plus").frame(width: 44, height: 44) }
                    }.accessibilityLabel("New terminal")
                        .disabled(session.creatingTerminal || session.state != .live || !session.capabilities.contains("terminal.create"))
                    Menu {
                        Toggle("Wrap output", isOn: $wrapOutput)
                        if session.capabilities.contains("task.catalog") {
                            Menu("Run configured task") {
                                ForEach(session.configuredTasks) { task in
                                    Button(task.label) { Task { await session.runConfiguredTask(task) } }
                                        .disabled(!session.capabilities.contains("task.run"))
                                }
                            }
                        }
                        Button("Remote clipboard") { showingClipboard = true }
                        Button("Recover session") { Task { await session.refresh(); await session.loadProjectContext(page: .terminal) } }
                    } label: { Image(systemName: "ellipsis").frame(width: 44, height: 44) }
                    Spacer()
                    Text(session.capabilities.contains("terminal.input") ? "Interactive" : "Read only").font(.caption)
                    if !followOutput { Button("Latest") { followOutput = true }.font(.caption) }
                    if session.terminalSnapshot?.terminal.taskState == "running" && session.capabilities.contains("task.stop") {
                        Button("Stop", role: .destructive) { Task { await session.stopTerminalTask() } }.font(.caption)
                    }
                }.padding(10)
                GeometryReader { geometry in
                ScrollViewReader { reader in
                ScrollView(wrapOutput ? .vertical : [.horizontal, .vertical]) {
                    VStack(alignment: .leading, spacing: 0) {
                    if session.terminalSnapshot == nil {
                        ContentUnavailableView {
                            Label("No terminal selected", systemImage: "terminal")
                        } description: {
                            Text(session.capabilities.contains("terminal.create") ? "Start a terminal in this Zed workspace." : "Open one in desktop Zed. Remote creation requires an updated bridge and terminal viewing/input permissions.")
                        } actions: {
                            if session.capabilities.contains("terminal.create") {
                                Button(session.creatingTerminal ? "Starting terminal…" : "New terminal") { Task { await session.createTerminal() } }
                                    .disabled(session.creatingTerminal || session.state != .live)
                            }
                        }
                    }
                    terminalText(session.terminalSnapshot)
                        .font(.system(size: 12, design: .monospaced)).textSelection(.enabled)
                        .fixedSize(horizontal: !wrapOutput, vertical: true)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).padding(10)
                    Color.clear.frame(height: 1).id("terminal-bottom")
                    }
                }.background(Color.black).foregroundStyle(Color.white)
                    .simultaneousGesture(DragGesture().onChanged { _ in followOutput = false })
                .onChange(of: session.terminalSnapshot?.content) { _, _ in if followOutput { reader.scrollTo("terminal-bottom", anchor: .bottom) } }
                .onChange(of: followOutput) { _, follow in if follow { reader.scrollTo("terminal-bottom", anchor: .bottom) } }
                }
                .task(id: "\(session.terminalSnapshot?.terminal.id ?? ""):\(Int(geometry.size.width)):\(Int(geometry.size.height))") {
                    let columns = min(max(Int((geometry.size.width - 20) / 7.3), 24), 120)
                    let rows = min(max(Int((geometry.size.height - 20) / 16), 8), 80)
                    await session.resizeTerminal(columns: columns, rows: rows)
                }
                }.frame(maxWidth: .infinity, maxHeight: .infinity).background(Color.black)
                if session.capabilities.contains("terminal.input") {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 4) {
                            ForEach(keys, id: \.0) { key in
                                Button(key.0) {
                                    let pending = input; sending = true
                                    Task {
                                        defer { sending = false }
                                        if !pending.isEmpty {
                                            guard await session.sendTerminalInput(pending, appendReturn: false) else { return }
                                            if input == pending { input = "" }
                                        }
                                        await session.sendTerminalInput(key.1, appendReturn: false)
                                    }
                                }.font(.system(size: 13, design: .monospaced)).frame(minWidth: 44, minHeight: 44)
                                    .background(ZLTheme.surface).disabled(sending || session.state != .live || session.terminalSnapshot == nil)
                            }
                        }.padding(6)
                    }
                    HStack {
                        Text("›").foregroundStyle(ZLTheme.healthy)
                        TextField("Command or reply", text: $input).focused($keyboardFocused)
                            .textInputAutocapitalization(.never).autocorrectionDisabled().font(.body.monospaced())
                            .submitLabel(.send).onSubmit { send() }
                        VoiceDraftButton(text: $input, scope: recoveryKey)
                        Button { send() } label: { Image(systemName: "return") }.frame(width: 44, height: 44).disabled(sending || session.state != .live || session.terminalSnapshot == nil)
                    }.padding(.horizontal, 10)
                } else { Text("Enable Send Terminal Input in desktop ZedLink settings.").font(.caption).padding(10) }
            }
            .task(id: recoveryKey) { input = UserDefaults.standard.string(forKey: recoveryKey) ?? "" }
            .onChange(of: input) { _, value in if session.terminalSnapshot != nil { UserDefaults.standard.set(value, forKey: recoveryKey) } }
            .sheet(isPresented: $showingClipboard) { RemoteClipboardView { input = $0 } }
            .navigationTitle(embedded ? "Workspace" : "Terminal").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if !embedded {
                    ToolbarItem(placement: .topBarTrailing) { Button("Done") { keyboardFocused = false; dismiss() } }
                }
                ToolbarItemGroup(placement: .keyboard) { Spacer(); Button("Hide keyboard") { keyboardFocused = false } }
            }
            .task {
                await session.loadProjectContext(page: .terminal)
                if session.terminalSnapshot == nil, let terminal = session.terminals.first {
                    await session.loadTerminal(terminal)
                }
                while !Task.isCancelled {
                    if let terminal = session.terminalSnapshot?.terminal { await session.loadTerminal(terminal, refresh: true) }
                    do { try await Task.sleep(for: .milliseconds(1000)) } catch { return }
                }
            }
    }

    private func send() {
        guard !sending, session.state == .live, session.terminalSnapshot != nil else { return }
        let value = input; sending = true
        Task {
            defer { sending = false }
            if await session.sendTerminalInput(value.isEmpty ? "\r" : value + "\n", appendReturn: false) { if input == value { input = "" } }
        }
    }
}


private let terminalFontRegistered: Bool = {
    guard let url = Bundle.main.url(forResource: "terminal-icons", withExtension: "ttf") else { return false }
    return CTFontManagerRegisterFontsForURL(url as CFURL, .process, nil)
}()

private func terminalColor(_ hex: String) -> Color? {
    guard hex.count == 7, hex.first == "#", let value = UInt32(hex.dropFirst(), radix: 16) else { return nil }
    return Color(red: Double((value >> 16) & 255) / 255, green: Double((value >> 8) & 255) / 255, blue: Double(value & 255) / 255)
}

private func terminalText(_ snapshot: NativeTerminalSnapshot?) -> Text {
    guard let snapshot else { return Text("") }
    var text = AttributedString()
    let runs = snapshot.styledRuns.isEmpty ? [NativeTerminalRun(text: snapshot.content, foreground: "", background: "", bold: false, italic: false, underline: false, dim: false)] : snapshot.styledRuns
    for run in runs {
        var segments: [(String, Bool)] = []
        for character in run.text {
            let scalar = character.unicodeScalars.first?.value ?? 0
            let icon = (0xe5fa...0xe6b7).contains(scalar) || (0xe700...0xe8ef).contains(scalar) || (0xf000...0xf2e0).contains(scalar) || (0xf400...0xf533).contains(scalar) || (0xf0001...0xf1af0).contains(scalar)
            if segments.last?.1 == icon {
                segments[segments.count - 1].0.append(character)
            } else { segments.append((String(character), icon)) }
        }
        for (segment, icon) in segments {
            var part = AttributedString(segment)
            var font = icon && terminalFontRegistered ? Font.custom("SymbolsNFM", size: 12) : Font.system(size: 12, design: .monospaced)
            if run.bold { font = font.bold() }
            if run.italic { font = font.italic() }
            part.font = font
            if let color = terminalColor(run.foreground) { part.foregroundColor = run.dim ? color.opacity(0.7) : color }
            if let color = terminalColor(run.background) { part.backgroundColor = color }
            if run.underline { part.underlineStyle = Text.LineStyle(pattern: .solid) }
            text += part
        }
    }
    return Text(text)
}
