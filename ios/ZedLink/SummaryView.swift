import SwiftUI

/// Screens pushed on the Summary tab's own navigation stack (§6.7): a thread opened here (or from
/// a push) pops back to Summary, not to the Sessions list.
enum SummaryRoute: Hashable {
    case thread(String)
    case limits
    case statistics
    case autopilotHistory
    case autopilotSettings
    case machine(String)
}

/// "Сводка": recent threads across every saved connection, host and workspace, newest first.
/// Rows are kept on the phone, so the tab still reads when a gateway is offline.
struct SummaryView: View {
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var summary: SummaryStore
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var library: SessionLibrary
    @State private var infoThread: ThreadRef?
    @Binding var path: [SummaryRoute]
    /// "Все", the unread threads or the notifications; a second tap on the tab switches it too.
    @Binding var scope: SummaryScope
    @State private var feedFilter = FeedFilter.all
    @State private var search = ""
    @State private var threadLimit = 40
    @State private var opening: String?
    /// Why the last tapped thread could not be opened (the Sessions tab shows the full issue).
    @State private var openIssue = ""
    @AppStorage(ThreadGrouping.key) private var grouping = ThreadGrouping.time
    @State private var accordion = ProjectAccordion()
    @AppStorage("zedlink.summary.statisticsExpanded") private var statisticsExpanded = false
    /// The project picked by tapping a row's project badge; the ✕ chip clears it.
    @State private var projectFilter: ProjectKey?

    /// Finished threads with unread events first (newest first among them), then the rest by last message.
    /// Archived threads show only under "Архив", the rest everywhere else.
    private var matching: [SummaryEntry] {
        let archive: Bool = scope == .archive
        let rows: [SummaryEntry] = summary.entries.filter {
            library.archived.contains(ThreadRef(entry: $0).pinKey) == archive
                && (search.isEmpty || $0.searchText.localizedCaseInsensitiveContains(search))
                && (projectFilter == nil || projectKey($0, severalGateways: false).id == projectFilter?.id)
        }
        let unseen: (SummaryEntry) -> Bool = { $0.status != .running && extras.unreadCount($0.id) > 0 }
        return rows.filter(unseen) + rows.filter { !unseen($0) }
    }

