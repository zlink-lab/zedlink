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
        XCTAssertNotNil(MessageText.refusal(GatewayFailure.native("TURN_EXPIRED")))
        XCTAssertNil(MessageText.refusal(GatewayFailure.native("BUSY")))
        XCTAssertNil(MessageText.refusal(GatewayFailure.invalidResponse))
    }

    func testSteerRetainsTurnIdentityWithoutPersistingMessageText() throws {
        var pending = PendingSend(id: "request", instanceID: "instance", epoch: "epoch",
                                  threadID: "thread", text: "private draft")
        pending.steerTurnID = 42
        XCTAssertEqual(pending.submissionParams["steer_turn_id"] as? Int, 42)
        let data = try JSONEncoder().encode(pending)
        XCTAssertFalse(String(decoding: data, as: UTF8.self).contains("private draft"))
        let restored = try JSONDecoder().decode(PendingSend.self, from: data)
        XCTAssertEqual(restored.steerTurnID, 42)
        XCTAssertNil(restored.text)
        let legacy = Data("{\"id\":\"r\",\"instanceID\":\"i\",\"epoch\":\"e\",\"threadID\":\"t\"}".utf8)
        XCTAssertNil(try JSONDecoder().decode(PendingSend.self, from: legacy).steerTurnID)
    }
}
