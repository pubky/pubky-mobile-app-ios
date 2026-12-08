import XCTest

/// Walks Home, a post, Settings and Search at the default text size and at the largest accessibility size, and
/// attaches a screenshot of each. Fixed-height chrome used to clip Dynamic Type text: at the default size the
/// tab, chip and search bar keep their design heights, at the largest they grow with their text.
@MainActor
final class DynamicTypeUITests: XCTestCase {
    private static let defaultSize = "UICTContentSizeCategoryL"
    private static let largestSize = "UICTContentSizeCategoryAccessibilityXXXL"

    private func launch(size: String) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-UIPreferredContentSizeCategoryName", size]
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    private func screenshot(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// The chrome's height at the default size is the design's (32pt chip, 48pt bar) and at the largest size it has
    /// grown with the text: a frame that stayed put is what clipped the label.
    private func assertHeight(_ element: XCUIElement, _ what: String, design: CGFloat, largest: Bool, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(element.exists, "\(what) exists", file: file, line: line)
        if largest {
            XCTAssertGreaterThan(element.frame.height, design * 1.4, "\(what) grows with the text: \(element.frame.height)pt", file: file, line: line)
        } else {
            XCTAssertEqual(element.frame.height, design, accuracy: 2, "\(what) keeps the design height: \(element.frame.height)pt", file: file, line: line)
        }
    }

    private func tour(size: String, name: String, largest: Bool) {
        let app = launch(size: size)

        // Home: the feed tabs and the first card.
        let drawerTab = app.buttons["home.feed.default"]
        XCTAssertTrue(drawerTab.waitForExistence(timeout: 15), "the feed tabs")
        XCTAssertTrue(app.buttons["home.feed.FEED0000000000000000000004"].waitForExistence(timeout: 15))
        assertHeight(drawerTab, "the drawer tab", design: 48, largest: largest)
        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 15))
        screenshot(app, "\(name)-1-home")
        app.swipeUp()
        screenshot(app, "\(name)-1b-home-scrolled")
        app.swipeDown()

        // The post, with its tag chips and action pills.
        let text = app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Hello from the fixture feed")).firstMatch
        XCTAssertTrue(text.waitForExistence(timeout: 15))
        text.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        screenshot(app, "\(name)-2-post")
        let tag = app.buttons["Tag bitcoin, 21"].firstMatch
        for _ in 0..<4 where !tag.isHittable { app.swipeUp() }
        assertHeight(tag, "the tag chip", design: 32, largest: largest)
        screenshot(app, "\(name)-2b-post-tags")

        // Settings: tabs, then a section with buttons.
        app.buttons["Settings"].tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        screenshot(app, "\(name)-3-settings-account")
        app.swipeUp()
        screenshot(app, "\(name)-3b-settings-account-scrolled")
        app.buttons["settings.tab.mutedUsers"].tap()
        screenshot(app, "\(name)-4-settings-muted")
        app.buttons["settings.tab.privacy"].tap()
        screenshot(app, "\(name)-5-settings-privacy")

        // Hot: the same tab bar with two-word labels.
        app.buttons["Hot"].tap()
        XCTAssertTrue(element(app, "screen.hot").waitForExistence(timeout: 10))
        screenshot(app, "\(name)-5b-hot")

        // Search: the field with its text, then the suggestions and results.
        app.buttons["Search"].tap()
        let field = app.textFields["search.field"]
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        let bar = element(app, "search.bar")
        // (The bar is an accessibility container: its frame is its contents', so the design height is judged on the
        // screenshot at the default size, and here only that the bar grows at the largest.)
        if largest { assertHeight(bar, "the search bar", design: 48, largest: true) }
        field.typeText("bitcoin")
        XCTAssertGreaterThanOrEqual(bar.frame.height, field.frame.height, "the search bar holds its text field")
        screenshot(app, "\(name)-6-search-typing")
        field.typeText("\n")
        XCTAssertTrue(app.staticTexts["People"].waitForExistence(timeout: 10))
        screenshot(app, "\(name)-7-search-results")
    }

    func testDefaultSizeTour() {
        tour(size: Self.defaultSize, name: "large", largest: false)
    }

    func testLargestAccessibilitySizeTour() {
        tour(size: Self.largestSize, name: "ax5", largest: true)
    }
}
