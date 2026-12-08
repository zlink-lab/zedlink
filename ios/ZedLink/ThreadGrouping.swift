import SwiftUI

/// How the thread lists are shown: one history by last message, or grouped by project like
/// Zed's sidebar. One setting of this phone for the Sessions and Summary lists.
enum ThreadGrouping: String, CaseIterable, Identifiable {
    case time, project

    static let key = "zedlink.threadGrouping"

    var id: String { rawValue }
    var label: String { self == .time ? "По времени" : "По проектам" }
}

/// The project a row is listed under.
struct ProjectKey: Equatable {
    let id: String
    let title: String
    /// The bare project name (its badge colour); "Без проекта" when there is none.
    let name: String

    init(scope: String = "", host: String?, project: String?, connection: String? = nil) {
        id = [scope, host ?? "", project ?? ""].joined(separator: "\u{1F}")
        name = project?.isEmpty == false ? project! : "Без проекта"
        let parts: [String] = [connection, host, project].compactMap { $0 }.filter { !$0.isEmpty }
        title = project?.isEmpty == false ? parts.joined(separator: " · ") : (parts + ["Без проекта"]).joined(separator: " · ")
    }
}

/// One line of a thread list: a project header or a thread.
enum ThreadListItem<Row: Identifiable>: Identifiable where Row.ID == String {
    case header(ProjectKey, count: Int, expanded: Bool)
    case thread(Row, id: String)

    /// A thread's identity includes its section: a lazy list that sees the same id move
    /// between layouts can leave the row blank.
    var id: String {
        switch self {
        case .header(let project, _, _): "header/" + project.id
        case .thread(_, let id): id
        }
    }

    /// `rows` come latest first, so projects are ordered by their latest message too.
    /// `time` keeps the first `limit` rows; `project` shows every row of the expanded projects.
    static func list(_ rows: [Row], grouping: ThreadGrouping, expanded: (String) -> Bool, limit: Int,
                     project: (Row) -> ProjectKey) -> [ThreadListItem] {
        guard grouping == .project else {
            return rows.prefix(limit).map { .thread($0, id: "time/" + $0.id) }
        }
        var order: [ProjectKey] = []
        var groups: [String: [Row]] = [:]
        for row in rows {
            let key: ProjectKey = project(row)
            if groups[key.id] == nil { order.append(key) }
            groups[key.id, default: []].append(row)
        }
        return order.flatMap { key -> [ThreadListItem] in
            let members: [Row] = groups[key.id] ?? []
            let open: Bool = expanded(key.id)
            let header = ThreadListItem.header(key, count: members.count, expanded: open)
            return [header] + (open ? members.map { .thread($0, id: key.id + "/" + $0.id) } : [])
        }
    }
}

/// Projects open like an accordion: a list starts with every project collapsed, expanding one
/// collapses the others, and a search shows every project expanded.
struct ProjectAccordion: Equatable {
    private(set) var open: String?

    func expanded(_ id: String, searching: Bool) -> Bool { searching || open == id }

    mutating func toggle(_ id: String) { open = open == id ? nil : id }
}

struct ThreadGroupingPicker: View {
    @Binding var grouping: ThreadGrouping

    var body: some View {
        Picker("Группировка", selection: $grouping) {
            ForEach(ThreadGrouping.allCases) { Text($0.label).tag($0) }
        }
        .pickerStyle(.segmented)
        .accessibilityIdentifier("thread-grouping")
    }
}

struct ProjectGroupHeader: View {
    let project: ProjectKey
    let count: Int
    let expanded: Bool
    let toggle: () -> Void
    /// Long press: a new chat in this project; nil hides the menu.
    var newChat: (() -> Void)? = nil

    var body: some View {
        Button(action: toggle) {
            HStack(spacing: 8) {
                Image(systemName: expanded ? "chevron.down" : "chevron.right").font(.caption).frame(width: 14)
                Circle().fill(ProjectTint.hue(project.name)).frame(width: 10, height: 10)
                Text(project.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                Spacer(minLength: 8)
                Text("\(count)").font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
            }
            .foregroundStyle(ZLTheme.ink)
            .frame(minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            if let newChat {
                Button("Новый чат", systemImage: "plus.bubble", action: newChat)
            }
        }
        .accessibilityValue(expanded ? "развёрнуто" : "свёрнуто")
        .accessibilityIdentifier("project-group")
    }
}
