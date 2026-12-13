import SwiftUI

/// What the Summary tab shows.
enum SummaryScope: String, CaseIterable, Identifiable {
    case all, unread, notifications, archive

    var id: String { rawValue }

    /// A tap on the already selected tab: to what is new, and from there back to everything.
    func afterRetap(unreadThreads: Int, newNotifications: Int) -> SummaryScope {
        guard self == .all else { return .all }
        if unreadThreads > 0 { return .unread }
        return newNotifications > 0 ? .notifications : .all
    }
}

/// "Все · ✉️ · 🔔 · 🗄", always above the Summary list: unread threads are letters, notifications the
/// bell, archived threads the box.
struct SummaryScopeBar: View {
    @Binding var scope: SummaryScope
    let unreadThreads: Int
    let newNotifications: Int

    var body: some View {
        HStack(spacing: 8) {
            button(.all, title: "Все", symbol: nil, count: 0, name: "Все")
            button(.unread, title: nil, symbol: "envelope", count: unreadThreads, name: "Непрочитанные")
            button(.notifications, title: nil, symbol: "bell", count: newNotifications, name: "Уведомления")
            button(.archive, title: nil, symbol: "archivebox", count: 0, name: "Архив")
        }
        .padding(.horizontal, 16).padding(.vertical, 6)
        .background(ZLTheme.background)
        .overlay(alignment: .bottom) { Hairline() }
    }

    private func button(_ value: SummaryScope, title: String?, symbol: String?, count: Int, name: String) -> some View {
        let selected: Bool = scope == value
        return Button { scope = value } label: {
            HStack(spacing: 5) {
                if let symbol { Image(systemName: selected ? symbol + ".fill" : symbol) }
                if let title { Text(title).lineLimit(1).minimumScaleFactor(0.8) }
                if count > 0 {
                    Text(count > 99 ? "99+" : String(count))
                        .font(.caption2.weight(.bold).monospacedDigit())
                        .padding(.horizontal, 5).frame(minWidth: 18, minHeight: 18)
                        .background(selected ? ZLTheme.background : ZLTheme.focus, in: Capsule())
                        .foregroundStyle(selected ? ZLTheme.ink : ZLTheme.background)
                }
            }
            .font(.subheadline.weight(selected ? .semibold : .regular))
            .foregroundStyle(selected ? ZLTheme.background : ZLTheme.ink)
            .frame(maxWidth: .infinity, minHeight: 36)
            .background(selected ? ZLTheme.focus : ZLTheme.surface, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(name)
        .accessibilityValue(count > 0 ? "новых: \(count)" : "")
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityIdentifier("summary-scope-" + value.rawValue)
    }
}

/// The rows of the bell: filter chips, the notifications of the last 30 days, "mark as read".
struct NotificationInbox: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @Binding var filter: FeedFilter
    let search: String

    private var shown: [FeedItem] {
        extras.feed.filter { item in
            filter.matches(item, unread: extras.isUnread(item))
                && (search.isEmpty || [item.title, item.body, item.subtitle ?? ""].joined(separator: " ")
                    .localizedCaseInsensitiveContains(search))
        }
    }

    var body: some View {
        let items: [FeedItem] = shown
        let fresh: [FeedItem] = items.filter { extras.isUnread($0) }
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(FeedFilter.allCases) { chip($0) }
            }
        }
        .listRowBackground(ZLTheme.background)
        .listRowSeparator(.hidden)
        if !fresh.isEmpty {
            Button("Прочитать всё показанное · \(fresh.count)", systemImage: "checkmark.circle") {
                // Without a filter this also covers notifications that arrive late from another gateway.
                if filter == .all && search.isEmpty { extras.markWholeFeedRead() }
                else { extras.markFeedRead(fresh) }
            }
            .font(.footnote)
            .listRowBackground(ZLTheme.background)
            .accessibilityIdentifier("notifications-mark-all-read")
        }
        if items.isEmpty {
            Text(emptyText).font(.subheadline).foregroundStyle(ZLTheme.muted)
                .listRowBackground(ZLTheme.background)
        }
        ForEach(items) { FeedButton(item: $0) }
    }

    private var emptyText: String {
        if extras.feed.isEmpty { return "Уведомлений пока нет. Здесь появятся пуши за последние 30 дней." }
        return filter == .new ? "Новых уведомлений нет." : "Ничего не найдено."
    }

    private func chip(_ value: FeedFilter) -> some View {
        let selected: Bool = filter == value
        return Button(value.label) { filter = value }
            .font(.footnote.weight(selected ? .semibold : .regular))
            .foregroundStyle(selected ? ZLTheme.background : ZLTheme.ink)
            .padding(.horizontal, 12).frame(minHeight: 32)
            .background(selected ? ZLTheme.focus : ZLTheme.surface, in: Capsule())
            .buttonStyle(.plain)
            .accessibilityAddTraits(selected ? .isSelected : [])
    }
}
