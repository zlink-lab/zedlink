import SwiftUI

/// Title of a thread for autopilot rows: the Summary row's title, else a short id.
@MainActor enum AutopilotTitles {
    static func title(_ summary: SummaryStore, gatewayID: String, targetID: String?, threadID: String?) -> String {
        guard let targetID, let threadID else { return "Zed" }
        let id: String = [gatewayID.lowercased(), targetID, threadID].joined(separator: "\n")
        return summary.entries.first(where: { $0.id == id })?.title ?? "Тред \(threadID.prefix(8))"
    }

    static func agent(_ summary: SummaryStore, gatewayID: String, targetID: String?, threadID: String?) -> String? {
        guard let targetID, let threadID else { return nil }
        let id: String = [gatewayID.lowercased(), targetID, threadID].joined(separator: "\n")
        return summary.entries.first(where: { $0.id == id })?.agent
    }
}

/// The "Автопилот" tab.
struct AutopilotTabView: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var summary: SummaryStore

    var body: some View {
        NavigationStack {
            List {
                if extras.autopilot.isEmpty {
                    Text("Ни один сохранённый gateway пока не сообщил об автопилоте.")
                        .font(.subheadline).foregroundStyle(ZLTheme.muted)
                        .listRowBackground(ZLTheme.background)
                }
                AutopilotSection()
            }
            .listStyle(.plain).scrollContentBackground(.hidden).background(ZLTheme.background)
            .navigationTitle("Автопилот").navigationBarTitleDisplayMode(.inline)
            .refreshable { await refresh() }
            .task {
                while !Task.isCancelled {
                    await refresh()
                    try? await Task.sleep(for: .seconds(60))
                }
            }
            .navigationDestination(for: SummaryRoute.self) { route in
                switch route {
                case .autopilotHistory: AutopilotHistoryView(scope: AutopilotHistoryScope())
                case .autopilotSettings: AutopilotSettingsView()
                default: EmptyView()
                }
            }
        }
    }

    private func refresh() async {
        // Job and log rows are titled from the summary's threads.
        await summary.refresh(profiles: profiles.profiles)
        await extras.refresh(profiles: profiles.profiles, preferring: session.profile)
    }
}

/// Scheduled jobs of every gateway (swipe to cancel), the last log lines and a link to the full
/// history. Hidden when no saved gateway supports `autopilot.status`.
struct AutopilotSection: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var summary: SummaryStore
    @State private var issue = ""
    @State private var editing: JobRow?

    private struct JobRow: Identifiable {
        let gatewayID: String
        let job: AutopilotJob
        var id: String { gatewayID + "\n" + job.jobID }
    }

    private struct LogRow: Identifiable {
        let gatewayID: String
        let entry: AutopilotLogEntry
        var id: String { gatewayID + "\n" + entry.id }
    }

    private var gateways: [String] { extras.autopilot.keys.sorted() }

    private var jobs: [JobRow] {
        gateways.flatMap { gateway in
            (extras.autopilot[gateway]?.jobs ?? []).map { JobRow(gatewayID: gateway, job: $0) }
        }.sorted { $0.job.at < $1.job.at }
    }

    private var log: [LogRow] {
        let rows: [LogRow] = gateways.flatMap { gateway in
            (extras.autopilot[gateway]?.log ?? []).map { LogRow(gatewayID: gateway, entry: $0) }
        }
        return Array(rows.sorted { $0.entry.at > $1.entry.at }.prefix(5))
    }

    private var disabledEverywhere: Bool {
        !gateways.isEmpty && gateways.allSatisfy { extras.autopilot[$0]?.settings.enabled == false }
    }

    var body: some View {
        if !extras.autopilot.isEmpty {
            Section {
                jobAndLogRows
                if !issue.isEmpty {
                    Text(issue).font(.caption).foregroundStyle(ZLTheme.danger).listRowBackground(ZLTheme.background)
                }
                NavigationLink(value: SummaryRoute.autopilotSettings) {
                    Label("Настройки автопилота", systemImage: "slider.horizontal.3")
                        .font(.footnote)
                }
                .listRowBackground(ZLTheme.background)
                .accessibilityIdentifier("summary-autopilot-settings")
            } header: {
                SectionLabel("Задания · \(jobs.count)")
                    .accessibilityIdentifier("summary-autopilot")
            }
        }
    }

    @ViewBuilder private var jobAndLogRows: some View {
        if jobs.isEmpty {
            Text(emptyText)
                .font(.footnote).foregroundStyle(ZLTheme.muted)
                .listRowBackground(ZLTheme.background)
        }
        ForEach(jobs) { row in
            Button { editing = row } label: { jobRow(row).contentShape(Rectangle()) }
                .buttonStyle(.plain)
                // A cache warm-up is the autopilot's own job: it can only be cancelled.
                .disabled(row.job.kind == "warm")
                .listRowBackground(ZLTheme.background)
                .swipeActions(edge: .trailing) {
                    Button("Отменить", role: .destructive) { cancel(row) }
                }
                .sheet(isPresented: Binding(get: { editing?.id == row.id }, set: { if !$0 { editing = nil } })) {
                    editor(row)
                }
        }
        ForEach(log) { row in
            logRow(row).listRowBackground(ZLTheme.background)
        }
        NavigationLink(value: SummaryRoute.autopilotHistory) {
            Label("История автопилота", systemImage: "list.bullet.rectangle.portrait")
                .font(.footnote)
        }
        .listRowBackground(ZLTheme.background)
        .accessibilityIdentifier("summary-autopilot-history")
    }

    private var emptyText: String {
        if disabledEverywhere { return "Автопилот выключен в настройках (Settings › Автопилот)." }
        return "Заданий нет. Автопродолжение включено для тредов по умолчанию; выключить или запланировать продолжение можно в полосе автопилота треда или командой /auto."
    }

    private func jobRow(_ row: JobRow) -> some View {
        HStack(spacing: 10) {
            Image(systemName: row.job.kind == "warm" ? "flame" : "clock.arrow.circlepath")
                .foregroundStyle(ZLTheme.focus).frame(width: 22)
            VStack(alignment: .leading, spacing: 3) {
                Text(AutopilotTitles.title(summary, gatewayID: row.gatewayID, targetID: row.job.targetID, threadID: row.job.threadID))
                    .font(.subheadline.weight(.medium)).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text(jobDetail(row.job))
                    .font(.caption).foregroundStyle(ZLTheme.muted).lineLimit(2)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.vertical, 4)
        .accessibilityElement(children: .combine)
        .accessibilityHint("Нажмите, чтобы изменить. Смахните влево, чтобы отменить")
        .accessibilityIdentifier("autopilot-job-" + row.job.jobID)
    }

    private func jobDetail(_ job: AutopilotJob) -> String {
        var parts: [String] = [job.kindLabel + " в " + ExtrasFormat.time(job.at), job.reasonLabel]
        if let sequence = job.sequence {
            parts.insert("Серия: " + sequence.progressLabel + " · " + (job.text ?? ""), at: 0)
        }
        if job.attempts > 0 { parts.append("попыток: \(job.attempts)") }
        return parts.joined(separator: " · ")
    }

    private func logRow(_ row: LogRow) -> some View {
        AutopilotLogRow(entry: row.entry,
                        title: AutopilotTitles.title(summary, gatewayID: row.gatewayID, targetID: row.entry.targetID, threadID: row.entry.threadID))
    }

    @ViewBuilder private func editor(_ row: JobRow) -> some View {
        // The sheet keeps the job as it was opened; the gateway refuses it if the series moved on.
        if let job = editing?.job,
           let profile = GatewayExtrasStore.route(gatewayID: row.gatewayID, in: profiles.profiles, preferring: session.profile) {
            AutopilotJobEditor(profile: profile, job: job,
                               threadTitle: AutopilotTitles.title(summary, gatewayID: row.gatewayID, targetID: job.targetID, threadID: job.threadID),
                               agent: AutopilotTitles.agent(summary, gatewayID: row.gatewayID, targetID: job.targetID, threadID: job.threadID))
                .environmentObject(extras)
        }
    }

    private func cancel(_ row: JobRow) {
        guard let profile = GatewayExtrasStore.route(gatewayID: row.gatewayID, in: profiles.profiles, preferring: session.profile) else { return }
        issue = ""
        Task {
            do { try await extras.cancel(profile: profile, jobID: row.job.jobID) }
            catch { issue = AutopilotText.failure(error) }
        }
    }
}

