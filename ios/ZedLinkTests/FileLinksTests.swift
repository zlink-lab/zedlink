import XCTest
@testable import ZedLink

final class FileLinksTests: XCTestCase {
    func testPathsAreFoundInProseButNotInWebAddresses() {
        let text = "компьютер: /prj/app/media/2.5/preview-desktop.png\nтелефон: там же, preview-mobile.png. "
            + "See src/main.rs:12, https://example.com/a.png and dev.to/restoapp, version 2.5."
        XCTAssertEqual(FileLinks.paths(in: text).map(\.path),
                       ["/prj/app/media/2.5/preview-desktop.png", "preview-mobile.png", "src/main.rs"])
    }

    func testBareNameIsLookedUpNextToTheAbsolutePath() {
        let message = "/prj/app/media/desktop.png and mobile.png"
        XCTAssertEqual(FileLinks.file("mobile.png", in: message).candidates, ["/prj/app/media/mobile.png", "mobile.png"])
        XCTAssertEqual(FileLinks.file("/prj/app/media/desktop.png", in: message).candidates, ["/prj/app/media/desktop.png"])
    }

    func testLinksResolveToPathsAndWebLinksAreLeftToTheSystem() throws {
        for (link, path) in [("src/main.rs#L3", "src/main.rs"), ("main.rs:12", "main.rs"), ("./a/b.png", "a/b.png"),
                             ("file:///prj/a%20b.png", "/prj/a b.png")] {
            XCTAssertEqual(FileLinks.path(from: try XCTUnwrap(URL(string: link))), path, link)
        }
        XCTAssertNil(FileLinks.path(from: try XCTUnwrap(URL(string: "https://example.com/a.png"))))
        XCTAssertEqual(FileLinks.path(from: try XCTUnwrap(FileLinks.url(for: "/prj/медиа/a.png"))), "/prj/медиа/a.png")
    }

    func testRenderedTextGetsFileLinks() {
        let linked = MarkdownDocument.cachedInline("Открой `/prj/app/a.png` или [сайт](https://example.com)")
        let links = linked.runs.compactMap { $0.link }
        XCTAssertEqual(links.compactMap(FileLinks.path(from:)), ["/prj/app/a.png"])
        XCTAssertEqual(links.count, 2)
    }
}
