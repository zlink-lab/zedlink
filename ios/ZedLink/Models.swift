import Foundation

enum RouteKind: String, CaseIterable, Codable, Identifiable {
    case tailscale = "Tailscale"
    case wireGuard = "WireGuard"
    case otherVPN = "Other VPN"
    case local = "Local HTTPS"
    case custom = "Custom HTTPS"
    /// A Yggdrasil address (200::/7) of the same gateway.
    case mesh = "Mesh (Yggdrasil)"

    var id: String { rawValue }

    var guidance: String {
        switch self {
        case .tailscale: "Connect your existing Tailscale app, then enter the workstation's verified HTTPS hostname."
        case .wireGuard: "Connect your existing WireGuard tunnel and enter a hostname routed to the workstation."
        case .otherVPN: "Connect a VPN that routes to the workstation, then enter its HTTPS address."
        case .local: "Join the same trusted local network and use a certificate valid for the entered hostname."
        case .custom: "Enter the HTTPS address of a trusted reverse proxy that forwards ZedLink API requests."
        case .mesh: "Run Yggdrasil on this iPhone, then enter the gateway's HTTPS address in 200::/7, for example https://[201:abcd::1]:8443."
        }
    }

    /// The route an address clearly belongs to, or nil when only the user can tell. Tailscale is
    /// claimed only for its CGNAT range 100.64.0.0/10, its IPv6 prefix and `*.ts.net` names;
    /// private ranges and `.local` names are the local network.
    static func detect(endpoint: String) -> RouteKind? {
        guard let rawHost = URLComponents(string: endpoint.trimmingCharacters(in: .whitespacesAndNewlines))?.host else { return nil }
        let host: String = rawHost.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        if host.isEmpty { return nil }
        if host.hasSuffix(".ts.net") { return .tailscale }
        if host.contains(":") {
            if isYggdrasil(host) { return .mesh }
            if host.hasPrefix("fd7a:115c:a1e0:") { return .tailscale }
            if host.hasPrefix("fc") || host.hasPrefix("fd") || host.hasPrefix("fe80:") || host == "::1" { return .local }
            return nil
        }
        let labels: [Substring] = host.split(separator: ".", omittingEmptySubsequences: false)
        let octets: [Int] = labels.compactMap { Int($0) }
        if labels.count == 4 && octets.count == 4 {
            guard octets.allSatisfy({ (0...255).contains($0) }) else { return nil }
            let first: Int = octets[0], second: Int = octets[1]
            if first == 100 && (64...127).contains(second) { return .tailscale }
            if first == 10 || first == 127 || (first == 172 && (16...31).contains(second))
                || (first == 192 && second == 168) || (first == 169 && second == 254) { return .local }
            return nil
        }
        if host == "localhost" || host.hasSuffix(".local") || host.hasSuffix(".lan") || host.hasSuffix(".home.arpa") || !host.contains(".") {
            return .local
        }
        return nil
    }

    /// Yggdrasil addresses and subnets: 200::/7, i.e. a first hextet of 0x0200–0x03ff.
    static func isYggdrasil(_ rawHost: String) -> Bool {
        let host: String = rawHost.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        guard host.contains(":"), !host.hasPrefix(":") else { return false }
        guard let first = host.split(separator: ":", omittingEmptySubsequences: false).first,
              (1...4).contains(first.count), let value = Int(first, radix: 16) else { return false }
        return (0x0200...0x03ff).contains(value)
    }
}

struct ConnectionProfile: Codable, Identifiable, Equatable {
    var id: UUID = UUID()
    var name: String
    var route: RouteKind
    var endpoint: String
    var gatewayID: String
    /// A second address of the same gateway on the Yggdrasil mesh. Optional: profiles saved before
    /// it existed decode without it (synthesized Codable uses `decodeIfPresent` for optionals).
    var meshEndpoint: String? = nil
    /// The address (`endpoint` or `meshEndpoint`) that passed the identity check last.
    var lastWorkingEndpoint: String? = nil

    /// The configured addresses of this gateway: the main one first, then the mesh one.
    var endpoints: [String] {
        guard let mesh = meshEndpoint?.trimmingCharacters(in: .whitespacesAndNewlines), !mesh.isEmpty,
              mesh != endpoint else { return [endpoint] }
        return [endpoint, mesh]
    }

