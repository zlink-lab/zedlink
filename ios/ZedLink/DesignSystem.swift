import SwiftUI
import UIKit

enum ZLTheme {
    static let background = Color(uiColor: UIColor { traits in
        if traits.accessibilityContrast == .high { return .systemBackground }
        return traits.userInterfaceStyle == .dark ? UIColor(red: 0, green: 0, blue: 0, alpha: 1) : .systemBackground
    })
    static let surface = Color(uiColor: UIColor { traits in
        if traits.accessibilityContrast == .high { return .secondarySystemBackground }
        return traits.userInterfaceStyle == .dark ? UIColor(red: 13 / 255, green: 14 / 255, blue: 16 / 255, alpha: 1) : .secondarySystemBackground
    })
    static let raised = Color(uiColor: UIColor { traits in
        if traits.accessibilityContrast == .high { return .tertiarySystemBackground }
        return traits.userInterfaceStyle == .dark ? UIColor(red: 21 / 255, green: 23 / 255, blue: 25 / 255, alpha: 1) : .tertiarySystemBackground
    })
    static let line = Color(uiColor: UIColor { traits in
        if traits.accessibilityContrast == .high { return .separator }
        return traits.userInterfaceStyle == .dark ? UIColor(red: 43 / 255, green: 45 / 255, blue: 48 / 255, alpha: 1) : .separator
    })
    static let ink = Color(uiColor: .label)
    static let muted = Color(uiColor: UIColor { traits in
        if traits.accessibilityContrast == .high { return .secondaryLabel }
        return traits.userInterfaceStyle == .dark
            ? UIColor(red: 0.64, green: 0.65, blue: 0.67, alpha: 1)
            : UIColor(red: 0.36, green: 0.38, blue: 0.41, alpha: 1)
    })
    static let subtle = muted
    private static func adaptive(_ dark: UIColor, _ light: UIColor) -> Color {
        Color(uiColor: UIColor { $0.userInterfaceStyle == .dark ? dark : light })
    }
    static let healthy = adaptive(UIColor(red: 0.47, green: 0.78, blue: 0.61, alpha: 1), UIColor(red: 0.10, green: 0.42, blue: 0.25, alpha: 1))
    static let warning = adaptive(UIColor(red: 0.89, green: 0.74, blue: 0.50, alpha: 1), UIColor(red: 0.50, green: 0.32, blue: 0.07, alpha: 1))
    static let danger = adaptive(UIColor(red: 0.92, green: 0.38, blue: 0.40, alpha: 1), UIColor(red: 0.72, green: 0.15, blue: 0.19, alpha: 1))
    static let focus = adaptive(UIColor(red: 0.84, green: 0.91, blue: 1, alpha: 1), UIColor(red: 0.13, green: 0.30, blue: 0.61, alpha: 1))
}

/// A readable primary action in both the OLED and light appearances.
struct ZLPrimaryButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(ZLTheme.background)
            .padding(.horizontal, 18)
            .frame(minHeight: 44)
            .background(ZLTheme.focus, in: RoundedRectangle(cornerRadius: 10))
            .opacity(isEnabled ? (configuration.isPressed ? 0.75 : 1) : 0.45)
    }
}

@MainActor func dismissZedLinkKeyboard() {
    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
}

struct Hairline: View {
    @Environment(\.displayScale) private var displayScale
    var body: some View { Rectangle().fill(ZLTheme.line).frame(height: 1 / displayScale) }
}

struct ConnectionStatusView: View {
    let state: LinkState

    private var color: Color {
        switch state {
        case .live: ZLTheme.healthy
        case .connecting, .reconnecting: ZLTheme.warning
        case .offline, .stale: ZLTheme.danger
        }
    }

    var body: some View {
        HStack(spacing: 6) {
            Image(systemName: state.symbol).font(.system(size: 8, weight: .bold))
            Text(state.label).font(.caption.monospaced().weight(.medium))
        }
        .foregroundStyle(color)
        .accessibilityElement(children: .combine)
        .accessibilityLabel("Connection \(state.label)")
    }
}

struct SectionLabel: View {
    let text: String
    init(_ text: String) { self.text = text }

    var body: some View {
        Text(text.uppercased())
            .font(.caption2.monospaced().weight(.semibold))
            .tracking(1.1)
            .foregroundStyle(ZLTheme.muted)
    }
}

