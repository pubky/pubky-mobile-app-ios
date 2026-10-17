import XCTest

/// Edit profile over the `restored` fixture. The fake Nexus keeps answering with the viewer's old profile (one
/// `bitcoin.org` link, no image), so what the profile shows after a save comes from the profile saved this session.
/// `-uiAvatarSampleImage` stands in for the photo picker and the crop (neither can be driven from here);
/// `-uiFailProfileWrites 1` fails the first `profile.json` write.
@MainActor
final class EditProfileUITests: XCTestCase {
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

    /// The form is one scroll view: swipe until `element` can be tapped. `isHittable` does not see the floating bottom
    /// bar, so an element under its buttons also has to be swiped above them.
    private func reveal(_ element: XCUIElement, in app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        let barButton = self.element(app, "home.bottomBar").buttons.firstMatch
        func tappable() -> Bool { element.isHittable && (!barButton.exists || element.frame.maxY <= barButton.frame.minY) }
        for _ in 0..<6 where !tappable() { app.swipeUp() }
        XCTAssertTrue(tappable(), "\(element) can be tapped: hittable \(element.isHittable), \(element.frame) vs bar \(barButton.frame)", file: file, line: line)
    }

    private func openOwnProfile(_ app: XCUIApplication) {
        let profile = app.buttons["home.profile"]
        XCTAssertTrue(profile.waitForExistence(timeout: 15))
        profile.tap()
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
    }

