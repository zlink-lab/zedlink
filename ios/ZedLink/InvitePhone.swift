import CoreImage.CIFilterBuiltins
import SwiftUI
import UIKit

/// The pairing link a QR code carries: `https://<endpoint>/#v=1&gateway=<id>&pair=<10 digits>`,
/// optionally with `name` (connection name) and `mesh` (second address) from a phone invite.
/// A link with only `gateway` (no code) loads the address for a manual code.
struct PairingLink: Equatable {
    var endpoint: String
    var gatewayID: String
    var code: String
    var name: String = ""
    var meshEndpoint: String = ""

    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")

    private static func encode(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: unreserved) ?? ""
    }

    /// An HTTPS gateway address with no credentials, query or fragment.
    static func isGatewayAddress(_ value: String) -> Bool {
        guard let parts = URLComponents(string: value) else { return false }
        return parts.scheme == "https" && parts.host?.isEmpty == false && parts.user == nil &&
            parts.password == nil && parts.query == nil && parts.fragment == nil
    }

    /// The link for `profile` with a one-time code; nil when the saved address is not a plain
    /// HTTPS address.
    static func invite(for profile: ConnectionProfile, code: String) -> String? {
        guard isGatewayAddress(profile.endpoint), var parts = URLComponents(string: profile.endpoint) else { return nil }
        if parts.path.isEmpty { parts.path = "/" }
        guard parts.path == "/" else { return nil }
        var fields: [String] = ["v=1", "gateway=\(encode(profile.gatewayID))", "pair=\(encode(code))"]
        let name: String = profile.name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !name.isEmpty { fields.append("name=\(encode(String(name.prefix(64))))") }
        if let mesh = profile.meshEndpoint?.trimmingCharacters(in: .whitespacesAndNewlines), !mesh.isEmpty,
           mesh != profile.endpoint, isGatewayAddress(mesh) {
            fields.append("mesh=\(encode(mesh))")
        }
        parts.percentEncodedFragment = fields.joined(separator: "&")
        return parts.string
    }

    /// Parses a desktop QR link or a phone invite; nil for anything else.
    static func parse(_ value: String) -> PairingLink? {
        guard let components = URLComponents(string: value.trimmingCharacters(in: .whitespacesAndNewlines)),
              components.scheme == "https", components.host?.isEmpty == false,
              components.user == nil, components.password == nil, components.query == nil,
              components.path.isEmpty || components.path == "/",
              let fragment = components.percentEncodedFragment,
              let query = URLComponents(string: "?\(fragment)")?.queryItems else { return nil }
        let names: [String] = query.map(\.name)
        guard Set(names).count == names.count else { return nil }
        func field(_ name: String) -> String? { query.first(where: { $0.name == name })?.value }
        let withCode: Bool = Set(names).isSuperset(of: ["v", "gateway", "pair"]) &&
            Set(names).isSubset(of: ["v", "gateway", "pair", "name", "mesh"])
        guard Set(names) == ["gateway"] || withCode,
              let gatewayID = field("gateway"), UUID(uuidString: gatewayID) != nil else { return nil }
        var code = ""
        if withCode {
            guard field("v") == "1", let pair = field("pair"), pair.count == 10,
                  pair.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
            code = pair
        }
        let mesh: String = field("mesh") ?? ""
        guard mesh.isEmpty || isGatewayAddress(mesh) else { return nil }
        var endpointParts = components
        endpointParts.fragment = nil
        guard let address = endpointParts.url?.absoluteString else { return nil }
        let name: String = String((field("name") ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(64))
        return PairingLink(endpoint: address, gatewayID: gatewayID, code: code, name: name, meshEndpoint: mesh)
    }
}


/// Several gateways and their addresses in one QR code:
/// `zedlink://invite?d=<base64url JSON>`, JSON `{"v":1,"g":[{"id":…,"code":…,"c":[{"n":…,"e":…,"m":…}]}]}`.
/// Each gateway has its own one-time code; the new phone pairs with each and saves every address.
struct InviteBundle: Equatable {
    struct Connection: Equatable {
        var name: String
        var endpoint: String
        var mesh: String = ""
    }
    struct Gateway: Equatable {
        var id: String
        var code: String
        var connections: [Connection]
    }
    var gateways: [Gateway]

    static let prefix = "zedlink://invite?d="
    static let maxGateways = 16
    static let maxConnections = 16

