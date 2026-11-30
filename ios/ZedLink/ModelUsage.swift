import SwiftUI

// MARK: Usage by model and project (`stats.models`)

struct ModelUsageRow: Equatable {
    let agent: String
    let model: String
    let project: String
    let requests: Int
    let tokens: TokenCounts
}

struct ModelUsageGroup: Identifiable, Equatable {
    let name: String
    let requests: Int
    let tokens: TokenCounts
    /// The same rows split by the other dimension; empty inside a part.
    let parts: [ModelUsageGroup]
    var id: String { name }
}

enum ModelUsageDimension: String, CaseIterable, Identifiable {
    case model = "Модели"
    case project = "Проекты"
    var id: String { rawValue }
    var other: ModelUsageDimension { self == .model ? .project : .model }
    func name(_ row: ModelUsageRow) -> String { self == .model ? row.model : row.project }
}

struct ModelUsageReport: Equatable {
    let rows: [ModelUsageRow]
    /// When the gateway last read the logs; nil while the first read is running.
    let scannedAt: Date?
    let truncated: Bool

    init(_ result: [String: Any]) {
        rows = (result["rows"] as? [[String: Any]] ?? []).compactMap { row in
            guard let model = row["model"] as? String, let project = row["project"] as? String else { return nil }
            return ModelUsageRow(agent: row["agent"] as? String ?? "?", model: model, project: project,
                                 requests: ExtrasJSON.int(row["requests"]) ?? 0, tokens: TokenCounts(row))
        }
        scannedAt = ExtrasJSON.date(result["scanned_at"])
        truncated = result["truncated"] as? Bool ?? false
    }

    var total: ModelUsageGroup { Self.group("", rows, parts: []) }

    /// Largest first, each with its split by the other dimension.
    func groups(by dimension: ModelUsageDimension) -> [ModelUsageGroup] {
        Self.split(rows, by: dimension) { Self.split($0, by: dimension.other) { _ in [] } }
    }

    private static func split(_ rows: [ModelUsageRow], by dimension: ModelUsageDimension,
                              parts: ([ModelUsageRow]) -> [ModelUsageGroup]) -> [ModelUsageGroup] {
        Dictionary(grouping: rows, by: dimension.name)
            .map { group($0.key, $0.value, parts: parts($0.value)) }
            .sorted { ($1.tokens.total, $0.name) < ($0.tokens.total, $1.name) }
    }

    private static func group(_ name: String, _ rows: [ModelUsageRow],
                              parts: [ModelUsageGroup]) -> ModelUsageGroup {
        ModelUsageGroup(name: name, requests: rows.reduce(0) { $0 + $1.requests },
                        tokens: rows.reduce(TokenCounts()) { $0 + $1.tokens }, parts: parts)
    }
}

struct ModelUsageView: View {
    private enum Period: Hashable {
        case days(Int)
        case custom
    }

    let gatewayID: String

    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager
    @State private var period = Period.days(7)
    @State private var from = Calendar.current.date(byAdding: .day, value: -6, to: Date()) ?? Date()
    @State private var to = Date()
    @State private var dimension = ModelUsageDimension.model
    @State private var report: ModelUsageReport?
    @State private var issue = ""
    @State private var loading = false

    private var query: [String: Any] {
        switch period {
        case .days(let days): return ["days": days]
        case .custom: return ["from": Self.day(from), "to": Self.day(max(from, to))]
        }
    }

    private var queryID: String {
        "\(gatewayID)|" + query.sorted { $0.key < $1.key }.map { "\($0.key)=\($0.value)" }.joined(separator: "&")
    }

