import XCTest

/// Journeys driven by the `-uiFixture <name>` launch argument (debug builds only).
final class SignInJourneyUITests: XCTestCase {
    private func launch(_ fixture: String) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", fixture]
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    func testSignedOutShowsSignInScreen() {
        let app = launch("signedOut")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "screen.signIn").exists)
        XCTAssertFalse(element(app, "signIn.notice").exists)
    }

    func testWaitingForRingAndCancel() {
        let app = launch("waiting")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(element(app, "screen.waiting").waitForExistence(timeout: 10))
        element(app, "waiting.cancel").tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Sign-in cancelled"].exists)
    }

    func testFinishingPreviousLockout() {
        let app = launch("finishingPrevious")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(element(app, "screen.finishingPrevious").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["A previous sign-in is still finishing"].exists)
    }

    func testRingUnavailableShowsStoreLink() {
        let app = launch("error")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "signIn.ringStoreLink").exists)
        XCTAssertTrue(app.staticTexts["Pubky Ring isn't available"].exists)
    }

    func testRestoringState() {
        let app = launch("restoring")
        XCTAssertTrue(element(app, "screen.restoring").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Restoring your session…"].exists)
        XCTAssertFalse(element(app, "signIn.button").exists)
    }

    func testAuthenticatedJourneyThroughFakeRingLandsOnHome() {
        let app = launch("authenticated")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["Hello from the fixture feed."].waitForExistence(timeout: 10))
    }

    func testRestoredSessionShowsHomeThenProfileAndSignOut() {
        let app = launch("restored")
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 10))

        element(app, "home.profile").tap()
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Satoshi"].waitForExistence(timeout: 10))
        element(app, "profile.signOut").tap()
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
    }

    func testPostDetailShowsReplies() {
        let app = launch("restored")
        XCTAssertTrue(app.staticTexts["Hello from the fixture feed."].waitForExistence(timeout: 15))
        app.staticTexts["Hello from the fixture feed."].tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["First reply."].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Second reply."].exists)
    }
}
