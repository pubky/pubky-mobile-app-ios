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

    /// The first card and its reply and "More" pills, the first and last of the action row.
    private func actionPills(_ app: XCUIApplication) -> (card: XCUIElement, reply: XCUIElement, menu: XCUIElement) {
        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20), "the first card")
        let reply = card.buttons["post.reply"]
        XCTAssertTrue(reply.waitForExistence(timeout: 5), "the reply pill")
        let menu = card.descendants(matching: .any)["post.menu"]
        XCTAssertTrue(menu.exists, "the more pill")
        return (card, reply, menu)
    }

    /// While the pills fit they are the design's single row, ending at the card's 24pt trailing padding.
    private func assertOneTrailingRow(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        let (card, reply, menu) = actionPills(app)
        XCTAssertLessThan(menu.frame.minY, reply.frame.maxY, "reply and More share a row: \(reply.frame), \(menu.frame)", file: file, line: line)
        XCTAssertLessThanOrEqual(abs(menu.frame.maxX - (card.frame.maxX - 24)), 0.5, "the row ends at the card's trailing padding: \(menu.frame) in \(card.frame)", file: file, line: line)
    }

    /// At the largest size the pills no longer fit one row and wrap (on main they stayed in it and their counts were
    /// cut to a single glyph): "More" moves under the reply pill.
    func testTheActionPillsWrapAtTheLargestSize() {
        let app = launch(size: "UICTContentSizeCategoryAccessibilityXXXL")
        let (_, reply, menu) = actionPills(app)
        XCTAssertGreaterThanOrEqual(menu.frame.minY, reply.frame.maxY, "More wrapped onto a second row: \(reply.frame), \(menu.frame)")
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = "ax5-card-pills"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testTheActionPillsAreOneTrailingRowAtTheDefaultSize() {
        assertOneTrailingRow(launch(size: "UICTContentSizeCategoryL"))
    }

    /// At AX L the pills fit with under 8pt to spare on an iPhone 17 Pro: they must stay the trailing row, not give
    /// way early to the wrapping layout's leading one.
    func testTheActionPillsAreOneTrailingRowWhenTheyJustFit() {
        assertOneTrailingRow(launch(size: "UICTContentSizeCategoryAccessibilityL"))
    }

    func testTheRowStaysOnOneLineAtTheDefaultSize() {
        let app = launch(size: "UICTContentSizeCategoryL")
        let (name, handle) = authorLines(app)
        XCTAssertLessThan(name.frame.height, handle.frame.height * 1.8, "one line: \(name.frame.height)pt against \(handle.frame.height)pt")
        XCTAssertLessThan(name.frame.minY, handle.frame.minY, "the name above the handle, as designed")
    }
}
