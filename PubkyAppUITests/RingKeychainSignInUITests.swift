import XCTest

/// Signing in with a pubky Pubky Ring shares through the keychain, from the sign-in screen's list. `-uiRingKeys default`
/// shares the fixture viewer, whom Nexus knows as "Satoshi", and a pubky nobody knows, which has no homeserver;
/// `-uiRingKeys mismatch` shares the viewer with a key that is another pubky's. A tap approves the sign-in in the app: with
/// `authenticated` the relay answers with the session of the key it approved, with `signedOut` it never answers.
@MainActor
final class RingKeychainSignInUITests: XCTestCase {
    /// `SDKFixtures.pubky`.
    private let viewer = "8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo"
    /// `SDKFixtures.unknownPubky`.
    private let unknown = "hqs71m75ftoj5qeozgxfwtch3cc8gmugp914ee5h635y9n157ieh"

    private func launch(_ fixture: String, ringKeys: String? = "default", _ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", fixture] + (ringKeys.map { ["-uiRingKeys", $0] } ?? []) + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// The card of `pubky` as a button, which it is unless it is signing in.
    private func row(_ app: XCUIApplication, _ pubky: String) -> XCUIElement {
        app.buttons["signIn.ring.\(pubky)"]
    }

    private func wait(_ element: XCUIElement, label: String, timeout: TimeInterval = 10) {
        expectation(for: NSPredicate(format: "label == %@", label), evaluatedWith: element)
        waitForExpectations(timeout: timeout)
    }

    /// `String.shortPubky`.
    private func short(_ pubky: String) -> String {
        "\(pubky.prefix(5))…\(pubky.suffix(4))"
    }

    private func screenshot(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    // MARK: The list

    func testRowsShowTheNexusNameOrTheBareKey() {
        let app = launch("signedOut")
        XCTAssertTrue(element(app, "signIn.ringList").waitForExistence(timeout: 10))
        wait(row(app, viewer), label: "Sign in as Satoshi")
        XCTAssertEqual(row(app, unknown).label, "Sign in as \(short(unknown))", "Nexus and the homeserver know no name for it")
        XCTAssertFalse(element(app, "signIn.ringEmpty").exists)
        XCTAssertFalse(element(app, "signIn.button").exists, "the deep-link sign-in is hidden")
        XCTAssertTrue(element(app, "signIn.join").exists, "New here? stays")
        screenshot(app, "Ring pubkys")
    }

    func testWithoutRingTheEmptyCardOffersToGetIt() {
        let app = launch("error", ringKeys: nil)
        XCTAssertTrue(element(app, "signIn.ringEmpty").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Sign in with Pubky Ring"].exists)
        XCTAssertEqual(element(app, "signIn.ringOpen").label, "Get Pubky Ring")
        XCTAssertFalse(element(app, "signIn.ringList").exists)
        screenshot(app, "Ring not installed")
    }

    func testWithRingSharingNoPubkyTheEmptyCardOffersToOpenIt() {
        let app = launch("signedOut", ringKeys: nil)
        XCTAssertTrue(element(app, "signIn.ringEmpty").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["No pubkys found"].exists)
        XCTAssertEqual(element(app, "signIn.ringOpen").label, "Open Pubky Ring")
        screenshot(app, "Ring installed, no pubkys")
    }

    // MARK: Signing in

    func testATapSignsInAndLandsOnHome() {
        let app = launch("authenticated")
        XCTAssertTrue(row(app, viewer).waitForExistence(timeout: 10))
        row(app, viewer).tap()
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Hello from the fixture feed")).firstMatch.waitForExistence(timeout: 10))
    }

    func testANewAccountStartsTheOnboarding() {
        let app = launch("authenticated", ["-uiNewAccount"])
        XCTAssertTrue(row(app, viewer).waitForExistence(timeout: 10))
        row(app, viewer).tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForExistence(timeout: 20), "a pubky without a profile starts the onboarding")
        XCTAssertTrue(app.staticTexts["Create your profile."].waitForExistence(timeout: 10))
    }

    func testCancelWhileSigningInReturnsToTheList() {
        let app = launch("signedOut")
        XCTAssertTrue(row(app, viewer).waitForExistence(timeout: 10))
        row(app, viewer).tap()

        // The relay never answers: the card shows progress and Cancel, and the other card waits.
        let cancel = element(app, "signIn.ringCancel")
        XCTAssertTrue(cancel.waitForExistence(timeout: 10))
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Signing in…")).firstMatch.exists)
        XCTAssertFalse(row(app, unknown).isEnabled, "one sign-in at a time")
        screenshot(app, "Signing in")

        cancel.tap()
        XCTAssertTrue(app.staticTexts["Sign-in cancelled"].waitForExistence(timeout: 10))
        XCTAssertTrue(row(app, viewer).waitForExistence(timeout: 10), "the card is a button again")
        XCTAssertTrue(row(app, viewer).isEnabled)
        XCTAssertTrue(row(app, unknown).isEnabled)
        XCTAssertFalse(element(app, "signIn.ringCancel").exists)
        screenshot(app, "Sign-in cancelled")
    }

    func testAPreviousSignInStillFinishingShowsTheLockout() {
        let app = launch("finishingPrevious")
        XCTAssertTrue(row(app, viewer).waitForExistence(timeout: 10))
        row(app, viewer).tap()
        XCTAssertTrue(element(app, "screen.finishingPrevious").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["A previous sign-in is still finishing"].exists)
    }

    // MARK: Refusals

    func testAKeyOfAnotherPubkyIsRefusedAndTheListStays() {
        // A Ring that would answer, so only the check of the key keeps the sign-in from going through.
        let app = launch("authenticated", ringKeys: "mismatch")
        XCTAssertTrue(row(app, viewer).waitForExistence(timeout: 10))
        row(app, viewer).tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Couldn't use that pubky"].exists)
        XCTAssertTrue(row(app, viewer).waitForExistence(timeout: 10))
        XCTAssertTrue(row(app, viewer).isEnabled, "it can be tried again")
        XCTAssertFalse(element(app, "screen.home").exists)
        screenshot(app, "Key of another pubky")
    }

    func testAPubkyWithNoHomeserverSaysItIsNotSetUp() {
        let app = launch("authenticated")
        XCTAssertTrue(row(app, unknown).waitForExistence(timeout: 10))
        row(app, unknown).tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["This pubky isn't set up yet"].exists)
        XCTAssertTrue(row(app, unknown).isEnabled)
        XCTAssertFalse(element(app, "screen.home").exists)
        screenshot(app, "Pubky not set up")
    }
}
