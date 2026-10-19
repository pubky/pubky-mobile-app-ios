import XCTest

/// Tombstones and deleting your own posts over the `restored` fixture with `-uiDeletionFixtures`: the feed
/// starts with a post of the viewer's that nothing points at, one of theirs with a tag, and somebody else's
/// tombstone with a reply under it. The fake homeserver accepts every write (or, with `-uiFailPostWrites n`,
/// fails the first n).
@MainActor
final class PostDeletionUITests: XCTestCase {
    private static let placeholder = "This post has been deleted by its author."

    private func launch(_ extra: [String] = [], deletionFixtures: Bool = true) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"] + (deletionFixtures ? ["-uiDeletionFixtures"] : []) + extra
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

    private func reveal(_ app: XCUIApplication, _ element: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        app.scroll(to: element, file: file, line: line)
    }

    // MARK: Tombstones

    func testATombstoneShowsThePlaceholderInsteadOfItsContent() {
        let app = launch()
        let placeholder = app.staticTexts["post.tombstone"].firstMatch
        reveal(app, placeholder)

        let tombstone = card(app, containing: Self.placeholder)
        XCTAssertTrue(tombstone.staticTexts["Fixture Author"].exists, "the author row stays")
        XCTAssertFalse(app.staticTexts["[DELETED]"].exists, "the raw marker is never shown")
        XCTAssertFalse(tombstone.buttons["post.menu"].exists, "no menu on a deleted post")
        XCTAssertFalse(tombstone.buttons["post.reply"].exists, "no reply pill")
        XCTAssertFalse(tombstone.buttons["Add tag"].exists, "no tag editor")
    }