/// One log line: action, thread, time, reason and detail code.
struct AutopilotLogRow: View {
    let entry: AutopilotLogEntry
    /// nil inside a thread (the thread is obvious there).
    let title: String?

    private var detail: String {
        var parts: [String] = [ExtrasFormat.time(entry.at)]
        if let reason = entry.reason { parts.append(AutopilotText.reason(reason)) }
        if let detail = entry.detail { parts.append(detail) }
        return parts.joined(separator: " · ")
    }

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: entry.symbol)
                .foregroundStyle(entry.action == "failed" ? ZLTheme.danger : ZLTheme.muted).frame(width: 22)
            VStack(alignment: .leading, spacing: 2) {
                Text(title.map { "\(entry.actionLabel) · \($0)" } ?? entry.actionLabel)
                    .font(.caption).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text(detail).font(.caption2).foregroundStyle(ZLTheme.muted).lineLimit(2)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .combine)
    }
}

/// Whether the autopilot strip is shown under thread headers. A setting of this phone.
enum AutopilotStripVisibility {
    static let key = "zedlink.thread.autopilotStrip"

    /// A swipe up or far enough to a side dismisses the strip.
    static func dismisses(_ translation: CGSize) -> Bool {
        translation.height < -24 || abs(translation.width) > 80
    }
}

/// "Продолжить в…" for one thread.
struct ThreadContinueSheet: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    let profile: ConnectionProfile
    let targetID: String
    let threadID: String
    let threadTitle: String
    let defaultText: String
    let agent: String?

    var body: some View {
        ContinueAtSheet(threadTitle: threadTitle, defaultText: defaultText,
                        fiveHourReset: { await extras.fiveHourReset(profile: profile, agent: agent) },
                        scheduleSeries: { date, series in
            await extras.scheduleSeriesFailure(profile: profile, targetID: targetID, threadID: threadID, at: date, series: series)
        }) { date, text in
            do {
                try await extras.schedule(profile: profile, targetID: targetID, threadID: threadID, at: date, text: text)
                await extras.loadThreadNotes(profile: profile, targetID: targetID, threadID: threadID)
                return nil
            } catch { return AutopilotText.failure(error) }
        }
    }
}

/// The autopilot of one thread in "Параметры треда". Hidden on gateways without `autopilot.status`.
struct ThreadAutopilotSection: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var session: SessionManager
    @AppStorage(AutopilotStripVisibility.key) private var showsStrip = true
    let ref: ThreadRef
    let profile: ConnectionProfile?
    @State private var busy = false
    @State private var issue = ""
    @State private var showingSchedule = false

    var body: some View {
        if let status = extras.autopilotStatus(gatewayID: ref.gatewayID) {
            let state: AutopilotThreadSummary = status.summary(targetID: ref.targetID, threadID: ref.threadID)
            Section {
                Text(state.statusText).font(.footnote)
                if let profile {
                    Toggle("Автопродолжение", isOn: Binding(get: { state.autoContinue },
                                                            set: { toggle(profile: profile, on: $0) }))
                        .disabled(busy || session.demoPreview)
                        .accessibilityIdentifier("thread-autopilot-toggle")
                    Button("Продолжить в…", systemImage: "clock") { showingSchedule = true }
                        .disabled(session.demoPreview)
                        .accessibilityIdentifier("thread-autopilot-schedule")
                        .sheet(isPresented: $showingSchedule) {
                            ThreadContinueSheet(profile: profile, targetID: ref.targetID, threadID: ref.threadID,
                                                threadTitle: ref.title, defaultText: status.settings.continueText,
                                                agent: session.threads.first { $0.id == ref.threadID }?.agentName)
                                .environmentObject(extras)
                        }
                    NavigationLink {
                        AutopilotHistoryView(scope: AutopilotHistoryScope(gatewayID: profile.gatewayID, targetID: ref.targetID, threadID: ref.threadID))
                    } label: { Label("История", systemImage: "list.bullet.rectangle") }
                }
                Toggle("Полоса под шапкой треда", isOn: $showsStrip)
                    .accessibilityIdentifier("thread-autopilot-strip-visible")
                if !issue.isEmpty {
                    Text(issue).font(.caption).foregroundStyle(ZLTheme.danger)
                }
            } header: { Text("Автопилот") } footer: {
                Text("Общие настройки: Settings › Автопилот.")
            }
        }
    }

    private func toggle(profile: ConnectionProfile, on: Bool) {
        busy = true; issue = ""
        Task {
            defer { busy = false }
            do { try await extras.setAutoContinue(profile: profile, targetID: ref.targetID, threadID: ref.threadID, on: on) }
            catch { issue = AutopilotText.failure(error) }
        }
    }
}

