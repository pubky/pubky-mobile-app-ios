import XCTest

/// The reply bar of a post's detail and the pills of a profile header at the default text size and at the largest
/// accessibility size. At the default size they keep their design heights (the bar's 44pt capsule, the 32pt pills);
/// at the largest their text grows them instead of being clipped to a fixed frame. Attaches a screenshot of each.
@MainActor
final class ProfileReplyBarDynamicTypeUITests: XCTestCase {
    private static let defaultSize = "UICTContentSizeCategoryL"
    private static let largestSize = "UICTContentSizeCategoryAccessibilityXXXL"

    private func launch(size: String) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-UIPreferredContentSizeCategoryName", size]
        app.launch()
        return app
    }

    private func screenshot(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// The control's height at the default size is the design's and at the largest size it has grown with the text.
    private func assertHeight(_ element: XCUIElement, _ what: String, design: CGFloat, largest: Bool, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(element.waitForExistence(timeout: 10), "\(what) exists", file: file, line: line)
        if largest {
            XCTAssertGreaterThan(element.frame.height, design * 1.4, "\(what) grows with the text: \(element.frame.height)pt", file: file, line: line)
        } else {
            XCTAssertEqual(element.frame.height, design, accuracy: 2, "\(what) keeps the design height: \(element.frame.height)pt", file: file, line: line)
        }
    }

    private func tour(size: String, name: String, largest: Bool) {
        let app = launch(size: size)

        // The reply bar under a post's thread.
        let text = app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Hello from the fixture feed")).firstMatch
        XCTAssertTrue(text.waitForExistence(timeout: 15))
        text.coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        let bar = app.buttons["postDetail.replyBar"]
        assertHeight(bar, "the reply bar", design: 60, largest: largest)
        XCTAssertTrue(bar.isHittable, "the reply bar is on screen")
        screenshot(app, "\(name)-reply-bar")

        // The own profile's header: avatar row, pills, status line.
        app.navigationBars.buttons.element(boundBy: 0).tap()
        let profile = app.buttons["home.profile"]
        XCTAssertTrue(profile.waitForExistence(timeout: 10))
        profile.tap()
        let copy = app.buttons["Copy pubky"]
        assertHeight(copy, "the copy pill", design: 32, largest: largest)
        screenshot(app, "\(name)-profile-header")
        let signOut = app.buttons["profile.signOut"]
        for _ in 0..<4 where !signOut.isHittable { app.swipeUp() }
        assertHeight(signOut, "the sign-out pill", design: 32, largest: largest)
        screenshot(app, "\(name)-profile-header-pills")
    }

    func testAtTheDefaultSize() { tour(size: Self.defaultSize, name: "default", largest: false) }

    func testAtTheLargestAccessibilitySize() { tour(size: Self.largestSize, name: "ax5", largest: true) }
}
