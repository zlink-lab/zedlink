import SwiftUI
import UIKit

struct SettingsView: View {
    @EnvironmentObject private var session: SessionManager
    @Binding var connectionDraft: ConnectionDraft
    /// Set by "Manage connections" anywhere in the app; opens Connections inside Settings.
    @Binding var showingConnections: Bool
    @ObservedObject private var notifications = ApprovalNotifications.shared
    @ObservedObject private var errorLog = ErrorLog.shared
    @AppStorage("zedlink.appearance") private var appearance = "dark"
    @AppStorage(DictationLanguage.storageKey) private var dictationLanguage = "system"
    @AppStorage(Telemetry.enabledKey) private var diagnostics = true

    var body: some View {
        NavigationStack {
            List {
                Section("This device") {
                    Picker("Appearance", selection: $appearance) {
                        Text("System").tag("system")
                        Text("Dark").tag("dark")
                        Text("Light").tag("light")
                    }.accessibilityIdentifier("settings-appearance")
                    Picker("Dictation language", selection: $dictationLanguage) {
                        ForEach(DictationLanguage.options) { option in
                            Text(option.label).tag(option.id)
                        }
                    }.accessibilityIdentifier("settings-dictation-language")
                    NavigationLink { NotificationSettingsView() } label: {
                        SettingsSummary(title: "Notifications", value: notifications.status)
                    }
                    Toggle(isOn: $diagnostics) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Диагностика")
                            Text("Ошибки, сбои и журнал запросов уходят разработчику, без токенов и кодов.")
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .accessibilityIdentifier("settings-diagnostics")
                    .onChange(of: diagnostics) { _, enabled in Telemetry.setEnabled(enabled) }
                }
                Section("Connection & access") {
                    Button { showingConnections = true } label: {
                        SettingsSummary(title: session.profile?.name ?? "Choose a connection", value: "Connections · pair, switch and check")
                    }.accessibilityIdentifier("settings-connections")
                    ConnectionStatusView(state: session.state)
                    if session.showsZedControl { ZedSettingsRow() }
                    NavigationLink { AutopilotSettingsView() } label: {
                        SettingsSummary(title: "Автопилот", value: "Автопродолжение, лимиты, прогрев")
                    }.accessibilityIdentifier("settings-autopilot")
                    NavigationLink("Diagnostics") { ConnectionDiagnosticsView() }
                    NavigationLink("Resume timing") { ResumeTimingView() }
                }
                VersionsSection()
                Section {
                    NavigationLink { ErrorLogView(closable: false) } label: {
                        LabeledContent("Ошибки", value: errorLog.entries.isEmpty ? "нет" : "\(errorLog.entries.count)")
                    }.accessibilityIdentifier("settings-error-log")
                    NavigationLink("Help & about") { SettingsHelpView() }
                }
            }.settingsList().navigationTitle("Settings").navigationBarTitleDisplayMode(.inline)
                .navigationDestination(isPresented: $showingConnections) {
                    ConnectionsView(draft: $connectionDraft, embedded: true)
                }
                .task { await notifications.refreshStatus() }
                .task(id: session.profile?.gatewayID ?? "") { _ = await session.refreshZedStatus() }
        }
    }
}

/// Zed's own state on the gateway host (`zed.status`) and its start/restart control.
private struct ZedSettingsRow: View {
    @EnvironmentObject private var session: SessionManager

