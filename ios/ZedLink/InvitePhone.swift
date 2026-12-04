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

/// Shown on a paired phone: a QR code another phone scans in "Add connection". The new phone
/// pairs with a one-time code and gets its own device credential; this phone stays paired.
struct InvitePhoneView: View {
    let profile: ConnectionProfile
    @Environment(\.dismiss) private var dismiss
    @State private var pairingID = ""
    @State private var code = ""
    @State private var link = ""
    @State private var expiresAt = Date()
    @State private var status = ""
    @State private var pairedName = ""
    @State private var issue = ""
    @State private var busy = false
    @State private var generation = 0

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 18) {
                    if !pairedName.isEmpty {
                        Label("Телефон «\(pairedName)» подключён", systemImage: "checkmark.circle.fill")
                            .font(.headline).foregroundStyle(ZLTheme.healthy)
                        Text("У него своя сессия. Этот телефон остаётся подключённым.")
                            .font(.footnote).foregroundStyle(ZLTheme.muted).multilineTextAlignment(.center)
                        Button("Готово") { dismiss() }.buttonStyle(ZLPrimaryButtonStyle())
                    } else if !link.isEmpty && status == "waiting" {
                        if let image = Self.qrImage(link) {
                            Image(uiImage: image).interpolation(.none).resizable().scaledToFit()
                                .frame(maxWidth: 280).padding(12).background(Color.white)
                                .clipShape(RoundedRectangle(cornerRadius: 12))
                                .accessibilityLabel("QR-код приглашения")
                                .accessibilityIdentifier("invite-qr")
                        }
                        Text("На новом телефоне: ZLink → Добавить подключение → Сканировать QR.")
                            .font(.footnote).foregroundStyle(ZLTheme.ink).multilineTextAlignment(.center)
                        VStack(spacing: 4) {
                            Text("Код вручную").font(.caption).foregroundStyle(ZLTheme.muted)
                            Text(Self.grouped(code)).font(.title3.monospaced()).textSelection(.enabled)
                                .accessibilityIdentifier("invite-code")
                        }
                        TimelineView(.periodic(from: .now, by: 1)) { context in
                            let left: Int = max(0, Int(expiresAt.timeIntervalSince(context.date)))
                            Text(left > 0 ? "Код действует ещё \(left / 60):\(String(format: "%02d", left % 60))" : "Код истёк")
                                .font(.caption).foregroundStyle(left > 0 ? ZLTheme.muted : ZLTheme.warning)
                        }
                        Text("Код одноразовый. Пока он открыт, новый код с рабочей станции его заменит.")
                            .font(.caption).foregroundStyle(ZLTheme.muted).multilineTextAlignment(.center)
                    } else if busy {
                        ProgressView("Получаю код у gateway…")
                    }
                    if status == "closed" && pairedName.isEmpty {
                        Text("Код больше не действует: истёк, исчерпаны попытки или его заменил другой код.")
                            .font(.footnote).foregroundStyle(ZLTheme.warning).multilineTextAlignment(.center)
                    }
                    if !issue.isEmpty {
                        Text(issue).font(.footnote).foregroundStyle(ZLTheme.warning).multilineTextAlignment(.center)
                    }
                    if pairedName.isEmpty && !busy && (status != "waiting" || !issue.isEmpty) {
                        Button("Новый код") { Task { await start() } }.buttonStyle(ZLPrimaryButtonStyle())
                            .accessibilityIdentifier("invite-new-code")
                    }
                }
                .padding(20).frame(maxWidth: .infinity)
            }
            .background(ZLTheme.background)
            .navigationTitle("Пригласить телефон").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("Закрыть") { dismiss() } } }
            .task { await start() }
            .task(id: generation) { await watch() }
        }
    }

    private func client() async throws -> GatewayClient {
        guard let token = await CredentialVault.shared.read(profile) else {
            throw GatewayFailure.native("Этот телефон не спарен с gateway, приглашать нечем.")
        }
        return GatewayClient(profile: profile, token: token)
    }

    private func start() async {
        guard !busy else { return }
        busy = true; issue = ""; status = ""; link = ""
        defer { busy = false }
        do {
            let invite = try await client().invitePhone()
            guard let value = PairingLink.invite(for: profile, code: invite.code) else {
                issue = "Адрес подключения не подходит для QR. Проверьте его в «Изменить подключение»."; return
            }
            pairingID = invite.pairingID; code = invite.code; link = value
            expiresAt = Date().addingTimeInterval(TimeInterval(invite.expiresSeconds))
            status = "waiting"
            generation += 1
        } catch { issue = error.localizedDescription }
    }

    /// Polls the invite until the new phone pairs or the code closes.
    private func watch() async {
        guard !pairingID.isEmpty, status == "waiting" else { return }
        let id: String = pairingID
        while !Task.isCancelled && status == "waiting" && pairingID == id {
            try? await Task.sleep(for: .seconds(2))
            guard !Task.isCancelled, pairingID == id else { return }
            do {
                let result = try await client().inviteStatus(id)
                guard pairingID == id else { return }
                issue = ""
                if result.status == "paired" { pairedName = result.deviceName ?? "новый телефон" }
                status = result.status
                if let left = result.expiresSeconds { expiresAt = Date().addingTimeInterval(TimeInterval(left)) }
            } catch {
                issue = "Не удалось проверить статус: \(error.localizedDescription)"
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
