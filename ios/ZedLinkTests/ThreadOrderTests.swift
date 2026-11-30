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

    func testAgeInDaysAndHours() {
        let now = Date(timeIntervalSince1970: 1_000_000)
        func ago(_ seconds: TimeInterval) -> String { ExtrasFormat.ago(now.addingTimeInterval(-seconds), now: now) }
        XCTAssertEqual(ago(30), "только что")
        XCTAssertEqual(ago(12 * 60), "12 мин назад")
        XCTAssertEqual(ago(5 * 3600 + 12 * 60), "5 ч 12 мин назад")
        XCTAssertEqual(ago(3 * 86400 + 5 * 3600), "3 дн 5 ч назад")
        XCTAssertEqual(ago(2 * 86400), "2 дн назад")
    }

    func testGatewayMessageTimeWinsOverZedTime() {
        let thread = WorkspaceHistoryThread(row: ["thread_id": "t", "updated_at": "2026-11-30T10:00:00Z",
                                                  "last_message_at": 100.0])
        XCTAssertEqual(thread?.activityAt, Date(timeIntervalSince1970: 100))
    }

    func testEqualDatesOrderByID() {
        let date = Date(timeIntervalSince1970: 100)
        XCTAssertTrue(ThreadOrder.precedes(date, "a", date, "b"))
        XCTAssertFalse(ThreadOrder.precedes(date, "b", date, "a"))
    }
}
