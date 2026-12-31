import SwiftUI

// Zed's "Import External Agent Threads" window and its thread history, driven from the phone
// (`import.scan`, `import.run`, `history.list`). The desktop does the listing and saving.

/// The whole server, or one of its `workspace.list` projects.
struct ImportScope: Identifiable, Equatable {
    var projectID: String? = nil
    var projectName: String? = nil

    var id: String { projectID ?? "" }
}

/// One agent on one host, a row of the desktop window.
struct ImportAgent: Identifiable, Equatable {
    let hostID: String
    let agentID: String
    let name: String
    let status: String
    let importable: Int
    let total: Int
    let error: String?

    var id: String { hostID + "\n" + agentID }
    var selectable: Bool { status == "ready" && importable > 0 }
    var caption: String {
        switch status {
        case "loading": return "загружаю список…"
        case "unsupported": return "не умеет отдавать список сессий"
        case "error": return error ?? "не удалось получить список"
        default:
            if total == 0 { return "тредов нет" }
            if importable == 0 { return "всё уже импортировано · \(total)" }
            return "новых: \(importable) из \(total)"
        }
    }
}

struct ImportHost: Identifiable, Equatable {
    let id: String
    let label: String
    let agents: [ImportAgent]
}

struct ImportScan: Equatable {
    let id: String
    let loading: Bool
    let hosts: [ImportHost]
    let closedHosts: [String]
    let otherChannels: [String]

    /// Checked rows are every selectable one the user did not uncheck, as in Zed.
    func selected(unchecked: Set<String>) -> [ImportAgent] {
        hosts.flatMap(\.agents).filter { $0.selectable && !unchecked.contains($0.id) }
    }

    static func decode(_ result: [String: Any]) -> ImportScan? {
        guard let id = result["scan_id"] as? String, !id.isEmpty else { return nil }
        let hostRows: [[String: Any]] = result["hosts"] as? [[String: Any]] ?? []
        let hosts: [ImportHost] = hostRows.compactMap(decodeHost)
        let closed: [[String: Any]] = result["closed_hosts"] as? [[String: Any]] ?? []
        return ImportScan(id: id, loading: result["state"] as? String == "loading", hosts: hosts,
                          closedHosts: closed.compactMap { $0["label"] as? String },
                          otherChannels: result["other_channels"] as? [String] ?? [])
    }

    private static func decodeHost(_ row: [String: Any]) -> ImportHost? {
        guard let hostID = row["host_id"] as? String else { return nil }
        let agentRows: [[String: Any]] = row["agents"] as? [[String: Any]] ?? []
        let agents: [ImportAgent] = agentRows.compactMap { agent -> ImportAgent? in
            guard let agentID = agent["agent_id"] as? String else { return nil }
            return ImportAgent(hostID: hostID, agentID: agentID, name: agent["name"] as? String ?? agentID,
                               status: agent["status"] as? String ?? "", importable: agent["importable"] as? Int ?? 0,
                               total: agent["total"] as? Int ?? 0, error: agent["error"] as? String)
        }
        return ImportHost(id: hostID, label: row["label"] as? String ?? hostID, agents: agents)
    }
}

/// A saved thread of Zed's thread history.
struct SavedThread: Identifiable, Equatable {
    let id: String
    let title: String
    let agentID: String
    let agentName: String
    let hostID: String
    let hostLabel: String
    let paths: [String]
    let updatedAt: Date?
    /// The project folder is gone from the computer, so the agent cannot resume there.
    let folderMissing: Bool

    static func decode(_ row: [String: Any]) -> SavedThread? {
        guard let id = row["thread_id"] as? String, !id.isEmpty else { return nil }
        let title: String = row["title"] as? String ?? ""
        return SavedThread(id: id, title: title.isEmpty ? "Без названия" : title,
                           agentID: row["agent_id"] as? String ?? "",
                           agentName: row["agent_name"] as? String ?? "Agent",
                           hostID: row["host_id"] as? String ?? "local",
                           hostLabel: row["host_label"] as? String ?? "",
                           paths: row["paths"] as? [String] ?? [],
                           updatedAt: date(row["updated_at"] as? String),
                           folderMissing: row["folder_missing"] as? Bool ?? false)
    }

