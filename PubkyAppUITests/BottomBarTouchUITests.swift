import XCTest

/// The floating bottom bar takes taps only on its row of buttons (with the row's padding and the safe area under it).
/// The gradient fading in above the row is drawn over content that is still visible, so a tap there reaches that
/// content, and a tap between the buttons does not fall through to the card behind.
@MainActor
final class BottomBarTouchUITests: XCTestCase {
    /// The row's padding above its buttons (`Spacing.s3`) and the gradient's reach above the row (`Spacing.s8`).
    private static let rowPadding: CGFloat = 12
    private static let fade: CGFloat = 32

    private func launch() -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()
        XCTAssertTrue(app.descendants(matching: .any).matching(identifier: "post.card").firstMatch.waitForExistence(timeout: 15))
        XCTAssertTrue(app.bottomBarButton.waitForExistence(timeout: 10), "the bar on Home")
        return app
    }

    private func point(_ app: XCUIApplication, x: CGFloat, y: CGFloat) -> XCUICoordinate {
        app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: x, dy: y))
    }

    /// Drags the feed slowly by `distance` points (positive moves the content up), holding at the end so it does not fling.
    private func drag(_ app: XCUIApplication, by distance: CGFloat) {
        let start = point(app, x: app.frame.midX, y: app.frame.height * 0.55)
        let end = point(app, x: app.frame.midX, y: app.frame.height * 0.55 - distance)
        start.press(forDuration: 0.1, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.5)
    }

    func testATapOnTheFadeAboveTheBarReachesTheContentBehindIt() {
        let app = launch()
        let rowTop = app.bottomBarButton.frame.minY - Self.rowPadding
        // The middle of the fade: on the bar's frame, above its row.
        let target = rowTop - Self.fade / 2

        // A reply pill below the fade, moved onto it.
        let pills = app.buttons.matching(identifier: "post.reply")
        let pill = (0..<pills.count).map { pills.element(boundBy: $0) }.first { $0.frame.midY > target + 40 }
        guard let pill else { return XCTFail("a reply pill below the fade") }
        for _ in 0..<4 {
            let distance = pill.frame.midY - target
            if abs(distance) < 8 { break }
            drag(app, by: distance)
        }
        XCTAssertTrue(pill.frame.minY < target && target < pill.frame.maxY, "the pill \(pill.frame) is under the fade at y \(target)")
        let bar = app.descendants(matching: .any)["home.bottomBar"]
        XCTAssertLessThanOrEqual(bar.frame.minY, target, "the point is on the bar's frame \(bar.frame)")

        point(app, x: pill.frame.midX, y: target).tap()
        XCTAssertTrue(app.textViews["composer.text"].waitForExistence(timeout: 10), "the pill took the tap: the reply sheet opened")
    }

    /// Under the row (the safe area) and between its buttons, the card behind never takes a tap. A tap in the narrow gap
    /// between two buttons may go to the nearer one, as the system's touch tolerance does: that is not checked.
    func testTapsOnTheBarBetweenAndUnderItsButtonsDoNotReachTheCardBehind() {
        let app = launch()
        let home = app.buttons["Home"]
        let search = app.buttons["Search"]
        let x = (home.frame.maxX + search.frame.minX) / 2
        let under = point(app, x: x, y: (home.frame.maxY + Self.rowPadding + app.frame.maxY) / 2)
        let gap = point(app, x: x, y: home.frame.midY)
        let cards = app.descendants(matching: .any).matching(identifier: "post.card").allElementsBoundByIndex
        for spot in [under, gap] {
            XCTAssertTrue(cards.contains { $0.frame.contains(spot.screenPoint) }, "a card is behind \(spot.screenPoint)")
        }
        let detail = app.descendants(matching: .any)["screen.postDetail"]

        under.tap()
        XCTAssertFalse(detail.waitForExistence(timeout: 3), "the card behind the safe area did not open")
        XCTAssertTrue(app.descendants(matching: .any)["screen.home"].exists, "still on Home")

        gap.tap()
        XCTAssertFalse(detail.waitForExistence(timeout: 3), "the card behind the gap did not open")
    }
}
