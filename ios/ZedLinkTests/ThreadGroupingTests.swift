import XCTest
@testable import ZedLink

final class ThreadGroupingTests: XCTestCase {
    private struct Row: Identifiable { let id: String; let project: String }
    private let rows = [Row(id: "1", project: "b"), Row(id: "2", project: "a"), Row(id: "3", project: "b")]

    private func ids(_ grouping: ThreadGrouping, accordion: ProjectAccordion = ProjectAccordion(), searching: Bool = false,
                     limit: Int = 10) -> [String] {
        ThreadListItem.list(rows, grouping: grouping, expanded: { accordion.expanded($0, searching: searching) }, limit: limit) {
            ProjectKey(host: "h", project: $0.project)
        }.map { item -> String in
            switch item {
            case .header(let project, let count, _): "\(project.title) \(count)"
            case .thread(let row, _): row.id
            }
        }
    }

    func testTimeKeepsOrderAndPages() {
        XCTAssertEqual(ids(.time, limit: 2), ["1", "2"])
    }

    func testProjectsStartCollapsedInOrderOfTheirLatestMessage() {
        XCTAssertEqual(ids(.project), ["h · b 2", "h · a 1"])
    }

    func testSearchExpandsEveryProject() {
        XCTAssertEqual(ids(.project, searching: true), ["h · b 2", "1", "3", "h · a 1", "2"])
    }

    func testExpandingOneProjectCollapsesTheOthers() {
        var accordion = ProjectAccordion()
        accordion.toggle(ProjectKey(host: "h", project: "b").id)
        XCTAssertEqual(ids(.project, accordion: accordion), ["h · b 2", "1", "3", "h · a 1"])
        accordion.toggle(ProjectKey(host: "h", project: "a").id)
        XCTAssertEqual(ids(.project, accordion: accordion), ["h · b 2", "h · a 1", "2"])
        accordion.toggle(ProjectKey(host: "h", project: "a").id)
        XCTAssertEqual(ids(.project, accordion: accordion), ["h · b 2", "h · a 1"])
    }
}