    func link() -> String? {
        let object: [String: Any] = ["v": 1, "g": gateways.map { gateway in
            ["id": gateway.id, "code": gateway.code, "c": gateway.connections.map { connection in
                var row: [String: Any] = ["n": connection.name, "e": connection.endpoint]
                if !connection.mesh.isEmpty { row["m"] = connection.mesh }
                return row
            }] as [String: Any]
        }]
        guard let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys, .withoutEscapingSlashes]) else { return nil }
        let encoded: String = data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .trimmingCharacters(in: CharacterSet(charactersIn: "="))
        return Self.prefix + encoded
    }

    static func parse(_ value: String) -> InviteBundle? {
        let text: String = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.count <= 8192, text.hasPrefix(prefix) else { return nil }
        var encoded: String = String(text.dropFirst(prefix.count))
            .replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        guard encoded.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "+" || $0 == "/") }) else { return nil }
        while encoded.count % 4 != 0 { encoded += "=" }
        guard let data = Data(base64Encoded: encoded),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              object["v"] as? Int == 1, let rows = object["g"] as? [[String: Any]],
              (1...maxGateways).contains(rows.count) else { return nil }
        var gateways: [Gateway] = []
        for row in rows {
            guard let id = (row["id"] as? String)?.lowercased(), UUID(uuidString: id) != nil,
                  !gateways.contains(where: { $0.id == id }),
                  let code = row["code"] as? String, code.count == 10, code.allSatisfy({ $0.isASCII && $0.isNumber }),
                  let items = row["c"] as? [[String: Any]], (1...maxConnections).contains(items.count) else { return nil }
            var connections: [Connection] = []
            for item in items {
                guard let endpoint = item["e"] as? String, PairingLink.isGatewayAddress(endpoint) else { return nil }
                let mesh: String = item["m"] as? String ?? ""
                guard mesh.isEmpty || PairingLink.isGatewayAddress(mesh) else { return nil }
                var name: String = String(((item["n"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(64))
                if name.isEmpty { name = "Desktop" }
                connections.append(Connection(name: name, endpoint: endpoint, mesh: mesh))
            }
            gateways.append(Gateway(id: id, code: code, connections: connections))
        }
        return InviteBundle(gateways: gateways)
    }

    /// The profiles the new phone saves for `gateway`.
    static func profiles(for gateway: Gateway) -> [ConnectionProfile] {
        gateway.connections.map { connection in
            ConnectionProfile(name: connection.name,
                              route: RouteKind.detect(endpoint: connection.endpoint) ?? .custom,
                              endpoint: connection.endpoint, gatewayID: gateway.id,
                              meshEndpoint: connection.mesh.isEmpty ? nil : connection.mesh)
        }
    }
}

/// One gateway's open invite on the inviting phone.
private struct GatewayInvite: Identifiable {
    var id: String { gatewayID }
    let gatewayID: String
    let title: String
    let client: ConnectionProfile
    let connections: [ConnectionProfile]
    var pairingID = ""
    var code = ""
    var status = ""
    var pairedName = ""
    var issue = ""
}

/// Shown on a paired phone: choose gateways and addresses, then show one QR code another phone
/// scans in "Add connection". The new phone pairs with one-time codes and gets its own device
/// credential on every chosen gateway; this phone stays paired.
struct InvitePhoneView: View {
    /// Pre-selected connection (from its details); nil selects every paired connection.
    var preselected: UUID? = nil
    @EnvironmentObject private var profiles: ProfileStore
    @Environment(\.dismiss) private var dismiss
    @State private var paired: Set<String> = []
    @State private var loaded = false
    @State private var selected: Set<UUID> = []
    @State private var invites: [GatewayInvite] = []
    @State private var link = ""
    @State private var expiresAt = Date()
    @State private var busy = false
    @State private var showingQR = false
    @State private var generation = 0

    private var groups: [(gatewayID: String, profiles: [ConnectionProfile])] {
        var order: [String] = []
        var rows: [String: [ConnectionProfile]] = [:]
        for profile in profiles.profiles where paired.contains(profile.gatewayID.lowercased()) {
            let key: String = profile.gatewayID.lowercased()
            if rows[key] == nil { order.append(key) }
            rows[key, default: []].append(profile)
        }
        return order.map { ($0, rows[$0] ?? []) }
    }

    var body: some View {
        NavigationStack {
            Group {
                if showingQR { qrPage } else { selectionPage }
            }
            .background(ZLTheme.background)
            .navigationTitle("Пригласить телефон").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Закрыть") { dismiss() } } }
            .task { await loadPaired() }
            .task(id: generation) { await watch() }
        }
    }

    private var selectionPage: some View {
        List {
            Section {
                Text("Отметьте подключения для нового телефона. Он получит свой доступ к каждому выбранному gateway, этот телефон останется подключённым.")
                    .font(.footnote).foregroundStyle(ZLTheme.muted)
            }
            if loaded && groups.isEmpty {
                Text("Нет спаренных подключений: приглашать нечем.").foregroundStyle(ZLTheme.warning)
            }
            ForEach(groups, id: \.gatewayID) { group in
                Section {
                    ForEach(group.profiles) { profile in
                        Button { toggle(profile.id) } label: {
                            HStack(spacing: 10) {
                                Image(systemName: selected.contains(profile.id) ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(selected.contains(profile.id) ? ZLTheme.healthy : ZLTheme.muted)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(profile.name).foregroundStyle(ZLTheme.ink)
                                    Text(profile.endpoint).font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                                        .lineLimit(1).truncationMode(.middle)
                                    if let mesh = profile.meshEndpoint, !mesh.isEmpty {
                                        Text("Mesh: " + mesh).font(.caption2.monospaced()).foregroundStyle(ZLTheme.muted)
                                            .lineLimit(1).truncationMode(.middle)
                                    }
                                }
                            }.contentShape(Rectangle())
                        }.buttonStyle(.plain)
                            .accessibilityIdentifier("invite-select-\(profile.id)")
                    }
                } header: {
                    HStack {
                        Text("Gateway " + String(group.gatewayID.prefix(8)))
                        Spacer()
                        let all: Bool = group.profiles.allSatisfy { selected.contains($0.id) }
                        Button(all ? "Снять все" : "Выбрать все") {
                            for profile in group.profiles {
                                if all { selected.remove(profile.id) } else { selected.insert(profile.id) }
                            }
                        }.font(.caption)
                    }
                }
            }
            Section {
                Button("Показать QR") { Task { await start() } }
                    .buttonStyle(ZLPrimaryButtonStyle())
                    .disabled(selected.isEmpty || busy)
                    .accessibilityIdentifier("invite-show-qr")
                if busy { ProgressView("Получаю коды у gateway…") }
            }
        }
        .scrollContentBackground(.hidden)
    }

    private var qrPage: some View {
        ScrollView {
            VStack(spacing: 16) {
                let waiting: Bool = invites.contains { $0.status == "waiting" }
                if waiting, !link.isEmpty, let image = Self.qrImage(link) {
                    Image(uiImage: image).interpolation(.none).resizable().scaledToFit()
                        .frame(maxWidth: 300).padding(12).background(Color.white)
                        .clipShape(RoundedRectangle(cornerRadius: 12))
                        .accessibilityLabel("QR-код приглашения").accessibilityIdentifier("invite-qr")
                    Text("На новом телефоне: ZLink → Добавить подключение → Сканировать QR.")
                        .font(.footnote).foregroundStyle(ZLTheme.ink).multilineTextAlignment(.center)
                    TimelineView(.periodic(from: .now, by: 1)) { context in
                        let left: Int = max(0, Int(expiresAt.timeIntervalSince(context.date)))
                        Text(left > 0 ? "Коды действуют ещё \(left / 60):\(String(format: "%02d", left % 60))" : "Коды истекли")
                            .font(.caption).foregroundStyle(left > 0 ? ZLTheme.muted : ZLTheme.warning)
                    }
                }
                VStack(alignment: .leading, spacing: 10) {
                    ForEach(invites) { invite in
                        VStack(alignment: .leading, spacing: 3) {
                            Text(invite.title).font(.subheadline.weight(.semibold)).foregroundStyle(ZLTheme.ink)
                            if !invite.pairedName.isEmpty {
                                Label("Подключён «\(invite.pairedName)»", systemImage: "checkmark.circle.fill")
                                    .font(.caption).foregroundStyle(ZLTheme.healthy)
                            } else if invite.status == "waiting" {
                                Text("Ждёт новый телефон · код \(Self.grouped(invite.code))")
                                    .font(.caption.monospaced()).foregroundStyle(ZLTheme.muted).textSelection(.enabled)
                            } else if invite.status == "closed" {
                                Text("Код больше не действует").font(.caption).foregroundStyle(ZLTheme.warning)
                            }
                            if !invite.issue.isEmpty {
                                Text(invite.issue).font(.caption).foregroundStyle(ZLTheme.warning)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                Text("Коды одноразовые. Пока они открыты, новый код с рабочей станции заменит код этого gateway.")
                    .font(.caption).foregroundStyle(ZLTheme.muted).multilineTextAlignment(.center)
                if invites.allSatisfy({ $0.status != "waiting" }) {
                    if invites.contains(where: { !$0.pairedName.isEmpty }) {
                        Button("Готово") { dismiss() }.buttonStyle(ZLPrimaryButtonStyle())
                    }
                    if invites.contains(where: { $0.pairedName.isEmpty }) {
                        Button("Новые коды") { Task { await start() } }
                            .disabled(busy).accessibilityIdentifier("invite-new-code")
                    }
                }
                Button("Изменить выбор") { showingQR = false; invites = []; link = ""; generation += 1 }.disabled(busy)
            }
            .padding(20).frame(maxWidth: .infinity)
        }
    }

    private func toggle(_ id: UUID) {
        if selected.contains(id) { selected.remove(id) } else { selected.insert(id) }
    }

    private func loadPaired() async {
        guard !loaded else { return }
        var result: Set<String> = []
        for profile in profiles.profiles where await CredentialVault.shared.read(profile) != nil {
            result.insert(profile.gatewayID.lowercased())
        }
        paired = result
        let candidates = profiles.profiles.filter { result.contains($0.gatewayID.lowercased()) }
        if let preselected, candidates.contains(where: { $0.id == preselected }) {
            selected = [preselected]
        } else {
            selected = Set(candidates.map(\.id))
        }
        loaded = true
    }

    private func start() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        // "Новые коды" keeps gateways the new phone already paired with.
        let kept: [GatewayInvite] = invites.filter { !$0.pairedName.isEmpty }
        var next: [GatewayInvite] = []
        for group in groups where !kept.contains(where: { $0.gatewayID == group.gatewayID }) {
            let chosen = group.profiles.filter { selected.contains($0.id) }
            guard let first = chosen.first else { continue }
            next.append(GatewayInvite(gatewayID: group.gatewayID, title: chosen.map(\.name).joined(separator: ", "),
                                      client: first, connections: chosen))
        }
        await withTaskGroup(of: (Int, GatewayInvite).self) { tasks in
            for (index, invite) in next.enumerated() {
                tasks.addTask {
                    var invite = invite
                    do {
                        guard let token = await CredentialVault.shared.read(invite.client) else {
                            throw GatewayFailure.native("Этот телефон не спарен с gateway.")
                        }
                        let result = try await GatewayClient(profile: invite.client, token: token).invitePhone()
                        invite.pairingID = result.pairingID; invite.code = result.code; invite.status = "waiting"
                    } catch { invite.issue = error.localizedDescription }
                    return (index, invite)
                }
            }
            for await (index, invite) in tasks { next[index] = invite }
        }
        invites = kept + next
        expiresAt = Date().addingTimeInterval(300)
        let ready = next.filter { $0.status == "waiting" }
        if ready.count == 1, ready[0].connections.count == 1 {
            link = PairingLink.invite(for: ready[0].connections[0], code: ready[0].code) ?? ""
        } else if !ready.isEmpty {
            let bundle = InviteBundle(gateways: ready.map { invite in
                InviteBundle.Gateway(id: invite.gatewayID, code: invite.code, connections: invite.connections.map {
                    InviteBundle.Connection(name: $0.name, endpoint: $0.endpoint, mesh: $0.meshEndpoint ?? "")
                })
            })
            link = bundle.link() ?? ""
        } else {
            link = ""
        }
        showingQR = true
        generation += 1
    }

    /// Polls every open invite until the new phone pairs or the codes close.
    private func watch() async {
        let round: Int = generation
        while !Task.isCancelled && generation == round && invites.contains(where: { $0.status == "waiting" }) {
            try? await Task.sleep(for: .seconds(2))
            guard !Task.isCancelled, generation == round else { return }
            for index in invites.indices where invites[index].status == "waiting" {
                let invite = invites[index]
                do {
                    guard let token = await CredentialVault.shared.read(invite.client) else { continue }
                    let result = try await GatewayClient(profile: invite.client, token: token).inviteStatus(invite.pairingID)
                    guard generation == round, invites.indices.contains(index) else { return }
                    invites[index].issue = ""
                    if result.status == "paired" { invites[index].pairedName = result.deviceName ?? "новый телефон" }
                    invites[index].status = result.status
                    if let left = result.expiresSeconds {
                        expiresAt = min(expiresAt, Date().addingTimeInterval(TimeInterval(left)))
                    }
                } catch {
                    guard generation == round, invites.indices.contains(index) else { return }
                    invites[index].issue = "Не удалось проверить статус: \(error.localizedDescription)"
                }
            }
        }
    }

    static func grouped(_ code: String) -> String {
        code.count == 10 ? "\(code.prefix(3)) \(code.dropFirst(3).prefix(3)) \(code.suffix(4))" : code
    }

    static func qrImage(_ value: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(value.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 10, y: 10)),
              let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: image)
    }
}

/// On the new phone after scanning a multi-connection invite: pairs with every gateway in it and
/// saves all its addresses. A gateway this phone is already paired with keeps its credential.
struct ImportInviteView: View {
    let bundle: InviteBundle
    var finished: () -> Void
    @EnvironmentObject private var profiles: ProfileStore
    @EnvironmentObject private var session: SessionManager
    @Environment(\.dismiss) private var dismiss
    @State private var deviceName = "iPhone"
    @State private var results: [String: String] = [:]
    @State private var succeeded: Set<String> = []
    @State private var busy = false
    @State private var done = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text("Телефон получит свой доступ к каждому gateway из приглашения. Сначала проверяются HTTPS и gateway ID.")
                        .font(.footnote).foregroundStyle(ZLTheme.muted)
                    TextField("Имя этого телефона", text: $deviceName).disabled(busy || done)
                }
                ForEach(bundle.gateways, id: \.id) { gateway in
                    Section("Gateway " + String(gateway.id.prefix(8))) {
                        ForEach(Array(gateway.connections.enumerated()), id: \.offset) { _, connection in
                            VStack(alignment: .leading, spacing: 2) {
                                Text(connection.name).foregroundStyle(ZLTheme.ink)
                                Text(connection.endpoint).font(.caption.monospaced()).foregroundStyle(ZLTheme.muted)
                                    .lineLimit(1).truncationMode(.middle)
                                if !connection.mesh.isEmpty {
                                    Text("Mesh: " + connection.mesh).font(.caption2.monospaced()).foregroundStyle(ZLTheme.muted)
                                        .lineLimit(1).truncationMode(.middle)
                                }
                            }
                        }
                        if let result = results[gateway.id] {
                            Label(result, systemImage: succeeded.contains(gateway.id) ? "checkmark.circle" : "exclamationmark.triangle")
                                .font(.caption).foregroundStyle(succeeded.contains(gateway.id) ? ZLTheme.healthy : ZLTheme.warning)
                        }
                    }
                }
                Section {
                    if done {
                        Button("Готово") { dismiss(); finished() }.buttonStyle(ZLPrimaryButtonStyle())
                    } else {
                        Button("Подключить") { Task { await importAll() } }
                            .buttonStyle(ZLPrimaryButtonStyle())
                            .disabled(busy || deviceName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                            .accessibilityIdentifier("import-invite")
                    }
                    if busy { ProgressView("Спариваю…") }
                }
            }
            .scrollContentBackground(.hidden).background(ZLTheme.background)
            .navigationTitle("Подключения из приглашения").navigationBarTitleDisplayMode(.inline)
            .interactiveDismissDisabled(busy)
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Закрыть") { dismiss() }.disabled(busy) } }
        }
    }

    private func importAll() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        let name: String = String(deviceName.trimmingCharacters(in: .whitespacesAndNewlines).prefix(64))
        var firstSaved: ConnectionProfile?
        for gateway in bundle.gateways where !succeeded.contains(gateway.id) {
            let candidates = InviteBundle.profiles(for: gateway)
            guard let first = candidates.first else { continue }
            do {
                if await CredentialVault.shared.read(first) != nil {
                    results[gateway.id] = "Уже спарено, адреса добавлены"
                } else {
                    let paired = try await GatewayClient(profile: first, token: nil).pair(code: gateway.code, deviceName: name)
                    try await CredentialVault.shared.write(paired.token, for: first)
                    results[gateway.id] = "Спарено"
                }
                for profile in candidates {
                    let saved = profiles.save(profile)
                    if firstSaved == nil { firstSaved = saved }
                }
                succeeded.insert(gateway.id)
            } catch {
                results[gateway.id] = error.localizedDescription
            }
        }
        if let firstSaved {
            profiles.markUsed(firstSaved)
            let session = session
            Task { @MainActor in await session.connect(firstSaved) }
        }
        done = succeeded.count == bundle.gateways.count
    }
}
