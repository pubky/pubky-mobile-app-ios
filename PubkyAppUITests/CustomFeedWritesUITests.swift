import XCTest

/// Creating, editing and deleting saved feeds over the `restored` fixture, which has two saved feeds on the viewer's
/// homeserver ("Mining" and "Bitcoin", ids `FEED0000000000000000000004` and `FEED0000000000000000000008`). The fake homeserver accepts every
/// write, lists what is PUT and forgets what is DELETEd (or, with `-uiFailWritesTo /feeds/ 1`, fails the first one).
@MainActor
final class CustomFeedWritesUITests: XCTestCase {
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

    /// The tab of a saved feed by its title (not the pencil beside it, whose label names the feed too). Its id is a hash once
    /// the feed was written, so it cannot be named.
    private func feedTab(_ app: XCUIApplication, titled title: String) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND NOT (identifier IN %@) AND label CONTAINS %@", "home.feed.", ["home.feed.edit", "home.feed.create"], title)).firstMatch
    }

    private func openCreateFeed(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        let create = app.buttons["home.feed.create"]
        XCTAssertTrue(create.waitForExistence(timeout: 15), "Create feed is a button", file: file, line: line)
        create.tap()
        XCTAssertTrue(element(app, "feed.sheet").waitForExistence(timeout: 10), "the sheet opens", file: file, line: line)
        XCTAssertTrue(app.staticTexts["Create Feed"].exists, file: file, line: line)
    }

    private func openEditFeed(_ app: XCUIApplication, tabID: String, file: StaticString = #filePath, line: UInt = #line) {
        let tab = app.buttons[tabID]
        XCTAssertTrue(tab.waitForExistence(timeout: 15), file: file, line: line)
        tab.tap()
        XCTAssertTrue(tab.isSelected, file: file, line: line)
        let pencil = app.buttons["home.feed.edit"]
        XCTAssertTrue(pencil.waitForExistence(timeout: 5), "the selected tab has a pencil", file: file, line: line)
        pencil.tap()
        XCTAssertTrue(element(app, "feed.sheet").waitForExistence(timeout: 10), file: file, line: line)
        XCTAssertTrue(app.staticTexts["Edit Feed"].exists, file: file, line: line)
    }

    private func type(_ text: String, intoNameOf app: XCUIApplication) {
        let name = app.textFields["feed.name"]
        XCTAssertTrue(name.waitForExistence(timeout: 5))
        // The end of the field, so the text is added to what is there.
        name.coordinate(withNormalizedOffset: CGVector(dx: 0.97, dy: 0.5)).tap()
        name.typeText(text)
    }

    private func addTag(_ tag: String, _ app: XCUIApplication) {
        let field = app.textFields["feed.tagField"]
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        field.typeText("\(tag)\n")
        XCTAssertTrue(element(app, "feed.tag.\(tag)").waitForExistence(timeout: 5), "the tag is a chip")
    }

    /// Scrolls the sheet until `element` can be tapped, above the floating bar's row where the bar shows under it.
    private func reveal(_ app: XCUIApplication, _ element: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        func tappable() -> Bool {
            element.exists && element.isHittable && app.isClearOfBottomBar(element)
        }
        var drags = 0
        while !tappable(), drags < 6 {
            app.swipeUp()
            drags += 1
        }
        XCTAssertTrue(tappable(), "\(element) can be tapped: \(element.frame) vs bar \(app.bottomBarButton.frame)", file: file, line: line)
    }

    // MARK: Create

    func testCreatingAFeedAddsItsTabAndSelectsIt() {
        let app = launch()
        openCreateFeed(app)
        type("Pubky news", intoNameOf: app)
        addTag("pubky", app)
        let save = app.buttons["feed.save"]
        reveal(app, save)
        XCTAssertTrue(save.isEnabled)
        save.tap()

        XCTAssertTrue(app.staticTexts["Feed created"].waitForExistence(timeout: 10), "the web's toast")
        XCTAssertTrue(element(app, "feed.sheet").waitForNonExistence(timeout: 10), "the sheet closes")
        let tab = feedTab(app, titled: "Pubky news")
        XCTAssertTrue(tab.waitForExistence(timeout: 10), "the new tab")
        XCTAssertTrue(tab.isSelected, "the new feed opens")
        XCTAssertFalse(app.buttons["home.feed.default"].isSelected)
        XCTAssertTrue(app.buttons["home.feed.edit"].exists, "and has the pencil")
        XCTAssertTrue(app.buttons["home.feed.FEED0000000000000000000004"].exists, "the others are still there")
    }

    func testSaveFeedNeedsANameAndATag() {
        let app = launch()
        openCreateFeed(app)
        let save = app.buttons["feed.save"]
        reveal(app, save)
        XCTAssertFalse(save.isEnabled, "nothing yet")

        type("Pubky news", intoNameOf: app)
        reveal(app, save)
        XCTAssertFalse(save.isEnabled, "a name alone is not enough")

        addTag("pubky", app)
        reveal(app, save)
        XCTAssertTrue(save.isEnabled)

        element(app, "feed.tag.pubky").tap()
        XCTAssertTrue(element(app, "feed.tag.pubky").waitForNonExistence(timeout: 5), "tapping a tag removes it")
        reveal(app, save)
        XCTAssertFalse(save.isEnabled, "and a feed without tags cannot be saved")
    }

    func testAFailedSaveKeepsTheSheetOpen() {
        let app = launch(["-uiFailWritesTo", "/feeds/", "1"])
        openCreateFeed(app)
        type("Pubky news", intoNameOf: app)
        addTag("pubky", app)
        let save = app.buttons["feed.save"]
        reveal(app, save)
        save.tap()

        XCTAssertTrue(app.staticTexts["Could not create feed. Try again."].waitForExistence(timeout: 10), "the web's copy, in the form")
        XCTAssertTrue(element(app, "feed.sheet").exists, "the form stays open")
        XCTAssertEqual(app.textFields["feed.name"].value as? String, "Pubky news", "with what was typed")
        XCTAssertFalse(feedTab(app, titled: "Pubky news").exists, "nothing was added")

        reveal(app, save)
        save.tap()
        XCTAssertTrue(app.staticTexts["Feed created"].waitForExistence(timeout: 10), "the next try works")
        XCTAssertTrue(feedTab(app, titled: "Pubky news").waitForExistence(timeout: 10))
    }

    // MARK: Edit and delete

    func testEditingAFeedRenamesItsTab() {
        let app = launch()
        openEditFeed(app, tabID: "home.feed.FEED0000000000000000000004")
        XCTAssertEqual(app.textFields["feed.name"].value as? String, "Mining", "the form starts from the stored feed")
        XCTAssertTrue(element(app, "feed.tag.mining").exists)
        type(" news", intoNameOf: app)
        let save = app.buttons["feed.save"]
        reveal(app, save)
        save.tap()

        XCTAssertTrue(app.staticTexts["Feed updated"].waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "feed.sheet").waitForNonExistence(timeout: 10))
        let renamed = feedTab(app, titled: "Mining news")
        XCTAssertTrue(renamed.waitForExistence(timeout: 10), "the tab shows the new name")
        XCTAssertTrue(renamed.isSelected, "and stays the open feed")
        // The fixture's id is not a hash of the config, so writing it again made a new file and removed the old one.
        XCTAssertFalse(app.buttons["home.feed.FEED0000000000000000000004"].exists, "the old file's tab is gone")
        XCTAssertTrue(app.buttons["home.feed.FEED0000000000000000000008"].exists)
    }

    func testDeletingTheSelectedFeedGoesBackToTheDrawerTab() {
        let app = launch()
        openEditFeed(app, tabID: "home.feed.FEED0000000000000000000004")
        let delete = app.buttons["feed.delete"]
        reveal(app, delete)
        delete.tap()

        XCTAssertTrue(app.staticTexts["Feed deleted"].waitForExistence(timeout: 10), "no question first, as on the web")
        XCTAssertTrue(element(app, "feed.sheet").waitForNonExistence(timeout: 10))
        XCTAssertTrue(app.buttons["home.feed.FEED0000000000000000000004"].waitForNonExistence(timeout: 10), "its tab is gone")
        XCTAssertTrue(app.buttons["home.feed.default"].isSelected, "the drawer's tab is the open feed again")
        XCTAssertFalse(app.buttons["home.feed.edit"].exists, "and has no pencil")
        XCTAssertTrue(app.buttons["home.feed.FEED0000000000000000000008"].exists)
    }
}
