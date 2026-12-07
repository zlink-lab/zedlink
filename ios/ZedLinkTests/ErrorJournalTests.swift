import XCTest
@testable import ZedLink

final class ErrorJournalTests: XCTestCase {
    private func entry(_ at: TimeInterval, message: String = "This action is not enabled in desktop Zed.", source: String = "rpc thread.edit_review") -> ErrorEntry {
        ErrorEntry(at: Date(timeIntervalSince1970: at), source: source, code: "UNSUPPORTED_CAPABILITY", message: message, detail: "gateway laptop · thread t1")
    }

    func testRepeatsFoldIntoOneEntry() {
        let journal = ErrorJournal()
        journal.add(entry(1)); journal.add(entry(2)); journal.add(entry(3))
        XCTAssertEqual(journal.entries.count, 1)
        XCTAssertEqual(journal.entries[0].count, 3)
        XCTAssertEqual(journal.entries[0].firstAt, Date(timeIntervalSince1970: 1))
        XCTAssertEqual(journal.entries[0].at, Date(timeIntervalSince1970: 3))
    }

    func testOldRepeatStartsANewEntry() {
        let journal = ErrorJournal(foldWindow: 1)
        journal.add(entry(0)); journal.add(entry(5))
        XCTAssertEqual(journal.entries.count, 2)
    }

    func testBoundedNewestKept() {
        let journal = ErrorJournal(limit: 3)
        for index in 1...5 { journal.add(entry(TimeInterval(index), message: "m\(index)")) }
        XCTAssertEqual(journal.entries.map(\.message), ["m3", "m4", "m5"])
    }

    func testBlankIgnoredAndNoticeDedupedAgainstRequest() {
        let journal = ErrorJournal()
        XCTAssertFalse(journal.add(ErrorEntry(at: Date(), source: "экран", message: "  ")))
        journal.add(entry(10, message: "Desktop Zed is unavailable."))
        XCTAssertTrue(journal.hasRecentMessage("Desktop Zed is unavailable.", now: Date(timeIntervalSince1970: 12)))
        XCTAssertFalse(journal.hasRecentMessage("Desktop Zed is unavailable.", now: Date(timeIntervalSince1970: 20)))
    }

    func testRoundTripAndText() throws {
        let journal = ErrorJournal()
        journal.add(entry(1)); journal.add(entry(2))
        journal.add(ErrorEntry(at: Date(timeIntervalSince1970: 3), source: "экран", message: "Live updates reconnecting"))
        let decoded = try JSONDecoder().decode([ErrorEntry].self, from: JSONEncoder().encode(journal.entries))
        XCTAssertEqual(decoded, journal.entries)
        let text = ErrorJournal.text(decoded[0])
        XCTAssertTrue(text.contains("rpc thread.edit_review"))
        XCTAssertTrue(text.contains("×2"))
        XCTAssertTrue(text.contains("code: UNSUPPORTED_CAPABILITY"))
        XCTAssertTrue(text.contains("thread t1"))
        let report = ErrorJournal.report(decoded, header: "ZLink test")
        XCTAssertTrue(report.hasPrefix("ZLink test\nОшибок: 2"))
        XCTAssertLessThan(report.range(of: "Live updates")!.lowerBound, report.range(of: "edit_review")!.lowerBound)
    }
}