    var body: some View {
        NavigationStack(path: $path) {
            ScrollViewReader { proxy in
                List {
                    switch scope {
                    case .all:
                        disconnectedSection
                        statusSection
                        statisticsSpoiler
                        projectFilterRow
                        threadsSection
                    case .unread:
                        disconnectedSection
                        openIssueRow
                        projectFilterRow
                        unreadSection
                    case .notifications:
                        disconnectedSection
                        openIssueRow
                        NotificationInbox(filter: $feedFilter, search: search)
                    case .archive:
                        disconnectedSection
                        openIssueRow
                        projectFilterRow
                        archiveSection
                    }
                }
                // The projects above an expanded one collapse; keep the expanded header in view.
                .onChange(of: accordion) { _, accordion in
                    if let open = accordion.open { proxy.scrollTo("header/" + open, anchor: .top) }
                }
            }
            .listStyle(.plain).scrollContentBackground(.hidden).background(ZLTheme.background)
            .safeAreaInset(edge: .top, spacing: 0) {
                SummaryScopeBar(scope: $scope, unreadThreads: unreadKeys.count,
                                newNotifications: extras.unreadFeedCount)
            }
            .sheet(item: $infoThread) { ThreadInfoSheet(ref: $0) }
            .sheet(item: $session.openedAlert) { NotificationTextSheet(item: $0) }
            .searchable(text: $search, prompt: "Search all connections")
            .navigationTitle("Сводка").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { Task { await refreshAll() } } label: {
                        if summary.refreshing { ProgressView().controlSize(.small) } else { Image(systemName: "arrow.clockwise") }
                    }
                    .disabled(summary.refreshing || profiles.profiles.isEmpty)
                    .accessibilityLabel("Refresh summary")
                }
            }
            .refreshable { await refreshAll() }
            .task {
                while !Task.isCancelled {
                    await refreshAll()
                    try? await Task.sleep(for: .seconds(60))
                }
            }
            .onChange(of: search) { _, _ in threadLimit = 40 }
            .navigationDestination(for: SummaryRoute.self) { route in
                switch route {
                case .thread(let threadID): ConversationView(threadID: threadID)
                case .limits: LimitsView()
                case .statistics: StatisticsView()
                case .autopilotHistory: AutopilotHistoryView(scope: AutopilotHistoryScope())
                case .autopilotSettings: AutopilotSettingsView()
                case .machine(let machineID): MachineDetailView(machineID: machineID)
                }
            }
        }
    }

    /// Limits, machines and token statistics, folded away until asked for.
    @ViewBuilder private var statisticsSpoiler: some View {
        if extras.allLimitAgents > 0 || !extras.machines.isEmpty || !extras.autopilot.isEmpty {
            Section {
                if statisticsExpanded {
                    limitsSection
                    machinesSection
                    statisticsLink
                }
            } header: {
                CollapsibleHeader(title: "Статистика", expanded: $statisticsExpanded)
                    .accessibilityIdentifier("summary-statistics-section")
            }
        }
    }

    /// "Статистика": shown once any saved gateway reports limits or the autopilot (wave 3).
    @ViewBuilder private var statisticsLink: some View {
        if extras.allLimitAgents > 0 || !extras.autopilot.isEmpty {
            NavigationLink(value: SummaryRoute.statistics) {
                Label("Статистика токенов и лимитов", systemImage: "chart.bar.xaxis")
                    .font(.subheadline)
            }
            .listRowBackground(ZLTheme.background)
            .accessibilityIdentifier("summary-statistics")
        }
    }

    /// Threads, then unread counts, limits and the autopilot of every saved gateway.
    private func refreshAll() async {
        await summary.refresh(profiles: profiles.profiles)
        await extras.refresh(profiles: profiles.profiles, preferring: session.profile)
    }

    /// Subscription limits (`limits.list`); tap for every window. Hidden without data.
    @ViewBuilder private var limitsSection: some View {
        if extras.allLimitAgents > 0 {
            NavigationLink(value: SummaryRoute.limits) { LimitsCard(limits: extras.limits) }
                .listRowBackground(ZLTheme.background)
                .listRowSeparator(.hidden)
                .accessibilityIdentifier("summary-limits")
        }
    }

    /// CPU, memory, swap and disk of every machine, under the limits.
    @ViewBuilder private var machinesSection: some View {
        let showsConnection: Bool = Set(extras.machines.map(\.gatewayID)).count > 1
        ForEach(extras.machines) { machine in
            // A button, not a link: the card draws its own chevron.
            Button { path.append(.machine(machine.id)) } label: {
                MachineCard(machine: machine, showsConnection: showsConnection)
            }
            .buttonStyle(.plain)
            .listRowBackground(ZLTheme.background)
            .listRowSeparator(.hidden)
            .accessibilityIdentifier("summary-machine-" + machine.hostID)
        }
    }

    @ViewBuilder private var statusSection: some View {
        if profiles.profiles.isEmpty {
            Text("Pair a gateway in Settings › Connections to see its threads here.")
                .font(.subheadline).foregroundStyle(ZLTheme.muted)
        }
        openIssueRow
        ForEach(summary.issues.keys.sorted(), id: \.self) { name in
            Label("\(name): \(summary.issues[name] ?? "") · showing last known", systemImage: "wifi.exclamationmark")
                .font(.caption).foregroundStyle(ZLTheme.warning)
        }
        if summary.entries.isEmpty && !profiles.profiles.isEmpty {
            Text(summary.refreshing ? "Loading threads from your connections…" : "No threads yet.")
                .font(.subheadline).foregroundStyle(ZLTheme.muted)
        }
    }

    /// Remote projects whose Zed window shows "Disconnected"; Zed retries on its own, the
    /// button asks it to try now.
    @ViewBuilder private var disconnectedSection: some View {
        ForEach(summary.disconnected) { project in
            DisconnectedProjectRow(project: project, profiles: profiles.profiles)
                .listRowBackground(ZLTheme.background)
        }
    }

    @ViewBuilder private var openIssueRow: some View {
        if !openIssue.isEmpty {
            Button { openIssue = "" } label: {
                Label(openIssue, systemImage: "exclamationmark.triangle")
                    .font(.caption).foregroundStyle(ZLTheme.warning)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(.plain)
            .accessibilityHint("Скрывает сообщение")
        }
    }

    /// The project filter in force, with a ✕ that shows every project again.
    @ViewBuilder private var projectFilterRow: some View {
        if let projectFilter {
            Button { withAnimation(.easeInOut(duration: 0.16)) { self.projectFilter = nil } } label: {
                HStack(spacing: 6) {
                    ProjectBadge(project: projectFilter.name)
                    Image(systemName: "xmark.circle.fill").foregroundStyle(ZLTheme.muted)
                }
            }
            .buttonStyle(.plain)
            .listRowBackground(ZLTheme.background)
            .listRowSeparator(.hidden)
            .accessibilityLabel("Фильтр: \(projectFilter.name)")
            .accessibilityHint("Показывает все проекты")
            .accessibilityIdentifier("summary-project-filter")
        }
    }

    /// Every thread with unread events, also one the list no longer knows.
    private var unreadKeys: [String] { extras.unread.filter { $0.value > 0 }.keys.sorted() }

    @ViewBuilder private var unreadSection: some View {
        let rows: [SummaryEntry] = matching.filter { extras.unreadCount($0.id) > 0 }
        let known: Set<String> = Set(summary.entries.map(\.id))
        let unknown: Int = unreadKeys.filter { !known.contains($0) }.count
        if unreadKeys.isEmpty {
            Text("Всё прочитано.").font(.subheadline).foregroundStyle(ZLTheme.muted)
                .listRowBackground(ZLTheme.background)
        } else {
            Section {
                ForEach(rows) { entry in
                    row(entry)
                        .swipeActions(edge: .trailing) {
                            Button("Прочитано") { markRead([entry.id]) }.tint(ZLTheme.focus)
                        }
                }
                if unknown > 0 {
                    Text("Ещё тредов, которых нет в списке: \(unknown)")
                        .font(.footnote).foregroundStyle(ZLTheme.muted)
                        .listRowBackground(ZLTheme.background)
                }
                // With a search, only what is shown.
                Button(search.isEmpty ? "Прочитать всё" : "Прочитать найденное", systemImage: "checkmark.circle") {
                    markRead(search.isEmpty ? unreadKeys : rows.map(\.id))
                }
                .font(.footnote)
                .listRowBackground(ZLTheme.background)
                .accessibilityIdentifier("summary-mark-all-read")
            } header: { SectionLabel("Непрочитанные · \(unreadKeys.count)") }
        }
    }

    /// Threads archived on this phone; "Вернуть из архива" in the long-press menu brings one back.
    @ViewBuilder private var archiveSection: some View {
        if matching.isEmpty {
            Text(search.isEmpty ? "Архив пуст. Удерживайте тред и выберите «Архивировать»." : "В архиве ничего не найдено.")
                .font(.subheadline).foregroundStyle(ZLTheme.muted)
                .listRowBackground(ZLTheme.background)
        } else {
            threadsSection
        }
    }

    private func markRead(_ keys: [String]) {
        Task { await extras.markAllRead(keys, profiles: profiles.profiles, preferring: session.profile) }
    }

    /// Every thread: one history by last message, or grouped by project.
    @ViewBuilder private var threadsSection: some View {
        let rows: [SummaryEntry] = matching
        let severalGateways: Bool = Set(rows.map { $0.gatewayID.lowercased() }).count > 1
        let searching: Bool = !search.isEmpty
        let accordion: ProjectAccordion = accordion
        if !rows.isEmpty {
            ThreadGroupingPicker(grouping: $grouping)
                .listRowBackground(ZLTheme.background)
                .listRowSeparator(.hidden)
        }
        let items: [ThreadListItem<SummaryEntry>] = ThreadListItem.list(
            rows, grouping: grouping, expanded: { accordion.expanded($0, searching: searching) },
            limit: threadLimit) { entry in
            projectKey(entry, severalGateways: severalGateways)
        }
        ForEach(items) { item in
            switch item {
            case .header(let project, let count, let expanded):
                ProjectGroupHeader(project: project, count: count, expanded: expanded,
                                   toggle: { withAnimation(.easeInOut(duration: 0.16)) { self.accordion.toggle(project.id) } },
                                   newChat: newChat(in: project, rows: rows, severalGateways: severalGateways))
                    .listRowBackground(ZLTheme.surface)
            case .thread(let entry, _):
                row(entry)
            }
        }
        if grouping == .time && rows.count > threadLimit {
            Button("Show more · \(rows.count - threadLimit) remaining") { threadLimit += 40 }
                .font(.footnote)
                .onAppear { threadLimit += 40 }
        }
    }

    private func projectKey(_ entry: SummaryEntry, severalGateways: Bool) -> ProjectKey {
        ProjectKey(scope: entry.gatewayID.lowercased() + "/" + entry.targetID, host: entry.hostLabel,
                   project: entry.workspaceLabel, connection: severalGateways ? entry.connectionName : nil)
    }

    /// A new chat in the project of its latest thread, on that thread's connection and with its agent.
    private func newChat(in project: ProjectKey, rows: [SummaryEntry], severalGateways: Bool) -> (() -> Void)? {
        guard let latest = rows.first(where: { projectKey($0, severalGateways: severalGateways).id == project.id }),
              latest.workspaceLabel?.isEmpty == false else { return nil }
        let ref = ThreadRef(entry: latest)
        return {
            Task {
                if await session.createThread(nextTo: ref, profiles: profiles.profiles),
                   let profile = session.profile { profiles.markUsed(profile) }
            }
        }
    }

    private func row(_ entry: SummaryEntry) -> some View {
        Button { open(entry) } label: {
            SummaryRow(entry: entry, opening: opening == entry.id, unread: extras.unreadCount(entry.id),
                       filterProject: filterProject(entry))
        }
            .buttonStyle(.plain)
            .disabled(opening != nil)
            .listRowBackground(ZLTheme.background)
            .accessibilityIdentifier("summary-thread-" + entry.threadID)
            .threadActions(ThreadRef(entry: entry), info: $infoThread)
            .accessibilityAction(named: "Только этот проект") { filterProject(entry)?() }
    }

    /// Shows only the threads of this entry's project; nil when it has none.
    private func filterProject(_ entry: SummaryEntry) -> (() -> Void)? {
        guard entry.workspaceLabel?.isEmpty == false else { return nil }
        return {
            withAnimation(.easeInOut(duration: 0.16)) {
                projectFilter = projectKey(entry, severalGateways: false)
                threadLimit = 40
            }
        }
    }

    /// Opens the thread on this tab's stack (`summaryThreadID`), so back returns to Summary.
    private func open(_ entry: SummaryEntry) {
        opening = entry.id
        openIssue = ""
        Task {
            defer { opening = nil }
            let opened: Bool = await session.openThread(gatewayID: entry.gatewayID, targetID: entry.targetID,
                                                        threadID: entry.threadID, hostID: entry.hostID,
                                                        projectID: entry.projectID, profiles: profiles.profiles,
                                                        destination: .summary)
            if opened, let profile = session.profile { profiles.markUsed(profile) }
            else if !opened && !session.openCancelled { openIssue = session.issue.isEmpty ? "Не удалось открыть тред." : session.issue }
        }
    }
}

