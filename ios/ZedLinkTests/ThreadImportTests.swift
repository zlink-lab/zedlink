import XCTest
@testable import ZedLink

final class ThreadImportTests: XCTestCase {
    private func agent(_ id: String, _ status: String, _ importable: Int, _ total: Int) -> [String: Any] {
        ["agent_id": id, "name": id, "status": status, "importable": importable, "total": total]
    }

    func testOnlyAgentsWithNewThreadsAreCheckedUnlessUnchecked() throws {
        let host: [String: Any] = ["host_id": "local", "label": "This computer",
                                   "agents": [agent("claude-acp", "ready", 3, 5), agent("codex", "ready", 0, 2),
                                              agent("gemini", "loading", 0, 0)]]
        let scan = try XCTUnwrap(ImportScan.decode([
            "state": "loading", "scan_id": "scan-2", "hosts": [host],
            "closed_hosts": [["host_id": "ssh:a@b", "label": "b"]], "other_channels": ["Zed Preview"],
        ]))
        XCTAssertTrue(scan.loading)
        XCTAssertEqual(scan.closedHosts, ["b"])
        XCTAssertEqual(scan.selected(unchecked: []).map(\.agentID), ["claude-acp"])
        XCTAssertEqual(scan.selected(unchecked: ["local\nclaude-acp"]), [])
        XCTAssertEqual(scan.hosts[0].agents[0].caption, "новых: 3 из 5")
        XCTAssertEqual(scan.hosts[0].agents[1].caption, "всё уже импортировано · 2")
    }

    func testHistoryRowReadsZedTimesWithAndWithoutFractions() throws {
        for time in ["2026-12-30T10:00:00+00:00", "2026-12-30T10:00:00.123456789+00:00"] {
            let thread = try XCTUnwrap(SavedThread.decode(["thread_id": "s-1", "updated_at": time]))
            XCTAssertNotNil(thread.updatedAt, time)
            XCTAssertEqual(thread.title, "Без названия")
        }
        XCTAssertNil(SavedThread.decode([:]))
    }
}
