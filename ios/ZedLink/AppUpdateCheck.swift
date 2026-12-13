import SwiftUI
import UIKit

/// The number of the newest TestFlight build, as the iOS workflow publishes it.
///
/// TestFlight has no public API an app can ask. After Apple has finished processing a build, the
/// `distribute` job of .github/workflows/ios-testflight.yml writes `update.json` onto the `ios-latest`
/// GitHub release; the app compares `build` with its own `CFBundleVersion` (the workflow's run number).
struct AppBuildManifest: Equatable, Decodable {
    let build: Int
    let version: String?

    static func decode(_ data: Data) -> AppBuildManifest? { try? JSONDecoder().decode(AppBuildManifest.self, from: data) }

    /// A build is offered only when it is strictly newer; an unreadable own build number offers nothing.
    func isNewer(than installed: String?) -> Bool {
        guard let installed = installed.flatMap({ Int($0) }) else { return false }
        return build > installed
    }

    var title: String { version.map { "\($0) (\(build))" } ?? "\(build)" }
}

/// Asks for the manifest at start and when the reader asks, and remembers which build was put off.
@MainActor final class AppUpdateStore: ObservableObject {
    static let manifestURL = URL(string: "https://github.com/zlink-lab/zedlink/releases/download/ios-latest/update.json")!
    /// Opens the app in the TestFlight app; the number is the App Store Connect id of «ZLink Lab».
    static let testFlightURL = URL(string: "itms-beta://beta.itunes.apple.com/v1/app/6839080918")!
    private static let dismissedKey = "zlink.update.dismissedBuild"

    @Published private(set) var available: AppBuildManifest?
    @Published var prompt = false
    @Published private(set) var checking = false
    /// Shown in Settings after a manual check.
    @Published private(set) var message = ""

    private let defaults: UserDefaults
    private let installedBuild: String?
    private let fetch: (URL) async throws -> Data
    private var lastChecked: Date?
    static let interval: TimeInterval = 6 * 60 * 60

    init(defaults: UserDefaults = .standard,
         installedBuild: String? = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String,
         fetch: @escaping (URL) async throws -> Data = AppUpdateStore.download) {
        self.defaults = defaults
        self.installedBuild = installedBuild
        self.fetch = fetch
    }

    nonisolated static func download(_ url: URL) async throws -> Data {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let (data, response) = try await URLSession.shared.data(for: request)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
        return data
    }

    /// Start of the app: always; coming back to the foreground: when the last look is over six hours old.
    func checkIfDue(now: Date = Date()) async {
        if let lastChecked, now.timeIntervalSince(lastChecked) < Self.interval { return }
        await check()
    }

    /// `manual`: the reader asked, so a build put off earlier is offered again and the result is worded.
    func check(manual: Bool = false) async {
        guard !checking else { return }
        checking = true
        lastChecked = Date()
        if manual { message = "" }
        defer { checking = false }
        do {
            let data = try await fetch(Self.manifestURL)
            guard let manifest = AppBuildManifest.decode(data) else { throw URLError(.cannotParseResponse) }
            if manifest.isNewer(than: installedBuild) {
                available = manifest
                if manual { message = "Вышла сборка \(manifest.title)."; prompt = true }
                else if defaults.integer(forKey: Self.dismissedKey) != manifest.build { prompt = true }
            } else {
                available = nil
                if manual { message = "Установлена последняя сборка." }
            }
        } catch {
            if manual { message = "Не удалось проверить сборку: \(error.localizedDescription)" }
        }
    }

    /// «Позже»: no automatic prompt for this build again; Settings still offers it.
    func later() {
        prompt = false
        if let build = available?.build { defaults.set(build, forKey: Self.dismissedKey) }
    }

    func openTestFlight() {
        prompt = false
        UIApplication.shared.open(Self.testFlightURL)
    }
}
