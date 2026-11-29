import SwiftUI
import UIKit

/// Which of the loaded entries the transcript lays out. The transcript is an eager stack, so its
/// height is exact; the window keeps that stack small.
enum TranscriptWindow {
    static let page = 40

    /// First entry index to lay out. `floor` is nil while the transcript shows only its tail,
    /// otherwise the oldest entry the reader has asked for.
    static func start(loaded: Range<Int>, floor: Int?) -> Int {
        let tail = max(loaded.lowerBound, loaded.upperBound - page)
        guard let floor else { return tail }
        return min(max(floor, loaded.lowerBound), tail)
    }
}

/// Scroll geometry of the transcript, separate from UIKit so it can be tested.
struct TranscriptScrollGeometry: Equatable {
    /// How close to the end still counts as reading the latest message.
    static let followDistance: CGFloat = 40

    var offset: CGFloat
    var contentHeight: CGFloat
    var viewportHeight: CGFloat
    var topInset: CGFloat = 0
    var bottomInset: CGFloat = 0

    /// The offset that shows the end; content shorter than the viewport stays at the top.
    var endOffset: CGFloat { max(-topInset, contentHeight + bottomInset - viewportHeight) }
    var isAtEnd: Bool { endOffset - offset <= Self.followDistance }
}

/// Keeps the transcript at its end while the reader is there. Only the reader's own scrolling
/// changes that: new content, the keyboard or a growing composer never do.
@MainActor final class TranscriptScrollController: ObservableObject {
    @Published private(set) var follows = true
    /// `follows` is published a run loop later; decisions use this value.
    private var following = true
    private weak var scrollView: UIScrollView?
    private var observations: [NSKeyValueObservation] = []
    private var pinScheduled = false
    private var expansionHold: Task<Void, Never>?

    func attach(_ view: UIScrollView) {
        guard scrollView !== view else { return }
        scrollView = view
        observations = [
            view.observe(\.contentOffset) { [weak self] _, _ in
                MainActor.assumeIsolated { self?.offsetChanged() }
            },
            view.observe(\.contentSize) { [weak self] _, _ in
                MainActor.assumeIsolated { self?.layoutChanged() }
            },
            view.observe(\.bounds) { [weak self] view, _ in
                // Scrolling moves the bounds origin too; only a new size is a layout change.
                MainActor.assumeIsolated { self?.boundsChanged(view.bounds.size) }
            },
        ]
        viewportSize = view.bounds.size
        layoutChanged()
    }

    /// Before jumping to an older message.
    func stopFollowing() { expansionHold?.cancel(); setFollowing(false) }

    func jumpToLatest() {
        expansionHold?.cancel()
        setFollowing(true)
        guard let scrollView else { return }
        // Setting the offset also stops a running deceleration.
        scrollView.setContentOffset(CGPoint(x: scrollView.contentOffset.x, y: geometry(scrollView).endOffset), animated: false)
    }

    /// The reader opens or closes a part of a message: it grows where it is instead of being
    /// pushed away by the pin to the end.
    func holdForExpansion() {
        guard following else { return }
        setFollowing(false)
        expansionHold = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(450))
            guard !Task.isCancelled, let self, let scrollView = self.scrollView else { return }
            // Still at the end (it was closed, or it is short): keep following.
            if self.geometry(scrollView).isAtEnd { self.setFollowing(true); self.layoutChanged() }
        }
    }

    /// Content was inserted above what is on screen: move with it.
    func shift(by distance: CGFloat) {
        guard !following, distance != 0 else { return }
        DispatchQueue.main.async { [weak self] in
            self?.scrollView?.contentOffset.y += distance
        }
    }

    /// Content, viewport or insets changed.
    func layoutChanged() {
        guard following, !pinScheduled else { return }
        pinScheduled = true
        // After the current layout pass, when the new sizes are in place.
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.pinScheduled = false
            guard self.following, let scrollView = self.scrollView, !Self.readerIsScrolling(scrollView) else { return }
            let end = self.geometry(scrollView).endOffset
            if abs(scrollView.contentOffset.y - end) > 0.5 { scrollView.contentOffset.y = end }
        }
    }

    private var viewportSize = CGSize.zero

    private func boundsChanged(_ size: CGSize) {
        guard size != viewportSize else { return }
        viewportSize = size
        layoutChanged()
    }

    private func offsetChanged() {
        guard let scrollView, Self.readerIsScrolling(scrollView) else { return }
        setFollowing(geometry(scrollView).isAtEnd)
    }

    private func setFollowing(_ value: Bool) {
        guard following != value else { return }
        following = value
        DispatchQueue.main.async { [weak self] in
            guard let self, self.follows != self.following else { return }
            self.follows = self.following
        }
    }

    private static func readerIsScrolling(_ view: UIScrollView) -> Bool {
        view.isTracking || view.isDragging || view.isDecelerating
    }

    private func geometry(_ view: UIScrollView) -> TranscriptScrollGeometry {
        TranscriptScrollGeometry(offset: view.contentOffset.y, contentHeight: view.contentSize.height,
                                 viewportHeight: view.bounds.height, topInset: view.adjustedContentInset.top,
                                 bottomInset: view.adjustedContentInset.bottom)
    }
}

private struct TranscriptExpansionKey: EnvironmentKey {
    static let defaultValue: TranscriptScrollController? = nil
}

extension EnvironmentValues {
    /// The enclosing transcript; a row tells it before the reader expands or collapses it.
    var transcriptScroll: TranscriptScrollController? {
        get { self[TranscriptExpansionKey.self] }
        set { self[TranscriptExpansionKey.self] = newValue }
    }
}

/// Placed inside the content of a `ScrollView`, hands its `UIScrollView` to the controller.
/// iOS 17 has no SwiftUI API that tells the reader's scrolling from layout changes.
struct TranscriptScrollAttachment: UIViewRepresentable {
    let controller: TranscriptScrollController

    final class Probe: UIView {
        var controller: TranscriptScrollController?

        override func didMoveToWindow() {
            super.didMoveToWindow()
            attach()
        }

        func attach() {
            guard window != nil else { return }
            var parent = superview
            while let view = parent {
                if let scrollView = view as? UIScrollView { controller?.attach(scrollView); return }
                parent = view.superview
            }
        }
    }

    func makeUIView(context: Context) -> Probe {
        let view = Probe()
        view.isUserInteractionEnabled = false
        view.controller = controller
        return view
    }

    func updateUIView(_ view: Probe, context: Context) {
        view.controller = controller
        view.attach()
    }
}