    /// Zed writes RFC 3339 with or without a fraction of a second.
    private static func date(_ text: String?) -> Date? {
        guard let text else { return nil }
        let formatter = ISO8601DateFormatter()
        if let date = formatter.date(from: text) { return date }
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter.date(from: text)
    }
}

// MARK: Import

struct ThreadImportView: View {
    let scope: ImportScope
    /// The presenter navigates to this thread after the sheet closes.
    let onOpen: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @State private var scan: ImportScan?
    @State private var unchecked: Set<String> = []
    @State private var includeOtherChannels = true
    @State private var issue = ""
    @State private var importing = false
    @State private var imported: Int?
    @State private var attempt = 0
    @State private var showingHistory = false
    @State private var openedFromHistory: String?

    var body: some View {
        NavigationStack {
            list
                .navigationTitle("Импорт тредов")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { toolbar }
                .safeAreaInset(edge: .bottom) { actions }
                .task(id: attempt) { await load() }
                .sheet(isPresented: $showingHistory, onDismiss: { finishOpening() }) {
                    ThreadHistoryView(scope: scope) { openedFromHistory = $0 }
                }
        }
    }

    private var list: some View {
        List {
            introSection
            if let scan {
                ForEach(scan.hosts) { host in hostSection(host) }
                channelSection(scan)
                closedSection(scan)
            }
        }
        .listStyle(.insetGrouped)
    }

    @ViewBuilder private var introSection: some View {
        Section {
            Text(introduction).font(.subheadline).foregroundStyle(ZLTheme.muted)
            if !issue.isEmpty { Text(issue).font(.subheadline).foregroundStyle(ZLTheme.warning) }
            if scan == nil && issue.isEmpty {
                HStack(spacing: 10) { ProgressView(); Text("Спрашиваю агентов…").font(.subheadline) }
            }
        }
    }

    private var introduction: String {
        if let name = scope.projectName {
            return "Проект \(name). Треды агентов, в том числе запущенные вне Zed, появятся в истории тредов."
        }
        return "Треды Claude, Codex и других агентов, в том числе запущенные вне Zed, появятся в истории тредов."
    }

    private func hostSection(_ host: ImportHost) -> some View {
        Section {
            if host.agents.isEmpty { Text("Внешних агентов нет.").foregroundStyle(ZLTheme.muted) }
            ForEach(host.agents) { agent in agentRow(agent) }
        } header: {
            Text(host.label)
        }
    }

    private func agentRow(_ agent: ImportAgent) -> some View {
        let checked: Bool = agent.selectable && !unchecked.contains(agent.id)
        return Button {
            if unchecked.contains(agent.id) { unchecked.remove(agent.id) } else { unchecked.insert(agent.id) }
        } label: {
            ImportRow(name: agent.name, caption: agent.caption, checked: checked,
                      busy: agent.status == "loading", failed: agent.status == "error")
        }
        .buttonStyle(.plain)
        .disabled(!agent.selectable || importing)
        .accessibilityIdentifier("import-agent-" + agent.agentID)
    }

    @ViewBuilder private func channelSection(_ scan: ImportScan) -> some View {
        if !scan.otherChannels.isEmpty {
            Section("Другие версии Zed") {
                Button { includeOtherChannels.toggle() } label: {
                    ImportRow(name: scan.otherChannels.joined(separator: ", "), caption: "треды из их истории",
                              checked: includeOtherChannels, busy: false, failed: false)
                }
                .buttonStyle(.plain)
                .disabled(importing)
            }
        }
    }

    @ViewBuilder private func closedSection(_ scan: ImportScan) -> some View {
        if !scan.closedHosts.isEmpty {
            Section("Не открыты") {
                Text(scan.closedHosts.joined(separator: ", ") + ": откройте проект на этом сервере, чтобы импортировать его треды.")
                    .font(.footnote).foregroundStyle(ZLTheme.muted)
            }
        }
    }