    /// Where a connection attempt starts: the address that worked last, else the main one.
    var preferredEndpoint: String {
        if let last = lastWorkingEndpoint, endpoints.contains(last) { return last }
        return endpoint
    }

    func isMeshEndpoint(_ address: String) -> Bool {
        endpoints.count > 1 && address == endpoints[1]
    }

    /// "через локалку" / "через mesh" for the address in use.
    func routeLabel(for address: String) -> String {
        if isMeshEndpoint(address) || (address == endpoint && route == .mesh) { return "через mesh" }
        return route == .local ? "через локалку" : "через \(route.rawValue)"
    }
}

struct ZedTarget: Identifiable, Equatable {
    let id: String
    let label: String
    let available: Bool
}

struct AgentOption: Identifiable, Equatable {
    let id: String
    let name: String
    let kind: String
}

struct NativeAgentActivity: Equatable {
    let phase: String
    let label: String
    let detail: String?

    static let ready = NativeAgentActivity(phase: "idle", label: "Ready", detail: nil)

    init(phase: String, label: String, detail: String?) {
        self.phase = phase
        self.label = label
        self.detail = detail?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? detail : nil
    }

    init(_ value: Any?, status: String, currentTurnID: Int?) {
        let row = value as? [String: Any]
        let fallbackWorking = currentTurnID != nil || status == "Generating"
        phase = row?["phase"] as? String ?? (fallbackWorking ? "responding" : "idle")
        label = row?["label"] as? String ?? (fallbackWorking ? "Agent is responding" : "Ready")
        let rawDetail = row?["detail"] as? String
        detail = rawDetail?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? rawDetail : nil
    }

    var isWorking: Bool { phase != "idle" }
    var isCompacting: Bool { phase == "compacting" }
    var isWaitingForApproval: Bool { phase == "waiting_for_approval" }
    var displayText: String { detail.map { "\(label) · \($0)" } ?? label }
}

struct NativeThread: Identifiable, Equatable {
    let id: String
    let title: String
    let status: String
    let currentTurnID: Int?
    var agentName = "Zed Agent"
    var retrying = false
    var failed = false
    var approvalCount: Int? = nil
    var inputCount: Int? = nil
    var activity = NativeAgentActivity.ready
    /// Display name of the Zed project that owns this thread, when desktop Zed reports one.
    var project: String? = nil
    /// Agent id from `thread.list` (`agent.id`), used to start a sibling session with the same agent.
    var agentID: String? = nil
    /// Workspace identity reported by newer bridges; older bridges omit these.
    var hostID: String? = nil
    var projectID: String? = nil
    var workspacePaths: [String] = []
    /// Human names from newer bridges (`host_label`, `workspace_label`), e.g. "hotbot2" · "zedlink".
    var hostLabel: String? = nil
    var workspaceLabel: String? = nil

    var searchText: String { [title, agentName, id, project ?? "", hostLabel ?? "", workspaceLabel ?? ""].joined(separator: " ") }
}

struct NativeCommand: Identifiable, Equatable {
    let name: String
    let description: String
    let category: String
    let requiresArgument: Bool
    var inputHint: String? = nil
    var execution = "prompt"
    var confirmation: String? = nil
    var warning: String? = nil

    var id: String { name }
}

struct NativeApproval: Identifiable, Equatable {
    let id: String
    let turnID: Int?
    let toolName: String
    let display: String
    let rawInput: String?
    let detailsTruncated: Bool
    let canApproveOnce: Bool
    let canDenyOnce: Bool
    let subagentID: String?
    let authorizationKind: String
    let decisions: [NativeApprovalDecision]
    var viewIdentity: String { "\(subagentID ?? "root"):\(turnID ?? -1):\(id)" }
}

struct NativeApprovalDecision: Identifiable, Equatable {
    let optionID: String
    let label: String
    let optionKind: String
    let choiceIndex: Int?
    let selectedPatternIndices: [Int]
    let action: String?

    var id: String {
        "\(optionID):\(choiceIndex.map(String.init) ?? "flat"):\(selectedPatternIndices.map(String.init).joined(separator: ","))"
    }

    var isRejecting: Bool { optionKind.hasPrefix("reject") }
    var displayLabel: String {
        guard let action else { return label }
        return "\(action == "allow" ? "Allow" : "Deny") · \(label)"
    }
}

