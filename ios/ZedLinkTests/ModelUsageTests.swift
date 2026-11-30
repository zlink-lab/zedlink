import XCTest
@testable import ZedLink

final class ModelUsageTests: XCTestCase {
    func testRowsAreGroupedByModelAndByProject() {
        func row(_ model: String, _ project: String, _ input: Int) -> [String: Any] {
            ["agent": "claude", "model": model, "project": project, "requests": 1, "input_tokens": input]
        }
        let report = ModelUsageReport(["scanned_at": 100,
                                       "rows": [row("big", "/a", 50), row("small", "/a", 5), row("big", "/b", 1)]])

        XCTAssertEqual(report.total.tokens.total, 56)
        XCTAssertEqual(report.total.requests, 3)
        let models = report.groups(by: .model)
        XCTAssertEqual(models.map(\.name), ["big", "small"])
        XCTAssertEqual(models.first?.parts.map(\.name), ["/a", "/b"])
        let projects = report.groups(by: .project)
        XCTAssertEqual(projects.map(\.tokens.total), [55, 1])
        XCTAssertEqual(projects.first?.parts.map(\.name), ["big", "small"])
    }
}
