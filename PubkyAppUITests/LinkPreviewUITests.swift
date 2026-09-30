import XCTest

/// The fixture feed's first post links https://pubky.app/about; the fake web proxy answers its
/// metadata, so these run offline (the page image is the only thing that would touch a network).
@MainActor
final class LinkPreviewUITests: XCTestCase {
    private func launch() -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()
        return app
    }

    private func preview(_ app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post.linkPreview").firstMatch
    }

    func testPreviewShowsTheProxyMetadataWithEntitiesDecoded() {
        let app = launch()
        let card = preview(app)
        XCTAssertTrue(card.waitForExistence(timeout: 15), "the first post's link preview")
        XCTAssertTrue(card.label.contains("Unlock the web & own your data"), "title from the proxy, &amp; decoded: \(card.label)")
        XCTAssertTrue(card.label.contains("pubky.app"), "host: \(card.label)")
    }

    func testTappingThePreviewAsksBeforeLeavingAndDoesNotOpenThePost() {
        let app = launch()
        let card = preview(app)
        XCTAssertTrue(card.waitForExistence(timeout: 15))
        card.tap()

        XCTAssertTrue(app.staticTexts["Leave Pubky?"].waitForExistence(timeout: 5), "the confirmation of the privacy setting")
        XCTAssertTrue(app.staticTexts["https://pubky.app/about"].exists, "the full destination is shown")
        XCTAssertTrue(app.buttons["Open pubky.app"].exists)
        XCTAssertFalse(app.descendants(matching: .any)["screen.postDetail"].exists, "the tap belongs to the card, not to the post behind it")

        // A sheet with Cancel on some runtimes, a popover (tap outside) on others.
        if app.buttons["Cancel"].exists {
            app.buttons["Cancel"].tap()
        } else {
            app.otherElements["PopoverDismissRegion"].firstMatch.tap()
        }
        XCTAssertTrue(app.staticTexts["Leave Pubky?"].waitForNonExistence(timeout: 5))
        XCTAssertTrue(card.exists, "still on the feed")
    }
}