    private var color: Color {
        switch session.zedHealth {
        case .running: ZLTheme.healthy
        case .hung, .down: ZLTheme.danger
        case .starting, .restarting, .unknown: ZLTheme.warning
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Text("Zed").foregroundStyle(ZLTheme.ink)
                Spacer(minLength: 8)
                if session.zedHealth == .starting || session.zedHealth == .restarting {
                    ProgressView().controlSize(.small)
                }
                Text(session.zedHealth.label).font(.caption.monospaced().weight(.medium)).foregroundStyle(color)
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("settings-zed-status")
            if !session.zedIssue.isEmpty {
                Text(session.zedIssue).font(.caption).foregroundStyle(ZLTheme.danger)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if session.canControlZed {
                ZedControlButton()
            } else if session.zedStatus != nil {
                Text("Запуск и перезапуск не настроены на gateway.").font(.caption).foregroundStyle(ZLTheme.muted)
            }
        }.padding(.vertical, 4)
    }
}

/// Versions of the app, the gateway and Zed, with one button that checks for updates and says
/// next to each version where it stands.
private struct VersionsSection: View {
    @EnvironmentObject private var session: SessionManager
    @EnvironmentObject private var extras: GatewayExtrasStore
    @EnvironmentObject private var updates: AppUpdateStore
    @State private var build: String?
    @State private var gatewayStatus = ""
    @State private var updateAvailable = false
    @State private var zedStatus = ""
    @State private var busy = false

