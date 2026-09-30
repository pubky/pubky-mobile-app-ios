import XCTest

/// The fixture account has two saved feeds ("Mining", "Bitcoin"). Choosing one, leaving Home and coming back
/// must leave both tabs as they were.
@MainActor
final class HomeFeedTabsUITests: XCTestCase {
    private func launch() -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()
        return app
    }

    func testReturningHomeKeepsTheSelectedFeedAndTheDrawerTab() {
        let app = launch()
        let drawerTab = app.buttons["home.feed.default"]
        let mining = app.buttons["home.feed.FEED0000000001"]
        XCTAssertTrue(drawerTab.waitForExistence(timeout: 15))
        XCTAssertTrue(mining.waitForExistence(timeout: 15), "the saved feeds load from the fake homeserver")
        let drawerTitle = drawerTab.label
        XCTAssertTrue(drawerTab.isSelected, "the drawer tab starts selected")

        mining.tap()
        XCTAssertTrue(mining.isSelected, "the saved feed is selected")
        XCTAssertFalse(drawerTab.isSelected)

        // A bottom-bar tab replaces the stack; Home is the root again afterwards.
        app.buttons["Settings"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.settings"].waitForExistence(timeout: 10))
        app.buttons["Home"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["screen.home"].waitForExistence(timeout: 10))

        XCTAssertTrue(mining.waitForExistence(timeout: 5))
        XCTAssertTrue(mining.isSelected, "the saved feed is still the selected tab")
        XCTAssertFalse(drawerTab.isSelected, "the drawer tab did not take over")
        XCTAssertEqual(drawerTab.label, drawerTitle, "and it still shows the drawer's own filter, not the feed's tag")
    }
}
