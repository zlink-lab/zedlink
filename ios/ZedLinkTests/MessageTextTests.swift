import XCTest
@testable import ZedLink

final class MessageTextTests: XCTestCase {
    private let old: Set<String> = ["thread.send", "thread.attachments"]
    private let current: Set<String> = ["thread.send", "thread.attachments", MessageText.longCapability, MessageText.attachmentsOnlyCapability]

    func testLimitCountsBytesNotCharacters() {
        let cyrillic = String(repeating: "ж", count: 1600)
        XCTAssertEqual(cyrillic.utf8.count, 3200)
        XCTAssertFalse(MessageText.fits(cyrillic, old))
        XCTAssertTrue(MessageText.fits(cyrillic, current))
        XCTAssertFalse(MessageText.fits(String(repeating: "ж", count: 17_000), current))
    }

    func testAttachmentsAloneGetTheirNamesOnlyForOlderZed() {
        XCTAssertEqual(MessageText.text("", attachmentNames: ["a.jpg", "b.pdf"], old), "Вложения: a.jpg, b.pdf")
        XCTAssertEqual(MessageText.text("", attachmentNames: ["a.jpg"], current), "")
        XCTAssertEqual(MessageText.text("hi", attachmentNames: ["a.jpg"], old), "hi")
    }

    func testLongCommentBecomesAFile() {
        let long = String(repeating: "ж", count: 2000)
        let (text, file) = MessageText.split(long, attachmentNames: ["a.jpg"], old)
        XCTAssertEqual(file?.data, Data(long.utf8))
        XCTAssertEqual(text, "Вложения: a.jpg, \(file?.fileName ?? "")")
        let (short, none) = MessageText.split("ok", attachmentNames: [], current)
        XCTAssertEqual(short, "ok")
        XCTAssertNil(none)
    }

    func testDefinitiveRefusalsAreRecognized() {
        XCTAssertNotNil(MessageText.refusal(GatewayFailure.native("INVALID_REQUEST")))
        XCTAssertNil(MessageText.refusal(GatewayFailure.native("BUSY")))
        XCTAssertNil(MessageText.refusal(GatewayFailure.invalidResponse))
    }
}
