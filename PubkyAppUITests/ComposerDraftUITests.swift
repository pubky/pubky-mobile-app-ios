import XCTest

/// The composer's draft over the `restored` fixture: what is typed is saved when the app leaves the foreground, and the
/// composer reopens with it at the next launch. `-uiKeepDrafts` lets the draft survive the relaunch (every other launch
/// starts with none, or an earlier journey's would reopen a composer over the next).
@MainActor
final class ComposerDraftUITests: XCTestCase {
    private func launch(keepingDrafts: Bool = false) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"] + (keepingDrafts ? ["-uiKeepDrafts"] : [])
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// Opens the composer from the Home button and waits for the text view.
    @discardableResult
    private func openNewPost(_ app: XCUIApplication) -> XCUIElement {
        let button = app.buttons["home.compose"]
        XCTAssertTrue(button.waitForExistence(timeout: 15), "the Home compose button")
        button.tap()
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10), "the composer opens on its text view")
        return field
    }

    /// Home gesture, then the system's word that the app is no longer in front.
    private func leaveForeground(_ app: XCUIApplication) {
        XCUIDevice.shared.press(.home)
        XCTAssertTrue(app.wait(for: .runningBackground, timeout: 10), "the app is in the background")
    }

    /// The app is killed from the background, as the system or the app switcher would.
    private func kill(_ app: XCUIApplication) {
        leaveForeground(app)
        app.terminate()
    }

    private func assertNoComposer(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(app.buttons["home.compose"].waitForExistence(timeout: 20), "the app is up", file: file, line: line)
        XCTAssertFalse(element(app, "screen.composer").waitForExistence(timeout: 3), "no composer reopens", file: file, line: line)
    }

    // MARK: Coming back

    func testADraftComesBackAfterTheAppIsKilled() {
        let app = launch()
        openNewPost(app).typeText("A thought that survives")
        kill(app)

        let relaunched = launch(keepingDrafts: true)
        let field = relaunched.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 20), "the composer reopens by itself")
        XCTAssertEqual(field.value as? String, "A thought that survives")
        XCTAssertTrue(relaunched.buttons["composer.post"].isEnabled, "and can be posted")
        XCTAssertTrue(relaunched.navigationBars["New post"].exists)
    }

    func testAnArticleDraftComesBackWithItsTitle() {
        let app = launch()
        openNewPost(app)
        let start = app.buttons["composer.articleButton"]
        XCTAssertTrue(start.waitForExistence(timeout: 5))
        start.tap()
        let body = app.textViews["composer.articleBody"]
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        body.typeText("The article body")
        app.segmentedControls.buttons["Title"].tap()
        let title = app.textFields["composer.articleTitle"]
        XCTAssertTrue(title.waitForExistence(timeout: 5))
        title.tap()
        title.typeText("The article title")
        kill(app)

        let relaunched = launch(keepingDrafts: true)
        XCTAssertTrue(relaunched.navigationBars["New Article"].waitForExistence(timeout: 20), "it reopens as an article")
        let restoredBody = relaunched.textViews["composer.articleBody"]
        XCTAssertTrue(restoredBody.waitForExistence(timeout: 10))
        XCTAssertEqual(restoredBody.value as? String, "The article body")
        relaunched.segmentedControls.buttons["Title"].tap()
        let restoredTitle = relaunched.textFields["composer.articleTitle"]
        XCTAssertTrue(restoredTitle.waitForExistence(timeout: 5))
        XCTAssertEqual(restoredTitle.value as? String, "The article title")
    }

    func testAReplyDraftComesBackOnItsPost() {
        let app = launch()
        let pill = app.buttons["post.reply"].firstMatch
        XCTAssertTrue(pill.waitForExistence(timeout: 15), "the first card's reply pill")
        pill.tap()
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.typeText("My reply, half written")
        kill(app)

        let relaunched = launch(keepingDrafts: true)
        let restored = relaunched.textViews["composer.text"]
        XCTAssertTrue(restored.waitForExistence(timeout: 20), "the reply composer reopens")
        XCTAssertEqual(restored.value as? String, "My reply, half written")
        XCTAssertTrue(relaunched.navigationBars["Reply"].exists, "as a reply")
        let parent = element(relaunched, "composer.parent")
        XCTAssertTrue(parent.waitForExistence(timeout: 5), "to the post it answers")
        XCTAssertTrue(parent.label.contains("Hello from the fixture feed"), parent.label)
    }

    // MARK: Staying gone

    func testDiscardingLeavesNoDraft() {
        let app = launch()
        openNewPost(app).typeText("Throw this away")
        leaveForeground(app)
        app.activate()
        XCTAssertTrue(element(app, "screen.composer").waitForExistence(timeout: 10), "back in the composer")

        app.buttons["composer.cancel"].tap()
        // iOS 26 shows the dialog as a popover, whose buttons match more than once.
        let discard = app.buttons["composer.discard"].firstMatch
        XCTAssertTrue(discard.waitForExistence(timeout: 5))
        discard.tap()
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "the sheet closed")
        kill(app)

        assertNoComposer(launch(keepingDrafts: true))
    }

    func testPublishingLeavesNoDraft() {
        let app = launch()
        openNewPost(app).typeText("Out it goes")
        leaveForeground(app)
        app.activate()
        XCTAssertTrue(element(app, "screen.composer").waitForExistence(timeout: 10))

        let post = app.buttons["composer.post"]
        XCTAssertTrue(post.isEnabled)
        post.tap()
        XCTAssertTrue(app.staticTexts["Post published"].waitForExistence(timeout: 10), "the confirmation banner")
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10))
        kill(app)

        assertNoComposer(launch(keepingDrafts: true))
    }
}