struct NativeElicitationField: Identifiable, Equatable {
    let id: String
    let title: String
    let type: String
    let required: Bool
    let choices: [String]
    var defaultValue: String? = nil
    var minimum: Double? = nil
    var maximum: Double? = nil
    var minLength: Int? = nil
    var maxLength: Int? = nil
    /// The question itself: an agent's multi-question form carries the header in `title`
    /// and the question text here.
    var description: String? = nil
}

struct NativeElicitation: Identifiable, Equatable {
    let id: String
    let message: String
    let url: String?
    let fields: [NativeElicitationField]
}

struct NativeEntryMeta: Equatable {
    let kind: String
    let callID: String?
    let elicitationID: String?

    static func page(_ raw: Any?, count: Int) -> [NativeEntryMeta?] {
        guard let rows = raw as? [[String: Any]], rows.count == count else {
            return Array(repeating: nil, count: count)
        }
        return rows.map { row in
            NativeEntryMeta(kind: row["kind"] as? String ?? "other",
                            callID: row["call_id"] as? String,
                            elicitationID: row["elicitation_id"] as? String)
        }
    }
}

/// When a transcript entry appeared and last changed, as the gateway saw it.
struct NativeEntryTime: Codable, Equatable {
    let at: Date
    let updatedAt: Date

    static func page(_ raw: Any?) -> [Int: NativeEntryTime] {
        var times: [Int: NativeEntryTime] = [:]
        for row in raw as? [[String: Any]] ?? [] {
            guard let index = row["index"] as? Int, let at = row["at"] as? Double,
                  let updated = row["updated_at"] as? Double else { continue }
            times[index] = NativeEntryTime(at: Date(timeIntervalSince1970: at),
                                           updatedAt: Date(timeIntervalSince1970: updated))
        }
        return times
    }
}

struct NativeQueueEntry: Identifiable, Equatable {
    let id: Int
    let preview: String
    let steer: Bool
    /// The queue's own id; nil on bridges without per-message actions.
    var entryID: Int? = nil
    /// The whole text, when the message can be moved back to the composer.
    var text: String? = nil
}

struct NativeEditReview: Equatable {
    let changedFiles: Int
    let linesAdded: Int
    let linesRemoved: Int
}

struct NativeModelOption: Identifiable, Equatable {
    let id: String
    let providerID: String
    let name: String
}

struct NativeAgentProfile: Identifiable, Equatable { let id: String; let name: String }

struct NativeThreadSettings: Equatable {
    let modelID: String?
    let providerID: String?
    let models: [NativeModelOption]
    let usedTokens: Int?
    let maxTokens: Int?
    let inputTokens: Int?
    let outputTokens: Int?
    let remainingTokens: Int?
    var profileID: String? = nil
    var profiles: [NativeAgentProfile] = []
    var thinkingEnabled: Bool? = nil
    var thinkingSupported = false
    var thinkingCanDisable = false
    /// `false` when the agent (for example an external ACP agent) owns its configuration.
    var editable: Bool? = nil
    var configurationOwner: String? = nil
    var modes: NativeSessionModes? = nil
    var configOptions: [NativeConfigOption] = []

    var managedByAgent: Bool { editable == false }
    /// Model choices can still be offered for an external agent that advertises them.
    var canSelectModels: Bool { editable != false || models.contains(where: { $0.providerID == "acp" }) }
}

struct NativeSessionMode: Identifiable, Equatable {
    let id: String
    let name: String
    let description: String?
}

struct NativeSessionModes: Equatable {
    let currentID: String?
    let available: [NativeSessionMode]
}

struct NativeConfigChoice: Identifiable, Equatable {
    let value: String
    let name: String
    var id: String { value }
}

struct NativeConfigOption: Identifiable, Equatable {
    let id: String
    let name: String
    let description: String?
    let currentValue: String?
    let options: [NativeConfigChoice]
}

extension NativeThreadSettings {
    /// Loosely typed scalar (string, number or bool) as the string the update call sends back.
    static func scalarText(_ value: Any?) -> String? {
        if let text = value as? String { return text }
        if let number = value as? NSNumber { return number.stringValue }
        return nil
    }

