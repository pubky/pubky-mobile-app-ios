import XCTest

/// Sending feedback from Settings ▸ FAQ and from the discovery drawer's Feedback card, over the `restored` fixture. The
/// fake web app accepts every message (or, with `-uiFailSupportRequests n`, refuses the first n), so nothing here reaches
/// the real support desk.
@MainActor
final class FeedbackUITests: XCTestCase {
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

    /// Settings ▸ FAQ, scrolled to the Send feedback button; opens the form.
    private func openFromSettings(_ app: XCUIApplication) {
        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 15))
        settings.tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        element(app, "settings.tab.help").tap()
        let send = app.buttons["settings.sendFeedback"]
        XCTAssertTrue(send.waitForExistence(timeout: 5))
        for _ in 0..<12 where !send.isHittable { app.swipeUp() }
        XCTAssertTrue(send.isHittable, "the Feedback section, below the FAQ")
        send.tap()
        XCTAssertTrue(element(app, "screen.feedback").waitForExistence(timeout: 10))
    }

    private func type(_ text: String, in app: XCUIApplication) {
        let field = element(app, "feedback.text")
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        field.typeText(text)
    }

    func testFeedbackFromFAQIsSentAndThanked() {
        let app = launch()
        openFromSettings(app)

        type("Love the app", in: app)
        let send = app.buttons["feedback.send"]
        XCTAssertTrue(send.waitForExistence(timeout: 5))
        send.tap()

        XCTAssertTrue(app.staticTexts["Thank you for helping us improve Pubky."].waitForExistence(timeout: 10), "the thanks")
        app.buttons["feedback.done"].tap()
        XCTAssertTrue(element(app, "screen.feedback").waitForNonExistence(timeout: 5), "the sheet is gone")
    }

    func testSendAppearsOnlyWithText() {
        let app = launch()
        openFromSettings(app)
        XCTAssertTrue(element(app, "feedback.text").waitForExistence(timeout: 5))

        let send = app.buttons["feedback.send"]
        XCTAssertFalse(send.exists && send.isEnabled, "nothing to send yet")
        type("   ", in: app)
        XCTAssertFalse(send.exists && send.isEnabled, "spaces are nothing")
        type("Hello", in: app)
        XCTAssertTrue(send.waitForExistence(timeout: 5))
        XCTAssertTrue(send.isEnabled)
    }

    func testClosingWithTextAsksFirst() {
        let app = launch()
        openFromSettings(app)

        type("Half a thought", in: app)
        app.buttons["feedback.cancel"].tap()
        XCTAssertTrue(app.staticTexts["Do you want to close it?"].waitForExistence(timeout: 5), "the question")
        XCTAssertTrue(app.staticTexts["If you do, you will lose the content."].exists)
        app.buttons["feedback.discard"].firstMatch.tap()
        XCTAssertTrue(element(app, "screen.feedback").waitForNonExistence(timeout: 5), "the text is dropped with the sheet")
    }

    func testARefusedFeedbackShowsWhy() {
        let app = launch(["-uiFailSupportRequests", "1"])
        openFromSettings(app)

        type("Love the app", in: app)
        app.buttons["feedback.send"].tap()
        let error = element(app, "feedback.error")
        XCTAssertTrue(error.waitForExistence(timeout: 10), "the refusal is shown")
        XCTAssertEqual(error.label, "Could not submit feedback. Try again.")
        XCTAssertEqual(element(app, "feedback.text").value as? String, "Love the app", "the text is kept")

        app.buttons["feedback.send"].tap()
        XCTAssertTrue(app.staticTexts["Thank you for helping us improve Pubky."].waitForExistence(timeout: 10), "the second try is accepted")
    }

    func testTheDrawersFeedbackCardOpensTheForm() {
        let app = launch()
        let discovery = app.buttons["home.discovery"]
        XCTAssertTrue(discovery.waitForExistence(timeout: 15))
        discovery.tap()
        XCTAssertTrue(element(app, "drawer.discovery").waitForExistence(timeout: 5), "the drawer is open")

        let card = app.buttons["drawer.feedback"]
        XCTAssertTrue(card.waitForExistence(timeout: 5))
        for _ in 0..<4 where !card.isHittable { app.swipeUp() }
        card.tap()
        XCTAssertTrue(element(app, "screen.feedback").waitForExistence(timeout: 10), "the card opens the form")
    }
}
