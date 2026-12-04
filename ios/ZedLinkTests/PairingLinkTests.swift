import XCTest
@testable import ZedLink

final class PairingLinkTests: XCTestCase {
    private let gateway = "a3a338b9-9b6b-4e07-9c1a-ca6b88a4e5d9"

    func testDesktopLinkStillParses() {
        let link = PairingLink.parse("https://desk.example.ts.net:8443/#v=1&gateway=\(gateway)&pair=0123456789")
        XCTAssertEqual(link, PairingLink(endpoint: "https://desk.example.ts.net:8443/", gatewayID: gateway, code: "0123456789"))
        XCTAssertEqual(PairingLink.parse("https://desk:8443/#gateway=\(gateway)")?.code, "")
    }

    func testInviteRoundTripsNameAndMesh() throws {
        let profile = ConnectionProfile(name: "Ноутбук & дом=1", route: .local, endpoint: "https://192.168.1.5:8443",
                                        gatewayID: gateway, meshEndpoint: "https://[201:abcd::1]:8443")
        let value = try XCTUnwrap(PairingLink.invite(for: profile, code: "9876543210"))
        let link = try XCTUnwrap(PairingLink.parse(value))
        XCTAssertEqual(link.gatewayID, gateway)
        XCTAssertEqual(link.code, "9876543210")
        XCTAssertEqual(link.name, "Ноутбук & дом=1")
        XCTAssertEqual(link.meshEndpoint, "https://[201:abcd::1]:8443")
        XCTAssertEqual(URLComponents(string: link.endpoint)?.host, "192.168.1.5")
        XCTAssertEqual(URLComponents(string: link.endpoint)?.port, 8443)
    }

    func testRejectsUnknownFieldsBadCodesAndInsecureMesh() {
        let base = "https://desk:8443/#v=1&gateway=\(gateway)"
        XCTAssertNil(PairingLink.parse(base + "&pair=0123456789&token=abc"))
        XCTAssertNil(PairingLink.parse(base + "&pair=012345678"))
        XCTAssertNil(PairingLink.parse(base + "&pair=01234567ab"))
        XCTAssertNil(PairingLink.parse(base + "&pair=0123456789&mesh=http%3A%2F%2Fevil"))
        XCTAssertNil(PairingLink.parse("http://desk:8443/#v=1&gateway=\(gateway)&pair=0123456789"))
        XCTAssertNil(PairingLink.parse("https://desk:8443/?x=1#v=1&gateway=\(gateway)&pair=0123456789"))
    }

    func testBundleRoundTripsSeveralGatewaysAndAddresses() throws {
        let other = "0f1e2d3c-4b5a-4968-8776-655443322110"
        let bundle = InviteBundle(gateways: [
            .init(id: gateway, code: "0123456789", connections: [
                .init(name: "Дом", endpoint: "https://192.168.1.5:8443", mesh: "https://[201:abcd::1]:8443"),
                .init(name: "Tailscale", endpoint: "https://desk.example.ts.net:8443"),
            ]),
            .init(id: other, code: "9876543210", connections: [.init(name: "Сервер", endpoint: "https://10.0.0.2:8443")]),
        ])
        let link = try XCTUnwrap(bundle.link())
        XCTAssertTrue(link.hasPrefix(InviteBundle.prefix))
        XCTAssertEqual(InviteBundle.parse(link), bundle)
        XCTAssertNil(PairingLink.parse(link))
        let saved = InviteBundle.profiles(for: bundle.gateways[0])
        XCTAssertEqual(saved.map(\.endpoint), ["https://192.168.1.5:8443", "https://desk.example.ts.net:8443"])
        XCTAssertEqual(saved[0].meshEndpoint, "https://[201:abcd::1]:8443")
        XCTAssertTrue(saved.allSatisfy { $0.gatewayID == gateway })
    }

    func testBundleRejectsBadCodesAddressesAndDuplicates() {
        func link(_ json: String) -> String {
            InviteBundle.prefix + Data(json.utf8).base64EncodedString()
                .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
                .trimmingCharacters(in: CharacterSet(charactersIn: "="))
        }
        let ok = #"{"v":1,"g":[{"id":"\#(gateway)","code":"0123456789","c":[{"n":"A","e":"https://a:1"}]}]}"#
        XCTAssertNotNil(InviteBundle.parse(link(ok)))
        XCTAssertNil(InviteBundle.parse(link(ok.replacingOccurrences(of: "0123456789", with: "012345678"))))
        XCTAssertNil(InviteBundle.parse(link(ok.replacingOccurrences(of: "https://a:1", with: "http://a:1"))))
        XCTAssertNil(InviteBundle.parse(link(ok.replacingOccurrences(of: #""v":1"#, with: #""v":2"#))))
        let twice = #"{"v":1,"g":[{"id":"\#(gateway)","code":"0123456789","c":[{"n":"A","e":"https://a:1"}]},{"id":"\#(gateway)","code":"0123456789","c":[{"n":"A","e":"https://a:1"}]}]}"#
        XCTAssertNil(InviteBundle.parse(link(twice)))
        XCTAssertNil(InviteBundle.parse(InviteBundle.prefix + "not*base64"))
    }
}
