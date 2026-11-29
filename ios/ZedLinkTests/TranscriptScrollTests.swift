import XCTest
@testable import ZedLink

final class TranscriptScrollTests: XCTestCase {
    func testWindowShowsTheTail() {
        XCTAssertEqual(TranscriptWindow.start(loaded: 0..<10, floor: nil), 0)
        XCTAssertEqual(TranscriptWindow.start(loaded: 100..<300, floor: nil), 300 - TranscriptWindow.page)
        XCTAssertEqual(TranscriptWindow.start(loaded: 5..<5, floor: nil), 5)
    }

    func testReaderWindowStaysWhileMessagesArrive() {
        XCTAssertEqual(TranscriptWindow.start(loaded: 100..<300, floor: 150), 150)
        XCTAssertEqual(TranscriptWindow.start(loaded: 100..<400, floor: 150), 150)
        // Asked for more than is loaded: show what there is until the page arrives.
        XCTAssertEqual(TranscriptWindow.start(loaded: 100..<300, floor: 60), 100)
        XCTAssertEqual(TranscriptWindow.start(loaded: 60..<300, floor: 60), 60)
        // A shorter transcript (after a rewind) still shows its tail.
        XCTAssertEqual(TranscriptWindow.start(loaded: 0..<50, floor: 45), 50 - TranscriptWindow.page)
    }

    func testEndOfTranscript() {
        var geometry = TranscriptScrollGeometry(offset: 0, contentHeight: 200, viewportHeight: 600)
        XCTAssertEqual(geometry.endOffset, 0)
        XCTAssertTrue(geometry.isAtEnd)
        geometry.contentHeight = 2_000
        XCTAssertEqual(geometry.endOffset, 1_400)
        XCTAssertFalse(geometry.isAtEnd)
        geometry.offset = 1_400 - TranscriptScrollGeometry.followDistance
        XCTAssertTrue(geometry.isAtEnd)
        geometry.offset -= 1
        XCTAssertFalse(geometry.isAtEnd)
        geometry.bottomInset = 300
        XCTAssertEqual(geometry.endOffset, 1_700)
    }

    func testAutopilotStripDismissal() {
        XCTAssertTrue(AutopilotStripVisibility.dismisses(CGSize(width: 0, height: -40)))
        XCTAssertTrue(AutopilotStripVisibility.dismisses(CGSize(width: -120, height: 5)))
        XCTAssertFalse(AutopilotStripVisibility.dismisses(CGSize(width: 30, height: 60)))
        XCTAssertFalse(AutopilotStripVisibility.dismisses(CGSize(width: 20, height: -10)))
    }
}
