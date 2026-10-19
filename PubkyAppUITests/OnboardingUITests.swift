import XCTest

/// The join screen and the onboarding of a new account. `authenticated -uiNewAccount` signs in through the fake Ring as a
/// pubky that has no `profile.json` and that Nexus does not know, which starts the profile, tags and follow steps.
/// `-uiFailProfileWrites 1` fails the first `profile.json` write.
@MainActor
final class OnboardingUITests: XCTestCase {
    /// The Fixture Author the fake Nexus suggests (`NexusFixtures.author`).
    private let author = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy"

    private func launch(fixture: String = "authenticated", newAccount: Bool = true, _ extra: [String] = []) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", fixture] + (newAccount ? ["-uiNewAccount"] : []) + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// The steps are scroll views: swipe until `element` can be tapped.
    private func reveal(_ element: XCUIElement, in app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        for _ in 0..<8 where !element.isHittable { app.swipeUp() }
        XCTAssertTrue(element.isHittable, "\(element) can be tapped", file: file, line: line)
    }

    private func wait(_ element: XCUIElement, label: String, timeout: TimeInterval = 15) {
        expectation(for: NSPredicate(format: "label == %@", label), evaluatedWith: element)
        waitForExpectations(timeout: timeout)
    }

    /// Finish waits while a follow is being written.
    private func waitUntilEnabled(_ element: XCUIElement, timeout: TimeInterval = 15) {
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: element)
        waitForExpectations(timeout: timeout)
    }

    /// Signs in through the fake Ring: the profile step, with the form seeded.
    private func signIn(_ app: XCUIApplication) {
        let signIn = app.buttons["signIn.button"]
        XCTAssertTrue(signIn.waitForExistence(timeout: 10))
        signIn.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForExistence(timeout: 20), "a pubky without a profile starts the onboarding")
        XCTAssertTrue(app.staticTexts["Create your profile."].waitForExistence(timeout: 10))
        XCTAssertTrue(app.textFields["editProfile.name"].waitForExistence(timeout: 10), "the form, seeded")
    }

    /// The profile step's Continue, then the tags step.
    private func continueFromProfile(_ app: XCUIApplication) {
        let save = app.buttons["editProfile.save"]
        reveal(save, in: app)
        save.tap()
        XCTAssertTrue(app.staticTexts["Tags of interest."].waitForExistence(timeout: 15))
    }

    private func continueFromTags(_ app: XCUIApplication) {
        let next = app.buttons["onboarding.continue"]
        reveal(next, in: app)
        next.tap()
        XCTAssertTrue(app.staticTexts["Follow your best matches."].waitForExistence(timeout: 15))
    }

    func testNewHereOpensInstallPubkyRingAndBackReturns() {
        let app = launch(fixture: "signedOut", newAccount: false)
        let join = app.buttons["signIn.join"]
        XCTAssertTrue(join.waitForExistence(timeout: 10), "\"New here?\" under the sign-in button")
        join.tap()

        XCTAssertTrue(element(app, "screen.join").waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Pubky Ring is a keychain for your identity keys in the Pubky ecosystem."].exists)
        XCTAssertTrue(app.staticTexts["Create your pubky in Pubky Ring first. Ring asks for an invite code."].exists, "what iOS needs and the web does not")
        XCTAssertTrue(element(app, "join.appStore").exists)
        XCTAssertTrue(element(app, "join.getInvite").exists, "the way to an invite code")
        let back = app.buttons["join.back"]
        reveal(back, in: app)
        back.tap()
        XCTAssertTrue(element(app, "screen.signIn").waitForExistence(timeout: 5))
        XCTAssertFalse(element(app, "screen.join").exists)
    }

    func testContinueWithPubkyRingSignsInAndStartsTheOnboarding() {
        let app = launch()
        let join = app.buttons["signIn.join"]
        XCTAssertTrue(join.waitForExistence(timeout: 10))
        join.tap()
        let next = app.buttons["join.continueWithRing"]
        XCTAssertTrue(next.waitForExistence(timeout: 5))
        reveal(next, in: app)
        next.tap()

        // The fake Ring approves; the pubky has no profile.json: the profile step, not Home.
        XCTAssertTrue(element(app, "screen.editProfile").waitForExistence(timeout: 20))
        XCTAssertTrue(app.staticTexts["Create your profile."].waitForExistence(timeout: 10))
        let name = app.textFields["editProfile.name"]
        XCTAssertTrue(name.waitForExistence(timeout: 10))
        XCTAssertFalse((name.value as? String ?? "").isEmpty, "a name to start from")
        reveal(app.buttons["onboarding.back"], in: app)
        XCTAssertFalse(app.buttons["onboarding.back"].isEnabled, "the first visit has no Back")
    }

    func testNewAccountRunsProfileTagsAndFollowThenWelcome() {
        let app = launch()
        signIn(app)
        let name = app.textFields["editProfile.name"]
        let chosen = name.value as? String ?? ""
        XCTAssertEqual(chosen.split(separator: "-").count, 3, "a random Adjective-Noun-Noun name: \(chosen)")
        continueFromProfile(app)

        // A popular interest and one of their own.
        let bitcoin = element(app, "onboarding.interest.bitcoin")
        XCTAssertTrue(bitcoin.waitForExistence(timeout: 10), "the month's hot tags")
        bitcoin.tap()
        let field = app.textFields["onboarding.interestField"]
        reveal(field, in: app)
        field.tap()
        field.typeText("music\n")
        XCTAssertTrue(element(app, "onboarding.interest.music").waitForExistence(timeout: 5), "their own interest, as a chip")
        XCTAssertTrue(app.staticTexts["Popular interests (1 selected)"].waitForExistence(timeout: 5), "only popular interests are counted")
        continueFromTags(app)

        // The starter pack: the Fixture Author, with the interest they share.
        XCTAssertTrue(element(app, "onboarding.suggestion.\(author)").waitForExistence(timeout: 10))
        let sharedTag = element(app, "onboarding.suggestionTag.\(author).bitcoin")
        XCTAssertTrue(sharedTag.exists, "the tag shared with the interests")
        XCTAssertEqual(sharedTag.elementType, .staticText, "display-only: read as text, not as a button")
        XCTAssertTrue(sharedTag.isEnabled, "and not dimmed")
        let follow = app.buttons["follow.\(author)"]
        reveal(follow, in: app)
        follow.tap()
        wait(follow, label: "Following")
        let finish = app.buttons["onboarding.finish"]
        reveal(finish, in: app)
        waitUntilEnabled(finish)
        finish.tap()

        // The welcome, with the name that was created, over Home.
        XCTAssertTrue(app.staticTexts["Welcome to Pubky!"].waitForExistence(timeout: 15))
        XCTAssertEqual(element(app, "welcome.name").label, chosen, "the profile the shell has, not Nexus's: Nexus does not know the account")
        let explore = app.buttons["welcome.explore"]
        explore.tap()
        XCTAssertTrue(explore.waitForNonExistence(timeout: 5), "closed for good")
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 10))

        // Nexus says the Fixture Author is not followed: only the follow made here knows.
        let profileButton = app.buttons["Open profile of Fixture Author"].firstMatch
        XCTAssertTrue(profileButton.waitForExistence(timeout: 15))
        profileButton.tap()
        XCTAssertTrue(element(app, "screen.userProfile").waitForExistence(timeout: 10))
        let following = app.buttons["follow.\(author)"]
        XCTAssertTrue(following.waitForExistence(timeout: 10))
        XCTAssertEqual(following.label, "Following")
    }

    func testFinishWithoutAFollowLandsHomeOnAll() {
        let app = launch()
        signIn(app)
        continueFromProfile(app)
        continueFromTags(app)
        XCTAssertTrue(element(app, "onboarding.suggestion.\(author)").waitForExistence(timeout: 10))
        let finish = app.buttons["onboarding.finish"]
        reveal(finish, in: app)
        finish.tap()

        let explore = app.buttons["welcome.explore"]
        XCTAssertTrue(explore.waitForExistence(timeout: 15))
        explore.tap()
        XCTAssertTrue(explore.waitForNonExistence(timeout: 5))
        let filters = app.buttons["home.filters"]
        XCTAssertTrue(filters.waitForExistence(timeout: 10))
        filters.tap()
        XCTAssertTrue(element(app, "drawer.filters").waitForExistence(timeout: 5))
        // The reach section comes first: its "All" is the first one, and "My network" (Home's default) is not selected.
        XCTAssertTrue(element(app, "filter.All").firstMatch.isSelected, "no follow was made: Home stays on All")
        XCTAssertFalse(element(app, "filter.My network").isSelected)
    }

    func testBackFromTagsRevisitsTheProfileWithoutSavingAgain() {
        let app = launch()
        signIn(app)
        reveal(app.buttons["onboarding.back"], in: app)
        XCTAssertFalse(app.buttons["onboarding.back"].isEnabled, "Back waits for the first save")
        let chosen = app.textFields["editProfile.name"].value as? String ?? ""
        continueFromProfile(app)

        let back = app.buttons["onboarding.back"]
        reveal(back, in: app)
        back.tap()
        XCTAssertTrue(app.staticTexts["Create your profile."].waitForExistence(timeout: 10), "the same form")
        XCTAssertEqual(app.textFields["editProfile.name"].value as? String, chosen, "with what was saved")
        XCTAssertTrue(app.buttons["onboarding.back"].isEnabled)
        let save = app.buttons["editProfile.save"]
        reveal(save, in: app)
        XCTAssertEqual(save.label, "Continue")
        save.tap()
        XCTAssertTrue(app.staticTexts["Tags of interest."].waitForExistence(timeout: 15))
        XCTAssertFalse(app.staticTexts["Profile updated"].exists, "nothing changed, so nothing was saved again")
    }

    func testAFailedFirstSaveSaysCouldNotRefreshProfileAndRetries() {
        let app = launch(["-uiFailProfileWrites", "1"])
        signIn(app)
        let save = app.buttons["editProfile.save"]
        reveal(save, in: app)
        save.tap()
        wait(save, label: "Try again!")
        XCTAssertTrue(app.staticTexts["Could not refresh profile"].waitForExistence(timeout: 5), "the web's copy for a first profile")
        XCTAssertTrue(element(app, "screen.editProfile").exists, "still on the profile step")

        save.tap()
        XCTAssertTrue(app.staticTexts["Tags of interest."].waitForExistence(timeout: 15), "the retry saves")
    }
}