/// The autopilot strip under the thread header (§6.1): status, on/off, "Продолжить в…",
/// "История" and token statistics. Swiping it away hides it; "Параметры треда" has the same
/// actions and brings it back. Hidden on gateways without `autopilot.status`.
struct AutopilotThreadStrip: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var summary: SummaryStore
    let threadID: String
    let threadTitle: String
    @AppStorage(AutopilotStripVisibility.key) private var visible = true
    @State private var dragOffset = CGSize.zero
    @State private var busy = false
    @State private var issue = ""
    @State private var showingSchedule = false
    @State private var showingHistory = false
    @State private var showingStats = false

    private var status: AutopilotStatus? {
        guard let profile = session.profile else { return nil }
        return extras.autopilotStatus(gatewayID: profile.gatewayID)
    }

    var body: some View {
        if visible, let status, let profile = session.profile, let targetID = session.targetID {
            let state: AutopilotThreadSummary = status.summary(targetID: targetID, threadID: threadID)
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 8) {
                    Image(systemName: state.active ? "bolt.circle.fill" : "bolt.slash.circle")
                        .foregroundStyle(state.active ? ZLTheme.healthy : ZLTheme.muted)
                    Text(state.statusText).font(.caption.weight(.medium)).lineLimit(2)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .accessibilityIdentifier("autopilot-strip-status")
                    if busy { ProgressView().controlSize(.mini) }
                    Button(state.autoContinue ? "Выключить" : "Включить") {
                        toggle(profile: profile, targetID: targetID, on: !state.autoContinue)
                    }
                    .disabled(busy || session.demoPreview)
                    .accessibilityLabel(state.autoContinue ? "Выключить автопродолжение" : "Включить автопродолжение")
                    .accessibilityIdentifier("autopilot-strip-toggle")
                }
                HStack(spacing: 8) {
                    Button("Продолжить в…") { showingSchedule = true }
                        .accessibilityIdentifier("autopilot-strip-schedule")
                    Button("История") { showingHistory = true }
                        .accessibilityIdentifier("autopilot-strip-history")
                    Button("Токены") { showingStats = true }
                        .accessibilityIdentifier("autopilot-strip-stats")
                    Spacer(minLength: 0)
                }
                .disabled(session.demoPreview)
                if !issue.isEmpty {
                    Text(issue).font(.caption2).foregroundStyle(ZLTheme.danger).lineLimit(3)
                }
            }
            .font(.caption)
            .buttonStyle(.bordered).controlSize(.mini)
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(ZLTheme.surface)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("autopilot-strip")
            .accessibilityAction(named: "Скрыть полосу автопилота") { visible = false }
            .contentShape(Rectangle())
            .offset(dragOffset)
            .gesture(DragGesture(minimumDistance: 16)
                .onChanged { value in
                    // Follow the finger along one axis; the strip cannot be pulled down.
                    let sideways = abs(value.translation.width) > abs(value.translation.height)
                    dragOffset = sideways ? CGSize(width: value.translation.width, height: 0)
                        : CGSize(width: 0, height: min(0, value.translation.height))
                }
                .onEnded { value in
                    withAnimation(.easeOut(duration: 0.2)) {
                        if AutopilotStripVisibility.dismisses(value.translation) { visible = false }
                        dragOffset = .zero
                    }
                })
            .clipped()
            .sheet(isPresented: $showingSchedule) {
                ThreadContinueSheet(profile: profile, targetID: targetID, threadID: threadID,
                                    threadTitle: threadTitle, defaultText: status.settings.continueText,
                                    agent: session.threads.first { $0.id == threadID }?.agentName)
                    .environmentObject(extras)
            }
            .sheet(isPresented: $showingHistory) {
                NavigationStack {
                    AutopilotHistoryView(scope: AutopilotHistoryScope(gatewayID: profile.gatewayID, targetID: targetID, threadID: threadID))
                        .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Закрыть") { showingHistory = false } } }
                }
                .environmentObject(extras).environmentObject(summary)
            }
            .sheet(isPresented: $showingStats) {
                NavigationStack {
                    ThreadStatsView(profile: profile, targetID: targetID, threadID: threadID, title: threadTitle)
                        .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Закрыть") { showingStats = false } } }
                }
                .environmentObject(extras).environmentObject(session)
            }
        }
    }

    private func toggle(profile: ConnectionProfile, targetID: String, on: Bool) {
        busy = true; issue = ""
        Task {
            defer { busy = false }
            do { try await extras.setAutoContinue(profile: profile, targetID: targetID, threadID: threadID, on: on) }
            catch { issue = AutopilotText.failure(error) }
        }
    }
}

/// One line above the composer: how many messages wait. Tap opens them, holding it offers the
/// frequent actions.
struct ThreadOutboxBar: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var session: SessionManager
    let threadID: String
    @State private var showing = false

    private var jobCount: Int { ThreadOutbox.jobs(extras, session, threadID).count }

    private var title: String {
        var parts: [String] = []
        if !session.queuedMessages.isEmpty { parts.append("В очереди \(session.queuedMessages.count)") }
        if jobCount > 0 { parts.append("Запланировано \(jobCount)") }
        return parts.joined(separator: " · ")
    }

    var body: some View {
        VStack(spacing: 0) {
            if !title.isEmpty {
                Button { showing = true } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "tray.full")
                        Text(title).lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                        Image(systemName: "chevron.up")
                    }
                    .font(.footnote).foregroundStyle(ZLTheme.ink)
                    .frame(minHeight: 40).padding(.horizontal, 14).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .contextMenu {
                    if let next = session.queuedMessages.first, ThreadOutbox.canAct(on: next, session) {
                        Button("Отправить следующее сейчас", systemImage: "paperplane") {
                            Task { await session.sendQueuedNow(next) }
                        }
                    }
                    Button("Показать всё", systemImage: "list.bullet") { showing = true }
                    if !session.queuedMessages.isEmpty && session.capabilities.contains("thread.queue.clear") {
                        Button("Очистить очередь", systemImage: "trash", role: .destructive) {
                            Task { await session.clearQueue() }
                        }
                    }
                }
                .background(ZLTheme.surface).overlay(alignment: .top) { Hairline() }
                .accessibilityIdentifier("thread-outbox")
            }
        }
        .task(id: threadID) {
            // The gateway sends jobs on its own: keep the count current while it is on screen.
            while !Task.isCancelled {
                if let profile = session.profile, !session.demoPreview,
                   extras.autopilotStatus(gatewayID: profile.gatewayID) != nil {
                    await extras.refreshAutopilot(profile)
                }
                do { try await Task.sleep(for: .seconds(15)) } catch { return }
            }
        }
        .sheet(isPresented: $showing) {
            ThreadOutbox(threadID: threadID)
                .environmentObject(extras).environmentObject(session)
                .presentationDetents([.medium, .large])
        }
    }
}