/// A stable colour slot of a project name, so a project has the same badge colour in every list and
/// on Android (`ProjectTint.slot` there): djb2 over the lower-cased UTF-8 bytes, modulo `count`.
enum ProjectTint {
    static let hues: [Color] = [
        Color(red: 0x2B / 255, green: 0xB3 / 255, blue: 0xA3 / 255), Color(red: 0x8E / 255, green: 0x6C / 255, blue: 0xF0 / 255),
        Color(red: 0xF0 / 255, green: 0x8A / 255, blue: 0x3C / 255), Color(red: 0xE0 / 255, green: 0x5A / 255, blue: 0x9A / 255),
        Color(red: 0x5D / 255, green: 0xB8 / 255, blue: 0x5C / 255), Color(red: 0x3D / 255, green: 0x8B / 255, blue: 0xF2 / 255),
        Color(red: 0xD9 / 255, green: 0xA6 / 255, blue: 0x2E / 255), Color(red: 0xE0 / 255, green: 0x60 / 255, blue: 0x5A / 255),
    ]

    static func slot(_ project: String, count: Int = 8) -> Int {
        var hash: UInt32 = 5381
        for byte in project.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().utf8 {
            hash = hash &* 33 &+ UInt32(byte)
        }
        return Int(hash % UInt32(count))
    }

    static func hue(_ project: String) -> Color { hues[slot(project, count: hues.count)] }
}

/// A project name as a coloured capsule, so a thread's project is found at a glance.
struct ProjectBadge: View {
    let project: String

    var body: some View {
        HStack(spacing: 4) {
            Circle().fill(ProjectTint.hue(project)).frame(width: 7, height: 7)
            Text(project).font(.caption.weight(.semibold)).foregroundStyle(ZLTheme.ink).lineLimit(1)
        }
        .padding(.horizontal, 6).padding(.vertical, 2)
        .background(ProjectTint.hue(project).opacity(0.22), in: RoundedRectangle(cornerRadius: 6))
    }
}

/// Where a thread lives: its project as a coloured badge, then the host letter and name.
/// `note` (a connection name) follows the host in muted text.
struct PlaceBadge: View {
    let host: String?
    let workspace: String?
    var note: String? = nil
    /// Tapping the project badge (the Summary list filters by it); nil leaves it inert.
    var onProject: (() -> Void)? = nil

    private var letter: String {
        guard let host, let first = host.first(where: { $0.isLetter || $0.isNumber }) else { return "?" }
        return String(first).uppercased()
    }

    private var rest: String { [host, note].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ") }

    var body: some View {
        if host != nil || workspace?.isEmpty == false || note != nil {
            HStack(spacing: 5) {
                if let workspace, !workspace.isEmpty {
                    if let onProject {
                        // Wins over the row's own tap: the badge filters, the rest of the row opens.
                        ProjectBadge(project: workspace).layoutPriority(1)
                            .highPriorityGesture(TapGesture().onEnded { onProject() })
                    } else {
                        ProjectBadge(project: workspace).layoutPriority(1)
                    }
                }
                if host != nil {
                    Text(letter)
                        .font(.caption2.weight(.bold).monospaced())
                        .foregroundStyle(ZLTheme.background)
                        .frame(width: 16, height: 16)
                        .background(ZLTheme.muted, in: RoundedRectangle(cornerRadius: 4))
                }
                if !rest.isEmpty {
                    Text(rest).font(.caption2).foregroundStyle(ZLTheme.muted).lineLimit(1)
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityLabel([workspace, host, note].compactMap { $0 }.joined(separator: ", "))
        }
    }
}

/// Three dots fading in turn: the agent is working on the desktop. Still with Reduce Motion.
struct TypingDots: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        TimelineView(.animation(minimumInterval: 1 / 30, paused: reduceMotion)) { context in
            let phase: Double = reduceMotion ? 0 : context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.2) / 0.4
            HStack(spacing: 5) {
                ForEach(0..<3, id: \.self) { dot in
                    // Each dot is brightest when the phase passes it.
                    let distance: Double = min(abs(phase - Double(dot)), 3 - abs(phase - Double(dot)))
                    Circle().fill(ZLTheme.muted).frame(width: 7, height: 7)
                        .opacity(reduceMotion ? 0.6 : 1 - 0.7 * min(distance, 1))
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Агент работает")
        .accessibilityIdentifier("agent-working")
    }
}

/// A running thread: a dot that fades in and out (still when Reduce Motion is on).
struct BlinkingDot: View {
    let color: Color
    var size: CGFloat = 10
    @State private var dim = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Circle().fill(color).frame(width: size, height: size)
            .opacity(dim ? 0.2 : 1)
            .onAppear {
                guard !reduceMotion else { return }
                withAnimation(.easeInOut(duration: 0.7).repeatForever(autoreverses: true)) { dim = true }
            }
            .accessibilityLabel("Выполняется")
    }
}
