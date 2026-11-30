import XCTest
@testable import ZedLink

final class ThreadGroupingTests: XCTestCase {
    private struct Row: Identifiable { let id: String; let project: String }
    private let rows = [Row(id: "1", project: "b"), Row(id: "2", project: "a"), Row(id: "3", project: "b")]

    private func ids(_ grouping: ThreadGrouping, collapsed: Set<String> = [], limit: Int = 10) -> [String] {
        ThreadListItem.list(rows, grouping: grouping, collapsed: collapsed, limit: limit) {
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

    func testProjectsFollowTheirLatestMessage() {
        XCTAssertEqual(ids(.project), ["h · b 2", "1", "3", "h · a 1", "2"])
    }

    func testCollapsedProjectKeepsItsHeader() {
        let collapsed = CollapsedProjects.set(CollapsedProjects.toggled("", ProjectKey(host: "h", project: "b").id))
        XCTAssertEqual(ids(.project, collapsed: collapsed), ["h · b 2", "h · a 1", "2"])
    }
}
