import XCTest

extension XCUIApplication {
    /// Scrolls the feed a little at a time until `element` exists and can be tapped: the list builds rows as
    /// they come near the screen, and a full swipe would carry a card past it, out of the accessibility tree.
    @MainActor
    func scroll(to element: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        _ = descendants(matching: .any).matching(identifier: "post.card").firstMatch.waitForExistence(timeout: 15)
        var drags = 0
        while !(element.exists && element.isHittable), drags < 14 {
            let start = coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.62))
            start.press(forDuration: 0.05, thenDragTo: coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.42)))
            drags += 1
        }
        XCTAssertTrue(element.exists && element.isHittable, "\(element) can be tapped", file: file, line: line)
    }
}
