import XCTest

/// Tombstones and deleting your own posts over the `restored` fixture with `-uiDeletionFixtures`: the feed
/// starts with a post of the viewer's that nothing points at, one of theirs with a tag, and somebody else's
/// tombstone with a reply under it. The fake homeserver accepts every write (or, with `-uiFailPostWrites n`,
/// fails the first n).
@MainActor
final class PostDeletionUITests: XCTestCase {
    private static let placeholder = "This post has been deleted by its author."

    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-uiDeletionFixtures"] + extra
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

    /// Scrolls the feed a little at a time until `element` can be tapped; a full swipe would carry a card past
    /// the screen, out of the accessibility tree.
    private func reveal(_ app: XCUIApplication, _ element: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(element.waitForExistence(timeout: 15), "\(element) exists", file: file, line: line)
        var drags = 0
        while !element.isHittable, drags < 8 {
            let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.62))
            start.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.42)))
            drags += 1
        }
        XCTAssertTrue(element.isHittable, "\(element) can be tapped", file: file, line: line)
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
}
