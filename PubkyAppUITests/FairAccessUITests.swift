import XCTest

/// "New here?": the phone step of the web's Fair Access (Selection, Phone, Code), then Install, whose Continue asks the fake
/// Ring to create and sign up a pubky. The fake Homegate takes the code 123456 and hands out an invite code, and no
/// fixture run ever texts a real phone. `-uiSmsInfo <geoblocked|unavailable>` and `-uiFailSmsSend <blocked|rateLimited>` make it
/// refuse; `-uiKeepInvite` lets the saved invite code survive a relaunch. `authenticated -uiNewAccount` ends in the
/// onboarding's profile step (with `-uiRingWithoutPubky`, only for a sign-up link); `waiting` and `error` end the sign-up
/// attempt without a session.
@MainActor
final class FairAccessUITests: XCTestCase {
    private let number = "+12015550123"

    private func launch(fixture: String = "signedOut", newAccount: Bool = false, _ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", fixture] + (newAccount ? ["-uiNewAccount"] : []) + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    private func text(_ app: XCUIApplication, containing fragment: String) -> XCUIElement {
        app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    /// The steps are scroll views: swipe until `element` can be tapped.
    private func reveal(_ element: XCUIElement, in app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        for _ in 0..<8 where !element.isHittable { app.swipeUp() }
        XCTAssertTrue(element.isHittable, "\(element) can be tapped", file: file, line: line)
    }

    private func waitUntilEnabled(_ element: XCUIElement, timeout: TimeInterval = 15) {
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: element)
        waitForExpectations(timeout: timeout)
    }

    // MARK: Steps

    /// "New here?", then Selection.
    private func openFairAccess(_ app: XCUIApplication) {
        let join = app.buttons["signIn.join"]
        XCTAssertTrue(join.waitForExistence(timeout: 10), "\"New here?\" under the sign-in button")
        join.tap()
        XCTAssertTrue(element(app, "screen.fairAccess").waitForExistence(timeout: 5))
    }

    /// Selection, then the phone step.
    private func openPhoneStep(_ app: XCUIApplication) {
        openFairAccess(app)
        let receive = app.buttons["fairAccess.receiveCode"]
        XCTAssertTrue(receive.waitForExistence(timeout: 10), "the card shows once the check has answered")
        waitUntilEnabled(receive)
        reveal(receive, in: app)
        receive.tap()
        XCTAssertTrue(element(app, "screen.fairAccessPhone").waitForExistence(timeout: 5))
    }

    private func enter(_ value: String, into field: XCUIElement) {
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        field.typeText(value)
    }

    /// The phone step: the number typed and Send Code tapped.
    private func sendCode(_ app: XCUIApplication, number: String? = nil) {
        enter(number ?? self.number, into: app.textFields["fairAccess.phone"])
        let send = app.buttons["fairAccess.sendCode"]
        reveal(send, in: app)
        send.tap()
    }

    /// The code step: the code typed and Verify Code tapped.
    private func verifyCode(_ app: XCUIApplication, code: String = "123456") {
        XCTAssertTrue(element(app, "screen.fairAccessCode").waitForExistence(timeout: 10))
        enter(code, into: app.textFields["fairAccess.code"])
        let verify = app.buttons["fairAccess.verify"]
        reveal(verify, in: app)
        waitUntilEnabled(verify)
        verify.tap()
    }

    /// Selection to Install with a valid code.
    private func reachInstall(_ app: XCUIApplication) {
        openPhoneStep(app)
        sendCode(app)
        verifyCode(app)
        XCTAssertTrue(element(app, "screen.join").waitForExistence(timeout: 10), "Install, with the invite code in hand")
    }

    private func continueWithRing(_ app: XCUIApplication) {
        let next = app.buttons["join.continueWithRing"]
        XCTAssertTrue(next.waitForExistence(timeout: 5))
        reveal(next, in: app)
        next.tap()
    }

    // MARK: Journeys

    func testNewHereOpensFairAccessAndBackReturns() {
        let app = launch()
        openFairAccess(app)

        XCTAssertTrue(app.staticTexts["LESS PRIVATE, BUT EASY"].waitForExistence(timeout: 10), "the web's SMS card")
        XCTAssertTrue(text(app, containing: "Synonym Software, S.A. de C.V.").exists, "the legal footer")
        let receive = app.buttons["fairAccess.receiveCode"]
        XCTAssertTrue(receive.exists)
        waitUntilEnabled(receive)

        let back = app.buttons["fairAccess.back"]
        reveal(back, in: app)
        back.tap()
        XCTAssertTrue(element(app, "screen.signIn").waitForExistence(timeout: 5))
        XCTAssertFalse(element(app, "screen.fairAccess").exists)
    }

