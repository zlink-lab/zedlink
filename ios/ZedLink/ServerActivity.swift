import SwiftUI
import UIKit

/// What the app is waiting on the server for. Every user-visible request announces itself here,
/// and a small banner above all screens (sheets too) says so, so a pause never looks like a hang.
/// Background polling does not announce itself.
@MainActor final class ServerActivity: ObservableObject {
    static let shared = ServerActivity()

    struct Operation: Equatable {
        let label: String
        let started: Date
        /// The banner offers ✕ for it (see `cancel()`).
        var cancellable: Bool = false
    }

    struct Banner: Equatable {
        let label: String
        /// The oldest operation has been running for a long time.
        let slow: Bool
        /// ✕ abandons the cancellable operations.
        var cancellable: Bool = false
    }

    /// Ends its operation; `defer { ticket.end() }` at the start of the request.
    struct Ticket {
        fileprivate let id: UUID?
        /// The user tapped ✕: the operation must not act on its result (open a screen and so on).
        @MainActor var isCancelled: Bool { id.map { ServerActivity.shared.cancelled.contains($0) } ?? false }
        @MainActor func end() { if let id { ServerActivity.shared.finish(id) } }
    }

    /// Requests faster than this show nothing.
    nonisolated static let showAfter: TimeInterval = 0.25
    nonisolated static let slowAfter: TimeInterval = 6
    /// A shown banner stays at least this long, so it does not flicker.
    nonisolated static let minimumShown: TimeInterval = 0.5

    @Published private(set) var banner: Banner?
    private var operations: [UUID: Operation] = [:]
    private var cancelled: Set<UUID> = []
    /// Where the banner is on screen, so its window lets every other touch through.
    fileprivate var bannerFrame: CGRect = .zero
    private var shownSince: Date?
    private var timer: Task<Void, Never>?
    private var window: UIWindow?

    /// A nil label announces nothing (the same code path used by a background refresh).
    /// `cancellable`: the banner shows ✕; the caller checks `ticket.isCancelled` before acting on its result.
    func begin(_ label: String?, cancellable: Bool = false) -> Ticket {
        guard let label else { return Ticket(id: nil) }
        let id = UUID()
        operations[id] = Operation(label: label, started: Date(), cancellable: cancellable)
        update()
        return Ticket(id: id)
    }

    /// ✕ on the banner: the cancellable operations stop announcing themselves and drop their result.
    /// Their requests are not torn down midway, so a half-made connection is never left behind.
    func cancel() {
        let ids = operations.filter { $0.value.cancellable }.map(\.key)
        guard !ids.isEmpty else { return }
        cancelled.formUnion(ids)
        ids.forEach { operations[$0] = nil }
        shownSince = .distantPast // hide at once, without the minimum display time
        update()
    }

    private func finish(_ id: UUID) {
        operations[id] = nil
        cancelled.remove(id)
        update()
    }

    /// The newest operation old enough to be worth showing.
    nonisolated static func banner(for operations: [Operation], now: Date) -> Banner? {
        let visible = operations.filter { now.timeIntervalSince($0.started) >= showAfter }
        guard let newest = visible.max(by: { $0.started < $1.started }) else { return nil }
        let slow = visible.contains { now.timeIntervalSince($0.started) >= slowAfter }
        return Banner(label: newest.label, slow: slow, cancellable: visible.contains { $0.cancellable })
    }

    private func update() {
        timer?.cancel(); timer = nil
        let now = Date()
        var next: Banner? = Self.banner(for: Array(operations.values), now: now)
        var wake: [TimeInterval] = operations.values.flatMap { operation in
            [Self.showAfter, Self.slowAfter].map { operation.started.addingTimeInterval($0).timeIntervalSince(now) }
        }.filter { $0 > 0 }
        if next == nil, let current = banner, let shownSince {
            let remaining = Self.minimumShown - now.timeIntervalSince(shownSince)
            if remaining > 0 { next = current; wake.append(remaining) }
        }
        if next != nil && banner == nil { shownSince = now }
        if next == nil { shownSince = nil }
        if next != banner { banner = next; present(next != nil) }
        if let delay = wake.min() {
            timer = Task { [weak self] in
                try? await Task.sleep(for: .seconds(delay + 0.01))
                guard !Task.isCancelled else { return }
                self?.update()
            }
        }
    }

    /// A window of its own that takes no touches but the banner's: it stays above sheets and full screen covers.
    private func present(_ visible: Bool) {
        guard visible else { window?.isHidden = true; return }
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        guard let scene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first else { return }
        if window?.windowScene !== scene {
            let next = PassThroughWindow(windowScene: scene)
            next.windowLevel = .normal + 1
            let host = UIHostingController(rootView: ServerActivityBanner(activity: self))
            host.view.backgroundColor = .clear
            next.rootViewController = host
            window = next
        }
        // The app may force light or dark; the extra window follows the main one.
        if let main = scene.windows.first(where: { $0 !== window }) {
            window?.overrideUserInterfaceStyle = main.traitCollection.userInterfaceStyle
        }
        window?.isHidden = false
    }
}

/// Touches outside a cancellable banner fall through to the app below.
private final class PassThroughWindow: UIWindow {
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        let activity = ServerActivity.shared
        guard activity.banner?.cancellable == true, activity.bannerFrame.contains(point) else { return nil }
        return super.hitTest(point, with: event)
    }
}

private struct ServerActivityBanner: View {
    @ObservedObject var activity: ServerActivity

    var body: some View {
        VStack {
            if let banner = activity.banner {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(banner.slow ? banner.label + " Сервер отвечает дольше обычного" : banner.label)
                        .font(.caption.weight(.medium)).foregroundStyle(ZLTheme.ink).lineLimit(2)
                    if banner.cancellable {
                        Button { activity.cancel() } label: {
                            Image(systemName: "xmark").font(.caption.weight(.bold)).foregroundStyle(ZLTheme.muted)
                                .frame(width: 28, height: 28).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Прервать")
                        .accessibilityIdentifier("server-activity-cancel")
                    }
                }
                .padding(.horizontal, 14).padding(.vertical, 8)
                .background(ZLTheme.raised, in: Capsule())
                .overlay(Capsule().stroke(ZLTheme.line, lineWidth: 1))
                .shadow(color: .black.opacity(0.25), radius: 8, y: 2)
                .padding(.horizontal, 24).padding(.top, 4)
                .accessibilityElement(children: banner.cancellable ? .contain : .combine)
                .accessibilityIdentifier("server-activity")
                .background(GeometryReader { proxy in
                    Color.clear
                        .onAppear { activity.bannerFrame = proxy.frame(in: .global) }
                        .onChange(of: proxy.frame(in: .global)) { _, frame in activity.bannerFrame = frame }
                })
            }
            Spacer()
        }
        .frame(maxWidth: .infinity)
    }
}
