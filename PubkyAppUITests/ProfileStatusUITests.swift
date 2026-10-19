import XCTest

/// Setting a status from the own profile, over the `restored` fixture. The fake Nexus keeps answering with the viewer's
/// old profile (status "🌴 Vacationing", whose button reads "Vacationing"), so what the profile shows after a choice comes
/// from the status saved this session; the fake homeserver keeps what was PUT. `-uiFailProfileWrites 1` fails the first
/// `profile.json` write.
@MainActor
final class ProfileStatusUITests: XCTestCase {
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

    /// Swipe until `element` can be tapped. `isHittable` does not see the floating bottom bar, so an element under its
    /// buttons also has to be swiped above them.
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

    private func wait(_ element: XCUIElement, label: String, timeout: TimeInterval = 15) {
        expectation(for: NSPredicate(format: "label == %@", label), evaluatedWith: element)
        waitForExpectations(timeout: timeout)
    }

    /// The status button on the own profile, once the profile has loaded.
    private func statusButton(_ app: XCUIApplication) -> XCUIElement {
        let status = app.buttons["profile.status"]
        XCTAssertTrue(status.waitForExistence(timeout: 10), "the own profile's status button")
        return status
    }

    private func openPicker(_ app: XCUIApplication, _ status: XCUIElement) {
        reveal(status, in: app)
        status.tap()
        XCTAssertTrue(element(app, "screen.statusPicker").waitForExistence(timeout: 10), "the Select Status sheet")
    }

    /// Chooses `option` in the open sheet, which closes.
    private func choose(_ option: String, in app: XCUIApplication) {
        let row = app.buttons["status.option.\(option)"]
        XCTAssertTrue(row.waitForExistence(timeout: 5))
        // The sheet opens half way: the rows at its foot wait below the fold, so it grows before it scrolls.
        let sheet = element(app, "screen.statusPicker")
        for _ in 0..<4 where !row.isHittable { sheet.swipeUp() }
        XCTAssertTrue(row.isHittable, "the \(option) row can be tapped")
        row.tap()
        XCTAssertTrue(element(app, "screen.statusPicker").waitForNonExistence(timeout: 10), "the sheet closed")
    }

    /// Taps the custom field just left of its right end, which puts the caret after the text. The element's frame is
    /// the dashed box, whose 20pt padding is not the text field and does not focus it (on the web the box's padding is
    /// not the input either), so the tap is 32pt in from the box's edge.
    private func focusAtTheEnd(_ field: XCUIElement) {
        field.coordinate(withNormalizedOffset: CGVector(dx: 1, dy: 0.5)).withOffset(CGVector(dx: -32, dy: 0)).tap()
    }

    func testChooseAPredefinedStatus() {
        let app = launch()
        openOwnProfile(app)
        let status = statusButton(app)
        XCTAssertEqual(status.label, "Vacationing", "a custom status, read the web's way: the emoji apart from the text")

        openPicker(app, status)
        let custom = app.textFields["status.custom"]
        XCTAssertTrue(custom.exists)
        XCTAssertEqual(custom.value as? String, "🌴 Vacationing", "a custom status starts in the field, emoji included")
        XCTAssertFalse(app.buttons["status.option.away"].isSelected, "a custom status selects no option")

        choose("away", in: app)
        wait(status, label: "Away")

        // A predefined status is the one selected option, and the custom field is empty.
        openPicker(app, status)
        XCTAssertTrue(app.buttons["status.option.away"].isSelected)
        XCTAssertFalse(app.buttons["status.option.sick"].isSelected)
        XCTAssertEqual(app.textFields["status.custom"].value as? String, "Add status", "an empty field reports its placeholder")
        choose("sick", in: app)
        wait(status, label: "Sick")
    }

    func testSetACustomStatus() {
        let app = launch()
        openOwnProfile(app)
        let status = statusButton(app)
        openPicker(app, status)

        // Clear the seeded status (the caret goes to the end), then type a new one; Done saves it. The field is below the
        // fold of the half-height sheet.
        let custom = app.textFields["status.custom"]
        XCTAssertTrue(custom.waitForExistence(timeout: 5))
        let sheet = element(app, "screen.statusPicker")
        for _ in 0..<4 where !custom.isHittable { sheet.swipeUp() }
        XCTAssertTrue(custom.isHittable, "the custom field can be tapped")
        focusAtTheEnd(custom)
        custom.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "🌴 Vacationing".count))
        XCTAssertEqual(custom.value as? String, "Add status", "an empty field reports its placeholder: it is empty")
        custom.typeText("Building 42\n")
        XCTAssertTrue(element(app, "screen.statusPicker").waitForNonExistence(timeout: 10), "the sheet closed")
        wait(status, label: "Building 42")

        // Back to No Status.
        openPicker(app, status)
        choose("noStatus", in: app)
        wait(status, label: "No Status")
    }

    func testTheCustomFieldStopsAtFiftyCharacters() {
        let app = launch()
        openOwnProfile(app)
        openPicker(app, statusButton(app))

        let custom = app.textFields["status.custom"]
        XCTAssertTrue(custom.waitForExistence(timeout: 5))
        let sheet = element(app, "screen.statusPicker")
        for _ in 0..<4 where !custom.isHittable { sheet.swipeUp() }
        focusAtTheEnd(custom)
        custom.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "🌴 Vacationing".count))
        custom.typeText(String(repeating: "a", count: 60))
        XCTAssertEqual((custom.value as? String)?.count, 50, "the web's maxLength, from the specs")
    }

    func testAFailedStatusSaveRollsBack() {
        let app = launch(["-uiFailProfileWrites", "1"])
        openOwnProfile(app)
        let status = statusButton(app)
        openPicker(app, status)
        choose("away", in: app)

        XCTAssertTrue(app.staticTexts["Could not update status. Try again."].waitForExistence(timeout: 15), "the error banner")
        wait(status, label: "Vacationing")
    }

    /// The status the profile shows survives an Edit profile save. (The fake Nexus never reflects the PUT, so what is shown
    /// comes from the status saved this session; that the save keeps the published `status` in its PUT is pinned by
    /// `EditProfileModelTests`.)
    func testAnEditProfileSaveKeepsTheStatus() {
        let app = launch()
        openOwnProfile(app)
        let status = statusButton(app)
        openPicker(app, status)
        choose("away", in: app)
        wait(status, label: "Away")

        let edit = app.buttons["profile.editProfile"]
        XCTAssertTrue(edit.waitForExistence(timeout: 10))
        reveal(edit, in: app)
        edit.tap()
        let name = app.textFields["editProfile.name"]
        XCTAssertTrue(name.waitForExistence(timeout: 10), "the form, seeded")
        name.coordinate(withNormalizedOffset: CGVector(dx: 0.95, dy: 0.5)).tap()
        name.typeText(" 21\n")
        let save = app.buttons["editProfile.save"]
        reveal(save, in: app)
        save.tap()
        XCTAssertTrue(element(app, "screen.editProfile").waitForNonExistence(timeout: 15), "the form is gone")

        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
        XCTAssertEqual(element(app, "profile.name").label, "Satoshi 21")
        let afterwards = statusButton(app)
        reveal(afterwards, in: app)
        XCTAssertEqual(afterwards.label, "Away", "the save kept the status")
    }
}
