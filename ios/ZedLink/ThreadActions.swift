import SwiftUI

/// What a thread row knows about its thread: enough for the long-press menu, the info sheet and
/// "go to workspace" on any connection.
struct ThreadRef: Identifiable, Equatable {
    let gatewayID: String
    let targetID: String
    let threadID: String
    var title: String
    var connectionName: String
    var hostID: String? = nil
    var hostLabel: String? = nil
    var projectID: String? = nil
    var workspaceLabel: String? = nil
    var paths: [String] = []
    var agent: String? = nil
    var state: String? = nil
    var updated: Date? = nil

    var id: String { [gatewayID.lowercased(), targetID, threadID].joined(separator: "\n") }
    /// The same key the Sessions list pins by, so a pin shows on both tabs.
    var pinKey: String { SessionLibrary.key(profile: gatewayID, target: targetID, thread: threadID) }
}

extension ThreadRef {
    init(entry: SummaryEntry) {
        self.init(gatewayID: entry.gatewayID, targetID: entry.targetID, threadID: entry.threadID, title: entry.title,
                  connectionName: entry.connectionName, hostID: entry.hostID, hostLabel: entry.hostLabel,
                  projectID: entry.projectID, workspaceLabel: entry.workspaceLabel, agent: entry.agent,
                  state: entry.status.label, updated: entry.activityAt)
    }
}

extension SessionManager {
    /// A thread of the connected target; nil while no connection is selected.
    func threadRef(_ threadID: String) -> ThreadRef? {
        guard let profile, let targetID else { return nil }
        let thread: NativeThread? = visibleThreads.first { $0.id == threadID }
        let history: RecentHistoryThread? = historyThread(threadID)
        let location: WorkspaceLocation? = thread.flatMap { workspaceLocation(for: $0) }
        return ThreadRef(gatewayID: profile.gatewayID, targetID: targetID, threadID: threadID,
                         title: thread?.title ?? history?.thread.title ?? "Тред",
                         connectionName: profile.name,
                         hostID: thread?.hostID ?? location?.host.id ?? history?.hostID,
                         hostLabel: thread?.hostLabel ?? location?.host.label ?? history?.hostLabel,
                         projectID: thread?.projectID ?? location?.project.id ?? history?.projectID,
                         workspaceLabel: thread?.workspaceLabel ?? location?.project.name ?? history?.project ?? thread?.project,
                         paths: thread?.workspacePaths ?? location?.project.paths ?? [],
                         agent: thread?.agentName ?? history.map { agentDisplayName($0.thread.agent) },
                         state: thread?.status,
                         updated: history?.thread.activityAt)
    }
}

/// Long press on a thread row: mark as read, pin, go to its workspace, start a new thread like it,
/// see its parameters, archive it.
struct ThreadActionsMenu: ViewModifier {
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var library: SessionLibrary
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var extras: GatewayExtrasStore
    @State private var handoff: ThreadRef?
    let ref: ThreadRef?
    @Binding var info: ThreadRef?

    func body(content: Content) -> some View {
        content.contextMenu {
            if let ref {
                if extras.unreadCount(ref.id) > 0 {
                    Button("Отметить прочитанным", systemImage: "checkmark.circle") {
                        Task {
                            await extras.markAllRead([ref.id], profiles: profiles.profiles, preferring: session.profile)
                        }
                    }
                    .disabled(session.demoPreview)
                }
                let pinned: Bool = library.pins.contains(ref.pinKey)
                Button(pinned ? "Открепить" : "Закрепить", systemImage: pinned ? "pin.slash" : "pin") {
                    library.toggle(ref.pinKey)
                }
                Button("Перейти в воркспейс", systemImage: "folder") {
                    Task { await session.showWorkspace(of: ref, profiles: profiles.profiles) }
                }
                .disabled(session.demoPreview)
                Button("Новый тред как этот", systemImage: "plus.bubble") {
                    dismissZedLinkKeyboard()
                    Task {
                        if await session.createThread(nextTo: ref, profiles: profiles.profiles),
                           let profile = session.profile { profiles.markUsed(profile) }
                    }
                }
                .disabled(session.demoPreview || session.creatingThread || session.workspaceProgress != nil)
                .accessibilityIdentifier("thread-new-like-this")
                Button("Продолжить у другого агента…", systemImage: "arrow.right.circle") {
                    dismissZedLinkKeyboard()
                    handoff = ref
                }
                .disabled(session.demoPreview)
                Button("Параметры треда", systemImage: "info.circle") { info = ref }
                let archived: Bool = library.archived.contains(ref.pinKey)
                Button(archived ? "Вернуть из архива" : "Архивировать",
                       systemImage: archived ? "tray.and.arrow.up" : "archivebox") {
                    withAnimation(.easeInOut(duration: 0.16)) { library.toggleArchive(ref.pinKey) }
                }
                .accessibilityIdentifier("thread-archive")
            }
        }
        .sheet(item: $handoff) { AgentHandoffSheet(ref: $0) }
    }
}