/// Queued and scheduled messages of a thread. Swipe right to send now, left to delete; hold a
/// row for the menu; tap to edit.
struct ThreadOutbox: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var session: SessionManager
    let threadID: String
    @State private var editing: AutopilotJob?
    @State private var busy = false
    @State private var issue = ""

    static func jobs(_ extras: GatewayExtrasStore, _ session: SessionManager, _ threadID: String) -> [AutopilotJob] {
        guard let profile = session.profile, let targetID = session.targetID,
              let status = extras.autopilotStatus(gatewayID: profile.gatewayID) else { return [] }
        return status.jobs
            .filter { $0.targetID == targetID && $0.threadID == threadID && $0.kind != "warm" }
            .sorted { $0.at < $1.at }
    }

    /// Per-message actions need a bridge that names queue entries.
    static func canAct(on entry: NativeQueueEntry, _ session: SessionManager) -> Bool {
        entry.entryID != nil && session.capabilities.contains("thread.queue.send_now")
    }

    private var jobs: [AutopilotJob] { Self.jobs(extras, session, threadID) }

    var body: some View {
        NavigationStack {
            List {
                if session.queuedMessages.isEmpty && jobs.isEmpty {
                    Text("Ничего не ждёт отправки.").foregroundStyle(ZLTheme.muted)
                }
                if !issue.isEmpty { Text(issue).font(.caption).foregroundStyle(ZLTheme.danger) }
                if !session.issue.isEmpty { Text(session.issue).font(.caption).foregroundStyle(ZLTheme.warning) }
                if !session.queuedMessages.isEmpty {
                    Section("В очереди Zed") {
                        ForEach(session.queuedMessages) { entry in queueRow(entry) }
                    }
                }
                if !jobs.isEmpty {
                    Section("Запланировано") {
                        ForEach(jobs) { job in jobRow(job) }
                    }
                }
            }
            .disabled(busy || session.demoPreview || session.selectedThreadID != threadID)
            .navigationTitle("Ожидают отправки").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } }
                if !session.queuedMessages.isEmpty && session.capabilities.contains("thread.queue.clear") {
                    ToolbarItem(placement: .primaryAction) {
                        Menu("Ещё", systemImage: "ellipsis.circle") {
                            Button("Очистить очередь", systemImage: "trash", role: .destructive) {
                                Task { await session.clearQueue() }
                            }
                        }
                    }
                }
            }
            .sheet(item: $editing) { job in editSheet(job) }
        }
    }

    @ViewBuilder private func queueRow(_ entry: NativeQueueEntry) -> some View {
        if Self.canAct(on: entry, session) {
            Button { edit(entry) } label: {
                Text(entry.preview).foregroundStyle(ZLTheme.ink).lineLimit(3)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .swipeActions(edge: .leading) {
                Button("Сейчас", systemImage: "paperplane") { Task { await session.sendQueuedNow(entry) } }
                    .tint(ZLTheme.focus)
            }
            .swipeActions(edge: .trailing) {
                Button("Удалить", systemImage: "trash", role: .destructive) { Task { await session.deleteQueued(entry) } }
            }
            .contextMenu {
                Button("Отправить сейчас", systemImage: "paperplane") { Task { await session.sendQueuedNow(entry) } }
                if entry.text != nil { Button("Изменить", systemImage: "pencil") { edit(entry) } }
                Button("Удалить", systemImage: "trash", role: .destructive) { Task { await session.deleteQueued(entry) } }
            }
        } else {
            Text(entry.preview).lineLimit(3)
        }
    }

    private func edit(_ entry: NativeQueueEntry) {
        guard entry.text != nil else {
            issue = "Это сообщение с вложениями или слишком длинное: измените его на компьютере."
            return
        }
        Task {
            await session.editQueued(entry)
            dismiss()
        }
    }

    private func jobRow(_ job: AutopilotJob) -> some View {
        Button { editing = job } label: {
            VStack(alignment: .leading, spacing: 3) {
                Text(job.text ?? job.kindLabel).foregroundStyle(ZLTheme.ink).lineLimit(3)
                Text(ExtrasFormat.time(job.at) + (job.sequence.map { " · " + $0.progressLabel } ?? ""))
                    .font(.caption).foregroundStyle(ZLTheme.muted)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .swipeActions(edge: .leading) {
            Button("Сейчас", systemImage: "paperplane") { runNow(job) }.tint(ZLTheme.focus)
        }
        .swipeActions(edge: .trailing) {
            Button("Отменить", systemImage: "trash", role: .destructive) { cancel(job) }
        }
        .contextMenu {
            Button("Отправить сейчас", systemImage: "paperplane") { runNow(job) }
            Button("Изменить", systemImage: "pencil") { editing = job }
            Button(job.sequence == nil ? "Отменить" : "Отменить всю серию", systemImage: "trash", role: .destructive) { cancel(job) }
        }
    }

    @ViewBuilder private func editSheet(_ job: AutopilotJob) -> some View {
        if let profile = session.profile {
            AutopilotJobEditor(profile: profile, job: job,
                               threadTitle: session.threads.first { $0.id == threadID }?.title ?? "Тред",
                               agent: session.threads.first { $0.id == threadID }?.agentName)
                .environmentObject(extras)
        }
    }

    private func runNow(_ job: AutopilotJob) {
        perform { try await extras.runNow(profile: $0, jobID: job.jobID) }
    }

    private func cancel(_ job: AutopilotJob) {
        perform { try await extras.cancel(profile: $0, jobID: job.jobID) }
    }

    private func perform(_ action: @escaping @MainActor (ConnectionProfile) async throws -> Void) {
        guard let profile = session.profile else { return }
        busy = true; issue = ""
        Task {
            defer { busy = false }
            do { try await action(profile) }
            catch { issue = AutopilotText.failure(error) }
        }
    }
}

/// Autopilot actions of this thread as small system notes (§6.4). They are never sent to the
/// agent. Transcript entries carry no time, so the notes of the last day follow the messages.
struct AutopilotThreadNotes: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var session: SessionManager
    let threadID: String
    /// Changes when the thread's turn state changes, to reload the notes.
    let trigger: String

    private var notes: [AutopilotLogEntry] {
        guard let profile = session.profile, let targetID = session.targetID else { return [] }
        let since: Date = Date().addingTimeInterval(-24 * 60 * 60)
        let recent: [AutopilotLogEntry] = extras.notes(gatewayID: profile.gatewayID, targetID: targetID, threadID: threadID)
            .filter { $0.at >= since }
        return Array(Array(recent.prefix(3)).reversed())
    }

    private var stopPercent: Int {
        guard let profile = session.profile else { return 98 }
        return extras.autopilotStatus(gatewayID: profile.gatewayID)?.settings.stopPercent ?? 98
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(notes) { entry in
                Label {
                    Text("\(ExtrasFormat.time(entry.at)) · \(entry.note(stopPercent: stopPercent))")
                } icon: { Image(systemName: entry.symbol) }
                .font(.caption2).foregroundStyle(ZLTheme.muted)
                .frame(maxWidth: .infinity, alignment: .center)
                .accessibilityIdentifier("autopilot-note-" + entry.id)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, notes.isEmpty ? 0 : 8)
        .task(id: trigger + "\n" + (session.autopilotNote ?? "")) {
            guard let profile = session.profile, let targetID = session.targetID, !session.demoPreview else { return }
            await extras.loadThreadNotes(profile: profile, targetID: targetID, threadID: threadID)
        }
    }
}

struct AutopilotHistoryScope: Hashable {
    /// nil: every saved gateway that supports the autopilot.
    var gatewayID: String? = nil
    var targetID: String? = nil
    var threadID: String? = nil
}

/// Full autopilot history (`autopilot.history`, newest first, paged by `before`).
struct AutopilotHistoryView: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var summary: SummaryStore
    let scope: AutopilotHistoryScope
    @State private var rows: [Row] = []
    @State private var complete: Set<String> = []
    @State private var loading = false
    @State private var issue = ""

    struct Row: Identifiable, Equatable {
        let gatewayID: String
        let entry: AutopilotLogEntry
        var id: String { gatewayID + "\n" + entry.id }
    }

    private var gateways: [ConnectionProfile] {
        let all: [ConnectionProfile] = GatewayExtrasStore.gateways(profiles.profiles, preferring: session.profile)
        if let gatewayID = scope.gatewayID {
            return all.filter { $0.gatewayID.caseInsensitiveCompare(gatewayID) == .orderedSame }
        }
        return all.filter { extras.autopilotStatus(gatewayID: $0.gatewayID) != nil }
    }

    private var canLoadMore: Bool {
        gateways.contains { !complete.contains($0.gatewayID.lowercased()) }
    }

    var body: some View {
        List {
            if rows.isEmpty {
                Text(loading ? "Загружаю историю…" : (issue.isEmpty ? "Автопилот ещё ничего не делал." : issue))
                    .font(.subheadline).foregroundStyle(ZLTheme.muted)
            } else if !issue.isEmpty {
                Text(issue).font(.caption).foregroundStyle(ZLTheme.warning)
            }
            ForEach(rows) { row in
                AutopilotLogRow(entry: row.entry,
                                title: scope.threadID == nil
                                    ? AutopilotTitles.title(summary, gatewayID: row.gatewayID, targetID: row.entry.targetID, threadID: row.entry.threadID)
                                    : nil)
            }
            if !rows.isEmpty && canLoadMore {
                Button(loading ? "Загружаю…" : "Показать ещё") { Task { await load(more: true) } }
                    .disabled(loading).font(.footnote)
            }
        }
        .listStyle(.insetGrouped).scrollContentBackground(.hidden).background(ZLTheme.background)
        .navigationTitle(scope.threadID == nil ? "История автопилота" : "Автопилот в треде")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await load(more: false) }
        .task { await load(more: false) }
    }

    private func load(more: Bool) async {
        guard !loading else { return }
        loading = true; issue = ""
        defer { loading = false }
        var next: [Row] = more ? rows : []
        var done: Set<String> = more ? complete : []
        for profile in gateways {
            let gateway: String = profile.gatewayID.lowercased()
            guard !done.contains(gateway) else { continue }
            let before: Date? = more ? next.filter { $0.gatewayID == gateway }.map(\.entry.at).min() : nil
            do {
                let page = try await extras.history(profile: profile, targetID: scope.targetID, threadID: scope.threadID,
                                                    before: before, limit: 100)
                let known: Set<String> = Set(next.map(\.id))
                next += page.entries.map { Row(gatewayID: gateway, entry: $0) }.filter { !known.contains($0.id) }
                if page.complete { done.insert(gateway) }
            } catch {
                issue = "\(profile.name): \(AutopilotText.failure(error))"
            }
        }
        rows = next.sorted { $0.entry.at > $1.entry.at }
        complete = done
    }
}

