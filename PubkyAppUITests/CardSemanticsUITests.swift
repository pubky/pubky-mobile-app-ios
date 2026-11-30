import XCTest

/// Cards are buttons (VoiceOver, Switch Control, Full Keyboard Access) that open the post, while everything
/// on them that acts on its own stays a separate control. The fixture feed's first post has links, a hashtag,
/// a mention, tag chips and the action pills.
@MainActor
final class CardSemanticsUITests: XCTestCase {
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

    /// The first post's card ("Hello from the fixture feed").
    private func firstCard(_ app: XCUIApplication) -> XCUIElement {
        let card = app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label CONTAINS %@", "Hello from the fixture feed")).firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 15))
        return card
    }

    private func assertOnFeed(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertFalse(element(app, "screen.postDetail").exists, "the control took the tap, the card did not open", file: file, line: line)
    }

    // MARK: Semantics

    func testACardIsAButtonWithALabel() {
        let app = launch()
        let open = firstCard(app).buttons["post.open"]
        XCTAssertTrue(open.exists, "the card is a button")
        XCTAssertEqual(open.elementType, .button)
        XCTAssertTrue(open.label.hasPrefix("Post by Fixture Author, "), open.label)
        XCTAssertTrue(open.isEnabled)
    }

    func testEveryControlOnTheCardIsSeparatelyReachable() {
        let app = launch()
        let card = firstCard(app)
        for label in ["Open profile of Fixture Author", "Tag pubky, 3", "Tag bitcoin, 21", "Add tag", "2 replies", "0 reposts", "Save post", "More"] {
            XCTAssertTrue(card.buttons[label].exists, "\(label) is its own control")
        }
        XCTAssertTrue(card.buttons["2 tags"].exists)
    }

    // MARK: Touch

    func testTappingTheEmptyPaddingOfACardOpensThePost() {
        let app = launch()
        let card = firstCard(app)
        // The top-left corner: inside the card's padding, over no control and no text.
        card.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: 8, dy: 8)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["First reply."].waitForExistence(timeout: 10))
    }

    func testTappingTheTextOpensThePost() {
        let app = launch()
        let text = app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Hello from the fixture feed")).firstMatch
        XCTAssertTrue(text.waitForExistence(timeout: 15))
        text.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
    }

    func testTappingTheAuthorOpensTheProfileNotThePost() {
        let app = launch()
        firstCard(app).buttons["Open profile of Fixture Author"].tap()
        XCTAssertTrue(element(app, "screen.userProfile").waitForExistence(timeout: 10))
        assertOnFeed(app)
    }

    func testATagChipTogglesTheTagWithoutOpeningThePost() {
        let app = launch()
        let card = firstCard(app)
        card.buttons["Tag pubky, 3"].tap()
        XCTAssertTrue(card.buttons["Tag pubky, 4"].waitForExistence(timeout: 10), "the viewer's tag was added")
        assertOnFeed(app)
    }

    /// The pill only reveals the tags (web `PostInlineTagsActions`): the field is there but not focused, so no
    /// keyboard comes up, and each tag is listed with its taggers. A second tap goes back to the chips.
    func testTheTagPillRevealsTheTagsWithoutTheKeyboard() {
        let app = launch()
        let card = firstCard(app)
        XCTAssertTrue(card.buttons["Add tag"].exists, "collapsed, the \"+\" is there")
        XCTAssertFalse(element(app, "tag.addField").exists, "collapsed, the field is not")

        card.buttons["2 tags"].tap()
        XCTAssertTrue(element(app, "tag.addField").waitForExistence(timeout: 5), "the field is revealed")
        XCTAssertEqual(app.keyboards.count, 0, "the pill must not focus the field")
        XCTAssertTrue(card.buttons["Search #pubky"].waitForExistence(timeout: 10), "each tag has its row")
        XCTAssertTrue(card.buttons["Search #bitcoin"].exists)
        let profiles = card.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Open profile of "))
        XCTAssertGreaterThanOrEqual(profiles.count, 3, "the author, and a tagger on each row")
        XCTAssertFalse(card.buttons["Add tag"].exists, "the panel replaces the chips")
        assertOnFeed(app)

        // The open panel pushes the pill down, towards the floating bar.
        let pill = card.buttons["2 tags"]
        app.scroll(to: pill)
        pill.tap()
        XCTAssertTrue(element(app, "tag.addField").waitForNonExistence(timeout: 5), "a second tap collapses it")
        XCTAssertTrue(card.buttons["Add tag"].waitForExistence(timeout: 5), "the chips are back")
        assertOnFeed(app)
    }

    func testTheReplyPillComposesWithoutOpeningThePost() {
        let app = launch()
        firstCard(app).buttons["2 replies"].tap()
        XCTAssertTrue(app.textViews["composer.text"].waitForExistence(timeout: 10))
        XCTAssertFalse(element(app, "screen.postDetail").exists)
    }

    func testTheMenuOpensWithoutOpeningThePost() {
        let app = launch()
        firstCard(app).buttons["More"].tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForExistence(timeout: 5))
        assertOnFeed(app)
    }

    func testALinkInTheTextIsItsOwnControl() {
        let app = launch()
        let card = firstCard(app)
        let link = card.links["pubky.app"]
        XCTAssertTrue(link.waitForExistence(timeout: 5), "a link in the text is exposed on its own")
        link.tap()
        XCTAssertTrue(app.staticTexts["Leave Pubky?"].waitForExistence(timeout: 5), "it asked before leaving, like any link")
        assertOnFeed(app)
    }

    func testAHashtagInTheTextOpensItsFeedNotThePost() {
        let app = launch()
        let hashtag = firstCard(app).links["#pubky"]
        XCTAssertTrue(hashtag.waitForExistence(timeout: 5))
        hashtag.tap()
        XCTAssertTrue(element(app, "screen.tagFeed").waitForExistence(timeout: 10))
        assertOnFeed(app)
    }

    // MARK: Previews and collections

    func testARepostPreviewIsAButtonThatOpensTheOriginal() {
        let app = launch()
        let preview = element(app, "post.repostPreview")
        app.scroll(to: preview)
        let open = preview.buttons["post.open"]
        XCTAssertTrue(open.exists)
        XCTAssertTrue(open.label.hasPrefix("Original post by "), open.label)
        preview.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: 6, dy: 6)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "A picture is worth")).firstMatch.waitForExistence(timeout: 10), "the original, not the repost")
    }

    func testACollectionCardIsAButtonThatOpensTheCollection() {
        let app = launch()
        let open = app.buttons["Collection Lightning Leaders, 2 posts"]
        app.scroll(to: open)
        open.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: 8, dy: 8)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "collection.items").waitForExistence(timeout: 10))
    }
}
