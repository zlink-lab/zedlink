import Foundation

// `metrics.hosts` / `metrics.history`: load of the gateway computer and of Zed's SSH hosts.
// The gateway samples once a minute and keeps 30 days; the phone only reads.

struct MachineDisk: Identifiable, Equatable {
    let mount: String
    let total: Double
    let used: Double
    let available: Double

    var id: String { mount }

    init?(_ row: [String: Any]) {
        guard let mount = row["mount"] as? String, let total = ExtrasJSON.number(row["total"]), total > 0 else { return nil }
        self.mount = mount
        self.total = total
        used = ExtrasJSON.number(row["used"]) ?? 0
        available = ExtrasJSON.number(row["available"]) ?? max(0, total - used)
    }

    /// As `df` counts it: space reserved for root is neither used nor available.
    var usedPercent: Double { used + available > 0 ? used * 100 / (used + available) : 0 }
}

struct Machine: Identifiable, Equatable {
    let gatewayID: String
    var connectionName: String
    let hostID: String
    let isLocal: Bool
    let label: String
    /// Why the last attempt to read the host failed (`SSH_FAILED`, `TIMEOUT`, …).
    let error: String?
    let sampledAt: Date?
    let cpuPercent: Double?
    let load1: Double?
    let cpus: Int
    let memUsed: Double
    let memTotal: Double
    let swapUsed: Double
    let swapTotal: Double
    let disks: [MachineDisk]

    /// Samples come every minute; older than this means the host is not being read.
    static let staleAfter: TimeInterval = 5 * 60

    var id: String { gatewayID.lowercased() + "\n" + hostID }