/// "Продолжить в…": a time within the next seven days and an optional text (`autopilot.schedule`).
struct ContinueAtSheet: View {
    @Environment(\.dismiss) private var dismiss
    let threadTitle: String
    let defaultText: String
    let heading: String
    let note: String
    let schedule: (Date, String?) async -> String?
    /// nil hides the series switch.
    let scheduleSeries: ((Date, AutopilotSequence) async -> String?)?
    private let fiveHourReset: (() async -> Date?)?
    private let startsAsSeries: Bool
    @State private var isSeries = false
    @State private var steps: [Step] = []
    @State private var cycles = 5
    @State private var pauseMinutes = 0
    @State private var date = ContinueAtSheet.defaultDate()
    @State private var text: String
    @State private var busy = false
    @State private var issue = ""

    init(threadTitle: String, defaultText: String, heading: String = "Продолжить в…",
         note: String = "Gateway отправит текст в этот тред в выбранное время; занятый тред поставит его в очередь. Не дальше 7 дней.",
         initialText: String = "", initialDate: Date? = nil,
         startsAsSeries: Bool = false, fiveHourReset: (() async -> Date?)? = nil,
         scheduleSeries: ((Date, AutopilotSequence) async -> String?)? = nil,
         schedule: @escaping (Date, String?) async -> String?) {
        self.threadTitle = threadTitle
        self.defaultText = defaultText
        self.heading = heading
        self.note = note
        self.schedule = schedule
        self.scheduleSeries = scheduleSeries
        self.fiveHourReset = fiveHourReset
        self.startsAsSeries = startsAsSeries
        _text = State(initialValue: initialText)
        if let initialDate, initialDate > Date().addingTimeInterval(60) {
            _date = State(initialValue: initialDate)
        }
    }

    private static func defaultDate() -> Date {
        let next = Date().addingTimeInterval(60 * 60)
        let minute = Calendar.current.component(.minute, from: next)
        let rounded = next.addingTimeInterval(TimeInterval(((5 - minute % 5) % 5) * 60))
        return Calendar.current.dateInterval(of: .minute, for: rounded)?.start ?? rounded
    }