    func testTheFootersLinksOpenTheInAppTexts() {
        let app = launch()
        openFairAccess(app)

        let terms = app.links["Terms of Service"]
        XCTAssertTrue(terms.waitForExistence(timeout: 10), "the legal footer's link")
        reveal(terms, in: app)
        terms.tap()
        let sheet = element(app, "screen.legal.terms")
        XCTAssertTrue(sheet.waitForExistence(timeout: 5), "the app's own text, not pubky.app/terms")
        XCTAssertTrue(app.staticTexts["TERMS AND CONDITIONS"].exists)
        app.buttons["legal.close"].tap()
        XCTAssertTrue(sheet.waitForNonExistence(timeout: 5))

        let privacy = app.links["Privacy Policy"]
        reveal(privacy, in: app)
        privacy.tap()
        XCTAssertTrue(element(app, "screen.legal.privacy").waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["SCOPE"].exists)
        app.buttons["legal.close"].tap()
        XCTAssertTrue(element(app, "screen.legal.privacy").waitForNonExistence(timeout: 5))
        XCTAssertTrue(element(app, "screen.fairAccess").exists, "still on Selection")
    }

    func testPhoneCodeThenRingSignUpStartsTheOnboarding() {
        // A Ring with no pubky answers only the sign-up link: a sign-in link would stay on the waiting screen.
        let app = launch(fixture: "authenticated", newAccount: true, ["-uiRingWithoutPubky"])
        openPhoneStep(app)

        enter(number, into: app.textFields["fairAccess.phone"])
        XCTAssertTrue(element(app, "fairAccess.phoneValid").waitForExistence(timeout: 5), "the check mark of a valid number")
        let send = app.buttons["fairAccess.sendCode"]
        reveal(send, in: app)
        send.tap()

        XCTAssertTrue(element(app, "screen.fairAccessCode").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["We sent a 6-digit verification code to +12015550123."].exists)
        verifyCode(app)

        // Install: what the old join screen showed, without the lines that sent someone to Ring or to the web first.
        XCTAssertTrue(element(app, "screen.join").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Pubky Ring is a keychain for your identity keys in the Pubky ecosystem."].exists)
        XCTAssertTrue(element(app, "join.appStore").exists)
        XCTAssertFalse(app.staticTexts["Create your pubky in Pubky Ring first. Ring asks for an invite code."].exists, "nothing has to happen in Ring first")
        XCTAssertFalse(element(app, "join.getInvite").exists, "and no link to the web's sign-up")

        // The fake Ring approves the sign-up link; the pubky has no profile.json: the profile step, not Home.
        continueWithRing(app)
        XCTAssertTrue(element(app, "screen.editProfile").waitForExistence(timeout: 20))
        XCTAssertTrue(app.staticTexts["Create your profile."].waitForExistence(timeout: 10))
    }

    func testASessionSpendsTheSavedCode() {
        // The fixture's pubky has a profile: the sign-up's session lands on Home.
        let app = launch(fixture: "authenticated")
        reachInstall(app)
        continueWithRing(app)
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 20))

        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 15))
        settings.tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        element(app, "settings.tab.account").tap()
        XCTAssertTrue(element(app, "profile.signOut").waitForExistence(timeout: 5))
        element(app, "profile.signOut").tap()

        // The code went when the session started: "New here?" opens Selection, not Install.
        openFairAccess(app)
        XCTAssertFalse(element(app, "screen.join").exists, "the code was spent")
    }

    func testAnInvalidNumberShowsTheWebsError() {
        let app = launch()
        openPhoneStep(app)
        sendCode(app, number: "12015550123")

        XCTAssertTrue(app.staticTexts["Enter a valid mobile number including country code."].waitForExistence(timeout: 5))
        XCTAssertTrue(element(app, "screen.fairAccessPhone").exists, "nothing was sent: still the phone step")
    }

    func testAWrongCodeSaysInvalidAndKeepsTheDigits() {
        let app = launch()
        openPhoneStep(app)
        sendCode(app)
        verifyCode(app, code: "000000")

        XCTAssertTrue(app.staticTexts["Verification Code Invalid. Try again."].waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "screen.fairAccessCode").exists)
        XCTAssertEqual(app.textFields["fairAccess.code"].value as? String, "000000", "the digits stay")
    }

    func testARefusedSeventhDigitDoesNotStayInTheCodeField() {
        let app = launch()
        openPhoneStep(app)
        sendCode(app)
        XCTAssertTrue(element(app, "screen.fairAccessCode").waitForExistence(timeout: 10))

        // The model keeps six digits: the seventh does not stay behind in the field, so one Backspace takes the sixth.
        let field = app.textFields["fairAccess.code"]
        enter("1234567", into: field)
        field.typeText(XCUIKeyboardKey.delete.rawValue)
        expectation(for: NSPredicate(format: "value == %@", "12345"), evaluatedWith: field)
        waitForExpectations(timeout: 5)
    }

    func testATapOnTheBoxesFocusesTheCodeField() {
        let app = launch()
        openPhoneStep(app)
        sendCode(app)
        XCTAssertTrue(element(app, "screen.fairAccessCode").waitForExistence(timeout: 10))
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5), "the step focuses the field")

        // The keyboard dragged away, then a tap on the first box's corner, off the field's line of text, brings it back.
        let margin = app.coordinate(withNormalizedOffset: CGVector(dx: 0.02, dy: 0.25))
        margin.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.02, dy: 0.98)))
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5))
        let field = app.textFields["fairAccess.code"]
        field.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: 4, dy: 4)).tap()
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5), "a tap anywhere on the boxes focuses the field")
    }

    func testResendWaitsAMinute() {
        let app = launch()
        openPhoneStep(app)
        sendCode(app)

        XCTAssertTrue(element(app, "screen.fairAccessCode").waitForExistence(timeout: 10))
        let resend = app.buttons["fairAccess.resend"]
        XCTAssertTrue(resend.waitForExistence(timeout: 5))
        XCTAssertFalse(resend.isEnabled, "locked for 60 s")
        XCTAssertTrue(resend.label.hasPrefix("Resend Code ("), "counting down: \(resend.label)")
    }

    func testAGeoblockedCountryCannotReceiveACode() {
        let app = launch(["-uiSmsInfo", "geoblocked"])
        openFairAccess(app)

        let alert = element(app, "fairAccess.unavailable")
        XCTAssertTrue(alert.waitForExistence(timeout: 10))
        XCTAssertTrue(alert.label.contains("Currently not available in your country"), alert.label)
        XCTAssertFalse(app.buttons["fairAccess.receiveCode"].isEnabled)
    }

    func testABlockedNumberSaysSo() {
        let app = launch(["-uiFailSmsSend", "blocked"])
        openPhoneStep(app)
        sendCode(app)

        XCTAssertTrue(app.staticTexts["This phone number cannot be used for verification."].waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "screen.fairAccessPhone").exists)
    }

    func testARateLimitSaysTooManyAttempts() {
        let app = launch(["-uiFailSmsSend", "rateLimited"])
        openPhoneStep(app)
        sendCode(app)

        // As pubky.app shows it: it cannot read the seconds to wait, so neither does the app.
        XCTAssertTrue(app.staticTexts["Too many verification attempts"].waitForExistence(timeout: 10))
        XCTAssertFalse(text(app, containing: "Retry in").exists)
    }

    func testRingMissingKeepsInstallItsCodeAndOnlyItsOwnNotice() {
        let app = launch(fixture: "error")

        // An earlier sign-in's notice is the sign-in screen's: it does not follow "New here?" into Fair Access.
        let signIn = app.buttons["signIn.button"]
        XCTAssertTrue(signIn.waitForExistence(timeout: 10))
        signIn.tap()
        XCTAssertTrue(text(app, containing: "Pubky Ring isn't available").waitForExistence(timeout: 10))
        reachInstall(app)
        XCTAssertFalse(element(app, "signIn.notice").exists, "the sign-in's notice stayed behind")

        // Continue: Ring cannot be opened, and Install says so, with the same code still in hand.
        continueWithRing(app)
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(text(app, containing: "Pubky Ring isn't available").exists)
        XCTAssertTrue(element(app, "signIn.ringStoreLink").exists)

        // Again: still Install (the code was kept, so no phone step), still the same notice, and Continue works again.
        continueWithRing(app)
        waitUntilEnabled(app.buttons["join.continueWithRing"])
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "screen.join").exists)
        XCTAssertFalse(element(app, "screen.fairAccess").exists)

        // Back starts over, and the attempt's notice goes with it: it does not show on the next Install.
        let back = app.buttons["join.back"]
        reveal(back, in: app)
        back.tap()
        XCTAssertTrue(element(app, "screen.fairAccess").waitForExistence(timeout: 5))
        openPhoneStepFromSelection(app)
        sendCode(app)
        verifyCode(app)
        XCTAssertTrue(element(app, "screen.join").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "signIn.notice").waitForNonExistence(timeout: 3), "the earlier attempt's notice went with Back")
    }

    func testCancellingTheSignUpReturnsToInstallSilently() {
        let app = launch(fixture: "waiting")
        reachInstall(app)
        continueWithRing(app)

        let cancel = app.buttons["waiting.cancel"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 10))
        cancel.tap()
        XCTAssertTrue(element(app, "screen.join").waitForExistence(timeout: 10), "back on Install, with its code")
        XCTAssertTrue(element(app, "signIn.notice").waitForNonExistence(timeout: 3), "the web's cancel says nothing, and Ring has made the pubky: not \"No changes were made\"")
    }

    func testACancelledSignUpLeavesNoNoticeOnTheSignInScreen() {
        let app = launch(fixture: "waiting")
        reachInstall(app)
        continueWithRing(app)
        let cancel = app.buttons["waiting.cancel"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 10))
        cancel.tap()
        XCTAssertTrue(element(app, "screen.join").waitForExistence(timeout: 10))

        let back = app.buttons["join.back"]
        reveal(back, in: app)
        back.tap()
        XCTAssertTrue(element(app, "screen.fairAccess").waitForExistence(timeout: 5))
        let leave = app.buttons["fairAccess.back"]
        reveal(leave, in: app)
        leave.tap()
        XCTAssertTrue(element(app, "screen.signIn").waitForExistence(timeout: 5))
        XCTAssertTrue(element(app, "signIn.notice").waitForNonExistence(timeout: 3), "not \"Sign-in cancelled\": that was not a sign-in")
    }

    func testAVerifiedCodeSurvivesARelaunch() {
        // The first launch has no -uiKeepInvite, so a code left by an earlier journey is removed.
        let app = launch(fixture: "waiting")
        reachInstall(app)
        app.terminate()

        // The app was ended while the user was installing Ring: "New here?" opens Install, not the phone step.
        let relaunched = launch(fixture: "waiting", ["-uiKeepInvite"])
        let join = relaunched.buttons["signIn.join"]
        XCTAssertTrue(join.waitForExistence(timeout: 10))
        join.tap()
        XCTAssertTrue(element(relaunched, "screen.join").waitForExistence(timeout: 5), "Install, with the code from before")
        XCTAssertFalse(element(relaunched, "screen.fairAccess").exists)
        XCTAssertTrue(relaunched.buttons["join.continueWithRing"].exists)

        // Back is the user's way to a new code: it removes the saved one.
        let back = relaunched.buttons["join.back"]
        reveal(back, in: relaunched)
        back.tap()
        XCTAssertTrue(element(relaunched, "screen.fairAccess").waitForExistence(timeout: 5))
        relaunched.terminate()

        let again = launch(fixture: "waiting", ["-uiKeepInvite"])
        let newHere = again.buttons["signIn.join"]
        XCTAssertTrue(newHere.waitForExistence(timeout: 10))
        newHere.tap()
        XCTAssertTrue(element(again, "screen.fairAccess").waitForExistence(timeout: 5), "the code is gone: the phone step again")
        XCTAssertFalse(element(again, "screen.join").exists)
    }

    /// Selection (already showing) to the phone step.
    private func openPhoneStepFromSelection(_ app: XCUIApplication) {
        let receive = app.buttons["fairAccess.receiveCode"]
        XCTAssertTrue(receive.waitForExistence(timeout: 10))
        waitUntilEnabled(receive)
        reveal(receive, in: app)
        receive.tap()
        XCTAssertTrue(element(app, "screen.fairAccessPhone").waitForExistence(timeout: 5))
    }
}
