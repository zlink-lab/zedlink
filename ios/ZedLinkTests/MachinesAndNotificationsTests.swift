import XCTest
@testable import ZedLink

final class MachinesAndNotificationsTests: XCTestCase {
    func testMachineRowShowsTheNearlyFullDisk() throws {
        let row: [String: Any] = [
            "host_id": "ssh:dev@gpu", "kind": "ssh", "label": "gpu", "sampled_at": 1000,
            "cpu_percent": 12.5, "load1": 0.5, "cpus": 8,
            "mem_used": 4, "mem_total": 16, "swap_used": 0, "swap_total": 0,
            "disks": [["mount": "/", "total": 100, "used": 20, "available": 80],
                      ["mount": "/data", "total": 100, "used": 95, "available": 5]],
        ]
        let machine = try XCTUnwrap(Machine(row, gatewayID: "G", connectionName: "Laptop"))
        XCTAssertEqual(machine.memPercent, 25)
        XCTAssertNil(machine.swapPercent)
        XCTAssertEqual(machine.mainDisk?.mount, "/data")
        XCTAssertTrue(machine.isStale(now: Date(timeIntervalSince1970: 2000)))
        XCTAssertFalse(machine.isStale(now: Date(timeIntervalSince1970: 1060)))
        XCTAssertNil(machine.errorLabel)
    }

    func testChartLineBreaksWhereSamplesPause() {
        let history = MachineHistory(["bucket_seconds": 60, "points": [
            ["at": 60, "cpu": 1], ["at": 120, "cpu": 2], ["at": 1200, "cpu": 3], ["at": 1260],
        ]])
        let values = MachineChartValue.series(history.points, bucket: history.bucket, value: { $0.cpu })
        XCTAssertEqual(values.map(\.segment), [0, 0, 1])
    }

    func testBytesUseBinaryUnits() {
        XCTAssertEqual(MachineFormat.bytes(512), "512 Б")
        XCTAssertEqual(MachineFormat.bytes(3.5 * 1_073_741_824), "3,5 ГБ")
        XCTAssertEqual(MachineFormat.bytes(120 * 1_073_741_824), "120 ГБ")
    }

    func testFeedItemWithAndWithoutThread() throws {
        let threadless = try XCTUnwrap(FeedItem(["id": 1, "at": 100, "event": "zed_update", "title": "Zed обновлён",
                                                 "body": "Установлен.", "thread_id": NSNull()], gatewayID: "g"))
        XCTAssertNil(threadless.threadID)
        let reply = try XCTUnwrap(FeedItem(["id": 2, "at": 200, "event": "done", "title": "T", "body": "Готово",
                                            "thread_id": "t1", "entry_index": 7], gatewayID: "g"))
        XCTAssertEqual(reply.entryIndex, 7)
        let alert = try XCTUnwrap(FeedItem(alert: ["gateway": "g", "type": "zed_update", "created": "100",
                                                   "alert_title": "Zed обновлён", "alert_body": "Установлен."]))
        XCTAssertEqual(alert.body, "Установлен.")
        XCTAssertNil(FeedItem(alert: ["gateway": "g"]))
    }

    func testApprovalFocusAsksForReview() {
        XCTAssertTrue(ThreadFocus(threadID: "t", entryIndex: nil, event: "approval").review)
        XCTAssertFalse(ThreadFocus(threadID: "t", entryIndex: 3, event: "done").review)
    }

    func testActivityBannerWaitsThenNamesTheNewestOperation() {
        let start = Date(timeIntervalSince1970: 100)
        let operations = [ServerActivity.Operation(label: "первая", started: start),
                          ServerActivity.Operation(label: "вторая", started: start.addingTimeInterval(1))]
        XCTAssertNil(ServerActivity.banner(for: operations, now: start.addingTimeInterval(0.1)))
        XCTAssertEqual(ServerActivity.banner(for: operations, now: start.addingTimeInterval(1.1))?.label, "первая")
        XCTAssertEqual(ServerActivity.banner(for: operations, now: start.addingTimeInterval(2))?.label, "вторая")
        XCTAssertEqual(ServerActivity.banner(for: operations, now: start.addingTimeInterval(7))?.slow, true)
    }

    func testNotificationReadStateAndRetap() throws {
        func item(_ number: Int, _ event: String, thread: String?) throws -> FeedItem {
            var row: [String: Any] = ["id": number, "at": 100 + number, "event": event, "body": "b"]
            if let thread { row["thread_id"] = thread }
            return try XCTUnwrap(FeedItem(row, gatewayID: "g"))
        }
        let done = try item(1, "done", thread: "t")
        let autopilot = try item(2, "autopilot", thread: "t")
        let update = try item(3, "zed_update", thread: nil)
        var state = FeedReadState()
        XCTAssertTrue(state.isUnread(done, threadUnread: 1))
        // The thread was read elsewhere; autopilot reports are not counted per thread.
        XCTAssertFalse(state.isUnread(done, threadUnread: 0))
        XCTAssertTrue(state.isUnread(autopilot, threadUnread: 0))
        state.markOpened([update])
        XCTAssertFalse(state.isUnread(update, threadUnread: nil))
        state.markAll(through: autopilot.at)
        XCTAssertFalse(state.isUnread(autopilot, threadUnread: 0))
        XCTAssertTrue(state.isUnread(update, threadUnread: nil))
        XCTAssertTrue(FeedFilter.system.matches(update, unread: false))
        XCTAssertFalse(FeedFilter.new.matches(update, unread: false))
        XCTAssertEqual(SummaryScope.all.afterRetap(unreadThreads: 2, newNotifications: 1), .unread)
        XCTAssertEqual(SummaryScope.all.afterRetap(unreadThreads: 0, newNotifications: 1), .notifications)
        XCTAssertEqual(SummaryScope.unread.afterRetap(unreadThreads: 2, newNotifications: 0), .all)
    }

    @MainActor func testAlertsWithoutThreadReachTheApp() throws {
        let suite = "notification-test-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let queue = NotificationResponseQueue(defaults: defaults, now: { 1000 })
        for type in ["zed_update", "push_test"] {
            queue.enqueue(id: type, data: ["type": type, "gateway": "gateway", "created": "1000",
                                           "alert_body": "text"], action: "approve")
            let response = try XCTUnwrap(queue.claim())
            XCTAssertEqual(response.action, "review")
            XCTAssertEqual(response.data["alert_body"], "text")
        }
    }
}
