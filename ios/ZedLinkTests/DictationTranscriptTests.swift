import XCTest
@testable import ZedLink

final class DictationTranscriptTests: XCTestCase {
    private func feed(_ steps: [(String, Bool)]) -> String {
        var transcript = DictationTranscript()
        for (text, ends) in steps { transcript.add(text, endsUtterance: ends, isFinal: false) }
        return transcript.text
    }

    func testPhraseAfterPauseIsAppended() {
        XCTAssertEqual(feed([("Первая", false), ("Первая фраза.", true), ("Вторая", false), ("Вторая фраза", false)]),
                       "Первая фраза. Вторая фраза")
    }

    func testRestartWithoutEndMarkKeepsEarlierText() {
        XCTAssertEqual(feed([("это довольно длинная первая фраза", false), ("а", false)]),
                       "это довольно длинная первая фраза а")
    }

    func testCumulativeResultIsNotDuplicated() {
        XCTAssertEqual(feed([("раз два три", true), ("раз два три четыре", false)]), "раз два три четыре")
    }

    func testRepeatedFinalResultAndEmptyResult() {
        var transcript = DictationTranscript()
        transcript.add("Привет.", endsUtterance: true, isFinal: false)
        transcript.add("Привет.", endsUtterance: true, isFinal: true)
        transcript.add("", endsUtterance: true, isFinal: true)
        XCTAssertEqual(transcript.text, "Привет.")
    }
}