    var body: some View {
        Section("Версии и обновления") {
            VStack(alignment: .leading, spacing: 4) {
                LabeledContent("Приложение", value: appVersion)
                if let available = updates.available {
                    Text("Вышла сборка \(available.title).").font(.caption).foregroundStyle(ZLTheme.warning)
                        .accessibilityIdentifier("settings-app-update")
                    Button("Открыть TestFlight") { updates.openTestFlight() }.font(.caption).buttonStyle(.bordered)
                } else if !updates.message.isEmpty {
                    Text(updates.message).font(.caption).foregroundStyle(ZLTheme.muted)
                } else {
                    Text("Новые сборки приходят через TestFlight.").font(.caption).foregroundStyle(ZLTheme.muted)
                }
            }
            VStack(alignment: .leading, spacing: 4) {
                LabeledContent("Gateway", value: build.map(Self.short) ?? "—")
                if !gatewayStatus.isEmpty {
                    Text(gatewayStatus).font(.caption)
                        .foregroundStyle(updateAvailable ? ZLTheme.warning : ZLTheme.muted)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityIdentifier("settings-gateway-update")
                }
                if updateAvailable {
                    Button("Обновить gateway") { Task { await install() } }
                        .font(.caption).buttonStyle(.bordered).disabled(busy)
                }
            }
            VStack(alignment: .leading, spacing: 4) {
                Text("Zed").foregroundStyle(ZLTheme.ink)
                if let update = session.zedStatus?.update { ZedUpdateRow(update: update) }
                else { Text("Gateway не сообщает версию Zed.").font(.caption).foregroundStyle(ZLTheme.muted) }
                if !zedStatus.isEmpty {
                    Text(zedStatus).font(.caption).foregroundStyle(ZLTheme.muted)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            Button { Task { await updates.check(manual: true); await check() } } label: {
                HStack {
                    Text("Проверить обновления")
                    Spacer()
                    if busy || updates.checking { ProgressView().controlSize(.small) }
                }
            }
            .disabled(busy || updates.checking || session.demoPreview)
            .accessibilityIdentifier("settings-check-updates")
        }
        .task(id: session.profile?.gatewayID ?? "") {
            build = nil; gatewayStatus = ""; zedStatus = ""; updateAvailable = false
            guard let profile = session.profile, !session.demoPreview else { return }
            build = try? await extras.gatewayBuild(profile: profile)
        }
    }

    private var appVersion: String {
        let info = Bundle.main.infoDictionary
        let version = info?["CFBundleShortVersionString"] as? String ?? "—"
        let number = info?["CFBundleVersion"] as? String ?? "—"
        return "\(version) (\(number))"
    }

    /// `gateway-v8+0123abcd` → `v8`.
    private static func short(_ build: String) -> String {
        let tag = build.split(separator: "+").first.map(String.init) ?? build
        return tag.hasPrefix("gateway-") ? String(tag.dropFirst(8)) : tag
    }

    /// True while the selected connection is still the one the request was made for.
    private func isCurrent(_ profile: ConnectionProfile) -> Bool {
        session.profile?.gatewayID == profile.gatewayID
    }

    private func check() async {
        guard let profile = session.profile, !busy else { return }
        busy = true; updateAvailable = false; zedStatus = ""
        gatewayStatus = "Проверяю…"
        defer { busy = false }
        do {
            let running: String? = try await extras.gatewayBuild(profile: profile)
            guard isCurrent(profile) else { return }
            build = running
            let result = try await extras.gatewayUpdate(profile: profile, action: "check")
            guard isCurrent(profile) else { return }
            let latest: String = (result["latest"] as? String).map(Self.short) ?? "?"
            switch result["state"] as? String {
            case "current": gatewayStatus = "Установлена последняя версия."
            case "available":
                gatewayStatus = "Доступна \(latest)."
                updateAvailable = true
            case "failed_earlier": gatewayStatus = "\(latest) не запустилась при прошлой установке, оставлена текущая."
            default: gatewayStatus = "Gateway ответил непонятно."
            }
            if result["zed_checked"] as? Bool == true {
                zedStatus = "Ищу новый Zed на компьютере…"
                try? await Task.sleep(for: .seconds(15))
                _ = await session.refreshZedStatus()
                guard isCurrent(profile) else { return }
                zedStatus = session.zedStatus?.update?.pendingTag == nil
                    ? "Новой версии пока не видно. Если она есть, то появится здесь после загрузки." : ""
            } else {
                zedStatus = "Автообновление Zed на компьютере не настроено."
            }
        } catch {
            guard isCurrent(profile) else { return }
            gatewayStatus = Self.failureText(error)
        }
    }

    private func install() async {
        guard let profile = session.profile, !busy else { return }
        busy = true
        defer { busy = false }
        let previous: String? = build
        do {
            _ = try await extras.gatewayUpdate(profile: profile, action: "install")
        } catch {
            if isCurrent(profile) { gatewayStatus = Self.failureText(error) }
            return
        }
        updateAvailable = false
        gatewayStatus = "Устанавливаю, gateway перезапустится…"
        for _ in 0..<20 {
            do { try await Task.sleep(for: .seconds(3)) } catch { return }
            // Unreachable while it restarts.
            let now: String? = try? await extras.gatewayBuild(profile: profile)
            guard isCurrent(profile) else { return }
            if let now, now != previous {
                build = now
                gatewayStatus = "Обновлён до \(Self.short(now))."
                return
            }
        }
        gatewayStatus = "Версия пока не изменилась. Проверьте ещё раз позже или посмотрите журнал на компьютере."
    }

    private static func failureText(_ error: Error) -> String {
        if GatewayFailure.isUnsupported(error) {
            return "Этот gateway ещё не умеет проверять обновления. Один раз обновите его на компьютере."
        }
        if case GatewayFailure.native(let code) = error {
            switch code {
            case "UPDATER_MISSING": return "Gateway установлен вручную: обновление из приложения недоступно."
            case "UPDATE_UNIT_MISSING": return "На компьютере не настроена служба обновления gateway."
            case "UPDATE_CHECK_FAILED": return "Не удалось получить список версий с GitHub."
            default: break
            }
        }
        return error.localizedDescription
    }
}

/// Installed and staged patched Zed release; the update itself runs on the gateway.
private struct ZedUpdateRow: View {
    @EnvironmentObject private var session: SessionManager
    let update: ZedUpdateStatus

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let installed = update.installedTag {
                Text("Версия: \(ZedUpdateStatus.short(installed))").font(.caption).foregroundStyle(ZLTheme.muted)
            }
            if let pending = update.pendingTag {
                Text("Обновление \(ZedUpdateStatus.short(pending)): \(update.waitingText)")
                    .font(.caption).foregroundStyle(ZLTheme.warning)
                    .fixedSize(horizontal: false, vertical: true)
                if !update.applying {
                    Button("Обновить без ожидания паузы") { Task { await session.updateZedNow() } }
                        .font(.caption)
                        .accessibilityHint("Установит обновление, как только все треды остановятся, без трёхминутной паузы.")
                }
            } else if let result = update.lastResultText {
                Text(result).font(.caption).foregroundStyle(ZLTheme.muted)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .accessibilityIdentifier("settings-zed-update")
    }
}

private struct ResumeTimingView: View {
    private var runs: [[String: Int]] { ResumeTrace.recent }
    private var liveTimes: [Int] { runs.compactMap { $0["Live ready"] }.sorted() }
    private func milliseconds(_ run: [String: Int], _ stage: String) -> String {
        run[stage].map { String($0) } ?? "—"
    }

    var body: some View {
        List {
            Section("Recent foreground resumes") {
                Text("Timing is stored only on this iPhone. It contains no conversation text, gateway address, or device identifier.")
                    .font(.footnote).foregroundStyle(ZLTheme.muted)
                if liveTimes.isEmpty {
                    Text("Open a saved conversation, leave ZedLink, then return to collect timings.")
                } else {
                    LabeledContent("Median to live", value: "\(liveTimes[liveTimes.count / 2]) ms")
                    LabeledContent("Slowest to live", value: "\(liveTimes.last ?? 0) ms")
                }
            }
            Section("Last \(runs.count) attempts") {
                ForEach(Array(runs.enumerated()), id: \.offset) { index, run in
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Attempt \(index + 1)").font(.caption.monospaced())
                        Text("Saved view \(milliseconds(run, "Conversation visible")) ms · snapshot \(milliseconds(run, "Native snapshot ready")) ms · live \(milliseconds(run, "Live ready")) ms")
                            .font(.footnote).foregroundStyle(ZLTheme.muted)
                    }
                }
            }
        }.settingsList().navigationTitle("Resume timing")
    }
}

private struct SettingsSummary: View {
    let title: String
    let value: String
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).foregroundStyle(ZLTheme.ink)
            Text(value).font(.caption).foregroundStyle(ZLTheme.muted).fixedSize(horizontal: false, vertical: true)
        }.padding(.vertical, 4)
    }
}

