import XCTest
@testable import ZedLink

final class SeriesEditTests: XCTestCase {
    /// Second of three cycles, the second message is next.
    private let series = AutopilotSequence(messages: ["a", "b"], cycles: 3, pauseMinutes: 0, position: 3)

    func testUntouchedSeriesIsUnchanged() {
        let edit = AutopilotSeriesEdit(series)
        XCTAssertEqual(edit.nextStep, 1)
        XCTAssertEqual(edit.minimumCycles, 2)
        XCTAssertFalse(edit.changed)
    }

    func testRemovingAnEarlierStepKeepsTheNextMessage() {
        var edit = AutopilotSeriesEdit(series)
        edit.steps.remove(at: 0)
        XCTAssertEqual(edit.nextStep, 0)
        XCTAssertEqual(edit.result.position, 1)
        XCTAssertEqual(edit.result.messages, ["b"])
    }

    func testRemovingTheLastWaitingStepStartsTheNextCycle() {
        var edit = AutopilotSeriesEdit(series)
        edit.steps.remove(at: 1)
        XCTAssertEqual(edit.nextStep, 1)
        XCTAssertEqual(edit.minimumCycles, 3)
        edit.cycles = 1
        XCTAssertEqual(edit.result.cycles, 3)
        XCTAssertEqual(edit.result.position, 2)
    }

    func testNewAndEmptySteps() {
        var edit = AutopilotSeriesEdit(series)
        edit.steps.append(.init(text: " "))
        XCTAssertFalse(edit.isValid)
        edit.steps[2].text = "c"
        XCTAssertTrue(edit.isValid)
        XCTAssertEqual(edit.result.position, 4)
    }
}