    private var range: ClosedRange<Date> {
        let now = Date()
        return now.addingTimeInterval(60)...now.addingTimeInterval(7 * 24 * 60 * 60 - 60)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(threadTitle).font(.subheadline.weight(.medium)).lineLimit(2)
                    DatePicker("Когда", selection: $date, in: range, displayedComponents: [.date, .hourAndMinute])
                        .accessibilityIdentifier("autopilot-continue-at")
                    SchedulePresetRows(date: $date, fiveHourReset: fiveHourReset)
                } footer: {
                    Text(note)
                }
                if scheduleSeries != nil {
                    Section {
                        Toggle("Серия по кругу", isOn: $isSeries)
                            .accessibilityIdentifier("autopilot-series")
                    }
                }
                if isSeries {
                    seriesSections
                } else {
                    Section("Текст") {
                        TextField(defaultText.isEmpty ? "продолжай" : defaultText, text: $text, axis: .vertical)
                            .lineLimit(1...4)
                            .accessibilityIdentifier("autopilot-continue-text")
                    }
                }
                if !issue.isEmpty {
                    Section { Text(issue).foregroundStyle(ZLTheme.danger).font(.footnote) }
                }
            }
            .navigationTitle(heading).navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() }.disabled(busy) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Запланировать") { submit() }.disabled(busy || (isSeries && seriesMessages == nil))
                        .accessibilityIdentifier("autopilot-schedule")
                }
            }
            .interactiveDismissDisabled(busy)
            .onAppear { if startsAsSeries { isSeries = true } }
            .onChange(of: isSeries) { _, on in
                guard on, steps.isEmpty else { return }
                let typed: String = text.trimmingCharacters(in: .whitespacesAndNewlines)
                steps = [Step(text: "/compact"), Step(text: typed.isEmpty ? "продолжай по плану" : typed)]
            }
        }
    }

    private struct Step: Identifiable {
        let id = UUID()
        var text: String
    }

    /// The trimmed messages; nil while one of them is empty.
    private var seriesMessages: [String]? {
        let messages: [String] = steps.map { $0.text.trimmingCharacters(in: .whitespacesAndNewlines) }
        return messages.isEmpty || messages.contains("") ? nil : messages
    }

    @ViewBuilder private var seriesSections: some View {
        Section {
            ForEach($steps) { $step in
                TextField("Сообщение", text: $step.text, axis: .vertical)
                    .lineLimit(1...4)
                    .deleteDisabled(steps.count < 2)
            }
            .onDelete { steps.remove(atOffsets: $0) }
            if steps.count < AutopilotSequence.maximumMessages {
                Button("Добавить сообщение", systemImage: "plus") { steps.append(Step(text: "")) }
                    .accessibilityIdentifier("autopilot-series-add")
            }
        } header: { Text("Сообщения по порядку") } footer: {
            Text("«/compact» сжимает контекст треда. Смахните строку влево, чтобы удалить.")
        }
        Section {
            Stepper("Циклов: \(cycles)", value: $cycles, in: 1...AutopilotSequence.maximumCycles)
                .accessibilityIdentifier("autopilot-series-cycles")
            Stepper("Пауза: \(max(1, pauseMinutes)) мин", value: $pauseMinutes, in: 0...1440, step: 5)
        } footer: {
            Text("Всего сообщений: \(steps.count * cycles). Первое уйдёт в выбранное время, каждое следующее — когда агент закончит предыдущее и пройдёт пауза. При лимите серия ждёт сброса. Изменить или отменить серию можно в Сводке.")
        }
    }

    private func submit() {
        busy = true; issue = ""
        let trimmed: String = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let chosen: Date = SchedulePreset.sendable(date, now: Date())
        let series: AutopilotSequence? = isSeries ? seriesMessages.map {
            AutopilotSequence(messages: $0, cycles: cycles, pauseMinutes: pauseMinutes)
        } : nil
        Task {
            let failure: String?
            if let series, let scheduleSeries {
                failure = await scheduleSeries(chosen, series)
            } else {
                failure = await schedule(chosen, trimmed.isEmpty ? nil : trimmed)
            }
            busy = false
            if let failure { issue = failure } else { dismiss() }
        }
    }
}

/// Editing a waiting job: the time and text of a single message, or a whole series.
struct AutopilotJobEditor: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    let profile: ConnectionProfile
    let job: AutopilotJob
    let threadTitle: String
    let agent: String?

    private func fiveHourReset() async -> Date? {
        await extras.fiveHourReset(profile: profile, agent: agent)
    }

    var body: some View {
        if let sequence = job.sequence {
            SeriesEditSheet(threadTitle: threadTitle, date: job.at, sequence: sequence,
                            fiveHourReset: fiveHourReset) { date, edit in
                do {
                    try await extras.updateSeries(profile: profile, jobID: job.jobID, at: date, edit: edit)
                    return nil
                } catch is AutopilotSequenceUnsupported {
                    return "Этот gateway ещё не умеет менять серию целиком. Обновите его."
                } catch { return AutopilotText.failure(error) }
            }
        } else {
            ContinueAtSheet(threadTitle: threadTitle, defaultText: job.text ?? "", heading: "Изменить",
                            note: "Новый текст и время запланированного сообщения.",
                            initialText: job.text ?? "", initialDate: job.at,
                            fiveHourReset: fiveHourReset) { date, text in
                do {
                    try await extras.update(profile: profile, jobID: job.jobID, at: date, text: text)
                    return nil
                } catch { return AutopilotText.failure(error) }
            }
        }
    }
}

/// A running series: when the next message goes out, every message, the cycles and the pause.
struct SeriesEditSheet: View {
    @Environment(\.dismiss) private var dismiss
    let threadTitle: String
    let save: (Date?, AutopilotSeriesEdit) async -> String?
    private let fiveHourReset: (() async -> Date?)?
    @State private var edit: AutopilotSeriesEdit
    @State private var date: Date
    /// An untouched time is not sent: a series waiting for the agent keeps its moment.
    @State private var moved = false
    @State private var busy = false
    @State private var issue = ""

    init(threadTitle: String, date: Date, sequence: AutopilotSequence,
         fiveHourReset: (() async -> Date?)? = nil,
         save: @escaping (Date?, AutopilotSeriesEdit) async -> String?) {
        self.threadTitle = threadTitle
        self.save = save
        self.fiveHourReset = fiveHourReset
        _edit = State(initialValue: AutopilotSeriesEdit(sequence))
        _date = State(initialValue: max(date, Date().addingTimeInterval(2 * 60)))
    }

