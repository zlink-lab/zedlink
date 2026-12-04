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
}