    func testATombstoneOpensItsThreadAndOffersNoReply() {
        let app = launch()
        let placeholder = app.staticTexts["post.tombstone"].firstMatch
        reveal(app, placeholder)
        placeholder.tap()

        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10), "the tombstone still opens")
        XCTAssertTrue(app.staticTexts["A reply under the deleted post"].waitForExistence(timeout: 10), "its replies stay reachable")
        XCTAssertTrue(app.staticTexts["post.tombstone"].exists, "the detail shows the placeholder too")
        XCTAssertFalse(app.buttons["postDetail.replyBar"].exists, "nobody replies to a deleted post")
        XCTAssertFalse(card(app, containing: Self.placeholder).buttons["post.menu"].exists, "and it has no menu")
        XCTAssertTrue(card(app, containing: "A reply under the deleted post").buttons["post.menu"].exists, "the reply under it is a regular post")
    }

    func testARepostOfADeletedPostShowsThePlaceholderAndStillOpensIt() {
        let app = launch()
        let preview = app.staticTexts.matching(identifier: "post.repostPreview").firstMatch
        app.scroll(to: preview)
        XCTAssertEqual(preview.label, Self.placeholder, "the preview of a deleted original is the placeholder alone")
        preview.tap()

        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["A reply under the deleted post"].waitForExistence(timeout: 10), "the original's thread, not the repost's")
    }

    // MARK: Menu

    func testTheMenuOffersDeleteOnlyOnTheViewersOwnPosts() {
        let app = launch()
        let mine = card(app, containing: "A post I will delete").buttons["post.menu"]
        XCTAssertTrue(mine.waitForExistence(timeout: 15))
        mine.tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["Copy text of post"].exists)
        XCTAssertTrue(app.buttons["Delete post"].exists, "their own post")
        dismissMenu(app)

        let theirs = card(app, containing: "Hello from the fixture feed").buttons["post.menu"]
        reveal(app, theirs)
        theirs.tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["Copy text of post"].exists)
        XCTAssertFalse(app.buttons["Delete post"].exists, "somebody else's post is not theirs to delete")
        dismissMenu(app)
    }

    // MARK: Deleting

    private func delete(_ app: XCUIApplication, cardContaining text: String) {
        let menu = card(app, containing: text).buttons["post.menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 15), "the menu of \(text)")
        menu.tap()
        let item = app.buttons["Delete post"]
        XCTAssertTrue(item.waitForExistence(timeout: 5))
        item.tap()
        XCTAssertTrue(app.staticTexts["Delete post?"].waitForExistence(timeout: 5), "the confirmation")
        XCTAssertTrue(app.staticTexts["This action cannot be undone. The post will be permanently deleted."].exists)
    }

    private func confirmDelete(_ app: XCUIApplication) {
        app.buttons["post.delete.confirm"].firstMatch.tap()
    }

    private func dismissMenu(_ app: XCUIApplication) {
        // A tap outside the menu closes it.
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.08)).tap()
        XCTAssertTrue(app.buttons["Copy link to post"].waitForNonExistence(timeout: 5))
    }

    func testDeletingAnOwnPostFromTheFeedRemovesIt() {
        let app = launch()
        delete(app, cardContaining: "A post I will delete")
        confirmDelete(app)

        XCTAssertTrue(app.staticTexts["A post I will delete"].waitForNonExistence(timeout: 10), "gone at once")
        XCTAssertTrue(app.staticTexts["A tagged post of mine"].exists, "the rest of the feed stays")
        XCTAssertFalse(element(app, "write.error").exists)
    }

    func testASearchDoesNotListAPostJustDeleted() {
        let app = launch()
        delete(app, cardContaining: "A post I will delete")
        confirmDelete(app)
        XCTAssertTrue(app.staticTexts["A post I will delete"].waitForNonExistence(timeout: 10), "gone from the feed")

        // The fake Nexus keeps returning it for "post", as the real one does until it has indexed the delete.
        app.buttons["Search"].tap()
        let field = element(app, "search.field")
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText("post")
        // People and posts come in together once the search has answered.
        XCTAssertTrue(app.staticTexts["People"].waitForExistence(timeout: 10), "the results are in")
        XCTAssertTrue(app.staticTexts["Posts"].exists, "the other post is a result")
        // Not listed, and not listed as a placeholder either (what the overlay does to a card it does not filter out).
        XCTAssertFalse(app.staticTexts["post.tombstone"].exists, "what the viewer deleted is not a result")
        XCTAssertFalse(app.staticTexts["A post I will delete"].exists)
    }

    func testCancellingTheConfirmationKeepsThePost() {
        let app = launch()
        delete(app, cardContaining: "A post I will delete")
        app.buttons["post.delete.cancel"].firstMatch.tap()

        XCTAssertTrue(app.staticTexts["Delete post?"].waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["A post I will delete"].exists, "nothing was deleted")
    }

    func testDeletingAPostWithATagLeavesATombstone() {
        let app = launch()
        delete(app, cardContaining: "A tagged post of mine")
        confirmDelete(app)

        XCTAssertTrue(app.staticTexts["A tagged post of mine"].waitForNonExistence(timeout: 10), "its text is gone")
        let placeholders = app.staticTexts.matching(identifier: "post.tombstone")
        XCTAssertTrue(placeholders.element(boundBy: 1).waitForExistence(timeout: 10), "a tombstone joined the one already in the feed")
    }

    func testDeletingFromTheDetailGoesBackToTheFeed() {
        let app = launch()
        let text = app.staticTexts["A post I will delete"]
        XCTAssertTrue(text.waitForExistence(timeout: 15))
        text.tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))

        delete(app, cardContaining: "A post I will delete")
        confirmDelete(app)

        XCTAssertTrue(element(app, "screen.postDetail").waitForNonExistence(timeout: 10), "the deleted post's screen closes")
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 10), "back on the feed")
        XCTAssertFalse(app.staticTexts["A post I will delete"].exists, "and it is not there")
    }

    func testAFailedDeleteBringsThePostBackWithANotice() {
        let app = launch(["-uiFailPostWrites", "1"])
        delete(app, cardContaining: "A post I will delete")
        confirmDelete(app)

        XCTAssertTrue(app.staticTexts["Couldn't reach your homeserver. Your change was undone."].waitForExistence(timeout: 10), "the homeserver refused")
        XCTAssertTrue(app.staticTexts["A post I will delete"].exists, "the post is back")

        // And the same delete goes through when tried again.
        app.buttons["Dismiss"].firstMatch.tap()
        delete(app, cardContaining: "A post I will delete")
        confirmDelete(app)
        XCTAssertTrue(app.staticTexts["A post I will delete"].waitForNonExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["Couldn't reach your homeserver. Your change was undone."].exists)
    }

    func testDeletingAReplyRemovesItFromTheThreadAndTakesOneOffTheCount() {
        let app = launch(deletionFixtures: false)
        let text = app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Hello from the fixture feed")).firstMatch
        XCTAssertTrue(text.waitForExistence(timeout: 15))
        text.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        XCTAssertTrue(app.staticTexts["Second reply."].waitForExistence(timeout: 10))
        XCTAssertTrue(app.buttons["2 replies"].firstMatch.exists)

        delete(app, cardContaining: "Second reply.")
        confirmDelete(app)

        XCTAssertTrue(app.staticTexts["Second reply."].waitForNonExistence(timeout: 10), "gone from the thread")
        XCTAssertTrue(app.staticTexts["First reply."].exists)
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS[c] %@", "Replies · 1")).firstMatch.exists, "the title counts one reply")
        XCTAssertTrue(app.buttons["1 replies"].firstMatch.exists, "so does the post")
        XCTAssertTrue(element(app, "screen.postDetail").exists, "the thread stays: only the reply went")
    }

    /// A post with a photo, published and deleted in one session: its blob and file record are deleted after the post
    /// (`FileDeletionService`). The journey cannot see the homeserver's DELETEs (the unit tests do); it is a smoke
    /// test: with the cleanup on, the post still goes and no notice shows.
    func testDeletingAPhotoPostYouJustPublishedRemovesIt() {
        let app = launch(["-uiAttachSampleImage"], deletionFixtures: false)

        let compose = app.buttons["home.compose"]
        XCTAssertTrue(compose.waitForExistence(timeout: 15), "the Home compose button")
        compose.tap()
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10), "the composer")
        let attachment = element(app, "composer.attachment.0")
        XCTAssertTrue(attachment.waitForExistence(timeout: 10), "the sample photo is in the draft")
        expectation(for: NSPredicate(format: "label == %@", "Image 1 of 1"), evaluatedWith: attachment)
        waitForExpectations(timeout: 10)

        field.typeText("A photo I will delete")
        let post = app.buttons["composer.post"]
        XCTAssertTrue(post.isEnabled)
        post.tap()
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 15), "the sheet closed")
        let published = app.staticTexts["Post published"]
        XCTAssertTrue(published.waitForExistence(timeout: 5), "the confirmation banner")
        XCTAssertTrue(published.waitForNonExistence(timeout: 15), "and it is gone before the menu is used")

        delete(app, cardContaining: "A photo I will delete")
        confirmDelete(app)

        XCTAssertTrue(app.staticTexts["A photo I will delete"].waitForNonExistence(timeout: 10), "gone at once")
        XCTAssertFalse(element(app, "write.error").exists, "the file cleanup shows nothing")
    }
}
