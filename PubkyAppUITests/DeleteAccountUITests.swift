import XCTest

/// Deleting the account from Settings ▸ Account, over the `restored` fixture. The fake homeserver lists a small app
/// directory (posts, a tag, settings, profile.json …) and accepts every DELETE; `-uiFailProfileWrites 3` fails the three
/// attempts at the last one, `profile.json`. A finished deletion signs out, which is the sign-in screen.
@MainActor
final class DeleteAccountUITests: XCTestCase {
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

    /// Settings ▸ Account ▸ Delete Account: the confirmation sheet is open.
    private func openDialog(_ app: XCUIApplication) {
        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 15))
        settings.tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))

        let delete = app.buttons["settings.deleteAccount"]
        XCTAssertTrue(delete.waitForExistence(timeout: 5), "the row's button, enabled and with its identifier")
        reveal(delete, in: app)
        XCTAssertTrue(delete.isEnabled)
        XCTAssertEqual(delete.label, "Delete Account", "not the disabled \"(coming soon)\" button")
        delete.tap()
        XCTAssertTrue(element(app, "screen.deleteAccount").waitForExistence(timeout: 10), "the confirmation sheet")
    }

    /// Waits for `element` to read `label` and be enabled.
    private func waitForIdle(_ element: XCUIElement, label: String, timeout: TimeInterval = 20) {
        expectation(for: NSPredicate(format: "label == %@ AND isEnabled == true", label), evaluatedWith: element)
        waitForExpectations(timeout: timeout)
    }

    func testCancelKeepsTheAccount() {
        let app = launch()
        openDialog(app)

        let sheet = element(app, "screen.deleteAccount")
        XCTAssertTrue(sheet.staticTexts["Delete Account"].exists, "the title")
        XCTAssertTrue(sheet.staticTexts["Are you sure? Your account information cannot be recovered."].exists)
        XCTAssertEqual(app.buttons["deleteAccount.confirm"].label, "Delete Account")

        app.buttons["deleteAccount.cancel"].tap()
        XCTAssertTrue(sheet.waitForNonExistence(timeout: 10), "the sheet closed")
        XCTAssertTrue(element(app, "screen.settings").exists, "still on Settings")
        XCTAssertFalse(element(app, "screen.signIn").exists, "still signed in")
    }

    func testDeleteAccountSignsOut() {
        let app = launch()
        openDialog(app)

        app.buttons["deleteAccount.confirm"].tap()
        XCTAssertTrue(element(app, "screen.signIn").waitForExistence(timeout: 15), "signed out after the last file")
    }

    /// At the largest accessibility size the text is taller than a medium sheet. Swiping the sheet brings the title and
    /// both buttons wholly inside it (the system's container around the dialog, which clips what overflows), and Cancel
    /// still closes it.
    func testBothButtonsCanBeReachedAtTheLargestTextSize() {
        let app = launch(["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        openDialog(app)

        let sheet = element(app, "screen.deleteAccount")
        let presented = app.otherElements.matching(NSPredicate(format: "identifier != %@", "screen.deleteAccount"))
            .containing(.any, identifier: "screen.deleteAccount").allElementsBoundByIndex.last
        func inView(_ part: XCUIElement) -> Bool {
            guard let presented else { return false }
            return part.isHittable && presented.frame.insetBy(dx: -1, dy: -1).contains(part.frame)
        }
        let title = sheet.staticTexts["Delete Account"].firstMatch
        XCTAssertTrue(inView(title), "the title, not cut off at the top: \(title.frame) in \(presented?.frame ?? .null)")
        let cancel = app.buttons["deleteAccount.cancel"]
        for button in [app.buttons["deleteAccount.confirm"], cancel] {
            for _ in 0..<4 where !inView(button) { sheet.swipeUp() }
            XCTAssertTrue(inView(button), "\(button.identifier) can be reached: \(button.frame) in \(presented?.frame ?? .null)")
        }

        cancel.tap()
        XCTAssertTrue(sheet.waitForNonExistence(timeout: 10), "the sheet closed")
        XCTAssertFalse(element(app, "screen.signIn").exists, "still signed in")
    }

    func testAFailedDeletionCanBeRetried() {
        let app = launch(["-uiFailProfileWrites", "3"])
        openDialog(app)

        // Every file goes, then profile.json fails its three attempts: the message, in the sheet, and an idle button.
        let confirm = app.buttons["deleteAccount.confirm"]
        confirm.tap()
        XCTAssertTrue(app.staticTexts["Failed to delete account. Please try again."].waitForExistence(timeout: 20), "the error banner")
        waitForIdle(confirm, label: "Delete Account")
        XCTAssertTrue(app.buttons["deleteAccount.cancel"].isEnabled)
        XCTAssertFalse(element(app, "screen.signIn").exists, "no sign-out after a failure")

        // The retry starts over, and the failures are used up.
        confirm.tap()
        XCTAssertTrue(element(app, "screen.signIn").waitForExistence(timeout: 15))
    }
}