    /// `modes: {current, available: [{id, name, description}]}`; optional so old bridges still decode.
    static func decodeModes(_ value: Any?) -> NativeSessionModes? {
        guard let row = value as? [String: Any] else { return nil }
        let rows: [[String: Any]] = row["available"] as? [[String: Any]] ?? row["available_modes"] as? [[String: Any]] ?? []
        let available: [NativeSessionMode] = rows.compactMap { item -> NativeSessionMode? in
            guard let id = item["id"] as? String, !id.isEmpty else { return nil }
            let name: String = item["name"] as? String ?? id
            let detail: String? = (item["description"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            return NativeSessionMode(id: id, name: name.isEmpty ? id : name, description: detail)
        }
        guard !available.isEmpty else { return nil }
        let current: String? = scalarText(row["current"]) ?? scalarText(row["current_mode_id"])
        return NativeSessionModes(currentID: current, available: available)
    }

    /// `config_options: [{id, name, description, current_value, options: [{value, name}]}]`.
    static func decodeConfigOptions(_ value: Any?) -> [NativeConfigOption] {
        guard let rows = value as? [[String: Any]] else { return [] }
        return rows.compactMap { row -> NativeConfigOption? in
            guard let id = row["id"] as? String, !id.isEmpty else { return nil }
            let choiceRows: [[String: Any]] = row["options"] as? [[String: Any]] ?? []
            let choices: [NativeConfigChoice] = choiceRows.compactMap { item -> NativeConfigChoice? in
                guard let value = scalarText(item["value"]) else { return nil }
                let name: String = item["name"] as? String ?? value
                return NativeConfigChoice(value: value, name: name.isEmpty ? value : name)
            }
            guard !choices.isEmpty else { return nil }
            let name: String = row["name"] as? String ?? id
            let detail: String? = (row["description"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            return NativeConfigOption(id: id, name: name.isEmpty ? id : name, description: detail,
                                      currentValue: scalarText(row["current_value"]), options: choices)
        }
    }
}

struct NativeRewindPoint: Identifiable, Equatable {
    let id: String
    let entryIndex: Int
    let entriesRemoved: Int
}

struct NativeSubagent: Identifiable, Equatable {
    let id: String
    let title: String
    let status: String
    let currentTurnID: Int?
    let entries: [String]
    var entryStartIndex = 0
    var totalEntries = 0
    var entriesTruncated = false
    var isActive: Bool { currentTurnID != nil || ["pending", "running", "inprogress", "in progress", "waiting", "generating"].contains(status.lowercased()) }
}
struct NativeProjectFile: Identifiable, Equatable { let id: String; let kind: String; let size: Int? }
struct NativeChange: Identifiable, Equatable { let id: String; let status: String; let staging: String }
struct NativeTerminal: Identifiable, Equatable {
    let id: String
    let title: String
    let workingDirectory: String?
    let taskLabel: String?
    let taskState: String?
}
struct NativeTerminalRun: Equatable {
    let text: String
    let foreground: String
    let background: String
    let bold: Bool
    let italic: Bool
    let underline: Bool
    let dim: Bool
}
struct NativeTerminalSnapshot: Equatable {
    let terminal: NativeTerminal
    let content: String
    let truncated: Bool
    var styledRuns: [NativeTerminalRun] = []
}
struct NativeConfiguredTask: Identifiable, Equatable {
    let id: String
    let label: String
    let source: String
}
struct NativeDebugScenario: Identifiable, Equatable {
    let id: String
    let label: String
    let adapter: String
    let source: String
}
struct NativeDebuggerThread: Identifiable, Equatable {
    let id: Int
    let name: String
    let status: String
}
struct NativeDebuggerSession: Identifiable, Equatable {
    let id: String
    let label: String
    let adapter: String
    let terminated: Bool
    let canRestart: Bool
    let canStepBack: Bool
    let threads: [NativeDebuggerThread]
}

/// Authoritative native failure, separate from gateway connectivity and send delivery.
struct NativeAgentError: Equatable {
    let kind: String
    let title: String
    let message: String
    let retrying: Bool

    init?(snapshot: [String: Any]) {
        if let error = snapshot["agent_error"] as? [String: Any],
           let title = error["title"] as? String, let message = error["message"] as? String {
            kind = error["kind"] as? String ?? "agent_error"
            self.title = title; self.message = message
            retrying = error["retrying"] as? Bool ?? false
        } else if snapshot["had_error"] as? Bool == true {
            kind = "agent_error"; title = "Agent request failed"
            message = "The last native Zed Agent turn failed. Open desktop Zed for additional details."
            retrying = false
        } else { return nil }
    }
}

struct ThreadSnapshot: Equatable {
    let threadID: String
    let title: String
    let status: String
    let currentTurnID: Int?
    let instanceID: String
    let epoch: String
    let lastSequence: Int
    let entries: [String]
    let entryStartIndex: Int
    let totalEntries: Int
    let hasOlderEntries: Bool
    let activityEntries: [String]
    let truncated: Bool
    let activityTruncated: Bool
    let pendingApprovals: [NativeApproval]
    let rewindPoints: [NativeRewindPoint]
    let subagents: [NativeSubagent]
    var agentError: NativeAgentError? = nil
    var entryMeta: [NativeEntryMeta?] = []
    /// By entry index; entries from before the gateway recorded times have none.
    var entryTimes: [Int: NativeEntryTime] = [:]
    var supportsSteering: Bool = false

    var isBusy: Bool { status == "Generating" || currentTurnID != nil }
}

/// The text of `thread.send` as desktop Zed accepts it.
enum MessageText {
    static let longCapability = "thread.send.text_32k"
    static let attachmentsOnlyCapability = "thread.send.attachments_only"
    static let fileName = "message.md"

    /// Bytes, not characters: a Cyrillic letter takes two.
    static func maxBytes(_ capabilities: Set<String>) -> Int {
        capabilities.contains(longCapability) ? 32 * 1024 : 3000
    }

    static func fits(_ text: String, _ capabilities: Set<String>) -> Bool {
        text.utf8.count <= maxBytes(capabilities)
    }

    static func tooLongMessage(_ text: String, _ capabilities: Set<String>) -> String {
        let kib = { (bytes: Int) in String(format: "%.1f", Double(bytes) / 1024) }
        return "Текст длиннее, чем принимает Zed: \(kib(text.utf8.count)) КБ из \(kib(maxBytes(capabilities))) КБ (кириллица — 2 байта на букву)."
    }

    /// Zed before zlink.16 refuses a message without text, so attachments alone go with their names.
    static func text(_ text: String, attachmentNames: [String], _ capabilities: Set<String>) -> String {
        guard text.isEmpty, !attachmentNames.isEmpty, !capabilities.contains(attachmentsOnlyCapability) else { return text }
        return "Вложения: " + attachmentNames.joined(separator: ", ")
    }

    /// Text for a message that carries uploaded files: a comment too long for Zed becomes one
    /// more file to upload.
    static func split(_ text: String, attachmentNames: [String], _ capabilities: Set<String>) -> (text: String, commentFile: PreparedUpload?) {
        guard !fits(text, capabilities) else { return (self.text(text, attachmentNames: attachmentNames, capabilities), nil) }
        let file = ProjectUploader.prepare(fileName: fileName, mimeType: "text/markdown", data: Data(text.utf8))
        return (self.text("", attachmentNames: attachmentNames + [file.fileName], capabilities), file)
    }

    /// Why Zed refused a `thread.send` for good: the same request would be refused again.
    static func refusal(_ error: Error) -> String? {
        guard case GatewayFailure.native(let code) = error else { return nil }
        switch code {
        case "INVALID_REQUEST": return "Zed не принял сообщение (INVALID_REQUEST): пустой текст или слишком длинный. Черновик сохранён."
        case "FILE_TOO_LARGE": return "Zed не принял вложение: файл слишком большой (FILE_TOO_LARGE). Черновик сохранён."
        case "UNSUPPORTED_FILE": return "Zed не принял вложение: такой тип файла не поддерживается (UNSUPPORTED_FILE). Черновик сохранён."
        case "FILE_UNAVAILABLE": return "Zed не нашёл приложенный файл (FILE_UNAVAILABLE). Черновик сохранён."
        case "UNSUPPORTED_CAPABILITY": return "Эта команда недоступна в Zed (UNSUPPORTED_CAPABILITY). Черновик сохранён."
        case "TURN_EXPIRED": return "Ход агента уже завершился. Сообщение не отправлено; черновик сохранён."
        default: return nil
        }
    }
}

struct PendingSend: Codable {
    var localConfirmed: Bool? = nil
    let id: String
    let instanceID: String
    let epoch: String
    let threadID: String
    // A draft remains in memory only. A relaunched app reconciles by ID without resending.
    var text: String?
    var contextPaths: [String] = []
    var attachments: [PromptAttachment] = []
    /// `upload_ref`s from `project.upload.commit` (files already written to the project).
    var uploadRefs: [String] = []
    var steerTurnID: Int? = nil

    var submissionParams: [String: Any] {
        var params: [String: Any] = ["instance_id": instanceID, "epoch": epoch, "thread_id": threadID, "text": text ?? ""]
        if localConfirmed == true { params["local_confirmed"] = true }
        if !contextPaths.isEmpty { params["context_paths"] = contextPaths }
        if !attachments.isEmpty { params["uploads"] = attachments.map(\.payload) }
        if !uploadRefs.isEmpty { params["upload_refs"] = uploadRefs }
        if let steerTurnID { params["steer_turn_id"] = steerTurnID }
        return params
    }

    enum CodingKeys: String, CodingKey { case id, instanceID, epoch, threadID, steerTurnID }
}

enum LinkState: Equatable {
    case offline
    case connecting
    case live
    case reconnecting
    case stale

    var label: String {
        switch self {
        case .offline: "Offline"
        case .connecting: "Connecting"
        case .live: "Live"
        case .reconnecting: "Reconnecting"
        case .stale: "Stale"
        }
    }

    var symbol: String {
        switch self {
        case .offline: "wifi.slash"
        case .connecting: "arrow.triangle.2.circlepath"
        case .live: "circle.fill"
        case .reconnecting: "arrow.clockwise"
        case .stale: "exclamationmark.triangle"
        }
    }
}

struct PromptAttachment: Identifiable, Equatable {
    let id = UUID()
    let name: String
    let mimeType: String
    let data: Data
    var isImage: Bool { mimeType.hasPrefix("image/") }
    var payload: [String: Any] { ["name": name, "mime_type": mimeType, "data": data.base64EncodedString()] }
}

struct ProjectSearchMatch: Identifiable {
    let path: String
    let line: Int
    let column: Int
    let preview: String
    var id: String { "\(path):\(line):\(column)" }
}

enum WorkspacePage: String { case files, changes, terminal, debug, activity }

// MARK: Workspaces (hosts, projects and thread history reported by desktop Zed)

struct WorkspaceHistoryThread: Identifiable, Equatable {
    let id: String
    let title: String?
    let agent: String
    /// Zed's own time; it also moves when Zed merely loads the thread.
    let updatedAt: Date?
    let loaded: Bool
    /// When the gateway last saw a message; nil on older gateways and for unseen threads.
    var lastMessageAt: Date? = nil

    var activityAt: Date? { lastMessageAt ?? updatedAt }
}

struct WorkspaceProject: Identifiable, Equatable {
    let id: String
    let hostID: String
    let paths: [String]
    let name: String
    let open: Bool
    let threads: [WorkspaceHistoryThread]
    /// A Zed window still holds the project with its remote server lost (Disconnected overlay).
    var disconnected: Bool = false
    /// When Zed tries again on its own; nil once the automatic attempts stopped.
    var reconnectAt: Date? = nil
    /// A reconnect or open is in progress.
    var opening: Bool = false
    var error: String? = nil
}

struct WorkspaceHost: Identifiable, Equatable {
    let id: String
    let kind: String
    let label: String
    let detail: String?
    let connected: Bool
    let projects: [WorkspaceProject]

    var isSSH: Bool { kind == "ssh" }
}

/// The breadcrumb selection: a host, optionally narrowed to one of its workspaces.
/// Labels are kept so the crumb reads correctly before `workspace.list` returns.
struct WorkspaceFilter: Codable, Equatable {
    let hostID: String
    let hostLabel: String
    var projectID: String? = nil
    var projectName: String? = nil

    var label: String {
        guard let projectName else { return hostLabel }
        return hostLabel + " › " + projectName
    }

    /// True when `thread` belongs to this host/workspace. Prefers the bridge's `project_id`,
    /// then `workspace_paths`, then the workspace's history thread ids, then the project name.
    func matches(_ thread: NativeThread, in hosts: [WorkspaceHost]) -> Bool {
        if let threadHost = thread.hostID, threadHost != hostID { return false }
        guard let host = hosts.first(where: { $0.id == hostID }) else {
            // Without workspace.list only the bridge's own ids can be compared.
            if let projectID, let threadProject = thread.projectID { return threadProject == projectID }
            if projectID == nil, thread.hostID != nil { return true }
            return hosts.isEmpty
        }
        if let projectID {
            if let threadProject = thread.projectID { return threadProject == projectID }
            guard let project = host.projects.first(where: { $0.id == projectID }) else { return false }
            return Self.thread(thread, belongsTo: project)
        }
        if thread.hostID == hostID { return true }
        if let threadProject = thread.projectID { return host.projects.contains(where: { $0.id == threadProject }) }
        return host.projects.contains(where: { Self.thread(thread, belongsTo: $0) })
    }

    static func thread(_ thread: NativeThread, belongsTo project: WorkspaceProject) -> Bool {
        if !thread.workspacePaths.isEmpty { return Set(thread.workspacePaths) == Set(project.paths) }
        if project.threads.contains(where: { $0.id == thread.id }) { return true }
        guard let name = thread.project else { return false }
        return name == project.name || project.paths.contains(where: { HostPath.lastComponent($0) == name })
    }

    /// Narrows `hosts` to the selected host and workspace (used for the thread list).
    func narrow(_ hosts: [WorkspaceHost]) -> [WorkspaceHost] {
        hosts.filter { $0.id == hostID }.map { host in
            guard let projectID else { return host }
            let projects: [WorkspaceProject] = host.projects.filter { $0.id == projectID }
            return WorkspaceHost(id: host.id, kind: host.kind, label: host.label, detail: host.detail,
                                 connected: host.connected, projects: projects)
        }
    }
}

/// A host/workspace pair a new session is created in.
struct WorkspaceLocation: Identifiable, Equatable {
    let host: WorkspaceHost
    let project: WorkspaceProject
    var id: String { host.id + "\n" + project.id }
}

/// A history thread with the project it belongs to, for the thread list.
struct RecentHistoryThread: Identifiable, Equatable {
    let thread: WorkspaceHistoryThread
    let project: String
    let host: String?
    var hostID: String = ""
    var projectID: String = ""
    /// Always set (also for "This computer"), for the host badge on rows.
    var hostLabel: String = ""

    var id: String { thread.id }
    var searchText: String { [thread.title ?? "", thread.agent, project, host ?? ""].joined(separator: " ") }
    var meta: String {
        var parts: [String] = [project]
        if let host { parts.append(host) }
        parts.append(thread.agent)
        if let date = thread.activityAt { parts.append(ExtrasFormat.ago(date)) }
        return parts.joined(separator: " · ")
    }

    /// Newest first, across every host and project.
    static func recent(in hosts: [WorkspaceHost]) -> [RecentHistoryThread] {
        var rows: [RecentHistoryThread] = []
        for host in hosts {
            for project in host.projects {
                for thread in project.threads {
                    rows.append(RecentHistoryThread(thread: thread, project: project.name, host: host.isSSH ? host.label : nil,
                                                    hostID: host.id, projectID: project.id, hostLabel: host.label))
                }
            }
        }
        return rows.sorted { ($0.thread.activityAt ?? .distantPast) > ($1.thread.activityAt ?? .distantPast) }
    }
}

extension WorkspaceHistoryThread {
    /// Never-sent drafts have no ACP session id; they cannot be opened remotely and are skipped.
    init?(row: [String: Any]) {
        guard let id = row["thread_id"] as? String, !id.isEmpty else { return nil }
        let title: String? = (row["title"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        self.init(id: id, title: title, agent: WorkspaceHistoryThread.agentName(row["agent"]),
                  updatedAt: WorkspaceHistoryThread.date(row["updated_at"] as? String),
                  loaded: row["loaded"] as? Bool ?? false,
                  lastMessageAt: (row["last_message_at"] as? Double).map { Date(timeIntervalSince1970: $0) })
    }

    /// `agent` is a name or id string, or `{id, name}` from newer bridges (e.g. `claude-acp`).
    static func agentName(_ value: Any?) -> String {
        if let text = value as? String, !text.isEmpty { return text }
        if let row = value as? [String: Any] {
            if let name = row["name"] as? String, !name.isEmpty { return name }
            if let id = row["id"] as? String, !id.isEmpty { return id }
        }
        return "Agent"
    }

    static func date(_ text: String?) -> Date? {
        guard let text else { return nil }
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = formatter.date(from: text) { return date }
        formatter.formatOptions = [.withInternetDateTime]
        return formatter.date(from: text)
    }
}

extension WorkspaceProject {
    init?(row: [String: Any], hostID: String) {
        guard let id = row["project_id"] as? String, let rawPaths = row["paths"] as? [String] else { return nil }
        let paths: [String] = rawPaths.filter { !$0.isEmpty }
        let rawName: String = row["name"] as? String ?? ""
        let name: String = rawName.isEmpty ? (paths.first ?? "Untitled project") : rawName
        let rows: [[String: Any]] = row["threads"] as? [[String: Any]] ?? []
        let threads: [WorkspaceHistoryThread] = rows.compactMap { WorkspaceHistoryThread(row: $0) }
        let error: String? = (row["error"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        self.init(id: id, hostID: hostID, paths: paths, name: name, open: row["open"] as? Bool ?? false, threads: threads,
                  disconnected: row["disconnected"] as? Bool ?? false,
                  reconnectAt: (row["reconnect_at"] as? Double).map { Date(timeIntervalSince1970: $0) },
                  opening: row["opening"] as? Bool ?? false, error: error)
    }
}

extension WorkspaceHost {
    init?(row: [String: Any]) {
        guard let id = row["host_id"] as? String, !id.isEmpty else { return nil }
        let rows: [[String: Any]] = row["projects"] as? [[String: Any]] ?? []
        let projects: [WorkspaceProject] = rows.compactMap { WorkspaceProject(row: $0, hostID: id) }
        let label: String = row["label"] as? String ?? id
        let detail: String? = (row["detail"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        self.init(id: id, kind: row["kind"] as? String == "ssh" ? "ssh" : "local", label: label.isEmpty ? id : label,
                  detail: detail, connected: row["connected"] as? Bool ?? false, projects: projects)
    }
}

struct HostDirectoryEntry: Identifiable, Equatable {
    let name: String
    let isDirectory: Bool
    var id: String { name }
}

struct HostDirectoryListing: Equatable {
    let path: String
    let entries: [HostDirectoryEntry]
}

/// One `host.directory` poll result. Callers repeat the request until `.ready`.
enum HostDirectoryState: Equatable {
    case connecting
    case loading
    case ready(HostDirectoryListing)
}

/// Path arithmetic for host folders. Hosts may be POSIX or Windows machines.
enum HostPath {
    private static func separatorFor(_ path: String) -> String {
        !path.contains("/") && path.contains("\\") ? "\\" : "/"
    }

    private static func isDrive(_ path: String) -> Bool {
        path.count == 2 && path.hasSuffix(":") && (path.first?.isLetter ?? false)
    }

    private static func isDriveRoot(_ path: String) -> Bool {
        path.count == 3 && path.hasSuffix(":\\") && (path.first?.isLetter ?? false)
    }

    static func parent(_ path: String) -> String? {
        let separator: String = separatorFor(path)
        var trimmed: String = path
        if trimmed.count > 1 && trimmed.hasSuffix(separator) && !isDriveRoot(trimmed) { trimmed.removeLast() }
        if trimmed.isEmpty || trimmed == "/" || trimmed == "~" || isDrive(trimmed) || isDriveRoot(trimmed) { return nil }
        guard let range = trimmed.range(of: separator, options: .backwards) else { return nil }
        let parent = String(trimmed[..<range.lowerBound])
        if parent.isEmpty { return separator }
        return isDrive(parent) ? parent + "\\" : parent
    }

    static func child(_ path: String, _ name: String) -> String {
        let separator: String = separatorFor(path)
        return path.hasSuffix(separator) ? path + name : path + separator + name
    }

    static func lastComponent(_ path: String) -> String {
        let parts = path.split(whereSeparator: { $0 == "/" || $0 == "\\" })
        return parts.last.map(String.init) ?? path
    }
}

enum SSHCommand {
    /// Accepts `ssh user@host -p 2222` or just `user@host -p 2222`, like Zed's Connect SSH Server dialog.
    static func normalized(_ text: String) -> String {
        let command: String = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if command.isEmpty || command == "ssh" { return "" }
        if command.hasPrefix("ssh ") || command.hasPrefix("ssh\t") { return command }
        return "ssh " + command
    }
}
