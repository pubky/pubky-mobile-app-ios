import XCTest

/// Creating collections, saving posts into them and deleting them over the `restored` fixture. The fake Nexus lists the
/// Lightning Leaders collection (by somebody else) wherever collections are asked for, and none of the viewer's own, so
/// New Collection starts on its intro. The fake homeserver accepts every write and lists what is PUT.
@MainActor
final class CollectionWritesUITests: XCTestCase {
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

    private func openCollections(_ app: XCUIApplication) {
        XCTAssertTrue(app.buttons["Collections"].waitForExistence(timeout: 15))
        app.buttons["Collections"].tap()
        XCTAssertTrue(element(app, "screen.collections").waitForExistence(timeout: 10))
    }

    /// Waits for `element` to be enabled: New Collection waits for the viewer's collections to load.
    private func waitUntilEnabled(_ element: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        let predicate = NSPredicate(format: "isEnabled == true")
        let result = XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: predicate, object: element)], timeout: 15)
        XCTAssertEqual(result, .completed, "\(element) is enabled", file: file, line: line)
    }

    /// The card whose text contains `fragment`.
    private func card(_ app: XCUIApplication, containing fragment: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    /// Opens the Save post sheet of the card that contains `fragment`.
    private func openSaveSheet(_ app: XCUIApplication, cardContaining fragment: String, file: StaticString = #filePath, line: UInt = #line) {
        let pill = card(app, containing: fragment).buttons["post.save"]
        app.scroll(to: pill, file: file, line: line)
        pill.tap()
        XCTAssertTrue(element(app, "save.sheet").waitForExistence(timeout: 10), "the Save post sheet opens", file: file, line: line)
    }

    private func closeSaveSheet(_ app: XCUIApplication) {
        app.buttons["save.close"].tap()
        XCTAssertTrue(app.buttons["save.close"].waitForNonExistence(timeout: 5), "the sheet closed")
    }

    private func waitForSelected(_ row: XCUIElement, _ selected: Bool, file: StaticString = #filePath, line: UInt = #line) {
        let predicate = NSPredicate(format: "isSelected == %@", NSNumber(value: selected))
        let result = XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: predicate, object: row)], timeout: 10)
        XCTAssertEqual(result, .completed, "the row is \(selected ? "" : "not ")selected", file: file, line: line)
    }

    private func waitForValue(_ element: XCUIElement, _ value: String, file: StaticString = #filePath, line: UInt = #line) {
        let predicate = NSPredicate(format: "value == %@", value)
        let result = XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: predicate, object: element)], timeout: 15)
        XCTAssertEqual(result, .completed, "\(element) reads \(value)", file: file, line: line)
    }

    /// Opens the Reading list's page from the Collections screen.
    private func openReadingList(_ app: XCUIApplication, posts: Int) {
        openCollections(app)
        let open = app.buttons["Collection Reading list, \(posts) post\(posts == 1 ? "" : "s")"].firstMatch
        XCTAssertTrue(open.waitForExistence(timeout: 10), "the collection is under My Collections")
        open.tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
    }

    private static let hello = "Hello from the fixture feed"
    private static let picture = "A picture is worth a thousand words"

    // MARK: Creating

    func testCreatingACollectionOpensIt() {
        let app = launch()
        openCollections(app)
        let new = app.buttons["collections.new"]
        XCTAssertTrue(new.waitForExistence(timeout: 10), "New Collection is a button")
        waitUntilEnabled(new)
        new.tap()

        XCTAssertTrue(app.staticTexts["Welcome to Collections"].waitForExistence(timeout: 10), "the first time: the intro")
        XCTAssertTrue(app.staticTexts["Please note: collections are public and discoverable."].exists)
        app.buttons["collections.intro.continue"].tap()

        let name = app.textFields["collectionForm.name"]
        XCTAssertTrue(name.waitForExistence(timeout: 5), "then the form")
        XCTAssertFalse(app.buttons["collectionForm.save"].isEnabled, "a title first")
        name.tap()
        name.typeText("Reading list\n")
        let save = app.buttons["collectionForm.save"]
        XCTAssertTrue(save.isEnabled)
        XCTAssertTrue(app.buttons["collectionForm.layout.grid"].isSelected, "Cards is the default layout")
        app.buttons["collectionForm.layout.list"].tap()
        XCTAssertTrue(app.buttons["collectionForm.layout.list"].isSelected)
        save.tap()

        XCTAssertTrue(app.staticTexts["Collection created"].waitForExistence(timeout: 10), "the web's toast")
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10), "and the new collection's page")
        XCTAssertTrue(app.staticTexts["Reading list"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["This collection is empty."].waitForExistence(timeout: 10))
    }

    func testCreatingACollectionWithAPostFromSavePost() {
        let app = launch()
        openSaveSheet(app, cardContaining: Self.hello)
        XCTAssertFalse(app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "save.collection.")).firstMatch.exists, "no collections of the viewer's yet")

        let field = app.textFields["save.newCollectionName"]
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["save.newCollectionCreate"].isEnabled, "a name first")
        field.tap()
        field.typeText("Favourites\n")

        XCTAssertTrue(app.staticTexts["Collection created and post saved."].waitForExistence(timeout: 10), "the web's toast, in the sheet")
        let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label CONTAINS %@", "save.collection.", "Favourites")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 10), "the new collection is a row")
        waitForSelected(row, true)
        XCTAssertEqual(field.value as? String, "Collection name", "the field is empty again (its placeholder shows)")
        closeSaveSheet(app)
        waitForValue(card(app, containing: Self.hello).buttons["post.save"], "Saved")
    }

    // MARK: In a collection

    func testAPostAlreadyInACollectionShowsSavedOnHomeAtLaunch() {
        let app = launch(["-uiCollectionFixtures"])
        let hello = card(app, containing: Self.hello).buttons["post.save"]
        XCTAssertTrue(hello.waitForExistence(timeout: 15))
        // Without opening Collections or Save post: the viewer's collections load with the session.
        waitForValue(hello, "Saved")

        let other = card(app, containing: "Second author checking in.").buttons["post.save"]
        app.scroll(to: other)
        XCTAssertEqual(other.value as? String ?? "", "", "a post in none of them is not saved")
    }

    func testAddingAPostToACollection() {
        let app = launch(["-uiCollectionFixtures"])
        openSaveSheet(app, cardContaining: Self.picture)
        let row = app.buttons["save.collection.0035QCOLL0001"]
        XCTAssertTrue(row.waitForExistence(timeout: 10), "the viewer's collection is a row")
        XCTAssertTrue(row.label.contains("Reading list"))
        XCTAssertFalse(row.isSelected)
        row.tap()
        XCTAssertTrue(app.staticTexts["Post added to collection."].waitForExistence(timeout: 10), "the web's toast")
        waitForSelected(row, true)
        closeSaveSheet(app)
        XCTAssertEqual(card(app, containing: Self.picture).buttons["post.save"].label, "Save post (1)", "the pill counts the collection at once")

        openReadingList(app, posts: 2)
        let added = card(app, containing: Self.picture)
        let first = card(app, containing: Self.hello)
        XCTAssertTrue(added.waitForExistence(timeout: 10), "the page lists the post just added")
        XCTAssertTrue(first.waitForExistence(timeout: 10))
        XCTAssertLessThan(added.frame.minY, first.frame.minY, "the newest first")
    }

    func testRemovingAPostFromACollection() {
        let app = launch(["-uiCollectionFixtures"])
        openReadingList(app, posts: 1)
        XCTAssertTrue(card(app, containing: Self.hello).waitForExistence(timeout: 10))

        openSaveSheet(app, cardContaining: Self.hello)
        let row = app.buttons["save.collection.0035QCOLL0001"]
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        waitForSelected(row, true)
        row.tap()
        XCTAssertTrue(app.staticTexts["Post removed from collection."].waitForExistence(timeout: 10))
        waitForSelected(row, false)
        XCTAssertTrue(app.buttons["save.close"].exists, "the sheet stays open")
        closeSaveSheet(app)
        XCTAssertTrue(card(app, containing: Self.hello).waitForNonExistence(timeout: 10), "the card leaves the collection's page once the sheet closes")
        XCTAssertTrue(app.staticTexts["This collection is empty."].waitForExistence(timeout: 10))
    }

    // MARK: Deleting

    func testDeletingYourCollectionLeavesItsPage() {
        let app = launch(["-uiCollectionFixtures"])
        openReadingList(app, posts: 1)
        XCTAssertFalse(app.buttons["collection.follow"].exists, "it is the viewer's own: no Follow")
        let delete = app.buttons["collection.delete"]
        XCTAssertTrue(delete.waitForExistence(timeout: 10), "Delete is on the page of the viewer's own collection")
        delete.tap()

        XCTAssertTrue(app.staticTexts["Delete collection?"].waitForExistence(timeout: 5), "asks first")
        // Matched by label: a subscript key longer than 128 characters throws.
        let question = "Are you sure you want to delete 'Reading list'? People following this collection will no longer have access to it. Posts inside the collection will not be deleted."
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label == %@", question)).firstMatch.exists)
        app.buttons["collection.deleteConfirm"].firstMatch.tap()

        XCTAssertTrue(element(app, "screen.postDetail").waitForNonExistence(timeout: 10), "the deleted collection's page is left")
        XCTAssertTrue(element(app, "screen.collections").waitForExistence(timeout: 10), "for where the viewer came from")
        XCTAssertFalse(app.buttons["Collection Reading list, 1 post"].exists, "the collection is gone from My Collections")
    }
}

