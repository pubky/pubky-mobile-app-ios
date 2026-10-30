import XCTest

/// Tapping a post's picture opens it full screen (web: the carousel dialog), not the post; the close button and a swipe
/// down bring the feed back. The fixture feed's second post has one picture.
@MainActor
final class MediaViewerUITests: XCTestCase {
    private func launch() -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    private func screenshot(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// Scrolls to the picture post's picture, once it has loaded: a button that opens the viewer.
    private func picture(_ app: XCUIApplication) -> XCUIElement {
        let picture = app.buttons.matching(identifier: "post.image.loaded").firstMatch
        app.scroll(to: picture)
        XCTAssertEqual(picture.label, "photo.png")
        return picture
    }

    func testTappingAPictureOpensTheViewerAndCloseBringsTheFeedBack() {
        let app = launch()
        let picture = picture(app)
        screenshot(app, "feed")

        picture.tap()
        XCTAssertTrue(element(app, "media.viewer").waitForExistence(timeout: 5), "the viewer opened")
        XCTAssertFalse(element(app, "screen.postDetail").exists, "the picture took the tap, the card did not open")
        screenshot(app, "viewer")

        app.buttons["media.viewer.close"].tap()
        XCTAssertTrue(element(app, "media.viewer").waitForNonExistence(timeout: 5))
        XCTAssertTrue(picture.exists, "back on the feed")
    }

    func testASwipeDownClosesTheViewer() {
        let app = launch()
        picture(app).tap()
        let viewer = element(app, "media.viewer")
        XCTAssertTrue(viewer.waitForExistence(timeout: 5))

        let start = viewer.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4))
        start.press(forDuration: 0.05, thenDragTo: viewer.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.85)))
        XCTAssertTrue(viewer.waitForNonExistence(timeout: 5), "the swipe down closed it")
    }

    func testADoubleTapZoomsInAndTheViewerStaysOpen() {
        let app = launch()
        picture(app).tap()
        let viewer = element(app, "media.viewer")
        XCTAssertTrue(viewer.waitForExistence(timeout: 5))

        viewer.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).doubleTap()
        screenshot(app, "zoomed")
        XCTAssertTrue(viewer.exists)
    }
}
