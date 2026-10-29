import XCTest

/// Composing journeys over the `restored` fixture: a signed-in account, the fixture feed and a fake
/// homeserver that accepts every write (or, with `-uiFailPostWrites n`, fails the first n post writes).
@MainActor
final class ComposeJourneyUITests: XCTestCase {
    private func launch(fixture: String = "restored", _ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", fixture] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    private func text(_ app: XCUIApplication, containing fragment: String) -> XCUIElement {
        app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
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

    private func post(_ app: XCUIApplication) {
        let button = app.buttons["composer.post"]
        XCTAssertTrue(button.waitForExistence(timeout: 5))
        XCTAssertTrue(button.isEnabled, "Post is enabled once there is something to say")
        button.tap()
    }

    private func assertComposerClosed(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "the sheet closed", file: file, line: line)
    }

    /// The first post card in the list, whoever wrote it.
    private func firstCard(_ app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
    }

    // MARK: Home button

    func testHomeButtonComposesAPostThatLandsOnTopOfTheFeed() {
        let app = launch()
        let field = openNewPost(app)
        XCTAssertFalse(app.buttons["composer.post"].isEnabled, "nothing to post yet")

        field.typeText("Shipping the composer #composetest")
        XCTAssertTrue(element(app, "composer.derivedTag.composetest").waitForExistence(timeout: 5), "the hashtag shows as a tag chip")

        // One explicit tag through the toolbar's tag button, then back to the text.
        app.buttons["composer.tagButton"].tap()
        let tagField = app.textFields["composer.tagField"]
        XCTAssertTrue(tagField.waitForExistence(timeout: 5))
        tagField.typeText("Art\n")
        XCTAssertTrue(element(app, "composer.tag.art").waitForExistence(timeout: 5), "lower-cased chip")

        post(app)
        // The banner first: it is gone four seconds after it shows, which the card checks below can outlast.
        XCTAssertTrue(app.staticTexts["Post published"].waitForExistence(timeout: 10), "the confirmation banner")
        assertComposerClosed(app)

        let card = firstCard(app)
        XCTAssertTrue(card.staticTexts["Satoshi"].waitForExistence(timeout: 10), "the viewer's own post is the first card")
        XCTAssertTrue(card.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Shipping the composer")).firstMatch.exists)
        XCTAssertTrue(card.buttons["Tag art, 1"].exists && card.buttons["Tag composetest, 1"].exists, "explicit and hashtag tags, as written")
    }

    func testViewOnTheBannerOpensTheNewPostBeforeNexusHasIt() {
        let app = launch()
        openNewPost(app).typeText("Only local for now")
        post(app)
        let view = app.buttons["publish.notice.view"]
        XCTAssertTrue(view.waitForExistence(timeout: 10))
        view.tap()

        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(text(app, containing: "Only local for now").waitForExistence(timeout: 10), "seeded with the local copy")
        XCTAssertTrue(app.staticTexts["No replies yet."].waitForExistence(timeout: 10), "a missing replies stream is not an error")
        XCTAssertTrue(app.buttons["postDetail.replyBar"].exists, "and it can be replied to")
    }

    func testThePublishedPostShowsOnTheOwnProfile() {
        let app = launch()
        openNewPost(app).typeText("Visible on my profile")
        post(app)
        assertComposerClosed(app)

        app.buttons["home.profile"].tap()
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
        XCTAssertTrue(text(app, containing: "Visible on my profile").waitForExistence(timeout: 10), "the overview's latest posts")
    }

    // MARK: Repost pill

    /// The pill reposts the card's post; on the viewer's own plain repost it reposts the original instead (web
    /// `getDisplayedPostId`), whose count already shows the repost.
    func testRepostPillRepostsAndTheOwnRepostActsOnTheOriginal() {
        let app = launch()
        let original = firstCard(app)
        XCTAssertTrue(original.waitForExistence(timeout: 15))
        let pill = original.buttons["post.repost"]
        XCTAssertTrue(pill.waitForExistence(timeout: 10))
        XCTAssertEqual(pill.label, "0 reposts")
        pill.tap()

        XCTAssertTrue(app.navigationBars["Repost"].waitForExistence(timeout: 10))
        let preview = element(app, "composer.repostPreview")
        XCTAssertTrue(preview.waitForExistence(timeout: 5))
        XCTAssertTrue(preview.label.hasPrefix("Reposting Fixture Author: Hello from the fixture feed"), preview.label)
        XCTAssertFalse(element(app, "screen.postDetail").exists, "the pill reposts, it does not navigate")
        post(app)
        XCTAssertTrue(element(app, "publish.notice").staticTexts["Reposted"].waitForExistence(timeout: 10), "the banner, before it goes")
        assertComposerClosed(app)

        // The viewer's repost is the first card now; its pill acts on the original, counted once.
        let repost = firstCard(app)
        XCTAssertTrue(repost.staticTexts["Satoshi"].waitForExistence(timeout: 10), "the viewer's own repost")
        let ownPill = repost.buttons["post.repost"]
        XCTAssertEqual(ownPill.label, "1 reposts", "the original's count with the new repost")
        XCTAssertTrue(repost.buttons["Tag pubky, 3"].exists && repost.buttons["2 replies"].exists, "its tags and replies are the original's too")
        // The repost card is taller than the original's: bring its pills above the floating bar (which `isHittable`
        // does not see) before tapping.
        let bar = element(app, "home.bottomBar").buttons.firstMatch
        func clearOfTheBar() -> Bool { ownPill.isHittable && (!bar.exists || ownPill.frame.maxY <= bar.frame.minY) }
        for _ in 0..<3 where !clearOfTheBar() {
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.6))
                .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4)))
        }
        XCTAssertTrue(clearOfTheBar(), "\(ownPill.frame) vs the bar's \(bar.frame)")
        ownPill.tap()
        XCTAssertTrue(preview.waitForExistence(timeout: 10))
        XCTAssertTrue(preview.label.hasPrefix("Reposting Fixture Author: Hello from the fixture feed"), "the original, not the repost: \(preview.label)")
        app.buttons["composer.cancel"].tap()
        assertComposerClosed(app)

        // The card opens the original too, with its thread: the "Reposted" line, not the preview, which always does.
        let header = repost.staticTexts["Reposted"]
        for _ in 0..<3 where !header.isHittable {
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4))
                .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.6)))
        }
        header.tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["First reply."].waitForExistence(timeout: 10), "the original's replies, not the repost's")
    }

    // MARK: Reply pill

    func testReplyPillOpensTheReplyComposerAndPublishesWithABanner() {
        let app = launch()
        let pill = app.buttons["post.reply"].firstMatch
        XCTAssertTrue(pill.waitForExistence(timeout: 15))
        XCTAssertEqual(pill.label, "2 replies")
        pill.tap()

        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        XCTAssertTrue(app.navigationBars["Reply"].exists)
        XCTAssertTrue(element(app, "composer.parent").exists, "the post being answered")
        XCTAssertFalse(element(app, "screen.postDetail").exists, "the pill replies, it does not navigate")
        field.typeText("Thanks for sharing")
        post(app)
        assertComposerClosed(app)

        XCTAssertTrue(app.staticTexts["Reply published"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["3 replies"].firstMatch.waitForExistence(timeout: 5), "the card counts it at once")
    }

    func testTappingTheCardStillOpensTheDetail() {
        let app = launch()
        XCTAssertTrue(text(app, containing: "Hello from the fixture feed").waitForExistence(timeout: 15))
        // The first words: the middle of this two-line text can land on the mention link.
        text(app, containing: "Hello from the fixture feed").coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["First reply."].waitForExistence(timeout: 10))
    }

    // MARK: Reply bar

    func testReplyFromThePostDetailShowsInTheThread() {
        let app = launch()
        XCTAssertTrue(text(app, containing: "Hello from the fixture feed").waitForExistence(timeout: 15))
        // The first words: the middle of this two-line text can land on the mention link.
        text(app, containing: "Hello from the fixture feed").coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Second reply."].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS[c] %@", "Replies · 2")).firstMatch.exists)

        let bar = app.buttons["postDetail.replyBar"]
        XCTAssertTrue(bar.waitForExistence(timeout: 5))
        XCTAssertTrue(bar.label.hasPrefix("Reply to Fixture Author"))
        // The bar's own container includes the gradient that fades content out above its buttons.
        XCTAssertLessThanOrEqual(bar.frame.maxY, app.buttons["Home"].frame.minY, "the reply bar sits above the floating bottom bar")
        bar.tap()

        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.typeText("A reply from the detail")
        post(app)
        assertComposerClosed(app)

        XCTAssertTrue(app.staticTexts["A reply from the detail"].waitForExistence(timeout: 10), "in the thread")
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS[c] %@", "Replies · 3")).firstMatch.exists, "the title counts it")
        XCTAssertTrue(app.buttons["3 replies"].firstMatch.exists, "so does the post")
        XCTAssertFalse(app.staticTexts["Reply published"].exists, "the reply is in front of the reader: no banner")
    }

    // MARK: Cancel

    func testCancelWithNothingTypedClosesAtOnce() {
        let app = launch()
        openNewPost(app)
        app.buttons["composer.cancel"].tap()
        assertComposerClosed(app)
        XCTAssertFalse(app.buttons["composer.discard"].firstMatch.exists, "no question when there is nothing to lose")
    }

    func testCancelWithContentAsksToDiscard() {
        let app = launch()
        let field = openNewPost(app)
        field.typeText("Half a thought")

        app.buttons["composer.cancel"].tap()
        XCTAssertTrue(app.staticTexts["Discard post?"].waitForExistence(timeout: 5))
        let keep = app.buttons["composer.keepEditing"].firstMatch
        XCTAssertTrue(keep.waitForExistence(timeout: 5))
        keep.tap()
        XCTAssertTrue(app.buttons["composer.discard"].firstMatch.waitForNonExistence(timeout: 5))
        XCTAssertTrue(element(app, "screen.composer").exists, "still composing")
        XCTAssertEqual(app.textViews["composer.text"].value as? String, "Half a thought", "nothing lost")

        app.buttons["composer.cancel"].tap()
        XCTAssertTrue(app.buttons["composer.discard"].firstMatch.waitForExistence(timeout: 5))
        app.buttons["composer.discard"].firstMatch.tap()
        assertComposerClosed(app)
        XCTAssertFalse(app.staticTexts["Post published"].exists)
        XCTAssertTrue(app.buttons["home.compose"].waitForExistence(timeout: 5), "back on Home")
    }

    // MARK: Failure and retry

    func testAFailedPublishKeepsTheTextAndRetrySucceeds() {
        let app = launch(["-uiFailPostWrites", "1"])
        openNewPost(app).typeText("Try me twice")
        post(app)

        let error = element(app, "composer.error")
        XCTAssertTrue(error.waitForExistence(timeout: 10))
        XCTAssertEqual(error.label, "Could not create post. Try again.")
        XCTAssertEqual(app.textViews["composer.text"].value as? String, "Try me twice", "the text is intact")
        XCTAssertFalse(app.staticTexts["Post published"].exists)

        post(app)
        assertComposerClosed(app)
        XCTAssertTrue(app.staticTexts["Post published"].waitForExistence(timeout: 5))
        XCTAssertTrue(firstCard(app).staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Try me twice")).firstMatch.waitForExistence(timeout: 10))
    }

    func testPublishingAfterTheRingKeySignInUsesTheSessionItPersisted() {
        let app = launch(fixture: "authenticated", ["-uiRingKeys", "default"])
        // The fixture viewer (`SDKFixtures.pubky`), as Pubky Ring shares it.
        let viewer = app.buttons["signIn.ring.8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo"]
        XCTAssertTrue(viewer.waitForExistence(timeout: 10))
        viewer.tap()
        openNewPost(app).typeText("Signed in a moment ago")
        post(app)
        assertComposerClosed(app)
        XCTAssertTrue(app.staticTexts["Post published"].waitForExistence(timeout: 5))
        XCTAssertTrue(firstCard(app).staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Signed in a moment ago")).firstMatch.waitForExistence(timeout: 10))
    }

    // MARK: Mentions

    func testASuggestedMentionIsWrittenAsThePubkyID() {
        let app = launch()
        let field = openNewPost(app)
        field.typeText("Hi @Fix")
        let suggestion = element(app, "mentionSuggestion.0")
        XCTAssertTrue(suggestion.waitForExistence(timeout: 10))
        suggestion.tap()

        let value = app.textViews["composer.text"].value as? String
        XCTAssertEqual(value, "Hi pubkyihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy ")
        XCTAssertTrue(element(app, "mentionSuggestions").waitForNonExistence(timeout: 5), "the list closes")
    }
}
