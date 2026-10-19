import XCTest

/// Editing your own posts over the `restored` fixture with `-uiEditFixtures`: the feed starts with a short post and an
/// article of the viewer's. The fake homeserver accepts every write (or, with `-uiFailPostWrites n`, fails the first n).
@MainActor
final class PostEditUITests: XCTestCase {
    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-uiEditFixtures"] + extra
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

    private func dismissMenu(_ app: XCUIApplication) {
        // A tap outside the menu closes it.
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.08)).tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForNonExistence(timeout: 5))
    }

    /// Opens Edit post from the menu of the card with `text` and waits for the composer.
    private func openEdit(_ app: XCUIApplication, cardContaining text: String, file: StaticString = #filePath, line: UInt = #line) {
        let menu = card(app, containing: text).buttons["post.menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 15), "the menu of \(text)", file: file, line: line)
        menu.tap()
        let item = app.buttons["Edit post"]
        XCTAssertTrue(item.waitForExistence(timeout: 5), "Edit post is in the menu", file: file, line: line)
        item.tap()
        XCTAssertTrue(element(app, "screen.composer").waitForExistence(timeout: 10), "the composer opens", file: file, line: line)
    }

    private func submit(_ app: XCUIApplication, label: String) {
        let button = app.buttons["composer.post"]
        XCTAssertTrue(button.waitForExistence(timeout: 5))
        XCTAssertEqual(button.label, label)
        XCTAssertTrue(button.isEnabled)
        button.tap()
    }

    // MARK: Menu

    func testTheMenuOffersEditOnTheViewersOwnPostsOnly() {
        let app = launch()
        let mine = card(app, containing: "A post I will edit").buttons["post.menu"]
        XCTAssertTrue(mine.waitForExistence(timeout: 15))
        mine.tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["Edit post"].exists, "their own post")
        XCTAssertTrue(app.buttons["Delete post"].exists)
        dismissMenu(app)

        let theirs = card(app, containing: "Hello from the fixture feed").buttons["post.menu"]
        app.scroll(to: theirs)
        theirs.tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["Edit post"].exists, "somebody else's post is not theirs to edit")
        dismissMenu(app)
    }

    // MARK: Editing

    func testEditingAPostUpdatesItsCard() {
        let app = launch()
        openEdit(app, cardContaining: "A post I will edit")

        XCTAssertTrue(app.navigationBars["Edit Post"].exists, "the sheet is titled for an edit")
        XCTAssertFalse(app.buttons["composer.tagButton"].exists, "an edit writes no tags")
        XCTAssertFalse(app.buttons["composer.photoButton"].exists)
        XCTAssertFalse(app.buttons["composer.articleButton"].exists)
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        XCTAssertEqual(field.value as? String, "A post I will edit", "the composer opens on the post's text")

        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "A post I will edit".count))
        field.typeText("An edited post")
        submit(app, label: "Edit")

        XCTAssertTrue(app.staticTexts["Post updated"].waitForExistence(timeout: 10), "the confirmation banner")
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "the sheet closed")
        XCTAssertTrue(card(app, containing: "An edited post").waitForExistence(timeout: 10), "the card shows the edit at once")
        XCTAssertFalse(app.staticTexts["A post I will edit"].exists, "and not the old text")
        XCTAssertFalse(app.buttons["publish.notice.view"].exists, "there is nothing to view")
    }

    func testAFailedEditKeepsTheTextAndRetrySucceeds() {
        let app = launch(["-uiFailPostWrites", "1"])
        openEdit(app, cardContaining: "A post I will edit")
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.typeText(" again")
        submit(app, label: "Edit")

        let message = element(app, "composer.error")
        XCTAssertTrue(message.waitForExistence(timeout: 10), "the failure shows in the composer")
        XCTAssertEqual(message.label, "Could not update post. Try again.")
        XCTAssertTrue(element(app, "screen.composer").exists, "the sheet stays open")
        XCTAssertEqual(field.value as? String, "A post I will edit again", "with the text intact")

        submit(app, label: "Edit")
        XCTAssertTrue(app.staticTexts["Post updated"].waitForExistence(timeout: 10), "the retry works")
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10))
        XCTAssertTrue(card(app, containing: "A post I will edit again").waitForExistence(timeout: 10))
    }

    func testEditingAnArticleKeepsItAnArticle() {
        let app = launch()
        let articleMenu = card(app, containing: "An article I will edit").buttons["post.menu"]
        app.scroll(to: articleMenu)
        openEdit(app, cardContaining: "An article I will edit")

        XCTAssertTrue(app.navigationBars["Edit Article"].waitForExistence(timeout: 5), "the sheet is titled for an article")
        XCTAssertTrue(app.segmentedControls.buttons["Content"].exists)
        XCTAssertTrue(app.segmentedControls.buttons["Title"].exists)
        XCTAssertTrue(app.segmentedControls.buttons["Preview"].exists)
        XCTAssertFalse(app.segmentedControls.buttons["Header"].exists, "an edit does not change the cover")

        let body = app.textViews["composer.articleBody"]
        XCTAssertTrue(body.waitForExistence(timeout: 5))
        XCTAssertEqual(body.value as? String, "The first paragraph.", "the body is the article's")
        body.typeText(" Edited.")

        app.segmentedControls.buttons["Title"].tap()
        let title = app.textFields["composer.articleTitle"]
        XCTAssertTrue(title.waitForExistence(timeout: 5))
        XCTAssertEqual(title.value as? String, "An article I will edit", "and so is the title")

        submit(app, label: "Publish Article")
        XCTAssertTrue(app.staticTexts["Post updated"].waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10))
        let edited = card(app, containing: "An article I will edit")
        XCTAssertTrue(edited.waitForExistence(timeout: 10), "still an article card, by its title")
        XCTAssertTrue(edited.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "The first paragraph. Edited.")).firstMatch.waitForExistence(timeout: 10), "with the edited paragraph")
    }

    func testCancellingAnEditAsksFirst() {
        let app = launch()
        openEdit(app, cardContaining: "A post I will edit")
        app.buttons["composer.cancel"].tap()

        XCTAssertTrue(app.staticTexts["Discard changes?"].waitForExistence(timeout: 5), "the prefilled text counts as something to lose")
        // iOS 26 shows the dialog as a popover, whose buttons match more than once.
        app.buttons["composer.keepEditing"].firstMatch.tap()
        XCTAssertTrue(element(app, "screen.composer").exists, "Keep editing stays")

        app.buttons["composer.cancel"].tap()
        let discard = app.buttons["composer.discard"].firstMatch
        XCTAssertTrue(discard.waitForExistence(timeout: 5))
        discard.tap()
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "Discard closes it")
        XCTAssertTrue(card(app, containing: "A post I will edit").exists, "and the post is as it was")
        XCTAssertFalse(app.staticTexts["Post updated"].exists)
    }
}
