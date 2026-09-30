import XCTest

/// The side drawers' backdrop is a real button ("Close menu") that closes them. The rest of their accessibility
/// (the panel is modal, focus moves into it, the two-finger scrub closes it) is not observable from XCUITest, whose
/// element tree ignores the modal trait and cannot perform the escape gesture.
@MainActor
final class DrawerAccessibilityUITests: XCTestCase {
    func testTheBackdropIsAButtonThatClosesTheDrawer() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()
        XCTAssertTrue(app.buttons["home.feed.default"].waitForExistence(timeout: 15), "the feed tabs")

        app.buttons["home.filters"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["drawer.filters"].waitForExistence(timeout: 5), "the drawer is open")
        let backdrop = app.buttons["Close menu"]
        XCTAssertTrue(backdrop.exists, "the backdrop is a button for assistive technology")

        // Away from the panel, which covers the leading 224 points.
        backdrop.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5)).tap()
        XCTAssertTrue(app.descendants(matching: .any)["drawer.filters"].waitForNonExistence(timeout: 5), "tapping it closes the drawer")
        XCTAssertTrue(app.buttons["home.filters"].exists)
    }

    /// The modal trait does not reach the floating bottom bar, which the shell draws over the whole stack: it is
    /// hidden from assistive technology while a drawer is open, and back once it closes.
    func testTheBottomBarIsOutOfReachWhileADrawerIsOpen() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()
        XCTAssertTrue(app.buttons["home.feed.default"].waitForExistence(timeout: 15), "the feed tabs")
        XCTAssertTrue(app.buttons["home.profile"].exists, "the bottom bar, before any drawer opens")

        app.buttons["home.discovery"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["drawer.discovery"].waitForExistence(timeout: 5), "the drawer is open")
        XCTAssertTrue(app.buttons["home.profile"].waitForNonExistence(timeout: 5), "the bottom bar is hidden from assistive technology")
        XCTAssertFalse(app.buttons["Home"].exists)

        // Away from the panel, which covers the trailing 228 points.
        app.buttons["Close menu"].coordinate(withNormalizedOffset: CGVector(dx: 0.05, dy: 0.5)).tap()
        XCTAssertTrue(app.descendants(matching: .any)["drawer.discovery"].waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.buttons["home.profile"].waitForExistence(timeout: 5), "the bottom bar is back")
    }
}
