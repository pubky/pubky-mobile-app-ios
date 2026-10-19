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
}
