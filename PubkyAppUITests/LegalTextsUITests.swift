import XCTest

/// The Terms of Service and the Privacy Policy, the web's dialogs as sheets in the app, over the `restored` fixture:
/// Settings' legal section opens each and Close dismisses it, a web link in one closes it and asks "Leave Pubky?", and the
/// text grows with Dynamic Type. Fair Access's footer links are in `FairAccessUITests`.
@MainActor
final class LegalTextsUITests: XCTestCase {
    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// Settings ▸ Terms of Service & Privacy, with both buttons on screen.
    private func openLegalSection(_ app: XCUIApplication) {
        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 15))
        settings.tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        element(app, "settings.tab.legal").tap()
        let privacy = app.buttons["settings.legal.privacy"]
        XCTAssertTrue(privacy.waitForExistence(timeout: 5))
        for _ in 0..<6 where !privacy.isHittable { app.swipeUp() }
        XCTAssertTrue(privacy.isHittable)
    }

    /// Half a screen up, without the fling a swipe adds, so nothing scrolls past unseen.
    private func scrollUp(_ app: XCUIApplication) {
        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.8))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.3))
        start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .fast, thenHoldForDuration: 0.1)
    }

    func testSettingsOpensEachTextAndCloseDismissesIt() {
        let app = launch()
        openLegalSection(app)

        app.buttons["settings.legal.terms"].tap()
        let terms = element(app, "screen.legal.terms")
        XCTAssertTrue(terms.waitForExistence(timeout: 5), "the app's own text, not pubky.app/terms")
        XCTAssertTrue(app.staticTexts["Terms of Service"].exists, "the web dialog's title")
        XCTAssertTrue(app.staticTexts["TERMS AND CONDITIONS"].exists)
        XCTAssertTrue(app.staticTexts["Effective Date: January 29, 2026"].exists)
        app.buttons["legal.close"].tap()
        XCTAssertTrue(terms.waitForNonExistence(timeout: 5), "Close dismisses it")

        app.buttons["settings.legal.privacy"].tap()
        let privacy = element(app, "screen.legal.privacy")
        XCTAssertTrue(privacy.waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Privacy Policy"].exists)
        XCTAssertTrue(app.staticTexts["Effective Date: January 29, 2026"].exists)
        XCTAssertTrue(app.staticTexts["SCOPE"].exists)
        app.buttons["legal.close"].tap()
        XCTAssertTrue(privacy.waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.buttons["settings.legal.terms"].isHittable, "back on Settings")
    }

    func testAWebLinkClosesTheTextAndAsksBeforeLeaving() {
        let app = launch()
        openLegalSection(app)
        app.buttons["settings.legal.privacy"].tap()
        let privacy = element(app, "screen.legal.privacy")
        XCTAssertTrue(privacy.waitForExistence(timeout: 5))

        // The FTC's page, under CHILDREN UNDER 18.
        let link = app.links["here"]
        for _ in 0..<40 where !(link.exists && link.isHittable) { scrollUp(app) }
        XCTAssertTrue(link.isHittable, "the link in the text is its own control")
        link.tap()

        XCTAssertTrue(app.staticTexts["Leave Pubky?"].waitForExistence(timeout: 5), "the privacy setting's question, as for any web link")
        XCTAssertFalse(privacy.exists, "asked once the text was closed")
    }

    func testTheTextGrowsWithDynamicType() {
        let app = launch(["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        openLegalSection(app)
        app.buttons["settings.legal.terms"].tap()
        XCTAssertTrue(element(app, "screen.legal.terms").waitForExistence(timeout: 5))
        let heading = app.staticTexts["TERMS AND CONDITIONS"]
        XCTAssertTrue(heading.exists)
        // One line of 16pt text is about 20pt high; at the largest size it is far taller, and it wraps.
        XCTAssertGreaterThan(heading.frame.height, 60, "the text follows Dynamic Type: \(heading.frame.height)pt")
    }
}
