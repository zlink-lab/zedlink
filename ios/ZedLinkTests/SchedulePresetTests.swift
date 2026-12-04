import XCTest
@testable import ZedLink

final class SchedulePresetTests: XCTestCase {
    private let now = Date(timeIntervalSince1970: 1_000_000)

    private func agent(_ id: String, resetsIn seconds: TimeInterval) -> AgentLimits {
        let window: [String: Any] = ["kind": "five_hour", "used_percent": 50,
                                     "resets_at": now.timeIntervalSince1970 + seconds]
        return AgentLimits(["agent": id, "windows": [window]])!
    }

    func testHoursCountFromNow() {
        XCTAssertEqual(SchedulePreset.after(hours: 3, now: now), now.addingTimeInterval(3 * 3600))
    }

    func testSoonStaysSendable() {
        let soon = SchedulePreset.soon(now: now)
        XCTAssertEqual(soon, now.addingTimeInterval(75))
        XCTAssertEqual(SchedulePreset.sendable(soon, now: now), soon)
        let later = now.addingTimeInterval(600)
        XCTAssertEqual(SchedulePreset.sendable(soon, now: later), later.addingTimeInterval(65))
    }

    func testCyclesFollowTheReset() {
        let reset = now.addingTimeInterval(600)
        XCTAssertEqual(SchedulePreset.cycle(1, reset: reset, now: now), reset.addingTimeInterval(120))
        XCTAssertEqual(SchedulePreset.cycle(2, reset: reset, now: now), reset.addingTimeInterval(5 * 3600 + 120))
        XCTAssertNil(SchedulePreset.cycle(1, reset: now, now: now))
        XCTAssertNil(SchedulePreset.cycle(1, reset: nil, now: now))
    }

    func testResetIsThatOfTheThreadsAgent() {
        let agents = [agent("claude", resetsIn: 600), agent("codex", resetsIn: 900)]
        XCTAssertEqual(SchedulePreset.fiveHourReset(agents, agent: "Claude Agent", now: now), now.addingTimeInterval(600))
        XCTAssertEqual(SchedulePreset.fiveHourReset(agents, agent: "Codex", now: now), now.addingTimeInterval(900))
        XCTAssertNil(SchedulePreset.fiveHourReset(agents, agent: "Zed Agent", now: now))
        XCTAssertNil(SchedulePreset.fiveHourReset(agents, agent: nil, now: now))
        XCTAssertEqual(SchedulePreset.fiveHourReset([agents[0]], agent: nil, now: now), now.addingTimeInterval(600))
    }
}