    static func day(_ date: Date) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.dateFormat = "yyyy-MM-dd"
        return formatter.string(from: date)
    }

    var body: some View {
        List {
            Section {
                Picker("Период", selection: $period) {
                    Text("Сегодня").tag(Period.days(1))
                    Text("7 дн.").tag(Period.days(7))
                    Text("30 дн.").tag(Period.days(30))
                    Text("90 дн.").tag(Period.days(90))
                    Text("Даты").tag(Period.custom)
                }
                .pickerStyle(.segmented)
                if period == .custom {
                    DatePicker("С", selection: $from, in: ...Date(), displayedComponents: .date)
                    DatePicker("По", selection: $to, in: from..., displayedComponents: .date)
                }
                Picker("Разрез", selection: $dimension) {
                    ForEach(ModelUsageDimension.allCases) { Text($0.rawValue).tag($0) }
                }
                .pickerStyle(.segmented)
            }
            if loading {
                HStack(spacing: 8) { ProgressView().controlSize(.small); Text("Загружаю…") }
            } else if let report, !report.rows.isEmpty {
                Section("Всего") { row(report.total, title: "Все модели и проекты") }
                Section {
                    ForEach(report.groups(by: dimension)) { group in
                        DisclosureGroup {
                            ForEach(group.parts) { part in row(part, title: title(part.name, dimension.other)) }
                        } label: {
                            row(group, title: title(group.name, dimension))
                        }
                    }
                } header: { Text(dimension.rawValue) } footer: { Text(note(report)) }
            } else {
                Text(emptyText).font(.footnote).foregroundStyle(ZLTheme.muted)
            }
        }
        .listStyle(.insetGrouped).scrollContentBackground(.hidden).background(ZLTheme.background)
        .navigationTitle("Модели и проекты").navigationBarTitleDisplayMode(.inline)
        .refreshable { await load() }
        .task(id: queryID) { await load() }
    }

    private var emptyText: String {
        if !issue.isEmpty { return issue }
        if let report, report.scannedAt == nil { return "Gateway ещё читает логи агентов. Потяните вниз через минуту." }
        return "За этот период расхода нет."
    }

    private func note(_ report: ModelUsageReport) -> String {
        var text = "По логам Claude Code и Codex на компьютере gateway. Агенты на SSH-хостах не учтены."
        if let at = report.scannedAt { text += " Обновлено \(at.formatted(date: .abbreviated, time: .shortened))." }
        if report.truncated { text += " Показаны только самые крупные строки." }
        return text
    }

    private func title(_ name: String, _ dimension: ModelUsageDimension) -> String {
        dimension == .project ? (name as NSString).lastPathComponent : name
    }

    private func row(_ group: ModelUsageGroup, title: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            HStack(alignment: .firstTextBaseline) {
                Text(title).font(.subheadline.weight(.medium)).lineLimit(2)
                Spacer()
                Text(TokenFormat.short(group.tokens.total)).font(.subheadline.monospacedDigit())
            }
            // A project's folder name may repeat; the path tells them apart.
            if group.name.hasPrefix("/") {
                Text(group.name).font(.caption2).foregroundStyle(ZLTheme.muted).lineLimit(1).truncationMode(.head)
            }
            Text("вход \(TokenFormat.short(group.tokens.input)) · выход \(TokenFormat.short(group.tokens.output)) · кэш чтение \(TokenFormat.short(group.tokens.cacheRead)) · кэш запись \(TokenFormat.short(group.tokens.cacheWrite)) · запросов \(group.requests)")
                .font(.caption).foregroundStyle(ZLTheme.muted)
        }
        .accessibilityElement(children: .combine)
    }

    private func load() async {
        guard let profile = GatewayExtrasStore.route(gatewayID: gatewayID, in: profiles.profiles,
                                                     preferring: session.profile) else { return }
        loading = true; issue = ""
        do {
            let loaded = try await extras.modelUsage(profile: profile, query: query)
            // A newer period has replaced this request.
            guard !Task.isCancelled else { return }
            report = loaded
        } catch {
            guard !Task.isCancelled else { return }
            report = nil
            issue = GatewayFailure.isUnsupported(error)
                ? "Этот gateway ещё не считает расход по моделям." : error.localizedDescription
        }
        loading = false
    }
}