    private var range: ClosedRange<Date> {
        let now = Date()
        return now.addingTimeInterval(60)...now.addingTimeInterval(7 * 24 * 60 * 60 - 60)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(threadTitle).font(.subheadline.weight(.medium)).lineLimit(2)
                    DatePicker("Следующее", selection: Binding(get: { date }, set: { date = $0; moved = true }),
                               in: range, displayedComponents: [.date, .hourAndMinute])
                        .accessibilityIdentifier("series-edit-at")
                    SchedulePresetRows(date: Binding(get: { date }, set: { date = $0; moved = true }),
                                       fiveHourReset: fiveHourReset)
                } footer: {
                    Text("Сейчас идёт \(edit.base.progressLabel). Новое время относится к следующему сообщению, дальше серия идёт по паузе.")
                }
                Section {
                    ForEach($edit.steps) { $step in
                        VStack(alignment: .leading, spacing: 4) {
                            if edit.nextStep < edit.steps.count && edit.steps[edit.nextStep].id == step.id {
                                Text("Следующее").font(.caption2).foregroundStyle(ZLTheme.focus)
                            }
                            TextField("Сообщение", text: $step.text, axis: .vertical).lineLimit(1...6)
                        }
                        .deleteDisabled(edit.steps.count < 2)
                    }
                    .onDelete { edit.steps.remove(atOffsets: $0) }
                    if edit.steps.count < AutopilotSequence.maximumMessages {
                        Button("Добавить сообщение", systemImage: "plus") { edit.steps.append(.init(text: "")) }
                    }
                } header: { Text("Сообщения по порядку") } footer: {
                    Text("Изменения действуют на все следующие отправки. Смахните строку влево, чтобы удалить.")
                }
                Section {
                    Stepper("Циклов: \(max(edit.cycles, edit.minimumCycles))",
                            value: Binding(get: { max(edit.cycles, edit.minimumCycles) }, set: { edit.cycles = $0 }),
                            in: min(edit.minimumCycles, AutopilotSequence.maximumCycles)...AutopilotSequence.maximumCycles)
                    Stepper("Пауза: \(max(1, edit.pauseMinutes)) мин", value: $edit.pauseMinutes, in: 0...1440, step: 5)
                } footer: {
                    Text("Пройдено циклов: \(edit.base.completedCycles). Всего сообщений: \(edit.result.total).")
                }
                if !issue.isEmpty {
                    Section { Text(issue).foregroundStyle(ZLTheme.danger).font(.footnote) }
                }
            }
            .navigationTitle("Серия").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() }.disabled(busy) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Сохранить") { submit() }
                        .disabled(busy || !edit.isValid || (!moved && !edit.changed))
                        .accessibilityIdentifier("series-edit-save")
                }
            }
            .interactiveDismissDisabled(busy)
        }
    }

    private func submit() {
        busy = true; issue = ""
        let chosen: Date? = moved ? SchedulePreset.sendable(date, now: Date()) : nil
        let changes: AutopilotSeriesEdit = edit
        Task {
            let failure: String? = await save(chosen, changes)
            busy = false
            if let failure { issue = failure } else { dismiss() }
        }
    }
}

/// Token statistics of one thread (`stats.thread`, §6.5) and its current context fill.
struct ThreadStatsView: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var session: SessionManager
    let profile: ConnectionProfile
    let targetID: String
    let threadID: String
    let title: String
    @State private var stats: ThreadTokenStats?
    @State private var loading = false
    @State private var issue = ""

    private var context: (used: Int, maximum: Int)? {
        guard session.selectedThreadID == threadID, let settings = session.threadSettings,
              let used = settings.usedTokens, let maximum = settings.maxTokens, maximum > 0 else { return nil }
        return (used, maximum)
    }

    var body: some View {
        List {
            Section {
                Text(title).font(.subheadline.weight(.medium)).lineLimit(3)
            }
            Section("Потрачено токенов") {
                if let stats {
                    LabeledContent("Всего", value: stats.tokens.total.formatted())
                    LabeledContent("Вход", value: stats.tokens.input.formatted())
                    LabeledContent("Выход", value: stats.tokens.output.formatted())
                    LabeledContent("Кэш, чтение", value: stats.tokens.cacheRead.formatted())
                    LabeledContent("Кэш, запись", value: stats.tokens.cacheWrite.formatted())
                    if stats.tokens.thought > 0 {
                        LabeledContent("Размышления (входят в выход)", value: stats.tokens.thought.formatted())
                    }
                    LabeledContent("Ходов", value: stats.turns.formatted())
                    Text(stats.compactions.map { "С учётом сжатий контекста (\($0))." } ?? "С учётом сжатий контекста.")
                        .font(.caption).foregroundStyle(ZLTheme.muted)
                } else if loading {
                    HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Загружаю…") }
                } else {
                    Text(issue.isEmpty ? "Нет данных." : issue).font(.footnote).foregroundStyle(ZLTheme.muted)
                }
            }
            Section("Контекст сейчас") {
                if let context {
                    LabeledContent("Заполнено", value: "\(context.used.formatted()) / \(context.maximum.formatted())")
                    ProgressView(value: Double(min(context.used, context.maximum)), total: Double(context.maximum))
                } else {
                    Text("Агент не сообщил заполнение контекста.").font(.footnote).foregroundStyle(ZLTheme.muted)
                }
            }
        }
        .listStyle(.insetGrouped).scrollContentBackground(.hidden).background(ZLTheme.background)
        .navigationTitle("Статистика треда").navigationBarTitleDisplayMode(.inline)
        .refreshable { await load() }
        .task { await load() }
    }

    private func load() async {
        loading = true; issue = ""
        defer { loading = false }
        do {
            stats = try await extras.threadStats(profile: profile, targetID: targetID, threadID: threadID)
        } catch {
            issue = GatewayFailure.isUnsupported(error)
                ? "Этот gateway ещё не считает токены тредов."
                : error.localizedDescription
        }
    }
}

