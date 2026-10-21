import XCTest

/// Settings ▸ Terms of Service & Privacy, over the `restored` fixture: each button opens its pubky.app page in Apple's
/// in-app browser, a sheet that the browser's own button closes. Only the sheet is checked, never the page, which needs the
/// network. Fair Access's footer links are in `FairAccessUITests`.
@MainActor
final class SettingsLegalUITests: XCTestCase {
    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// Settings ▸ Terms of Service & Privacy, with both buttons on screen.
    private func openLegalSection(_ app: XCUIApplication) {
        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 15))
        settings.tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        element(app, "settings.tab.legal").tap()
        let privacy = app.buttons["settings.legal.privacy"]
        XCTAssertTrue(privacy.waitForExistence(timeout: 5))
        for _ in 0..<6 where !privacy.isHittable { app.swipeUp() }
        XCTAssertTrue(privacy.isHittable)
    }

    func testEachButtonOpensItsPageInTheInAppBrowser() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()
        openLegalSection(app)

        // Terms a second time: the sheet the browser closed can open again.
        for (button, page) in [("settings.legal.terms", "terms"), ("settings.legal.privacy", "privacy"), ("settings.legal.terms", "terms")] {
            app.buttons[button].tap()
            let sheet = element(app, "screen.legal.\(page)")
            XCTAssertTrue(sheet.waitForExistence(timeout: 10), "the \(page) page's sheet")
            InAppBrowser.close(sheet)
            XCTAssertTrue(sheet.waitForNonExistence(timeout: 5), "the browser's button closes it")
        }
        XCTAssertTrue(app.buttons["settings.legal.terms"].isHittable, "back on Settings")
    }
}

/// `SFSafariViewController` in a sheet, as XCUITest sees it.
@MainActor
enum InAppBrowser {
    /// Taps the browser's own button in `sheet`: Done before iOS 26, Close after.
    static func close(_ sheet: XCUIElement, file: StaticString = #filePath, line: UInt = #line) {
        let button = sheet.buttons.matching(NSPredicate(format: "label IN %@", ["Done", "Close"])).firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 10), "the in-app browser's Done or Close", file: file, line: line)
        button.tap()
    }
}
