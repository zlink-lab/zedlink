import QuickLook
import SwiftUI

/// A project file named in a message. `candidates` are tried in order.
struct LinkedFile: Identifiable, Equatable {
    let candidates: [String]
    var id: String { candidates.joined(separator: "\n") }
    var name: String { candidates.last.map { ($0 as NSString).lastPathComponent } ?? "File" }
}

enum FileLinks {
    static let scheme = "zlink-file"

    private static let extensions = "png|jpe?g|gif|webp|heic|svg|pdf|md|markdown|txt|log|json|ya?ml|toml|xml|csv|html|css|rs|swift|kts?|java|go|py|rb|php|sh|sql|tsx?|jsx?|cpp|hpp|c|h|lock|mp4|mov|mp3|wav|docx|xlsx|pptx|zip|apk|ipa|tar|t?gz|7z|dmg|m4a|webm|ini|conf|diff|patch|tsv|ipynb"
    /// A path or file name with a known extension that is not part of a longer word or web address.
    private static let expression = try? NSRegularExpression(
        pattern: "(?<![\\p{L}\\p{N}_./@+:~-])/?(?:[\\p{L}\\p{N}_.@+-]+/)*[\\p{L}\\p{N}_.@+-]*[\\p{L}\\p{N}_@+-]\\.(?:\(extensions))(?![\\p{L}\\p{N}_/-]|\\.[\\p{L}\\p{N}])")

    static func paths(in text: String) -> [(path: String, range: Range<String.Index>)] {
        guard let expression else { return [] }
        return expression.matches(in: text, range: NSRange(text.startIndex..., in: text)).compactMap { match in
            guard let range = Range(match.range, in: text) else { return nil }
            return (String(text[range]), range)
        }
    }

    /// Turns file paths in rendered text into links; existing links stay as they are.
    static func linked(_ text: AttributedString) -> AttributedString {
        var result = text
        let plain = String(text.characters)
        for (path, range) in paths(in: plain) {
            let start = result.characters.index(result.startIndex, offsetBy: plain.distance(from: plain.startIndex, to: range.lowerBound))
            let end = result.characters.index(start, offsetBy: plain[range].count)
            guard !result[start..<end].runs.contains(where: { $0.link != nil }),
                  let url = url(for: path) else { continue }
            result[start..<end].link = url
        }
        return result
    }

    static func url(for path: String) -> URL? {
        var allowed = CharacterSet.urlPathAllowed
        allowed.remove(charactersIn: ":")
        return path.addingPercentEncoding(withAllowedCharacters: allowed).flatMap { URL(string: scheme + ":" + $0) }
    }

    /// The file a tapped link points to, or nil for web and app links.
    static func path(from url: URL) -> String? {
        var value = url.absoluteString
        if url.scheme == scheme { value.removeFirst(scheme.count + 1) }
        // ChatGPT models name files they made as `sandbox:/mnt/data/a.pdf`.
        else if url.scheme == "file" || url.scheme == "sandbox" { value = url.path(percentEncoded: true) }
        // `main.rs:12` parses as a URL whose scheme is the file name.
        else if let other = url.scheme, !other.contains(".") { return nil }
        if let fragment = value.firstIndex(of: "#") { value = String(value[..<fragment]) }
        value = value.replacingOccurrences(of: ":[0-9]+(?:[-:][0-9]+)?$", with: "", options: .regularExpression)
        guard let decoded = value.removingPercentEncoding, !decoded.isEmpty else { return nil }
        if url.scheme == nil, !decoded.contains("/"), paths(in: decoded).isEmpty { return nil }
        return decoded.hasPrefix("./") ? String(decoded.dropFirst(2)) : decoded
    }