    @ToolbarContentBuilder private var toolbar: some ToolbarContent {
        ToolbarItem(placement: .cancellationAction) {
            Button("Готово") { dismiss() }
        }
        ToolbarItem(placement: .topBarTrailing) {
            Button { imported = nil; attempt += 1 } label: { Image(systemName: "arrow.clockwise") }
                .disabled(importing)
                .accessibilityLabel("Обновить список")
        }
    }

    private var selected: [ImportAgent] { scan?.selected(unchecked: unchecked) ?? [] }
    private var channels: Bool { includeOtherChannels && !(scan?.otherChannels.isEmpty ?? true) }

    private var importTitle: String {
        if importing { return "Импортирую…" }
        let count: Int = selected.reduce(0) { $0 + $1.importable }
        return count > 0 ? "Импортировать (\(count))" : "Импортировать"
    }

    private var actions: some View {
        VStack(spacing: 8) {
            if let imported {
                Text(imported == 0 ? "Новых тредов не нашлось." : "Импортировано тредов: \(imported).")
                    .font(.subheadline).foregroundStyle(ZLTheme.healthy)
            }
            HStack(spacing: 10) {
                Button("История") { showingHistory = true }
                    .buttonStyle(.bordered).frame(maxWidth: .infinity)
                Button(importTitle) { Task { await runImport() } }
                    .buttonStyle(.borderedProminent).frame(maxWidth: .infinity)
                    .disabled(importing || scan == nil || (selected.isEmpty && !channels))
                    .accessibilityIdentifier("import-run")
            }
        }
        .padding(12)
        .background(ZLTheme.surface)
    }

    private func finishOpening() {
        guard let id = openedFromHistory else { return }
        openedFromHistory = nil
        onOpen(id)
        dismiss()
    }

    private func request(scanID: String?) async throws -> ImportScan {
        var params: [String: Any] = [:]
        if let projectID = scope.projectID { params["project_id"] = projectID }
        if let scanID { params["scan_id"] = scanID }
        let result = try await session.importRPC("import.scan", params)
        guard let decoded = ImportScan.decode(result) else { throw GatewayFailure.invalidResponse }
        return decoded
    }

    private func load() async {
        issue = ""
        scan = nil
        do {
            var current: ImportScan = try await request(scanID: nil)
            scan = current
            while current.loading {
                try await Task.sleep(for: .milliseconds(1500))
                current = try await request(scanID: current.id)
                scan = current
            }
        } catch {
            if !Task.isCancelled { issue = SessionManager.failureText(error) }
        }
    }

    private func runImport() async {
        guard let scanned = scan else { return }
        importing = true
        issue = ""
        defer { importing = false }
        let agents: [[String: String]] = selected.map { ["host_id": $0.hostID, "agent_id": $0.agentID] }
        do {
            let result = try await session.importRPC("import.run", [
                "scan_id": scanned.id, "agents": agents, "other_channels": channels,
            ])
            imported = result["imported"] as? Int ?? 0
            includeOtherChannels = false
            // The counts are computed against what is saved now.
            scan = try await request(scanID: scanned.id)
        } catch {
            issue = SessionManager.failureText(error)
        }
    }
}

private struct ImportRow: View {
    let name: String
    let caption: String
    let checked: Bool
    let busy: Bool
    let failed: Bool

    var body: some View {
        HStack(spacing: 12) {
            if busy {
                ProgressView().frame(width: 22)
            } else {
                Image(systemName: checked ? "checkmark.square.fill" : "square")
                    .foregroundStyle(checked ? ZLTheme.ink : ZLTheme.muted).frame(width: 22)
            }
            VStack(alignment: .leading, spacing: 3) {
                Text(name).foregroundStyle(ZLTheme.ink)
                Text(caption).font(.caption).foregroundStyle(failed ? ZLTheme.warning : ZLTheme.muted).lineLimit(3)
            }
            Spacer(minLength: 0)
        }
        .frame(minHeight: 44)
        .contentShape(Rectangle())
    }
}

// MARK: History

