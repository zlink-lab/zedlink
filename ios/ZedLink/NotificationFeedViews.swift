import SwiftUI

/// One notification in Summary and in the full list.
struct FeedRow: View {
    let item: FeedItem
    var opening = false

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Group {
                if opening { ProgressView().controlSize(.small) }
                else { Image(systemName: item.symbol).foregroundStyle(ZLTheme.focus) }
            }
            .frame(width: 22)
            VStack(alignment: .leading, spacing: 3) {
                Text(item.title).font(.subheadline.weight(.medium)).foregroundStyle(ZLTheme.ink).lineLimit(1)
                Text(item.body).font(.footnote).foregroundStyle(ZLTheme.ink).lineLimit(2)
                Text([item.subtitle, ExtrasFormat.time(item.at)].compactMap { $0 }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(ZLTheme.muted).lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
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
    let item: FeedItem
    @State private var opening = false

    var body: some View {
        Button {
            guard let threadID = item.threadID else { session.openedAlert = item; return }
            opening = true
            Task {
                defer { opening = false }
                let opened = await session.openThread(
                    gatewayID: item.gatewayID, targetID: item.targetID, threadID: threadID,
                    hostID: item.hostID, projectID: item.projectID, profiles: profiles.profiles, destination: .summary,
                    focus: ThreadFocus(threadID: threadID, entryIndex: item.entryIndex, event: item.event))
                // The thread is gone or unreachable: the text is still readable.
                if !opened { session.openedAlert = item }
            }
        } label: { FeedRow(item: item, opening: opening) }
        .buttonStyle(.plain)
        .disabled(opening)
        .listRowBackground(ZLTheme.background)
    }
}

/// "Уведомления" in Summary: collapsed to the newest one.
struct NotificationSummarySection: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @AppStorage("zedlink.summary.notificationsExpanded") private var expanded = false

    var body: some View {
        let items: [FeedItem] = extras.feed
        if !items.isEmpty {
            Section {
                ForEach(items.prefix(expanded ? 6 : 1)) { FeedButton(item: $0) }
                if expanded {
                    NavigationLink(value: SummaryRoute.notifications) {
                        Label("Все уведомления", systemImage: "bell").font(.footnote)
                    }
                    .listRowBackground(ZLTheme.background)
                    .accessibilityIdentifier("summary-notifications-all")
                }
            } header: {
                CollapsibleHeader(title: "Уведомления", expanded: $expanded)
                    .accessibilityIdentifier("summary-notifications")
            }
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

/// Every notification of the last 30 days.
struct NotificationListView: View {
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager

    var body: some View {
        List {
            if extras.feed.isEmpty {
                Text("Уведомлений пока нет.").foregroundStyle(ZLTheme.muted)
            }
            ForEach(extras.feed) { FeedButton(item: $0) }
        }
        .listStyle(.plain).scrollContentBackground(.hidden).background(ZLTheme.background)
        .navigationTitle("Уведомления").navigationBarTitleDisplayMode(.inline)
        .refreshable { await extras.refreshFeed(profiles: profiles.profiles, preferring: session.profile) }
        .task { await extras.refreshFeed(profiles: profiles.profiles, preferring: session.profile) }
    }
}

/// The full text of a notification that leads to no thread.
struct NotificationTextSheet: View {
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var profiles: ProfileStore
    let item: FeedItem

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
    }
}
