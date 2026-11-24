import XCTest

extension XCUIApplication {
    /// The padding of the floating bar's row above its buttons (`Spacing.s3`). The row takes taps from there down, so a
    /// tap in it lands on the bar (or the nearer button), not on the content behind.
    static let bottomBarRowPadding: CGFloat = 12

    /// The floating bar's first button. The bar starts taking taps `bottomBarRowPadding` above its top. It does not
    /// exist while the keyboard is up, as the bar is hidden then.
    @MainActor
    var bottomBarButton: XCUIElement {
        descendants(matching: .any)["home.bottomBar"].buttons.firstMatch
    }

    /// Whether `element` sits fully above the floating bar's row, which starts `bottomBarRowPadding` above its buttons.
    /// `isHittable` does not see the bar, which is drawn over the content: a tap on an element under the row lands on
    /// the bar.
    @MainActor
    func isClearOfBottomBar(_ element: XCUIElement) -> Bool {
        let bar = bottomBarButton
        return !bar.exists || element.frame.maxY <= bar.frame.minY - Self.bottomBarRowPadding
    }

    /// Scrolls the feed a little at a time until `element` exists, can be tapped and sits fully above the floating
    /// bar's row: the list builds rows as they come near the screen, and a full swipe would carry a card past it,
    /// out of the accessibility tree.
    @MainActor
    func scroll(to element: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        _ = descendants(matching: .any).matching(identifier: "post.card").firstMatch.waitForExistence(timeout: 15)
        func tappable() -> Bool {
            element.exists && element.isHittable && isClearOfBottomBar(element)
        }
        var drags = 0
        while !tappable(), drags < 14 {
            let start = coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.62))
            start.press(forDuration: 0.05, thenDragTo: coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.42)))
            drags += 1
        }
        XCTAssertTrue(tappable(), "\(element) can be tapped above the bar: \(element.frame) vs bar \(bottomBarButton.frame)", file: file, line: line)
    }
}
