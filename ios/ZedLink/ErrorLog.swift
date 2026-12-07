import Foundation
import SwiftUI
import UIKit

/// One failure the app saw: a gateway request that failed (`source` = `rpc thread.settings`) or a
/// notice shown on screen (`source` = `экран`). Repeats of the same failure fold into `count`.
/// Never holds credentials: only method names, codes, messages, hosts and thread ids.
struct ErrorEntry: Codable, Equatable, Identifiable {
    var at: Date
    var source: String
    var code: String?
    var message: String
    var detail: String = ""
    var count: Int = 1
    var firstAt: Date

    var id: String { "\(firstAt.timeIntervalSince1970):\(source):\(code ?? ""):\(message.hashValue)" }

    init(at: Date, source: String, code: String? = nil, message: String, detail: String = "", count: Int = 1, firstAt: Date? = nil) {
        self.at = at; self.source = source; self.code = code; self.message = message
        self.detail = detail; self.count = count; self.firstAt = firstAt ?? at
    }
}

/// The journal itself, without UI: newest last, bounded, repeats folded. Thread-safe.
final class ErrorJournal: @unchecked Sendable {
    private let lock = NSLock()
    private var items: [ErrorEntry] = []
    let limit: Int
    let foldWindow: TimeInterval

    init(limit: Int = 300, foldWindow: TimeInterval = 600) { self.limit = limit; self.foldWindow = foldWindow }

    var entries: [ErrorEntry] { lock.lock(); defer { lock.unlock() }; return items }

    func replace(_ entries: [ErrorEntry]) { lock.lock(); items = Array(entries.suffix(limit)); lock.unlock() }

    func clear() { lock.lock(); items.removeAll(); lock.unlock() }

    /// Adds an entry, or bumps a recent one with the same source, code, message and detail. False when nothing changed.
    @discardableResult func add(_ entry: ErrorEntry) -> Bool {
        var clean = entry
        clean.message = String(entry.message.trimmingCharacters(in: .whitespacesAndNewlines).prefix(4000))
        clean.detail = String(entry.detail.trimmingCharacters(in: .whitespacesAndNewlines).prefix(4000))
        if clean.message.isEmpty && (clean.code ?? "").isEmpty { return false }
        lock.lock(); defer { lock.unlock() }
        let start = max(0, items.count - 30)
        for index in stride(from: items.count - 1, through: start, by: -1) {
            let old = items[index]
            if clean.at.timeIntervalSince(old.at) > foldWindow { break }
            if old.source == clean.source && old.code == clean.code && old.message == clean.message && old.detail == clean.detail {
                var bumped = old
                bumped.at = clean.at; bumped.count += 1
                items.remove(at: index); items.append(bumped)
                return true
            }
        }
        items.append(clean)
        if items.count > limit { items.removeFirst(items.count - limit) }
        return true
    }

    /// A notice on screen repeats the message of a request that just failed; that one already has the details.
    func hasRecentMessage(_ message: String, now: Date, within: TimeInterval = 5) -> Bool {
        let trimmed = message.trimmingCharacters(in: .whitespacesAndNewlines)
        lock.lock(); defer { lock.unlock() }
        for entry in items.reversed() {
            if now.timeIntervalSince(entry.at) > within { break }
            if entry.message == trimmed { return true }
        }
        return false
    }

    private static let timeFormat: DateFormatter = {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyy-MM-dd HH:mm:ss"
        return format
    }()

    /// Plain text for the clipboard: what to paste into a chat or an issue.
    static func text(_ entry: ErrorEntry) -> String {
        var text = "\(timeFormat.string(from: entry.at))  \(entry.source)"
        if entry.count > 1 { text += "  ×\(entry.count) с \(timeFormat.string(from: entry.firstAt))" }
        text += "\n"
        if let code = entry.code, !code.isEmpty { text += "code: \(code)\n" }
        text += entry.message.isEmpty ? "(без текста)" : entry.message
        if !entry.detail.isEmpty { text += "\n" + entry.detail }
        return text
    }

    static func report(_ entries: [ErrorEntry], header: String) -> String {
        var text = header.trimmingCharacters(in: .whitespacesAndNewlines) + "\nОшибок: \(entries.count)\n\n"
        text += entries.reversed().map(Self.text).joined(separator: "\n\n")
        return text.trimmingCharacters(in: .whitespacesAndNewlines) + "\n"
    }
}

/// The app-wide error journal, kept across launches. Requests and screens record into it from any thread.
final class ErrorLog: ObservableObject, @unchecked Sendable {
    static let shared = ErrorLog()
    private static let storageKey = "zedlink.errorLog.v1"
    private let journal = ErrorJournal()

    /// Bumps on every change so SwiftUI redraws the journal screen and the counters.
    @Published private(set) var revision = 0
    /// The journal sheet is open (presented over the whole app, so an open thread stays open).
    @Published var showing = false

    private init() {
        if let data = UserDefaults.standard.data(forKey: Self.storageKey),
           let stored = try? JSONDecoder().decode([ErrorEntry].self, from: data) {
            journal.replace(stored)
        }
    }

    var entries: [ErrorEntry] { journal.entries }

    func clear() { journal.clear(); changed() }

