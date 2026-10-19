import XCTest

/// Saving posts to Bookmarks over the `restored` fixture. The fake Nexus lists the image post ("A picture is worth a
/// thousand words") and the Lightning Leaders collection as the viewer's bookmarks and never lists anything else, so
/// a post saved here only shows in Bookmarks through the app's own overlay. The fake homeserver accepts every write
/// (or, with `-uiFailWritesTo <fragment> <n>`, fails the first n to URLs containing the fragment).
@MainActor
final class BookmarksUITests: XCTestCase {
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

    /// The card whose text contains `fragment`.
    private func card(_ app: XCUIApplication, containing fragment: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    private func openBookmarks(_ app: XCUIApplication) {
        XCTAssertTrue(app.buttons["Collections"].waitForExistence(timeout: 15))
        app.buttons["Collections"].tap()
        XCTAssertTrue(element(app, "collections.bookmarks").waitForExistence(timeout: 10))
        element(app, "collections.bookmarks").tap()
        XCTAssertTrue(element(app, "screen.bookmarks").waitForExistence(timeout: 10))
    }

    /// Opens the Save post sheet of the card that contains `fragment` and returns its Bookmarks row.
    @discardableResult
    private func openSaveSheet(_ app: XCUIApplication, cardContaining fragment: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let pill = card(app, containing: fragment).buttons["post.save"]
        app.scroll(to: pill, file: file, line: line)
        pill.tap()
        let row = app.buttons["save.bookmarks"]
        XCTAssertTrue(row.waitForExistence(timeout: 5), "the sheet's Bookmarks row", file: file, line: line)
        return row
    }

    /// Waits for the row's selected state (a check mark) to be `selected`: the write is not instant.
    private func waitForSelected(_ row: XCUIElement, _ selected: Bool, file: StaticString = #filePath, line: UInt = #line) {
        let predicate = NSPredicate(format: "isSelected == %@", NSNumber(value: selected))
        let result = XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: predicate, object: row)], timeout: 10)
        XCTAssertEqual(result, .completed, "the Bookmarks row is \(selected ? "" : "not ")selected", file: file, line: line)
    }

    /// Waits for `element`'s label to be `label`: the write is not instant.
    private func waitForLabel(_ element: XCUIElement, _ label: String, file: StaticString = #filePath, line: UInt = #line) {
        let predicate = NSPredicate(format: "label == %@", label)
        let result = XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: predicate, object: element)], timeout: 10)
        XCTAssertEqual(result, .completed, "\(element) reads \(label)", file: file, line: line)
    }

    private func closeSaveSheet(_ app: XCUIApplication) {
        app.buttons["save.close"].tap()
        XCTAssertTrue(app.buttons["save.close"].waitForNonExistence(timeout: 5), "the sheet closed")
    }

    // MARK: Saving

    func testSavingAPostToBookmarksListsItThere() {
        let app = launch()
        let hello = "Hello from the fixture feed"
        let row = openSaveSheet(app, cardContaining: hello)
        XCTAssertFalse(row.isSelected, "not saved yet")
        row.tap()
        XCTAssertTrue(app.staticTexts["Post saved to bookmarks"].waitForExistence(timeout: 10), "the sheet's own banner")
        waitForSelected(row, true)
        closeSaveSheet(app)
        XCTAssertEqual(card(app, containing: hello).buttons["post.save"].value as? String, "Saved", "the card's pill reads saved")

        openBookmarks(app)
        let listed = card(app, containing: hello)
        let picture = card(app, containing: "A picture is worth a thousand words")
        XCTAssertTrue(listed.waitForExistence(timeout: 10), "listed although the fake Nexus never returns it")
        XCTAssertTrue(picture.exists)
        XCTAssertLessThan(listed.frame.minY, picture.frame.minY, "the newest save is on top")
        XCTAssertFalse(app.staticTexts["Lightning Leaders"].exists, "a bookmarked collection is not in Bookmarks")

        // Removing it from its own sheet: the card and the sheet stay until the sheet closes.
        let row2 = openSaveSheet(app, cardContaining: hello)
        waitForSelected(row2, true)
        row2.tap()
        XCTAssertTrue(app.staticTexts["Post removed from bookmarks"].waitForExistence(timeout: 10))
        waitForSelected(row2, false)
        XCTAssertTrue(app.buttons["save.close"].exists, "the sheet did not close under the finger")
        closeSaveSheet(app)
        XCTAssertTrue(card(app, containing: hello).waitForNonExistence(timeout: 10), "the card leaves when the sheet closes")
        XCTAssertTrue(card(app, containing: "A picture is worth a thousand words").exists, "the rest of the list is as it was")
    }

    func testTheSavePillOfARepostActsOnTheRepostNotItsOriginal() {
        let app = launch()
        // The fixture feed has the viewer's plain repost of the picture post, which the fake Nexus lists as bookmarked. On
        // the repost's card the tags, reply and repost act on the original, but the web saves the card's own post.
        let picture = card(app, containing: "A picture is worth a thousand words").buttons["post.save"]
        app.scroll(to: picture)
        XCTAssertEqual(picture.value as? String, "Saved", "the original is bookmarked")

        let repost = app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label BEGINSWITH %@", "Repost by")).firstMatch
        let pill = repost.buttons["post.save"]
        app.scroll(to: pill)
        XCTAssertEqual(pill.value as? String ?? "", "", "the repost itself is not")
    }

    func testRemovingABookmarkTakesThePostOffBookmarks() {
        let app = launch()
        openBookmarks(app)
        let picture = "A picture is worth a thousand words"
        XCTAssertTrue(card(app, containing: picture).waitForExistence(timeout: 10))
        XCTAssertEqual(card(app, containing: picture).buttons["post.save"].value as? String, "Saved", "Nexus lists it as the viewer's bookmark")

        let row = openSaveSheet(app, cardContaining: picture)
        waitForSelected(row, true)
        row.tap()
        XCTAssertTrue(app.staticTexts["Post removed from bookmarks"].waitForExistence(timeout: 10))
        waitForSelected(row, false)
        XCTAssertTrue(app.buttons["save.close"].exists, "the card stays under the open sheet")
        closeSaveSheet(app)
        XCTAssertTrue(card(app, containing: picture).waitForNonExistence(timeout: 10), "gone from Bookmarks once the sheet closes")
    }

    func testARefusedBookmarkIsUndone() {
        let app = launch(["-uiFailWritesTo", "/bookmarks/", "1"])
        let hello = "Hello from the fixture feed"
        let row = openSaveSheet(app, cardContaining: hello)
        row.tap()
        XCTAssertTrue(app.staticTexts["Could not add bookmark"].waitForExistence(timeout: 10), "the web's copy, in the sheet")
        waitForSelected(row, false)

        row.tap()
        XCTAssertTrue(app.staticTexts["Post saved to bookmarks"].waitForExistence(timeout: 10), "the next try works")
        waitForSelected(row, true)
        closeSaveSheet(app)
        XCTAssertEqual(card(app, containing: hello).buttons["post.save"].value as? String, "Saved")
    }

    // MARK: Following a collection

    func testUnfollowingACollectionFromItsPage() {
        let app = launch()
        XCTAssertTrue(app.buttons["Collections"].waitForExistence(timeout: 15))
        app.buttons["Collections"].tap()
        let open = app.buttons["Collection Lightning Leaders, 2 posts"].firstMatch
        XCTAssertTrue(open.waitForExistence(timeout: 10))
        open.tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))

        let follow = app.buttons["collection.follow"]
        XCTAssertTrue(follow.waitForExistence(timeout: 10))
        XCTAssertEqual(follow.label, "Unfollow", "the fake Nexus lists it among the viewer's bookmarks")
        follow.tap()
        XCTAssertTrue(app.staticTexts["You've unfollowed this collection"].waitForExistence(timeout: 10), "the web's toast")
        waitForLabel(follow, "Follow")

        follow.tap()
        XCTAssertTrue(app.staticTexts["You are now following this collection."].waitForExistence(timeout: 10))
        waitForLabel(follow, "Unfollow")
    }
}
