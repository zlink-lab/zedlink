import SwiftUI
import UIKit

/// Copies `text` and shows a check mark for a moment.
struct CopyButton: View {
    let text: String
    let label: String
    var title: String? = nil
    @State private var copies = 0
    @State private var copied = false

    var body: some View {
        Button {
            UIPasteboard.general.string = text
            copied = true
            copies += 1
        } label: {
            HStack(spacing: 4) {
                Image(systemName: copied ? "checkmark" : "doc.on.doc")
                    .foregroundStyle(copied ? ZLTheme.healthy : ZLTheme.muted)
                if let title { Text(title) }
            }
            .font(.caption).frame(minWidth: 44, minHeight: 44).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(copied ? "Copied" : label)
        .sensoryFeedback(.success, trigger: copies)
        // Restarted by every tap, so the mark stays for the full time after the last one.
        .task(id: copies) {
            guard copied else { return }
            do { try await Task.sleep(for: .milliseconds(1500)) } catch { return }
            copied = false
        }
    }
}

enum ForkedAnswer {
    static let fileName = "answer.md"
    /// The bridge's limit for the text of one message.
    static let maxDraftBytes = 3000
}

private struct ForkSourceThreadKey: EnvironmentKey {
    static let defaultValue: String? = nil
}

extension EnvironmentValues {
    /// The thread whose answers may start a new session; nil hides the button (subagent reader).
    var forkSourceThreadID: String? {
        get { self[ForkSourceThreadKey.self] }
        set { self[ForkSourceThreadKey.self] = newValue }
    }
}

/// Splits the task: a new session in the same workspace and with the same agent, with this answer
/// attached. Nothing is sent until the user writes the message.
struct ForkAnswerButton: View {
    @EnvironmentObject private var session: SessionManager
    @Environment(\.forkSourceThreadID) private var threadID
    let answer: String
    @State private var busy = false

    private var available: Bool {
        session.state == .live && !session.demoPreview && session.capabilities.contains("thread.create")
            && !session.creatingThread && session.workspaceProgress == nil
            && session.threads.contains { $0.id == threadID }
    }

    var body: some View {
        if let threadID {
            Button {
                busy = true
                dismissZedLinkKeyboard()
                Task {
                    defer { busy = false }
                    await session.createSiblingThread(of: threadID, forkedAnswer: answer)
                }
            } label: {
                HStack(spacing: 4) {
                    if busy { ProgressView().controlSize(.mini) }
                    else { Image(systemName: "arrow.triangle.branch") }
                    Text("В новый чат")
                }
                .font(.caption).foregroundStyle(ZLTheme.muted)
                .padding(.horizontal, 8).frame(minHeight: 44).contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(busy || !available)
            .accessibilityHint("Creates a new session with this answer attached")
        }
    }
}
