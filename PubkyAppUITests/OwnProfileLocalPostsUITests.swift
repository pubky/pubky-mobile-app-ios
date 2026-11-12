import XCTest

/// What the viewer publishes or deletes shows on their own profile at once: the Replies tab lists a reply they just
/// wrote, and the post and reply counts agree with the lists. The fixture's own profile counts one post and no replies.
@MainActor
final class OwnProfileLocalPostsUITests: XCTestCase {
    private func launch(_ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    private func publish(_ app: XCUIApplication, _ text: String) {
        let field = app.textViews["composer.text"]
        XCTAssertTrue(field.waitForExistence(timeout: 10), "the composer")
        field.typeText(text)
        app.buttons["composer.post"].tap()
        XCTAssertTrue(element(app, "screen.composer").waitForNonExistence(timeout: 10), "the sheet closed")
    }

    private func openOwnProfile(_ app: XCUIApplication) {
        let profile = app.buttons["home.profile"]
        XCTAssertTrue(profile.waitForExistence(timeout: 15))
        profile.tap()
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
    }

    func testAReplyShowsOnTheRepliesTabAndInItsCount() {
        let app = launch()
        let pill = app.buttons["post.reply"].firstMatch
        XCTAssertTrue(pill.waitForExistence(timeout: 15))
        pill.tap()
        publish(app, "A reply for my profile")

        openOwnProfile(app)
        XCTAssertTrue(app.staticTexts["Posts by Satoshi (1)"].waitForExistence(timeout: 10), "a reply is not a post")
        element(app, "profile.tab.replies").tap()
        XCTAssertTrue(app.staticTexts["A reply for my profile"].waitForExistence(timeout: 10), "the reply is on the Replies tab")
        XCTAssertTrue(app.staticTexts["Replies (1)"].exists, "and counted")
    }

    func testAPostCountsInThePostsHeading() {
        let app = launch()
        let compose = app.buttons["home.compose"]
        XCTAssertTrue(compose.waitForExistence(timeout: 15))
        compose.tap()
        publish(app, "A post for my profile")

        openOwnProfile(app)
        XCTAssertTrue(app.staticTexts["Posts by Satoshi (2)"].waitForExistence(timeout: 10), "the fixture's one post and the new one")
        XCTAssertTrue(app.staticTexts["A post for my profile"].exists)
    }

    func testADeletedPostLeavesTheCount() {
        let app = launch(["-uiDeletionFixtures"])
        let menu = app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label CONTAINS %@", "A post I will delete")).firstMatch.buttons["post.menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 15))
        menu.tap()
        app.buttons["Delete post"].tap()
        // The confirmation shows once the menu's popover has closed.
        XCTAssertTrue(app.staticTexts["Delete post?"].waitForExistence(timeout: 5), "the confirmation")
        app.buttons["post.delete.confirm"].firstMatch.tap()
        XCTAssertTrue(app.staticTexts["A post I will delete"].waitForNonExistence(timeout: 10))

        openOwnProfile(app)
        XCTAssertTrue(app.staticTexts["Posts by Satoshi (0)"].waitForExistence(timeout: 10), "the fixture's one post, deleted")
    }
}