    /// "…/media/a.png, and next to it b.png": a relative name may belong to the folder of an
    /// absolute path in the same message.
    static func file(_ path: String, in message: String) -> LinkedFile {
        guard !path.hasPrefix("/"), !path.hasPrefix("~/"),
              let neighbour = paths(in: message).first(where: { $0.path.hasPrefix("/") })?.path else {
            return LinkedFile(candidates: [path])
        }
        let sibling = ((neighbour as NSString).deletingLastPathComponent as NSString).appendingPathComponent(path)
        return LinkedFile(candidates: path.contains("/") ? [path, sibling] : [sibling, path])
    }

    /// Files shown as pictures or documents rather than as source text.
    static func isDocument(_ path: String) -> Bool {
        ["png", "jpg", "jpeg", "gif", "webp", "heic", "pdf", "mp4", "mov", "mp3", "wav", "docx", "xlsx", "pptx", "zip"]
            .contains((path as NSString).pathExtension.lowercased())
    }

    static func failureText(_ error: Error) -> String {
        guard case GatewayFailure.native(let code) = error else { return error.localizedDescription }
        switch code {
        case "FILE_UNAVAILABLE": return "Файла нет на компьютере с проектом, либо у Zed нет прав на его чтение."
        case "FILE_TOO_LARGE": return "Файл больше 25 МБ."
        case "UNSUPPORTED_FILE", "UNSUPPORTED_CAPABILITY", "INVALID_REQUEST":
            return "Zed не отдал этот файл (\(code)). Проверьте, что на компьютере обновлена сборка ZLink и открыт доступ к файлам проекта."
        case "PROJECT_NOT_OPEN": return "Проект не открыт в Zed."
        default: return error.localizedDescription
        }
    }
}

struct LinkedFileSheet: View {
    let file: LinkedFile
    @EnvironmentObject private var session: SessionManager
    @Environment(\.dismiss) private var dismiss
    @State private var loaded: (url: URL, path: String, text: String?)?
    @State private var failure: String?

    var body: some View {
        NavigationStack {
            Group {
                if let loaded {
                    if let text = loaded.text {
                        CodeReviewView(content: text, title: loaded.path, truncated: false, initialLine: nil)
                    } else {
                        QuickLookView(url: loaded.url).ignoresSafeArea(edges: .bottom)
                    }
                } else if let failure {
                    ContentUnavailableView("Файл не открылся", systemImage: "doc.questionmark",
                                           description: Text(failure + "\n\n" + (file.candidates.last ?? "")))
                } else {
                    ProgressView("Загружаю файл…")
                }
            }
            .navigationTitle(file.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Готово") { dismiss() } }
                if let loaded {
                    ToolbarItem(placement: .primaryAction) { ShareLink(item: loaded.url) }
                }
            }
        }
        .task { await load() }
        .onDisappear {
            if let folder = loaded?.url.deletingLastPathComponent() { try? FileManager.default.removeItem(at: folder) }
        }
    }

    private func load() async {
        guard loaded == nil else { return }
        failure = nil
        for (index, path) in file.candidates.enumerated() {
            do {
                let data = try await session.fetchProjectFile(path)
                let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let url = folder.appendingPathComponent((path as NSString).lastPathComponent)
                try data.write(to: url, options: [.atomic, .completeFileProtection])
                let text = FileLinks.isDocument(path) || data.contains(0) ? nil : String(data: data, encoding: .utf8)
                loaded = (url, path, text)
                return
            } catch is CancellationError {
                return
            } catch {
                // The next candidate is another reading of the same name.
                if index == file.candidates.count - 1 { failure = FileLinks.failureText(error) }
            }
        }
    }
}

private struct QuickLookView: UIViewControllerRepresentable {
    let url: URL

    final class Coordinator: NSObject, QLPreviewControllerDataSource {
        var url: URL
        init(url: URL) { self.url = url }
        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }
        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> QLPreviewItem { url as NSURL }
    }

    func makeCoordinator() -> Coordinator { Coordinator(url: url) }

    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        controller.dataSource = context.coordinator
        return controller
    }

    func updateUIViewController(_ controller: QLPreviewController, context: Context) {
        guard context.coordinator.url != url else { return }
        context.coordinator.url = url
        controller.reloadData()
    }
}
