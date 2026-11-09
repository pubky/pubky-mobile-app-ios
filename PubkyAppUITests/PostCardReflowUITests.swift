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

    /// The first card and its tag, reply and "More" pills; the tag pill starts the action row and "More" ends it.
    private func actionPills(_ app: XCUIApplication) -> (card: XCUIElement, tag: XCUIElement, reply: XCUIElement, menu: XCUIElement) {
        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20), "the first card")
        let reply = card.buttons["post.reply"]
        XCTAssertTrue(reply.waitForExistence(timeout: 5), "the reply pill")
        let tag = card.buttons.matching(NSPredicate(format: "label ENDSWITH %@", " tags")).firstMatch
        XCTAssertTrue(tag.exists, "the tag pill")
        let menu = card.descendants(matching: .any)["post.menu"]
        XCTAssertTrue(menu.exists, "the more pill")
        return (card, tag, reply, menu)
    }

    /// While the pills fit they are a single row, starting at the card's 24pt leading padding like the tags above it.
    private func assertOneLeadingRow(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        let (card, tag, _, menu) = actionPills(app)
        XCTAssertLessThan(menu.frame.minY, tag.frame.maxY, "the tag pill and More share a row: \(tag.frame), \(menu.frame)", file: file, line: line)
        XCTAssertLessThanOrEqual(abs(tag.frame.minX - (card.frame.minX + 24)), 0.5, "the row starts at the card's leading padding: \(tag.frame) in \(card.frame)", file: file, line: line)
    }

    /// At the largest size the pills no longer fit one row and wrap (on main they stayed in it and their counts were
    /// cut to a single glyph): "More" moves under the reply pill.
    func testTheActionPillsWrapAtTheLargestSize() {
        let app = launch(size: "UICTContentSizeCategoryAccessibilityXXXL")
        let (_, _, reply, menu) = actionPills(app)
        XCTAssertGreaterThanOrEqual(menu.frame.minY, reply.frame.maxY, "More wrapped onto a second row: \(reply.frame), \(menu.frame)")
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = "ax5-card-pills"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testTheActionPillsAreOneLeadingRowAtTheDefaultSize() {
        assertOneLeadingRow(launch(size: "UICTContentSizeCategoryL"))
    }

    /// At AX L the pills fit with under 8pt to spare on an iPhone 17 Pro: they must stay one row, not wrap early.
    func testTheActionPillsAreOneLeadingRowWhenTheyJustFit() {
        assertOneLeadingRow(launch(size: "UICTContentSizeCategoryAccessibilityL"))
    }

    func testTheRowStaysOnOneLineAtTheDefaultSize() {
        let app = launch(size: "UICTContentSizeCategoryL")
        let (name, handle) = authorLines(app)
        XCTAssertLessThan(name.frame.height, handle.frame.height * 1.8, "one line: \(name.frame.height)pt against \(handle.frame.height)pt")
        XCTAssertLessThan(name.frame.minY, handle.frame.minY, "the name above the handle, as designed")
    }
}