    private func openEditProfile(_ app: XCUIApplication) {
        let edit = app.buttons["profile.editProfile"]
        XCTAssertTrue(edit.waitForExistence(timeout: 10), "the own profile's Edit profile pill")
        edit.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForExistence(timeout: 10))
        XCTAssertTrue(app.textFields["editProfile.name"].waitForExistence(timeout: 10), "the form, seeded")
    }

    private func wait(_ element: XCUIElement, label: String, timeout: TimeInterval = 15) {
        expectation(for: NSPredicate(format: "label == %@", label), evaluatedWith: element)
        waitForExpectations(timeout: timeout)
    }

    func testEditProfile() {
        let app = launch(["-uiAvatarSampleImage", "-uiFailProfileWrites", "1"])
        openOwnProfile(app)
        XCTAssertTrue(element(app, "profile.avatar.initial").waitForExistence(timeout: 10), "the fixture viewer has no picture")
        openEditProfile(app)

        // The saved link's row, its title upper-cased as the web's form does; then a longer name (digits: nothing to
        // autocorrect).
        let bitcoin = app.textFields["editProfile.link.0"]
        XCTAssertTrue(bitcoin.exists)
        XCTAssertEqual(bitcoin.label, "BITCOIN.ORG")
        let name = app.textFields["editProfile.name"]
        XCTAssertEqual(name.value as? String, "Satoshi")
        name.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5)).tap()
        name.typeText(" 21\n")
        XCTAssertEqual(name.value as? String, "Satoshi 21")

        // "Add link": Twitter, then its row takes an @handle.
        let addLink = app.buttons["editProfile.addLink"]
        reveal(addLink, in: app)
        addLink.tap()
        let label = app.textFields["editProfile.newLinkLabel"]
        XCTAssertTrue(label.waitForExistence(timeout: 5), "the Add link sheet")
        let saveLink = app.buttons["editProfile.saveLink"]
        XCTAssertFalse(saveLink.isEnabled, "nothing typed yet")
        label.tap()
        label.typeText("Twitter")
        let url = app.textFields["editProfile.newLinkURL"]
        url.tap()
        url.typeText("https://x.com/satoshi")
        XCTAssertTrue(saveLink.isEnabled)
        saveLink.tap()
        XCTAssertTrue(label.waitForNonExistence(timeout: 5), "the sheet closed")

        let twitter = app.textFields["editProfile.link.1"]
        XCTAssertTrue(twitter.waitForExistence(timeout: 5), "the new row")
        XCTAssertEqual(twitter.label, "TWITTER")
        XCTAssertEqual(twitter.value as? String, "https://x.com/satoshi")
        reveal(twitter, in: app)
        twitter.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5)).tap()
        twitter.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "https://x.com/satoshi".count))
        XCTAssertEqual(twitter.placeholderValue, "@user", "the X row's placeholder")
        XCTAssertEqual(twitter.value as? String, "@user", "an empty field reports its placeholder: the row is empty")
        twitter.typeText("@satoshi\n")
        XCTAssertEqual(twitter.value as? String, "@satoshi")

        // A picture: the sample, cropped to its centre.
        let avatarAction = app.buttons["editProfile.avatarAction"]
        reveal(avatarAction, in: app)
        XCTAssertEqual(avatarAction.label, "Choose file")
        avatarAction.tap()
        XCTAssertTrue(element(app, "editProfile.avatar.image").waitForExistence(timeout: 10), "the crop is the preview")
        wait(avatarAction, label: "Delete")

        // The first profile.json write fails: "Try again!" and the banner.
        let save = app.buttons["editProfile.save"]
        reveal(save, in: app)
        XCTAssertEqual(save.label, "Save Profile")
        save.tap()
        wait(save, label: "Try again!")
        XCTAssertTrue(app.staticTexts["Could not update profile"].waitForExistence(timeout: 5), "the error banner")
        XCTAssertTrue(element(app, "screen.editProfile").exists, "still on the form")

        // The retry saves: the banner, then the profile with what was saved.
        save.tap()
        XCTAssertTrue(app.staticTexts["Profile updated"].waitForExistence(timeout: 15), "the confirmation banner")
        XCTAssertTrue(element(app, "screen.editProfile").waitForNonExistence(timeout: 10), "the form is gone")
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
        let profileName = element(app, "profile.name")
        XCTAssertTrue(profileName.waitForExistence(timeout: 10))
        XCTAssertEqual(profileName.label, "Satoshi 21")
        XCTAssertTrue(element(app, "profile.avatar.local").waitForExistence(timeout: 10), "the uploaded picture, from this device")
        let twitterLink = app.buttons["Open Twitter"]
        for _ in 0..<4 where !twitterLink.exists { app.swipeUp() }
        XCTAssertTrue(twitterLink.exists, "the added link, titled as typed in the dialog (the web upper-cases only the titles it loads into the form)")
        XCTAssertTrue(app.buttons["Open BITCOIN.ORG"].exists, "the saved link, with the title the form gave it")

        // Again: Delete the picture and save.
        for _ in 0..<4 where !app.buttons["profile.editProfile"].isHittable { app.swipeDown() }
        openEditProfile(app)
        XCTAssertTrue(element(app, "editProfile.avatar.local").waitForExistence(timeout: 10), "the saved picture")
        reveal(avatarAction, in: app)
        XCTAssertEqual(avatarAction.label, "Delete")
        avatarAction.tap()
        XCTAssertTrue(element(app, "editProfile.avatar.initial").waitForExistence(timeout: 5))
        wait(avatarAction, label: "Choose file")
        reveal(save, in: app)
        save.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForNonExistence(timeout: 15))
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "profile.avatar.initial").waitForExistence(timeout: 10), "no picture any more")

        // A card of the viewer's that Nexus still serves with the old name shows the saved one.
        let ownCard = app.buttons["Open profile of Satoshi 21"].firstMatch
        for _ in 0..<6 where !ownCard.exists { app.swipeUp() }
        XCTAssertTrue(ownCard.exists, "the viewer's post card follows the profile saved this session")
    }

    /// The profile's Links section: the own profile's Add Link opens Edit profile, and a profile left without links
    /// says so (web `ProfilePageLinks`).
    func testAddLinkOpensEditProfileAndNoLinksIsSaid() {
        let app = launch()
        openOwnProfile(app)
        let addLink = app.buttons["profile.addLink"]
        reveal(addLink, in: app)
        XCTAssertTrue(app.buttons["Open bitcoin.org"].exists, "the fixture viewer's one link, above Add Link")
        XCTAssertFalse(app.staticTexts["No links added yet."].exists)
        addLink.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForExistence(timeout: 10))
        XCTAssertTrue(app.textFields["editProfile.name"].waitForExistence(timeout: 10), "the form, seeded")

        let remove = app.buttons["editProfile.removeLink.0"]
        reveal(remove, in: app)
        remove.tap()
        XCTAssertTrue(app.textFields["editProfile.link.0"].waitForNonExistence(timeout: 5), "the row is gone")
        let save = app.buttons["editProfile.save"]
        reveal(save, in: app)
        save.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForNonExistence(timeout: 15))
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
        let empty = app.staticTexts["No links added yet."]
        for _ in 0..<4 where !empty.exists { app.swipeUp() }
        XCTAssertTrue(empty.exists, "the empty state, from the profile saved this session")
        XCTAssertFalse(app.buttons["Open bitcoin.org"].exists)
        XCTAssertTrue(app.buttons["profile.addLink"].exists, "and Add Link still offered")
    }

    func testSettingsOpensEditProfileAndCancelReturns() {
        let app = launch()
        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 15))
        settings.tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))

        let edit = app.buttons["settings.editProfile"]
        XCTAssertTrue(edit.waitForExistence(timeout: 5))
        reveal(edit, in: app)
        XCTAssertTrue(edit.isEnabled)
        edit.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForExistence(timeout: 10))
        XCTAssertTrue(app.textFields["editProfile.name"].waitForExistence(timeout: 10), "the form, seeded")

        let cancel = app.buttons["editProfile.cancel"]
        reveal(cancel, in: app)
        cancel.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForNonExistence(timeout: 10))
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10), "back on Settings")
    }
}