private extension View {
    func settingsList() -> some View {
        self.listStyle(.plain).scrollContentBackground(.hidden).background(ZLTheme.background)
    }
}

private struct NotificationSettingsView: View {
    @EnvironmentObject private var session: SessionManager
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @ObservedObject private var notifications = ApprovalNotifications.shared
    @State private var busy = false
    @State private var result = ""

    var body: some View {
        List {
            Section("Local Agent alerts") {
                Text(notifications.status).foregroundStyle(ZLTheme.muted)
                Text("Shows approvals, input requests, completed or cancelled turns, request failures, and context compaction while this app is receiving native Zed updates.")
                    .font(.footnote).foregroundStyle(ZLTheme.muted)
                if notifications.blocked {
                    Button("Open iPhone notification settings", action: openSystemSettings)
                } else if !notifications.enabled {
                    Button("Enable alerts") {
                        run {
                            let allowed = try await notifications.enable()
                            if allowed { await session.syncAPNs() }
                            result = allowed ? "Alerts enabled." : "Permission was not granted."
                        }
                    }.disabled(busy)
                }
                if notifications.enabled {
                    if notifications.permitted {
                        Button("Send test notification") {
                            run { try await notifications.sendTest(); result = "Test scheduled in three seconds. Check Notification Center if Focus hides the banner." }
                        }.disabled(busy)
                    }
                    Button("Disable alerts") {
                        notifications.disable(); result = ""
                        Task { await session.syncAPNs() }
                    }.disabled(busy)
                }
                if !notifications.blocked { Button("System notification settings", action: openSystemSettings) }
                if !result.isEmpty { Text(result).font(.caption) }
                if !notifications.lastError.isEmpty { Text(notifications.lastError).font(.caption).foregroundStyle(ZLTheme.danger) }
            }
            Section("Background delivery") {
                LabeledContent("Native push", value: notifications.nativePushStatus)
                if notifications.enabled && notifications.permitted {
                    Button("Retry native push registration") {
                        run { await session.syncAPNs() }
                    }.disabled(busy || session.state != .live)
                    if notifications.nativePushStatus.hasPrefix("Registered with gateway") {
                        Button("Send native push test") {
                            run {
                                try await session.testAPNs()
                                result = "APNs accepted the test; check iPhone Notification Center."
                            }
                        }.disabled(busy || session.state != .live)
                    }
                }
                LabeledContent("Apple Watch", value: notifications.permitted && notifications.enabled ? "System controlled" : "Enable alerts first")
                Text("Apple Watch can mirror these iPhone alerts. After starting the test below, lock the iPhone and keep the paired watch unlocked and on your wrist. Apple decides which one device receives the alert.")
                    .font(.footnote).foregroundStyle(ZLTheme.muted)
                if notifications.enabled && notifications.permitted {
                    Button("Test Apple Watch in 10 seconds") {
                        run {
                            try await notifications.sendAppleWatchTest()
                            result = "Watch test scheduled. Lock the iPhone now; check Watch app → Notifications if it stays on the phone."
                        }
                    }.disabled(busy).accessibilityIdentifier("test-apple-watch-notification")
                }
                Text("Local alerts need incoming app updates. Background completion, stop, approval, input, and failure alerts require a signed app, an APNs-enabled gateway, and a physical-device test. Browser push is a separate option.").font(.footnote).foregroundStyle(ZLTheme.muted)
                if let profile = session.profile, let url = URL(string: profile.endpoint), url.scheme == "https" {
                    Link("Set up browser push", destination: url)
                }
            }
        }.settingsList().navigationTitle("Notifications").navigationBarTitleDisplayMode(.inline)
            .task { await notifications.refreshStatus() }
            .onChange(of: scenePhase) { _, phase in if phase == .active { Task { await notifications.refreshStatus() } } }
    }
    private func openSystemSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
    }
    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        busy = true; result = ""
        Task {
            defer { busy = false }
            do { try await operation() } catch { result = error.localizedDescription }
        }
    }
}

