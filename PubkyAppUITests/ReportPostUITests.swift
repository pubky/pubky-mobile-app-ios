import XCTest

/// Reporting a post from its More menu over the `restored` fixture. The fake web app accepts every report (or, with
/// `-uiFailSupportRequests n`, refuses the first n), so nothing here reaches the real support desk.
@MainActor
final class ReportPostUITests: XCTestCase {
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

    /// The card whose text contains `fragment`.
    private func card(_ app: XCUIApplication, containing fragment: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    private func openMenu(_ app: XCUIApplication, ofCardContaining text: String) {
        let menu = card(app, containing: text).buttons["post.menu"]
        app.scroll(to: menu)
        menu.tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForExistence(timeout: 5), "the menu of \(text)")
    }

    private func dismissMenu(_ app: XCUIApplication) {
        // A tap outside the menu closes it.
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.08)).tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForNonExistence(timeout: 5))
    }

    /// Opens the report sheet of somebody else's post.
    private func openReport(_ app: XCUIApplication) {
        openMenu(app, ofCardContaining: "Hello from the fixture feed")
        let item = app.buttons["Report post"]
        XCTAssertTrue(item.waitForExistence(timeout: 5), "somebody else's post offers a report")
        item.tap()
        XCTAssertTrue(element(app, "screen.reportPost").waitForExistence(timeout: 10))
    }

    /// Picks `issue`, continues, and types `reason`.
    private func fill(_ app: XCUIApplication, issue: String, reason: String) {
        let issueRow = app.buttons["report.issue.\(issue)"]
        XCTAssertTrue(issueRow.waitForExistence(timeout: 5))
        issueRow.tap()
        app.buttons["report.continue"].tap()
        let field = element(app, "report.reason")
        XCTAssertTrue(field.waitForExistence(timeout: 5), "the reason step")
        field.tap()
        field.typeText(reason)
    }

    func testReportingSomebodyElsesPostSendsItAndThanks() {
        let app = launch()
        openReport(app)

        XCTAssertTrue(app.staticTexts["What sort of issue are you reporting?"].exists)
        let continueButton = app.buttons["report.continue"]
        XCTAssertFalse(continueButton.isEnabled, "nothing picked yet")
        app.buttons["report.issue.harassment"].tap()
        XCTAssertTrue(continueButton.isEnabled)
        continueButton.tap()

        XCTAssertTrue(app.staticTexts["Please describe the reason why you're reporting this post."].waitForExistence(timeout: 5))
        XCTAssertEqual(element(app, "report.counter").label, "0/1000")
        XCTAssertFalse(app.buttons["report.submit"].isEnabled, "no reason yet")
        let field = element(app, "report.reason")
        field.tap()
        field.typeText("Spam and threats")
        XCTAssertEqual(element(app, "report.counter").label, "16/1000")
        XCTAssertTrue(app.buttons["report.submit"].isEnabled)
        app.buttons["report.submit"].tap()

        XCTAssertTrue(app.staticTexts["Your report will be reviewed soon. Thank you."].waitForExistence(timeout: 10), "the thanks")
        app.buttons["report.done"].tap()
        XCTAssertTrue(element(app, "screen.reportPost").waitForNonExistence(timeout: 5), "the sheet is gone")
    }

    func testOwnPostsOfferNoReport() {
        let app = launch()
        openMenu(app, ofCardContaining: "Hello from the fixture feed")
        XCTAssertTrue(app.buttons["Report post"].exists, "somebody else's post")
        dismissMenu(app)

        openMenu(app, ofCardContaining: "Second author checking in.")
        XCTAssertFalse(app.buttons["Report post"].exists, "the viewer's own post is not reported")
        dismissMenu(app)
    }

    func testARefusedReportKeepsTheReasonAndSendsOnTheNextTry() {
        let app = launch(["-uiFailSupportRequests", "1"])
        openReport(app)
        fill(app, issue: "harassment", reason: "Spam and threats")
        app.buttons["report.submit"].tap()

        let error = element(app, "report.error")
        XCTAssertTrue(error.waitForExistence(timeout: 10), "the refusal is shown")
        XCTAssertEqual(error.label, "Could not submit report. Try again.")
        XCTAssertEqual(element(app, "report.reason").value as? String, "Spam and threats", "the text is kept")

        app.buttons["report.submit"].tap()
        XCTAssertTrue(app.staticTexts["Your report will be reviewed soon. Thank you."].waitForExistence(timeout: 10), "the second try is accepted")
    }

    func testCopyrightOpensTheWebFormInsteadOfSending() {
        let app = launch()
        openReport(app)
        app.buttons["report.issue.copyright"].tap()
        app.buttons["report.continue"].tap()

        XCTAssertTrue(element(app, "screen.reportPost").waitForNonExistence(timeout: 10), "the sheet closes: there is nothing to write")
        XCTAssertTrue(app.staticTexts["Leave Pubky?"].waitForExistence(timeout: 5), "the web form opens through the app's link confirmation")
        XCTAssertTrue(app.staticTexts["https://pubky.app/copyright"].exists)

        // A sheet with Cancel on some runtimes, a popover (tap outside) on others.
        if app.buttons["Cancel"].exists {
            app.buttons["Cancel"].tap()
        } else {
            app.otherElements["PopoverDismissRegion"].firstMatch.tap()
        }
        XCTAssertTrue(app.staticTexts["Leave Pubky?"].waitForNonExistence(timeout: 5))
    }
}
