import XCTest

/// Writing an article over the `restored` fixture: the composer's article mode, its four parts, the preview, a cover
/// (`-uiArticleSampleCover` stands in for the photo picker) and the publish blockers.
@MainActor
final class ArticleComposeUITests: XCTestCase {
    private let bodyText = "A paragraph from the fixture article."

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

    /// Taps Add article and waits for the article editor's body.
    private func startArticle(_ app: XCUIApplication) {
        let button = app.buttons["composer.articleButton"]
        XCTAssertTrue(button.waitForExistence(timeout: 5), "the toolbar offers Add article")
        button.tap()
        XCTAssertTrue(app.textViews["composer.articleBody"].waitForExistence(timeout: 10), "the article editor opens on its body")
    }

    private func segment(_ app: XCUIApplication, _ label: String) -> XCUIElement {
        app.segmentedControls.buttons[label]
    }

    private func typeBody(_ app: XCUIApplication, _ text: String) {
        segment(app, "Content").tap()
        let body = app.textViews["composer.articleBody"]
        XCTAssertTrue(body.waitForExistence(timeout: 5))
        body.tap()
        body.typeText(text)
    }

    private func typeTitle(_ app: XCUIApplication, _ text: String) {
        segment(app, "Title").tap()
        let title = app.textFields["composer.articleTitle"]
        XCTAssertTrue(title.waitForExistence(timeout: 5), "the Title part")
        title.tap()
        title.typeText(text)
    }

    private func publish(_ app: XCUIApplication) {
        let button = app.buttons["composer.post"]
        XCTAssertTrue(button.waitForExistence(timeout: 5))
        XCTAssertTrue(button.isEnabled, "Publish Article is enabled once there is a title and a body")
        button.tap()
    }

    /// The first post card in the list, whoever wrote it.
    private func firstCard(_ app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
    }

    // MARK: Journeys

    func testAddArticleOpensTheArticleEditor() {
        let app = launch()
        openNewPost(app)
        startArticle(app)

        XCTAssertTrue(app.navigationBars["New Article"].exists, "the sheet is titled for an article")
        for label in ["Content", "Title", "Header", "Preview"] {
            XCTAssertTrue(segment(app, label).exists, "the \(label) part")
        }
        let publish = app.buttons["composer.post"]
        XCTAssertEqual(publish.label, "Publish Article")
        XCTAssertFalse(publish.isEnabled, "no title and no body yet")
        XCTAssertFalse(app.buttons["composer.articleButton"].exists, "an article cannot be started twice")
        XCTAssertFalse(app.buttons["composer.photoButton"].exists, "the cover is picked in Header")
        XCTAssertFalse(app.buttons["composer.mentionButton"].exists, "there are no mentions in an article")
        XCTAssertTrue(app.textFields["composer.tagField"].exists, "tags stay")
        XCTAssertFalse(app.textViews["composer.text"].exists, "the post's text view is gone")
        let tagField = app.textFields["composer.tagField"]
        let body = app.textViews["composer.articleBody"]
        XCTAssertEqual(tagField.frame.minX, body.frame.minX, accuracy: 1, "the tags line up with the editor, with no avatar to clear: \(tagField.frame) vs \(body.frame)")
    }

    func testAnArticleIsPublishedAndShowsAsAnArticleCard() {
        let app = launch()
        openNewPost(app)
        startArticle(app)
        typeBody(app, bodyText)
        XCTAssertFalse(app.buttons["composer.post"].isEnabled, "a body without a title")
        typeTitle(app, "Fixture article title")

        publish(app)
        XCTAssertTrue(app.staticTexts["Post published"].waitForExistence(timeout: 10), "the confirmation banner")
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "the sheet closed")

        let card = firstCard(app)
        XCTAssertTrue(card.staticTexts["Fixture article title"].waitForExistence(timeout: 10), "the first card is the article, by its title")
        XCTAssertTrue(card.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", bodyText)).firstMatch.exists, "with its first paragraph")
    }

    func testThePreviewShowsWhatWillBePublished() {
        let app = launch()
        openNewPost(app)
        startArticle(app)

        segment(app, "Preview").tap()
        XCTAssertTrue(app.staticTexts["Untitled article"].waitForExistence(timeout: 5), "no title yet")
        XCTAssertTrue(app.staticTexts["Nothing to preview yet."].exists, "and no body")

        typeBody(app, bodyText)
        typeTitle(app, "Previewed title")
        segment(app, "Preview").tap()
        XCTAssertTrue(app.staticTexts["Previewed title"].waitForExistence(timeout: 5), "the typed title")
        XCTAssertTrue(app.staticTexts[bodyText].exists, "and the typed body")
        XCTAssertFalse(app.staticTexts["Untitled article"].exists)
        XCTAssertFalse(app.staticTexts["Nothing to preview yet."].exists)
    }

    func testStartingAnArticleDropsThePhotos() {
        let app = launch(["-uiAttachSampleImage"])
        openNewPost(app)
        let attachment = element(app, "composer.attachment.0")
        XCTAssertTrue(attachment.waitForExistence(timeout: 10), "the sample photo is in the draft")

        startArticle(app)
        XCTAssertTrue(element(app, "composer.error").waitForExistence(timeout: 5), "the notice")
        XCTAssertTrue(app.staticTexts["Articles support one cover image"].exists)
        XCTAssertFalse(attachment.exists, "the photo is gone from the draft")
    }

    func testAnArticleWithACoverPublishes() {
        let app = launch(["-uiArticleSampleCover"])
        openNewPost(app)
        startArticle(app)
        segment(app, "Header").tap()
        let add = app.buttons["composer.cover.add"]
        XCTAssertTrue(add.waitForExistence(timeout: 5), "the empty cover slot")
        add.tap()
        XCTAssertTrue(element(app, "composer.cover").waitForExistence(timeout: 10), "the cover is in the slot")
        XCTAssertTrue(app.buttons["composer.cover.remove"].exists, "with its Remove image button")
        XCTAssertFalse(add.exists, "the slot holds one image")

        typeBody(app, bodyText)
        typeTitle(app, "An article with a cover")
        publish(app)
        XCTAssertTrue(app.staticTexts["Post published"].waitForExistence(timeout: 15), "the confirmation banner")
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "the sheet closed")

        let card = firstCard(app)
        XCTAssertTrue(card.staticTexts["An article with a cover"].waitForExistence(timeout: 10))
        let cover = card.descendants(matching: .any).matching(NSPredicate(format: "label == %@", "Cover image")).firstMatch
        XCTAssertTrue(cover.waitForExistence(timeout: 10), "the card shows the cover")
    }

    func testAHandTypedAttachmentReferenceIsRefused() {
        let app = launch()
        openNewPost(app)
        startArticle(app)
        typeBody(app, "![x](attachment:0)")
        typeTitle(app, "Refused")

        publish(app)
        let message = "Articles cannot link files as attachment references directly. Remove them or insert the file again."
        XCTAssertTrue(app.staticTexts[message].waitForExistence(timeout: 5), "the web's message")
        XCTAssertTrue(element(app, "screen.composer").exists, "the sheet stays open")
        XCTAssertTrue(app.buttons["composer.post"].isEnabled, "and can try again")

        typeBody(app, " more")
        XCTAssertTrue(app.staticTexts[message].waitForNonExistence(timeout: 5), "an edit clears it")
    }
}