private struct SummaryRow: View {
    let entry: SummaryEntry
    let opening: Bool
    /// Agent events since this device last read the thread (`summary.unread`); 0 hides it.
    var unread: Int = 0
    /// Tapping the project badge filters the list by that project.
    var filterProject: (() -> Void)? = nil

    private var tint: Color {
        switch entry.status {
        case .running: ZLTheme.focus
        case .waiting: ZLTheme.warning
        case .done: ZLTheme.healthy
        case .error: ZLTheme.danger
        }
    }

    var body: some View {
        HStack(spacing: 10) {
            Group {
                if opening { ProgressView().controlSize(.small) }
                else if entry.status == .running { BlinkingDot(color: tint) }
                else { Image(systemName: entry.status.symbol).foregroundStyle(tint) }
            }.frame(width: 22)
            VStack(alignment: .leading, spacing: 4) {
                PlaceBadge(host: entry.hostLabel, workspace: entry.workspaceLabel, onProject: filterProject)
                Text(entry.title).font(.body.weight(.medium)).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text(meta).font(.caption).foregroundStyle(ZLTheme.muted).lineLimit(2)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if unread > 0 {
                Text(unread > 99 ? "99+" : String(unread))
                    .font(.caption2.weight(.bold).monospacedDigit())
                    .foregroundStyle(ZLTheme.background)
                    .padding(.horizontal, 6).frame(minWidth: 20, minHeight: 20)
                    .background(ZLTheme.focus, in: Capsule())
                    .accessibilityLabel("Непрочитанных: \(unread)")
                    .accessibilityIdentifier("summary-unread-" + entry.threadID)
            }
            Image(systemName: "chevron.right").font(.caption).foregroundStyle(ZLTheme.muted)
        }
        .padding(.vertical, 6)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    private var meta: String {
        var parts: [String] = [entry.status.label, entry.connectionName]
        if let agent = entry.agent, !agent.isEmpty { parts.append(agent) }
        parts.append(ExtrasFormat.ago(entry.activityAt))
        return parts.joined(separator: " · ")
    }
}

private struct DisconnectedProjectRow: View {
    @EnvironmentObject private var summary: SummaryStore
    let project: DisconnectedProject
    let profiles: [ConnectionProfile]
    @State private var requesting = false
    @State private var failure: String?

    var body: some View {
        HStack(alignment: .center, spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Label("\(project.hostLabel) › \(project.projectName): нет связи", systemImage: "bolt.horizontal.circle")
                    .font(.subheadline.weight(.semibold)).foregroundStyle(ZLTheme.warning)
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    Text(status(now: context.date)).font(.caption).foregroundStyle(ZLTheme.muted)
                }
                if let error = failure ?? project.error {
                    Text(error).font(.caption2).foregroundStyle(ZLTheme.muted).lineLimit(2)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if busy {
                ProgressView().controlSize(.small)
            } else {
                Button("Переподключить") { reconnect() }
                    .buttonStyle(.bordered).controlSize(.small)
                    .accessibilityIdentifier("summary-reconnect")
            }
        }
        .accessibilityIdentifier("summary-disconnected")
    }

    private var busy: Bool { requesting || project.reconnecting }

    private func status(now: Date) -> String {
        if busy { return "Zed переподключается…" }
        guard let reconnectAt = project.reconnectAt else { return "Zed больше не пробует сам." }
        let seconds = Int(reconnectAt.timeIntervalSince(now).rounded(.up))
        return seconds > 0 ? "Zed попробует сам через \(seconds) с." : "Zed переподключается…"
    }

    private func reconnect() {
        requesting = true
        failure = nil
        Task {
            do { try await summary.reconnect(project, profiles: profiles) } catch { failure = error.localizedDescription }
            requesting = false
        }
    }
}
