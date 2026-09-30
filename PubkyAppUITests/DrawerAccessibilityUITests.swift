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
}