struct AgentHandoffSheet: View {
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var profiles: ProfileStore
    @Environment(\.dismiss) private var dismiss
    @State private var agents: [AgentOption] = []
    @State private var agent: AgentOption?
    @State private var loading = true
    @State private var working = false
    @State private var issue: String?
    @State private var progress = ""
    let ref: ThreadRef

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if loading {
                        ProgressView("Загружаю агентов…")
                    } else if agents.isEmpty && issue == nil {
                        Text("Для этого проекта нет другого доступного агента.")
                    } else if !agents.isEmpty {
                        Picker("Агент", selection: $agent) {
                            Text("Выбрать").tag(nil as AgentOption?)
                            ForEach(agents) { option in Text(option.name).tag(Optional(option)) }
                        }
                        .disabled(working)
                    }
                } footer: {
                    Text("Zed остановит этот тред, сохранит переписку в .zlink/ctx и отправит её выбранному агенту в новом чате.")
                }
                if let issue { Text(issue).foregroundStyle(.red) }
                if working { ProgressView(progress) }
                if let agent, !working {
                    Button(issue == nil ? "Перенести и продолжить" : "Повторить") {
                        working = true
                        issue = nil
                        progress = "Подготавливаю перенос…"
                        Task {
                            defer { working = false }
                            do {
                                try await session.handoff(ref, to: agent) { progress = $0 }
                                dismiss()
                            } catch { issue = error.localizedDescription }
                        }
                    }
                }
            }
            .navigationTitle("Продолжить у другого агента")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() }.disabled(working) }
            }
        }
        .interactiveDismissDisabled(working)
        .task {
            defer { loading = false }
            do {
                agents = try await session.handoffAgents(for: ref, profiles: profiles.profiles)
                if agents.count == 1 { agent = agents.first }
            } catch { issue = error.localizedDescription }
        }
    }
}

extension View {
    func threadActions(_ ref: ThreadRef?, info: Binding<ThreadRef?>) -> some View {
        modifier(ThreadActionsMenu(ref: ref, info: info))
    }
}

struct ThreadInfoSheet: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var library: SessionLibrary
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var extras: GatewayExtrasStore
    let ref: ThreadRef

    private var profile: ConnectionProfile? {
        GatewayExtrasStore.route(gatewayID: ref.gatewayID, in: profiles.profiles, preferring: session.profile)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(ref.title).font(.subheadline.weight(.medium))
                    row("Состояние", ref.state)
                    row("Агент", ref.agent)
                    row("Изменён", ref.updated.map { $0.formatted(date: .abbreviated, time: .shortened) })
                }
                Section("Где") {
                    row("Подключение", ref.connectionName)
                    row("Хост", ref.hostLabel)
                    row("Воркспейс", ref.workspaceLabel)
                    ForEach(ref.paths, id: \.self) { path in
                        Text(path).font(.caption.monospaced()).textSelection(.enabled)
                    }
                    row("ID треда", ref.threadID)
                }
                ThreadAutopilotSection(ref: ref, profile: profile)
                Section {
                    Button(library.pins.contains(ref.pinKey) ? "Открепить" : "Закрепить", systemImage: "pin") {
                        library.toggle(ref.pinKey)
                    }
                    Button("Перейти в воркспейс", systemImage: "folder") {
                        let target: ThreadRef = ref
                        dismiss()
                        Task { await session.showWorkspace(of: target, profiles: profiles.profiles) }
                    }
                    .disabled(session.demoPreview)
                    if let profile {
                        NavigationLink {
                            ThreadStatsView(profile: profile, targetID: ref.targetID, threadID: ref.threadID, title: ref.title)
                        } label: { Label("Токены", systemImage: "chart.bar") }
                    }
                }
            }
            .navigationTitle("Параметры треда").navigationBarTitleDisplayMode(.inline)
            .task {
                // A list may open this sheet before the gateway's autopilot was ever loaded.
                guard let profile, !session.demoPreview,
                      extras.autopilotStatus(gatewayID: ref.gatewayID) == nil else { return }
                await extras.refreshAutopilot(profile)
            }
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Закрыть") { dismiss() } } }
        }
    }

    @ViewBuilder private func row(_ name: String, _ value: String?) -> some View {
        if let value, !value.isEmpty {
            LabeledContent(name) { Text(value).textSelection(.enabled) }
        }
    }
}
