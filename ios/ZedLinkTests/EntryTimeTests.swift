import XCTest
@testable import ZedLink

final class EntryTimeTests: XCTestCase {
    func testParsesGatewayTimes() {
        let rows: [[String: Any]] = [["index": 7, "at": 1_800_000_000, "updated_at": 1_800_000_060], ["index": 8]]
        let raw = try? JSONSerialization.jsonObject(with: JSONSerialization.data(withJSONObject: rows))
        let times = NativeEntryTime.page(raw)
        XCTAssertEqual(times.keys.sorted(), [7])
        XCTAssertEqual(times[7]?.updatedAt, Date(timeIntervalSince1970: 1_800_000_060))
        XCTAssertTrue(NativeEntryTime.page(nil).isEmpty)
    }
}