private struct ConnectionDiagnosticsView: View {
    @EnvironmentObject private var session: SessionManager
    private var prefix: String { session.state == .live ? "" : "Last known · " }
    private func capability(_ id: String) -> String {
        if session.capabilities.isEmpty { return "Unknown" }
        return prefix + (session.capabilities.contains(id) ? "Available" : "Unavailable")
    }
    var body: some View {
        List {
            Section("Current connection") {
                ConnectionStatusView(state: session.state)
                if let profile = session.profile {
                    SettingsSummary(title: profile.name, value: profile.endpoint)
                    SettingsSummary(title: "Gateway identity", value: profile.gatewayID).textSelection(.enabled)
                    SettingsSummary(title: "Workspace", value: session.targets.first { $0.id == session.targetID }?.label ?? "Not selected")
                    Button("Reconnect") { Task { await session.refresh() } }.disabled(session.state == .connecting)
                } else { Text("Choose a connection to inspect access.") }
                if !session.issue.isEmpty { Text(session.issue).font(.caption).foregroundStyle(ZLTheme.danger) }
            }
            Section("Advertised access") {
                LabeledContent("Files", value: capability("project.files"))
                LabeledContent("Terminal viewing", value: capability("terminal.list"))
                LabeledContent("Terminal input", value: capability("terminal.input"))
                LabeledContent("Debugger", value: capability("debugger.snapshot"))
                LabeledContent("Clipboard read", value: capability("clipboard.read"))
                LabeledContent("Clipboard write", value: capability("clipboard.write"))
                Text("Change remote access permissions in desktop Zed.").font(.caption).foregroundStyle(ZLTheme.muted)
            }
        }.settingsList().navigationTitle("Diagnostics").navigationBarTitleDisplayMode(.inline)
    }
}

private struct SettingsHelpView: View {
    var body: some View {
        List {
            Section("App") {
                LabeledContent("Version", value: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "Unavailable")
                LabeledContent("Build", value: Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "Unavailable")
            }
            Section("Documentation") {
                Link("Setup & pairing", destination: URL(string: "https://github.com/tjnull/zedlink/blob/main/wiki/Running-and-Pairing.md")!)
                Link("Security & access", destination: URL(string: "https://github.com/tjnull/zedlink/blob/main/wiki/Security.md")!)
                Link("License", destination: URL(string: "https://github.com/tjnull/zedlink/blob/main/LICENSE")!)
            }
        }.settingsList().navigationTitle("Help & about").navigationBarTitleDisplayMode(.inline)
    }
}
