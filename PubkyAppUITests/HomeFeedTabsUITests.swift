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
        let mining = app.buttons["home.feed.FEED0000000000000000000004"]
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

    /// The logo brings the first post back to where it started, and does nothing once it is there. The post is found
    /// by its text: `post.card` `firstMatch` is whichever card is first in the tree once rows have left it.
    func testTheLogoScrollsTheFeedBackToTheTop() {
        let app = launch()
        let firstPost = app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Hello from the fixture feed")).firstMatch
        XCTAssertTrue(firstPost.waitForExistence(timeout: 15))
        XCTAssertTrue(firstPost.isHittable, "the first post starts on screen")
        let top = firstPost.frame.minY

        for _ in 0..<6 where firstPost.exists && firstPost.isHittable { app.swipeUp() }
        XCTAssertFalse(firstPost.exists && firstPost.isHittable, "the swipes took the first post off screen")

        let logo = app.buttons["home.logo"]
        logo.tap()
        XCTAssertTrue(waitUntil(firstPost, restsAt: top), "the first post is back where it started")

        logo.tap()
        XCTAssertEqual(firstPost.frame.minY, top, accuracy: 2, "already at the top, the logo does nothing")
    }

    /// `element` turns hittable as soon as its row is back on screen, before the scroll has stopped.
    private func waitUntil(_ element: XCUIElement, restsAt y: CGFloat, timeout: TimeInterval = 5) -> Bool {
        let hittable = NSPredicate(format: "exists == true AND isHittable == true")
        guard XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: hittable, object: element)], timeout: timeout) == .completed else { return false }
        let deadline = Date().addingTimeInterval(timeout)
        while abs(element.frame.minY - y) > 2, Date() < deadline { Thread.sleep(forTimeInterval: 0.1) }
        return abs(element.frame.minY - y) <= 2
    }
}