    func record(_ source: String, message: String, code: String? = nil, detail: String = "") {
        if journal.add(ErrorEntry(at: Date(), source: source, code: code, message: message, detail: detail)) { changed() }
    }

    /// A gateway call failed. Cancelled calls are not failures.
    func recordFailure(_ source: String, _ error: Error, detail: String = "") {
        if error is CancellationError { return }
        if let url = error as? URLError, url.code == .cancelled { return }
        var code: String?
        if let failure = error as? GatewayFailure {
            switch failure {
            case .native(let value) where value.allSatisfy({ $0.isUppercase || $0 == "_" }): code = value
            case .status(let status): code = "HTTP \(status)"
            case .turnsRunning: code = "TURNS_RUNNING"
            default: break
            }
        } else if let url = error as? URLError {
            code = "URLError \(url.code.rawValue)"
        }
        let kind = String(describing: type(of: error))
        record(source, message: error.localizedDescription, code: code,
               detail: [detail, kind].filter { !$0.isEmpty }.joined(separator: "\n"))
    }

    /// A notice the user saw; skipped when it repeats a request failure recorded a moment ago.
    func recordNotice(_ source: String, _ message: String) {
        guard !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !journal.hasRecentMessage(message, now: Date()) else { return }
        record(source, message: message)
    }

    func report() -> String {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "—"
        let build = info?["CFBundleVersion"] as? String ?? "—"
        let device = UIDevice.current
        return ErrorJournal.report(entries, header: "ZLink iOS \(version) (\(build)) · \(device.systemName) \(device.systemVersion) · \(device.model)")
    }

    private func changed() {
        let entries = journal.entries
        DispatchQueue.main.async {
            if let data = try? JSONEncoder().encode(entries) { UserDefaults.standard.set(data, forKey: Self.storageKey) }
            self.revision += 1
        }
    }
}

/// «Ошибки»: every failure the app saw, newest first; tap one to copy it, or copy them all.
struct ErrorLogView: View {
    @ObservedObject private var log = ErrorLog.shared
    @Environment(\.dismiss) private var dismiss
    var closable = true
    @State private var copied = ""
    @State private var confirmingClear = false

    var body: some View {
        let _ = log.revision
        let entries = Array(log.entries.reversed())
        List {
            Section {
                Text(copied.isEmpty ? "Нажмите на ошибку, чтобы скопировать её." : copied)
                    .font(.footnote).foregroundStyle(copied.isEmpty ? ZLTheme.muted : ZLTheme.ink)
            }
            if entries.isEmpty {
                Text("Ошибок нет.").foregroundStyle(ZLTheme.muted)
            }
            ForEach(entries) { entry in
                Button {
                    UIPasteboard.general.string = ErrorJournal.text(entry)
                    flash("Ошибка скопирована")
                } label: {
                    VStack(alignment: .leading, spacing: 3) {
                        HStack {
                            Text("\(entry.at.formatted(date: .abbreviated, time: .standard)) · \(entry.source)")
                            Spacer()
                            if entry.count > 1 { Text("×\(entry.count)") }
                        }.font(.caption2.monospaced()).foregroundStyle(ZLTheme.muted)
                        if let code = entry.code {
                            Text(code).font(.caption.monospaced().weight(.semibold)).foregroundStyle(ZLTheme.warning)
                        }
                        Text(entry.message).font(.footnote).foregroundStyle(ZLTheme.ink)
                        if !entry.detail.isEmpty {
                            Text(entry.detail).font(.caption2.monospaced()).foregroundStyle(ZLTheme.muted)
                        }
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
                .contextMenu {
                    Button { UIPasteboard.general.string = ErrorJournal.text(entry); flash("Ошибка скопирована") } label: {
                        Label("Копировать", systemImage: "doc.on.doc")
                    }
                    Button { UIPasteboard.general.string = entry.message; flash("Текст скопирован") } label: {
                        Label("Копировать только текст", systemImage: "text.quote")
                    }
                }
            }
        }
        .navigationTitle("Ошибки").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if closable {
                ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } }
            }
            ToolbarItemGroup(placement: .primaryAction) {
                Button { confirmingClear = true } label: { Image(systemName: "trash") }
                    .disabled(entries.isEmpty)
                    .accessibilityLabel("Очистить журнал ошибок")
                Button("Копировать всё") { UIPasteboard.general.string = log.report(); flash("Скопировано: \(entries.count)") }
                    .disabled(entries.isEmpty)
                    .accessibilityIdentifier("error-log-copy-all")
            }
        }
        .confirmationDialog("Очистить журнал ошибок?", isPresented: $confirmingClear, titleVisibility: .visible) {
            Button("Очистить", role: .destructive) { log.clear() }
        }
        .accessibilityIdentifier("error-log")
    }

    private func flash(_ text: String) {
        copied = text
        Task { @MainActor in
            try? await Task.sleep(for: .seconds(2))
            if copied == text { copied = "" }
        }
    }
}

/// Presents `ErrorLogView` as a sheet over the whole app when `ErrorLog.shared.showing` is set.
struct ErrorLogPresenter: ViewModifier {
    @ObservedObject private var log = ErrorLog.shared
    func body(content: Content) -> some View {
        content.sheet(isPresented: $log.showing) {
            NavigationStack { ErrorLogView() }
        }
    }
}
