import XCTest

/// What the moderation account flagged, over the `restored` fixture with `-uiModerationFixtures`: a post of the flagged
/// author at the top of the feed, and a plain repost of it under it. The feed is the fake Nexus; nothing here leaves the
/// device.
@MainActor
final class ModerationBlurUITests: XCTestCase {
    private static let flaggedText = "A post the moderator flagged"

    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-uiModerationFixtures"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    private func placeholders(_ app: XCUIApplication) -> XCUIElementQuery {
        app.buttons.matching(identifier: "post.moderated")
    }

    func testAModeratedPostIsBlurredUntilTapped() {
        let app = launch()
        let placeholder = placeholders(app).firstMatch
        XCTAssertTrue(placeholder.waitForExistence(timeout: 15), "the flagged post is a placeholder")
        XCTAssertEqual(placeholder.label, "Post content moderated.")
        XCTAssertFalse(app.staticTexts[Self.flaggedText].exists, "its text is not drawn")

        placeholder.tap()
        XCTAssertTrue(app.staticTexts[Self.flaggedText].firstMatch.waitForExistence(timeout: 5), "tapping shows it")
        XCTAssertFalse(element(app, "screen.postDetail").exists, "the tap showed the post, it did not open it")
    }

    func testTheRepostPreviewOfAModeratedPostIsBlurredAndShowingItShowsBoth() {
        let app = launch()
        let all = placeholders(app)
        XCTAssertTrue(all.firstMatch.waitForExistence(timeout: 15))
        XCTAssertEqual(all.count, 2, "the post itself and the preview of it in the repost")

        // The repost's own placeholder: an index would move once the post's card scrolls out of the tree.
        let preview = element(app, "post.repostPreview").buttons["post.moderated"]
        app.scroll(to: preview)
        preview.tap()
        XCTAssertTrue(app.staticTexts[Self.flaggedText].firstMatch.waitForExistence(timeout: 5))
        XCTAssertFalse(element(app, "screen.postDetail").exists, "and the repost behind the preview did not open")
        // Back at the top, where the post's own card is in the tree again.
        app.swipeDown()
        XCTAssertTrue(app.staticTexts[Self.flaggedText].firstMatch.waitForExistence(timeout: 5))
        XCTAssertEqual(all.count, 0, "one post, shown once: both places show it")
    }

    func testAPostShownOnTheCardIsShownInItsDetail() {
        let app = launch()
        let placeholder = placeholders(app).firstMatch
        XCTAssertTrue(placeholder.waitForExistence(timeout: 15))
        placeholder.tap()
        let text = app.staticTexts[Self.flaggedText].firstMatch
        XCTAssertTrue(text.waitForExistence(timeout: 5))

        text.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts[Self.flaggedText].firstMatch.waitForExistence(timeout: 5), "the detail shows the text")
        XCTAssertEqual(placeholders(app).count, 0, "and no placeholder")
    }

    func testAModeratedCollectionIsBlurredUntilTapped() {
        let app = launch(["-uiModerationCollection"])
        let placeholder = placeholders(app).firstMatch
        XCTAssertTrue(placeholder.waitForExistence(timeout: 15), "the flagged collection is the first card")
        XCTAssertEqual(placeholder.label, "Collection content moderated.")
        XCTAssertFalse(app.buttons["Collection Lightning Leaders, 2 posts"].exists, "the collection card is not drawn")

        placeholder.tap()
        XCTAssertTrue(app.buttons["Collection Lightning Leaders, 2 posts"].waitForExistence(timeout: 5), "tapping shows the collection")
        XCTAssertFalse(element(app, "screen.postDetail").exists, "the tap showed the collection, it did not open it")
    }

    /// The composer says what the card says, not what it hides.
    func testTheReplyComposerDoesNotSayWhatTheModeratedParentHides() {
        let app = launch()
        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 15))
        card.buttons["post.reply"].tap()

        let parent = element(app, "composer.parent")
        XCTAssertTrue(parent.waitForExistence(timeout: 10), "the post being answered")
        XCTAssertEqual(parent.label, "Replying to Flagged Author: Post content moderated.")
        XCTAssertFalse(app.staticTexts[Self.flaggedText].exists, "its text is not drawn either")
    }

    func testTheRepostComposerDoesNotSayWhatTheModeratedOriginalHides() {
        let app = launch()
        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 15))
        card.buttons["post.repost"].tap()

        let preview = element(app, "composer.repostPreview")
        XCTAssertTrue(preview.waitForExistence(timeout: 10), "the post being reposted")
        XCTAssertEqual(preview.label, "Reposting Flagged Author: Post content moderated.")
    }

    func testTurningTheSettingOffShowsModeratedPosts() {
        let app = launch()
        XCTAssertTrue(placeholders(app).firstMatch.waitForExistence(timeout: 15), "blurred to begin with")

        app.buttons["Settings"].tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        element(app, "settings.tab.privacy").tap()
        let toggle = app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS %@", "Blur censored posts or profile pictures")).firstMatch
        XCTAssertTrue(toggle.waitForExistence(timeout: 5))
        toggle.tap()

        app.buttons["Home"].tap()
        XCTAssertTrue(app.staticTexts[Self.flaggedText].firstMatch.waitForExistence(timeout: 10), "shown without a tap")
        XCTAssertEqual(placeholders(app).count, 0)
    }

    /// The flagged author's picture (the fixture image loader serves it offline) is blurred, and the first tap on it shows
    /// it instead of opening the profile; the picture is part of the author button again after that.
    func testAFlaggedProfilePictureIsShownByATapThatDoesNotOpenTheProfile() {
        let app = launch()
        let author = app.buttons["Open profile of Flagged Author"].firstMatch
        XCTAssertTrue(author.waitForExistence(timeout: 15))
        let avatar = author.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0.5)).withOffset(CGVector(dx: 20, dy: 0))

        avatar.tap()
        XCTAssertFalse(element(app, "screen.userProfile").waitForExistence(timeout: 2), "the tap showed the picture, it did not open the profile")

        avatar.tap()
        XCTAssertTrue(element(app, "screen.userProfile").waitForExistence(timeout: 10), "shown now, the picture opens the profile like any other")
    }

    /// On the flagged author's profile the first tap on the blurred picture shows it instead of enlarging it, and the next
    /// tap enlarges it. The card's name opens the profile: a tap on the card's picture would already have shown it.
    func testAFlaggedProfilePictureIsShownByATapBeforeTheNextEnlargesIt() {
        let app = launch()
        let author = app.buttons["Open profile of Flagged Author"].firstMatch
        XCTAssertTrue(author.waitForExistence(timeout: 15))
        author.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0.5)).withOffset(CGVector(dx: 70, dy: 0)).tap()
        XCTAssertTrue(element(app, "screen.userProfile").waitForExistence(timeout: 10))
        let picture = element(app, "profile.avatar.image").firstMatch
        XCTAssertTrue(picture.waitForExistence(timeout: 10), "the fixture image loader serves it offline")
        let zoom = element(app, "profile.avatar.zoom")

        picture.tap()
        XCTAssertFalse(zoom.waitForExistence(timeout: 2), "the tap showed the picture, it did not enlarge it")

        picture.tap()
        XCTAssertTrue(zoom.waitForExistence(timeout: 5), "shown now, the picture enlarges like any other")
    }
}