struct ThreadHistoryView: View {
    let scope: ImportScope
    /// Called with a thread `thread.list` exposes; the sheet then closes.
    let onOpen: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @State private var query = ""
    @State private var threads: [SavedThread] = []
    @State private var total = 0
    @State private var next: Int?
    @State private var loading = true
    @State private var issue = ""

    var body: some View {
        NavigationStack {
            list
                .navigationTitle("История тредов")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Готово") { dismiss() }
                    }
                }
                .searchable(text: $query, prompt: "Поиск по названию и папке")
                .task(id: query) {
                    if !query.isEmpty { try? await Task.sleep(for: .milliseconds(400)) }
                    if !Task.isCancelled { await load(offset: 0) }
                }
        }
    }

    private var list: some View {
        List {
            statusSection
            Section {
                ForEach(threads) { thread in row(thread) }
                if loading { HStack(spacing: 10) { ProgressView(); Text("Загружаю…") } }
                if let next, !loading {
                    Button("Показать ещё") { Task { await load(offset: next) } }
                }
            } header: {
                Text((scope.projectName.map { $0 + " · " } ?? "") + "тредов: \(total)")
            }
        }
        .listStyle(.insetGrouped)
    }

    @ViewBuilder private var statusSection: some View {
        if let progress = session.workspaceProgress {
            Section { HStack(spacing: 10) { ProgressView(); Text(progress).font(.subheadline) } }
        }
        let problem: String = issue.isEmpty ? session.workspaceIssue : issue
        if !problem.isEmpty {
            Section { Text(problem).font(.subheadline).foregroundStyle(ZLTheme.warning) }
        }
        if threads.isEmpty && !loading && issue.isEmpty {
            Section {
                Text(query.isEmpty ? "История пуста. Импортируйте треды агентов." : "Ничего не найдено.")
                    .font(.subheadline).foregroundStyle(ZLTheme.muted)
            }
        }
    }

    private func row(_ thread: SavedThread) -> some View {
        Button { open(thread) } label: {
            VStack(alignment: .leading, spacing: 3) {
                Text(thread.title).font(.subheadline.weight(.medium)).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text(meta(thread)).font(.caption).foregroundStyle(ZLTheme.muted).lineLimit(1)
                if thread.folderMissing {
                    Text("папка проекта удалена").font(.caption2).foregroundStyle(ZLTheme.muted)
                }
            }
            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(session.workspaceProgress != nil)
    }

    private func meta(_ thread: SavedThread) -> String {
        var parts: [String] = [thread.agentName]
        if thread.hostID != "local" { parts.append(thread.hostLabel) }
        let folders: [String] = thread.paths.compactMap { $0.split(separator: "/").last.map(String.init) }
        parts.append(folders.joined(separator: ", "))
        if let date = thread.updatedAt { parts.append(ExtrasFormat.ago(date)) }
        return parts.filter { !$0.isEmpty }.joined(separator: " · ")
    }

    private func open(_ thread: SavedThread) {
        session.clearWorkspaceIssue()
        let history = WorkspaceHistoryThread(id: thread.id, title: thread.title, agent: thread.agentID,
                                             updatedAt: thread.updatedAt, loaded: false)
        Task {
            guard let id = await session.openHistoryThread(history) else { return }
            onOpen(id)
            dismiss()
        }
    }

    private func load(offset: Int) async {
        loading = true
        defer { loading = false }
        var params: [String: Any] = ["offset": offset]
        if let projectID = scope.projectID { params["project_id"] = projectID }
        let trimmed: String = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { params["query"] = trimmed }
        do {
            let result = try await session.importRPC("history.list", params)
            let rows: [[String: Any]] = result["threads"] as? [[String: Any]] ?? []
            let page: [SavedThread] = rows.compactMap(SavedThread.decode)
            if offset == 0 {
                threads = page
            } else {
                let known: Set<String> = Set(threads.map(\.id))
                threads += page.filter { !known.contains($0.id) }
            }
            total = result["total"] as? Int ?? threads.count
            next = result["next_offset"] as? Int
            issue = ""
        } catch {
            if !Task.isCancelled { issue = SessionManager.failureText(error) }
        }
    }
}
