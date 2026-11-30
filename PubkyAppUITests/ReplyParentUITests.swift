import XCTest

/// The reply sheet quotes the post it answers with its media, not just its words. `-uiReplyParent` puts a
/// post with only an image, or only a link, first in the fixture feed.
@MainActor
final class ReplyParentUITests: XCTestCase {
    private func launch(parent: String) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-uiReplyParent", parent]
        app.launch()
        return app
    }

    /// Taps the first card's reply pill and returns the composer's text view once the sheet is up.
    private func openReply(_ app: XCUIApplication) -> XCUIElement {
        let pill = app.buttons["post.reply"].firstMatch
        XCTAssertTrue(pill.waitForExistence(timeout: 15), "the first card's reply pill")
        app.scroll(to: pill)
        pill.tap()
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10), "the reply sheet")
        return field
    }

    private func screenshot(_ app: XCUIApplication, named name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    /// With the keyboard up, the field must still be on screen above it, under the quoted post.
    private func assertFieldStaysUsable(_ app: XCUIApplication, field: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        field.typeText("Nice one")
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5), "the keyboard is up", file: file, line: line)
        XCTAssertTrue(field.isHittable, "the text field is still reachable", file: file, line: line)
        XCTAssertLessThanOrEqual(field.frame.minY + 40, keyboard.frame.minY, "at least a line of the field shows above the keyboard", file: file, line: line)
    }

    func testAnImageOnlyParentShowsItsPictureInsteadOfTheWordAttachment() {
        let app = launch(parent: "image")
        let field = openReply(app)

        let parent = app.descendants(matching: .any)["composer.parent"]
        XCTAssertTrue(parent.exists, "the post being answered")
        XCTAssertTrue(parent.label.contains("1 image"), "the picture is part of what the sheet quotes: \(parent.label)")
        XCTAssertFalse(parent.label.contains("Attachment"), "no stand-in word: \(parent.label)")
        assertFieldStaysUsable(app, field: field)
        screenshot(app, named: "reply-to-image-post")
    }

    func testALinkOnlyParentShowsItsPreviewCard() {
        let app = launch(parent: "link")
        let field = openReply(app)

        let parent = app.descendants(matching: .any)["composer.parent"]
        XCTAssertTrue(parent.exists, "the post being answered")
        XCTAssertTrue(parent.label.contains("Link: youtube.com"), "the link card is part of what the sheet quotes: \(parent.label)")
        assertFieldStaysUsable(app, field: field)
        screenshot(app, named: "reply-to-link-post")
    }
}
