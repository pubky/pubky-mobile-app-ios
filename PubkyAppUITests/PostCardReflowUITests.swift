import XCTest

/// At the accessibility text sizes the author row of a card reflows: the name wraps instead of truncating to "Fix…"
/// and the date moves under the author instead of breaking over two lines beside it. At the default size the row is
/// the design's single line.
@MainActor
final class PostCardReflowUITests: XCTestCase {
    private func launch(size: String) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-UIPreferredContentSizeCategoryName", size]
        app.launch()
        return app
    }

    /// The first card's author name and short pubky: the name is bold 16, the pubky 12 muted.
    private func authorLines(_ app: XCUIApplication) -> (name: XCUIElement, handle: XCUIElement) {
        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20), "the first card")
        let name = card.staticTexts["post.author"]
        XCTAssertTrue(name.waitForExistence(timeout: 5), "the author's name")
        let handle = card.staticTexts["IHGJY…5CWY"]
        XCTAssertTrue(handle.exists, "the author's short pubky")
        return (name, handle)
    }

    func testTheNameWrapsInsteadOfTruncatingAtTheLargestSize() {
        let app = launch(size: "UICTContentSizeCategoryAccessibilityXXXL")
        let (name, handle) = authorLines(app)
        XCTAssertEqual(name.label, "Fixture Author")
        // One line of the name is about 1.3 times the handle's line; wrapped onto two it is over 2.
        XCTAssertGreaterThan(name.frame.height, handle.frame.height * 1.8, "the name took two lines: \(name.frame.height)pt against \(handle.frame.height)pt")
        XCTAssertGreaterThan(name.frame.width, 120, "each word whole (\"Fixture\"), not cut to \"Fix…\": \(name.frame.width)pt")
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = "ax5-card-header"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// The action pills (tags, replies, reposts, collect, more) wrap onto a second row at the largest size instead of
    /// squeezing their counts: every pill stays inside the card, the menu included.
    func testTheActionPillsStayInsideTheCardAtTheLargestSize() {
        let app = launch(size: "UICTContentSizeCategoryAccessibilityXXXL")
        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20), "the first card")
        let reply = card.buttons["post.reply"]
        XCTAssertTrue(reply.waitForExistence(timeout: 5), "the reply pill")
        let menu = card.descendants(matching: .any)["post.menu"]
        XCTAssertTrue(menu.exists, "the more pill")
        for (name, pill) in [("reply", reply), ("more", menu)] {
            XCTAssertLessThanOrEqual(pill.frame.maxX, card.frame.maxX + 0.5, "the \(name) pill ends inside the card: \(pill.frame) in \(card.frame)")
            XCTAssertGreaterThanOrEqual(pill.frame.minX, card.frame.minX - 0.5, "the \(name) pill starts inside the card")
        }
        // A pill's count at this size is taller than the 16pt icon beside it is wide; squeezed, the pill would be
        // narrower than it is tall.
        XCTAssertGreaterThan(reply.frame.width, reply.frame.height, "the reply count is whole, not clipped: \(reply.frame)")
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = "ax5-card-pills"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testTheRowStaysOnOneLineAtTheDefaultSize() {
        let app = launch(size: "UICTContentSizeCategoryL")
        let (name, handle) = authorLines(app)
        XCTAssertLessThan(name.frame.height, handle.frame.height * 1.8, "one line: \(name.frame.height)pt against \(handle.frame.height)pt")
        XCTAssertLessThan(name.frame.minY, handle.frame.minY, "the name above the handle, as designed")
    }
}
