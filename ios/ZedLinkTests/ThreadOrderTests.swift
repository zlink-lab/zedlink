import XCTest
@testable import ZedLink

final class ThreadOrderTests: XCTestCase {
    func testNewestFirstWithUndatedLiveThreadOnTop() {
        let rows: [(id: String, date: Date?)] = [
            ("old", Date(timeIntervalSince1970: 100)), ("new", Date(timeIntervalSince1970: 300)),
            ("live", nil), ("middle", Date(timeIntervalSince1970: 200)),
        ]
        let sorted = rows.sorted { ThreadOrder.precedes($0.date, $0.id, $1.date, $1.id) }
        XCTAssertEqual(sorted.map(\.id), ["live", "new", "middle", "old"])
    }

    func testEqualDatesOrderByID() {
        let date = Date(timeIntervalSince1970: 100)
        XCTAssertTrue(ThreadOrder.precedes(date, "a", date, "b"))
        XCTAssertFalse(ThreadOrder.precedes(date, "b", date, "a"))
    }
}
