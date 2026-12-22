import XCTest

/// Settings ▸ Help ▸ Network diagnostics (Debug builds only), over the `restored` fixture, whose diagnostics client gives
/// fixed answers: nothing here reaches the network. Nothing runs before Run; then the session's homeserver is reported
/// on, both probes answer, the result copies, and Close returns to Settings.
@MainActor
final class NetworkDiagnosticsUITests: XCTestCase {
    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// The List loads rows as they scroll in: swipes until `target` is on screen.
    private func scrollTo(_ target: XCUIElement, in screen: XCUIElement) -> Bool {
        for _ in 0..<8 where !(target.exists && target.isHittable) { screen.swipeUp() }
        return target.exists
    }

    func testRunShowsTheReportAndBothProbesAndCopiesThem() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"]
        app.launch()

        let settings = app.buttons["Settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 15))
        settings.tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        element(app, "settings.tab.help").tap()
        let open = app.buttons["settings.help.networkDiagnostics"]
        XCTAssertTrue(open.waitForExistence(timeout: 5))
        // Clear of the floating bottom bar, which covers the end of the card.
        for _ in 0..<10 where !(open.isHittable && open.frame.maxY < app.frame.height * 0.75) { app.swipeUp() }
        open.tap()

        XCTAssertTrue(element(app, "screen.networkDiagnostics").waitForExistence(timeout: 10))
        let state = element(app, "networkDiagnostics.report.State")
        XCTAssertTrue(state.waitForExistence(timeout: 5))
        XCTAssertTrue(state.label.contains("not run"), "nothing runs before Run: \(state.label)")

        app.buttons["networkDiagnostics.run"].tap()
        let route = element(app, "networkDiagnostics.report.Route")
        XCTAssertTrue(route.waitForExistence(timeout: 10))
        XCTAssertTrue(route.label.contains("domain homeserver.example"), route.label)
        XCTAssertTrue(element(app, "networkDiagnostics.header.Why this one").label.contains("session's homeserver"))
        let screen = element(app, "screen.networkDiagnostics")
        let dht = element(app, "networkDiagnostics.dht.Outcome")
        XCTAssertTrue(scrollTo(dht, in: screen))
        XCTAssertTrue(dht.label.contains("found"), dht.label)
        let relays = element(app, "networkDiagnostics.relays.Outcome")
        XCTAssertTrue(scrollTo(relays, in: screen))
        XCTAssertTrue(relays.label.contains("found"), relays.label)

        for _ in 0..<8 where !app.buttons["networkDiagnostics.copy"].isHittable { screen.swipeDown() }
        app.buttons["networkDiagnostics.copy"].tap()
        XCTAssertTrue(element(app, "networkDiagnostics.copied").waitForExistence(timeout: 5))

        app.buttons["networkDiagnostics.close"].tap()
        XCTAssertTrue(element(app, "screen.networkDiagnostics").waitForNonExistence(timeout: 5))
        XCTAssertTrue(element(app, "screen.settings").exists, "back on Settings")
    }
}
