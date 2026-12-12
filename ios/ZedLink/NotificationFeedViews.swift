import SwiftUI

/// One notification in Summary and in the full list.
struct FeedRow: View {
    let item: FeedItem
    var opening = false
    var unread = false

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Group {
                if opening { ProgressView().controlSize(.small) }
                else { Image(systemName: item.symbol).foregroundStyle(ZLTheme.focus) }
            }
            .frame(width: 22)
            VStack(alignment: .leading, spacing: 3) {
                Text(item.title).font(.subheadline.weight(unread ? .semibold : .regular))
                    .foregroundStyle(ZLTheme.ink).lineLimit(1)
                Text(item.body).font(.footnote).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text([item.subtitle, ExtrasFormat.time(item.at)].compactMap { $0 }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(ZLTheme.muted).lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if unread {
                Circle().fill(ZLTheme.focus).frame(width: 8, height: 8).padding(.top, 5)
                    .accessibilityLabel("Новое")
            }
            Image(systemName: item.threadID == nil ? "doc.text" : "chevron.right")
                .font(.caption).foregroundStyle(ZLTheme.muted)
        }
        .padding(.vertical, 4)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityHint(item.threadID == nil ? "Открывает текст уведомления" : "Открывает сообщение в треде")
    }
}

/// A tap opens the message the notification is about; one without a thread opens its text.
struct FeedButton: View {
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var extras: GatewayExtrasStore
    let item: FeedItem
    @State private var opening = false

    var body: some View {
        let unread: Bool = extras.isUnread(item)
        return Button {
            extras.markFeedRead([item])
            guard let threadID = item.threadID else { session.openedAlert = item; return }
            opening = true
            Task {
                defer { opening = false }
                let opened = await session.openThread(
                    gatewayID: item.gatewayID, targetID: item.targetID, threadID: threadID,
                    hostID: item.hostID, projectID: item.projectID, profiles: profiles.profiles, destination: .summary,
                    focus: ThreadFocus(threadID: threadID, entryIndex: item.entryIndex, event: item.event))
                // The thread is gone or unreachable: the text is still readable.
                if !opened && !session.openCancelled { session.openedAlert = item }
            }
        } label: { FeedRow(item: item, opening: opening, unread: unread) }
        .buttonStyle(.plain)
        .disabled(opening)
        .listRowBackground(ZLTheme.background)
        .swipeActions(edge: .trailing) {
            if unread { Button("Прочитано") { extras.markFeedRead([item]) }.tint(ZLTheme.focus) }
        }
    }
}

struct CollapsibleHeader: View {
    let title: String
    @Binding var expanded: Bool

    var body: some View {
        Button { withAnimation { expanded.toggle() } } label: {
            HStack {
                SectionLabel(title)
                Spacer()
                Image(systemName: expanded ? "chevron.up" : "chevron.down")
                    .font(.caption).foregroundStyle(ZLTheme.muted)
            }
            .frame(minHeight: 32)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityValue(expanded ? "развёрнуто" : "свёрнуто")
    }
}

/// The full text of a notification that leads to no thread.
struct NotificationTextSheet: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var extras: GatewayExtrasStore
    let item: FeedItem

    /// The feed row of this alert (a tapped push carries no feed id).
    private var feedRows: [FeedItem] {
        extras.feed.filter { row in
            row.gatewayID.caseInsensitiveCompare(item.gatewayID) == .orderedSame && row.title == item.title
                && abs(row.at.timeIntervalSince(item.at)) < 120
        }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Label(item.title, systemImage: item.symbol).font(.headline)
                    Text([item.subtitle, ExtrasFormat.time(item.at)].compactMap { $0 }.joined(separator: " · "))
                        .font(.caption).foregroundStyle(ZLTheme.muted)
                    Text(item.body).font(.body).textSelection(.enabled)
                    if item.event == "zed_hung" {
                        Button("Состояние Zed") {
                            let alert = item
                            dismiss()
                            Task {
                                await session.handleZedNotification(gatewayID: alert.gatewayID, targetID: alert.targetID,
                                                                    restart: false, profiles: profiles.profiles)
                            }
                        }
                        .buttonStyle(ZLPrimaryButtonStyle())
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(16)
            }
            .background(ZLTheme.background)
            .navigationTitle("Уведомление").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Закрыть") { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
        .onAppear { extras.markFeedRead(feedRows) }
    }
}