/// Settings › Автопилот: every `autopilot.settings` field of one gateway.
struct AutopilotSettingsView: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager
    @State private var gatewayID = ""
    @State private var draft = AutopilotSettings()
    @State private var loadedFor = ""
    @State private var busy = false
    @State private var loading = false
    @State private var result = ""
    @State private var failed = false
    @AppStorage(AutopilotStripVisibility.key) private var showsStrip = true

    private var gateways: [ConnectionProfile] { GatewayExtrasStore.gateways(profiles.profiles, preferring: session.profile) }
    private var profile: ConnectionProfile? {
        GatewayExtrasStore.route(gatewayID: gatewayID, in: profiles.profiles, preferring: session.profile)
    }
    private var status: AutopilotStatus? { gatewayID.isEmpty ? nil : extras.autopilotStatus(gatewayID: gatewayID) }

    private var budgetFooter: String {
        let hold = "Когда окно лимита почти израсходовано, продолжение откладывается до сброса."
        guard draft.hasStopPercent else { return hold }
        var text = hold + " У предела остановки gateway прерывает идущие ходы этого агента, до сброса прогревает кэш и продолжает после сброса."
        if draft.hasUserTurnsBypassLimits {
            text += draft.userTurnsBypassLimits
                ? " Ходы, начатые вами с телефона или в Zed, не прерываются."
                : " Это касается и ходов, начатых вами."
        }
        return text
    }

    var body: some View {
        Form {
            Section {
                Toggle("Полоса под шапкой треда", isOn: $showsStrip)
                    .accessibilityIdentifier("autopilot-strip-visible")
            } footer: {
                Text("Только на этом телефоне. Полосу можно смахнуть вверх или в сторону.")
            }
            if gateways.count > 1 {
                Section {
                    Picker("Gateway", selection: $gatewayID) {
                        ForEach(gateways) { Text($0.name).tag($0.gatewayID.lowercased()) }
                    }
                }
            }
            if gateways.isEmpty {
                Text("Сначала добавьте подключение в Settings › Connections.").foregroundStyle(ZLTheme.muted)
            } else if status == nil {
                Section {
                    if loading {
                        HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Загружаю настройки…") }
                    } else {
                        Text("Этот gateway не отвечает на autopilot.status: он недоступен или ещё не обновлён.")
                            .foregroundStyle(ZLTheme.muted)
                        Button("Повторить") { Task { await load(force: true) } }
                    }
                }
            } else {
                fields
            }
            if !result.isEmpty {
                Section { Text(result).font(.footnote).foregroundStyle(failed ? ZLTheme.danger : ZLTheme.healthy) }
            }
        }
        .scrollContentBackground(.hidden).background(ZLTheme.background)
        .navigationTitle("Автопилот").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("Сохранить") { save() }
                    .disabled(busy || status == nil || status?.settings == draft)
                    .accessibilityIdentifier("autopilot-settings-save")
            }
        }
        .task {
            if gatewayID.isEmpty { gatewayID = gateways.first?.gatewayID.lowercased() ?? "" }
            await load(force: false)
        }
        .onChange(of: gatewayID) { _, _ in Task { await load(force: false) } }
        .onChange(of: status?.settings) { _, settings in
            // Fill the form once per gateway; later refreshes do not overwrite edits.
            if let settings, loadedFor != gatewayID { draft = settings; loadedFor = gatewayID }
        }
    }

    @ViewBuilder private var fields: some View {
        if draft.hasEnabled {
            Section {
                Toggle("Автопилот включён", isOn: $draft.enabled)
                    .accessibilityIdentifier("autopilot-enabled")
            } footer: {
                Text("Общий выключатель. Автопродолжение включено для каждого треда, пока его не выключить в параметрах треда.")
            }
        }
        Section {
            TextField("продолжай", text: $draft.continueText, axis: .vertical).lineLimit(1...4)
            Stepper("Не больше \(draft.dailyLimit) действий в день на тред", value: $draft.dailyLimit, in: 1...50)
        } header: { Text("Продолжение") } footer: {
            Text("Этот текст отправляется в тред при автопродолжении.")
        }
        Section {
            Toggle("Запускать закрытый Zed", isOn: $draft.allowZedStart)
            Toggle("Перезапускать зависший Zed", isOn: $draft.allowZedRestart)
        } header: { Text("Zed") } footer: {
            Text("Перезапуск прерывает работающие ходы агентов. Подтверждения инструментов автопилот никогда не даёт сам.")
        }
        Section {
            Stepper("Ждать при использовании ≥ \(draft.holdPercent) %", value: $draft.holdPercent, in: 50...100)
            if draft.hasStopPercent {
                Stepper("Останавливать ход при ≥ \(draft.stopPercent) %", value: $draft.stopPercent, in: 50...100)
            }
            if draft.hasStopPercent && draft.hasUserTurnsBypassLimits {
                Toggle("Мои ходы не останавливать", isOn: $draft.userTurnsBypassLimits)
            }
            Stepper("…если до сброса больше \(draft.holdMinResetMinutes) мин", value: $draft.holdMinResetMinutes, in: 0...600, step: 5)
        } header: { Text("Бюджет") } footer: {
            Text(budgetFooter)
        }
        if draft.hasCompactEnabled {
            Section {
                Toggle("Сжатие и новый тред при лимите", isOn: $draft.compactEnabled)
                    .accessibilityIdentifier("autopilot-compact-enabled")
                if draft.compactEnabled && draft.hasCompactPercent {
                    Stepper("Если контекст больше \(draft.compactPercent) %", value: $draft.compactPercent, in: 5...95, step: 5)
                }
            } header: { Text("Контекст при остановке по лимиту") } footer: {
                Text("Пауза между ходами: тред сжимается. Обрыв посреди работы: переписка сохраняется в .zlink/ctx, а работа продолжается в новом треде.")
            }
        }
        Section {
            Stepper("Агент завис, если нет событий \(draft.stallMinutes) мин", value: $draft.stallMinutes, in: 1...240)
        } header: { Text("Зависание") } footer: {
            Text("Тогда ход останавливается и тред продолжается заново (только при включённом автопродолжении).")
        }
        Section {
            Button("Сбросить к значениям по умолчанию") { draft = draft.resetToDefaults() }.disabled(busy)
        }
    }

    private func load(force: Bool) async {
        guard let profile else { return }
        if status != nil && !force {
            if loadedFor != gatewayID, let settings = status?.settings { draft = settings; loadedFor = gatewayID }
            return
        }
        loading = true
        await extras.refreshAutopilot(profile)
        loading = false
        if let settings = status?.settings, loadedFor != gatewayID { draft = settings; loadedFor = gatewayID }
    }

    private func save() {
        guard let profile, let original = status?.settings else { return }
        busy = true; result = ""; failed = false
        let next: AutopilotSettings = draft
        Task {
            defer { busy = false }
            do {
                draft = try await extras.updateSettings(profile: profile, settings: next, original: original)
                result = "Сохранено на gateway."
            } catch {
                failed = true
                result = AutopilotText.failure(error)
            }
        }
    }
}
