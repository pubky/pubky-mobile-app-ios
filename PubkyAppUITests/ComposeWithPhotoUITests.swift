import XCTest

/// A post with a photo over the `restored` fixture: `-uiAttachSampleImage` attaches a JPEG drawn at launch (the system
/// photo picker cannot be driven from here), the fake homeserver takes the upload, and the post shows its picture at
/// once from the uploaded file.
@MainActor
final class ComposeWithPhotoUITests: XCTestCase {
    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    func testComposeWithPhoto() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-uiAttachSampleImage"]
        app.launch()

        let compose = app.buttons["home.compose"]
        XCTAssertTrue(compose.waitForExistence(timeout: 15), "the Home compose button")
        compose.tap()
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10), "the composer")

        let attachment = element(app, "composer.attachment.0")
        XCTAssertTrue(attachment.waitForExistence(timeout: 10), "the sample photo is in the draft")
        let loaded = NSPredicate(format: "label == %@", "Image 1 of 1")
        expectation(for: loaded, evaluatedWith: attachment)
        waitForExpectations(timeout: 10)
        XCTAssertTrue(app.buttons["composer.removeAttachment.0"].exists, "with its trash button")
        XCTAssertTrue(app.buttons["composer.photoButton"].isEnabled, "nine more fit")

        field.typeText("A photo from the fixture")
        let post = app.buttons["composer.post"]
        XCTAssertTrue(post.isEnabled)
        post.tap()
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 15), "the sheet closed")
        XCTAssertTrue(app.staticTexts["Post published"].waitForExistence(timeout: 5), "the confirmation banner")

        let card = app.descendants(matching: .any).matching(identifier: "post.card").firstMatch
        XCTAssertTrue(card.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "A photo from the fixture")).firstMatch.waitForExistence(timeout: 10), "the new post is the first card")
        XCTAssertTrue(card.buttons["post.image.loaded"].waitForExistence(timeout: 10), "with its picture, drawn from the uploaded file (the CDN has no such file); tapping it opens the viewer")
    }

    func testRemovingThePhotoLeavesNothingToPost() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored", "-uiAttachSampleImage"]
        app.launch()

        let compose = app.buttons["home.compose"]
        XCTAssertTrue(compose.waitForExistence(timeout: 15), "the Home compose button")
        compose.tap()
        let attachment = element(app, "composer.attachment.0")
        XCTAssertTrue(attachment.waitForExistence(timeout: 10), "the sample photo is in the draft")
        expectation(for: NSPredicate(format: "label == %@", "Image 1 of 1"), evaluatedWith: attachment)
        waitForExpectations(timeout: 10)
        let post = app.buttons["composer.post"]
        XCTAssertTrue(post.isEnabled, "a photo alone can be posted")

        app.buttons["composer.removeAttachment.0"].tap()
        XCTAssertTrue(attachment.waitForNonExistence(timeout: 5), "the photo is gone from the draft")
        XCTAssertFalse(app.buttons["composer.removeAttachment.0"].exists)
        XCTAssertFalse(post.isEnabled, "nothing left to post")
        XCTAssertTrue(app.buttons["composer.photoButton"].isEnabled)

        // Nothing to lose: Cancel closes at once.
        app.buttons["composer.cancel"].tap()
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "the sheet closed")
    }
}