    init?(_ row: [String: Any], gatewayID: String, connectionName: String) {
        guard let hostID = row["host_id"] as? String, !hostID.isEmpty else { return nil }
        self.gatewayID = gatewayID
        self.connectionName = connectionName
        self.hostID = hostID
        isLocal = row["kind"] as? String == "local"
        label = (row["label"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? hostID
        error = row["error"] as? String
        sampledAt = ExtrasJSON.date(row["sampled_at"])
        cpuPercent = ExtrasJSON.number(row["cpu_percent"])
        load1 = ExtrasJSON.number(row["load1"])
        cpus = ExtrasJSON.int(row["cpus"]) ?? 0
        memUsed = ExtrasJSON.number(row["mem_used"]) ?? 0
        memTotal = ExtrasJSON.number(row["mem_total"]) ?? 0
        swapUsed = ExtrasJSON.number(row["swap_used"]) ?? 0
        swapTotal = ExtrasJSON.number(row["swap_total"]) ?? 0
        disks = (row["disks"] as? [[String: Any]] ?? []).compactMap { MachineDisk($0) }
    }

    var memPercent: Double? { memTotal > 0 ? memUsed * 100 / memTotal : nil }
    var swapPercent: Double? { swapTotal > 0 ? swapUsed * 100 / swapTotal : nil }

    /// The disk shown on the dashboard: one that is nearly full, else the system disk.
    var mainDisk: MachineDisk? {
        if let fullest = disks.max(by: { $0.usedPercent < $1.usedPercent }), fullest.usedPercent >= 90 { return fullest }
        return disks.first
    }

    func isStale(now: Date = Date()) -> Bool {
        guard let sampledAt else { return true }
        return now.timeIntervalSince(sampledAt) > Self.staleAfter
    }

    var errorLabel: String? {
        switch error ?? "" {
        case "": nil
        case "SSH_FAILED": "SSH не подключается без пароля"
        case "TIMEOUT": "не отвечает"
        case "UNSUPPORTED_HOST": "не удалось прочитать (нужен Linux)"
        default: error
        }
    }
}

struct MachinePoint: Identifiable, Equatable {
    let at: Date
    let cpu: Double?
    let cpuMax: Double?
    let load1: Double?
    let mem: Double?
    let memMax: Double?
    let swap: Double?
    let swapMax: Double?
    let diskAvailable: Double?
    let diskTotal: Double?

    var id: Date { at }

    init?(_ row: [String: Any]) {
        guard let at = ExtrasJSON.date(row["at"]) else { return nil }
        self.at = at
        cpu = ExtrasJSON.number(row["cpu"])
        cpuMax = ExtrasJSON.number(row["cpu_max"])
        load1 = ExtrasJSON.number(row["load1"])
        mem = ExtrasJSON.number(row["mem"])
        memMax = ExtrasJSON.number(row["mem_max"])
        swap = ExtrasJSON.number(row["swap"])
        swapMax = ExtrasJSON.number(row["swap_max"])
        diskAvailable = ExtrasJSON.number(row["disk_available"])
        diskTotal = ExtrasJSON.number(row["disk_total"])
    }
}

/// One drawn value; a new `segment` starts after a pause in the samples, so the line breaks there.
struct MachineChartValue: Identifiable, Equatable {
    let at: Date
    let value: Double
    let segment: Int

    var id: Date { at }

    static func series(_ points: [MachinePoint], bucket: TimeInterval,
                       value: (MachinePoint) -> Double?) -> [MachineChartValue] {
        var result: [MachineChartValue] = []
        var segment = 0
        var previous: Date?
        for point in points {
            guard let number = value(point) else { continue }
            if let previous, point.at.timeIntervalSince(previous) > max(bucket, 60) * 2.5 { segment += 1 }
            previous = point.at
            result.append(MachineChartValue(at: point.at, value: number, segment: segment))
        }
        return result
    }
}

struct MachineHistory: Equatable {
    let bucket: TimeInterval
    let points: [MachinePoint]

    init(_ result: [String: Any]) {
        bucket = ExtrasJSON.number(result["bucket_seconds"]) ?? 60
        points = (result["points"] as? [[String: Any]] ?? []).compactMap { MachinePoint($0) }.sorted { $0.at < $1.at }
    }
}

enum MachineFormat {
    /// "3,4 ГБ", "120 ГБ", "1,8 ТБ" (binary units, as `df -h`).
    static func bytes(_ value: Double) -> String {
        let units = ["Б", "КБ", "МБ", "ГБ", "ТБ", "ПБ"]
        var amount = max(0, value)
        var unit = 0
        while amount >= 1024 && unit < units.count - 1 { amount /= 1024; unit += 1 }
        let digits = amount < 10 && unit > 0 ? 1 : 0
        let text = String(format: "%.\(digits)f", amount).replacingOccurrences(of: ".", with: ",")
        return "\(text) \(units[unit])"
    }
}

// MARK: Notification feed (`notifications.list`)

/// A push the gateway raised, or the text of a tapped alert that belongs to no thread.
struct FeedItem: Identifiable, Equatable {
    let gatewayID: String
    let number: Int
    let at: Date
    let event: String
    let title: String
    let subtitle: String?
    let body: String
    let targetID: String
    let threadID: String?
    let projectID: String?
    let hostID: String?
    let entryIndex: Int?

    var id: String { "\(gatewayID.lowercased())\n\(number)\n\(Int(at.timeIntervalSince1970))" }

    init?(_ row: [String: Any], gatewayID: String) {
        guard let number = ExtrasJSON.int(row["id"]), let at = ExtrasJSON.date(row["at"]) else { return nil }
        self.gatewayID = gatewayID
        self.number = number
        self.at = at
        event = row["event"] as? String ?? ""
        title = row["title"] as? String ?? "ZLink"
        subtitle = (row["subtitle"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        body = row["body"] as? String ?? ""
        targetID = row["target_id"] as? String ?? ""
        threadID = (row["thread_id"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        projectID = row["project_id"] as? String
        hostID = row["host_id"] as? String
        entryIndex = ExtrasJSON.int(row["entry_index"])
    }

    /// The text of a tapped push without a thread, taken from the alert itself.
    init?(alert data: [String: String]) {
        guard let gateway = data["gateway"], let body = data["alert_body"] else { return nil }
        gatewayID = gateway
        number = 0
        at = data["created"].flatMap { TimeInterval($0) }.map { Date(timeIntervalSince1970: $0) } ?? Date()
        event = data["event"] ?? data["type"] ?? ""
        title = data["alert_title"] ?? "ZLink"
        subtitle = data["alert_subtitle"]
        self.body = body
        targetID = data["target"] ?? ""
        threadID = nil
        projectID = nil
        hostID = nil
        entryIndex = nil
    }

    var symbol: String {
        switch event {
        case "approval": "hand.raised"
        case "input": "questionmark.bubble"
        case "done": "checkmark.circle"
        case "error": "exclamationmark.triangle"
        case "stopped": "stop.circle"
        case "autopilot": "clock.arrow.circlepath"
        case "zed_hung": "exclamationmark.octagon"
        case "zed_update": "arrow.down.circle"
        default: "bell"
        }
    }
}

/// Which notifications this iPhone has already shown. A notification about a thread also counts
/// as read once the thread itself has nothing unread.
struct FeedReadState: Codable, Equatable {
    /// Everything up to this moment is read ("Прочитать всё").
    var through = Date.distantPast
    /// Newer ones that were opened one by one (`FeedItem.id`), oldest first.
    var opened: [String] = []

    static let key = "zedlink.feedRead"
    private static let openedLimit = 500
    /// Events the gateway also counts per thread (`summary.unread`).
    private static let threadEvents: Set<String> = ["approval", "input", "done", "error", "stopped"]

    /// `threadUnread`: the thread's `summary.unread` count, nil when the gateway does not count.
    func isUnread(_ item: FeedItem, threadUnread: Int?) -> Bool {
        if item.at <= through || opened.contains(item.id) { return false }
        if item.threadID != nil && threadUnread == 0 && Self.threadEvents.contains(item.event) { return false }
        return true
    }

    mutating func markOpened(_ items: [FeedItem]) {
        for item in items where item.at > through && !opened.contains(item.id) { opened.append(item.id) }
        if opened.count > Self.openedLimit { opened.removeFirst(opened.count - Self.openedLimit) }
    }

    mutating func markAll(through date: Date) {
        through = max(through, date)
        opened = []
    }

    static func load(_ defaults: UserDefaults = .standard) -> FeedReadState {
        defaults.data(forKey: key).flatMap { try? JSONDecoder().decode(FeedReadState.self, from: $0) } ?? FeedReadState()
    }

    func save(_ defaults: UserDefaults = .standard) {
        if let data = try? JSONEncoder().encode(self) { defaults.set(data, forKey: Self.key) }
    }
}

/// The chips of the notification list.
enum FeedFilter: String, CaseIterable, Identifiable {
    case all, new, decisions, done, problems, system

    var id: String { rawValue }

    var label: String {
        switch self {
        case .all: "Все"
        case .new: "Новые"
        case .decisions: "Ждут меня"
        case .done: "Готово"
        case .problems: "Проблемы"
        case .system: "Система"
        }
    }

    func matches(_ item: FeedItem, unread: Bool) -> Bool {
        switch self {
        case .all: true
        case .new: unread
        case .decisions: ["approval", "input"].contains(item.event)
        case .done: item.event == "done"
        case .problems: ["error", "stopped", "zed_hung"].contains(item.event)
        case .system: ["autopilot", "zed_update", "zed_hung"].contains(item.event)
        }
    }
}

/// Where a conversation should scroll when it was opened from a notification.
struct ThreadFocus: Equatable {
    let id = UUID()
    let threadID: String
    /// The transcript entry the notification is about.
    let entryIndex: Int?
    /// The notification asks for a decision: show the pending request.
    let review: Bool
    let created = Date()

    init(threadID: String, entryIndex: Int?, event: String?) {
        self.threadID = threadID
        self.entryIndex = entryIndex
        review = event == "approval" || event == "input"
    }

    /// A conversation that could not be shown in time keeps its normal position.
    var isCurrent: Bool { Date().timeIntervalSince(created) < 90 }
}
