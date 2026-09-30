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
}
