import XCTest

/// Data in the social v1 layout, which Nexus serves for accounts pubky.app migrated since 2026-12-01. With
/// `-uiV1Fixtures` a migrated user's posts top the `restored` feed: a picture and a video with no file metadata, a repost
/// of the picture post, a reply to it, a v1 collection and a deleted post. With `-uiAccountMigrated` the viewer's own
/// account has a v1 profile, and the app signs it out with an explanation. Never taps Play: AVPlayer bypasses the fake
/// client.
@MainActor
final class SocialV1UITests: XCTestCase {
    private func launch(_ extra: [String]) -> XCUIApplication {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "restored"] + extra
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    /// The card whose text contains `fragment`.
    private func card(_ app: XCUIApplication, containing fragment: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    private func screenshot(_ app: XCUIApplication, _ name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testTheV1FeedShowsItsMediaTheRepostAndTheTombstone() {
        let app = launch(["-uiV1Fixtures"])

        // The v1 picture, drawn from the v1 static route with a row synthesised from its URI (its name is the filename).
        let picture = card(app, containing: "A picture from the v1 tree")
            .buttons.matching(identifier: "post.image.loaded").firstMatch
        app.scroll(to: picture)
        XCTAssertEqual(picture.label, "AKSZ57W2RFKHV1EHK007FQQ8TW.png")
        screenshot(app, "v1 picture")

        let video = card(app, containing: "A video from the v1 tree")
            .buttons.matching(identifier: "post.video").firstMatch
        app.scroll(to: video)
        XCTAssertEqual(video.label, "Play video 7BKXG1FPF2D680NCPW5D82BAGM.mp4", "the v1 video is shown, not dropped")

        // The v1 repost's original resolves through its v1 URI; scoped to the preview containing the v1 picture post's
        // text because the default feed also carries a repost below it.
        let embed = app.descendants(matching: .any).matching(identifier: "post.repostPreview")
            .containing(NSPredicate(format: "label CONTAINS %@", "A picture from the v1 tree")).firstMatch
        app.scroll(to: embed)
        let original = embed.buttons["post.open"]
        XCTAssertTrue(original.exists, "the embed shows the v1 original, not \"not found\"")
        XCTAssertTrue(original.label.hasPrefix("Original post by "), original.label)
        screenshot(app, "v1 repost")

        // Nexus's `deleted: true` with empty content is a tombstone.
        let tombstone = app.staticTexts["post.tombstone"].firstMatch
        app.scroll(to: tombstone)
        XCTAssertEqual(tombstone.label, "This post has been deleted by its author.")
    }

    func testAMigratedAccountLandsSignedOutWithTheNotice() {
        let app = launch(["-uiAccountMigrated"])
        let notice = element(app, "signIn.notice")
        XCTAssertTrue(notice.waitForExistence(timeout: 15), "signed out by the social v1 check")
        XCTAssertTrue(element(app, "screen.signIn").exists)
        XCTAssertEqual(notice.staticTexts["signIn.notice.title"].label, "Your account needs an update")
        XCTAssertTrue(notice.staticTexts["signIn.notice.detail"].label.contains("new data format that this app does not support yet"))
        screenshot(app, "migrated notice")
    }

    func testALegacyGrantAsksForUpdatedPermissionsAndSignInUpgradesToHome() {
        let app = launch(["-uiLegacyGrant"])
        let notice = element(app, "signIn.notice")
        XCTAssertTrue(notice.waitForExistence(timeout: 15), "legacy grant signed out for permission upgrade")
        XCTAssertTrue(element(app, "screen.signIn").exists)
        XCTAssertEqual(notice.staticTexts["signIn.notice.title"].label, "Update your permissions")
        XCTAssertTrue(notice.staticTexts["signIn.notice.detail"].label.contains("Sign in again to approve them"))
        screenshot(app, "legacy grant notice")

        app.buttons["signIn.button"].tap()
        XCTAssertTrue(element(app, "post.card").waitForExistence(timeout: 15), "upgraded grant reaches Home")
    }

    func testATrimmedGrantIsRefusedWithInsufficientPermissionsNotice() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", "authenticated", "-uiTrimmedGrant"]
        app.launch()

        let signIn = app.buttons["signIn.button"]
        XCTAssertTrue(signIn.waitForExistence(timeout: 15))
        signIn.tap()

        let notice = element(app, "signIn.notice")
        XCTAssertTrue(notice.waitForExistence(timeout: 15), "trimmed grant refused with notice")
        XCTAssertEqual(notice.staticTexts["signIn.notice.title"].label, "Permissions not granted")
        XCTAssertTrue(notice.staticTexts["signIn.notice.detail"].label.contains("Pubky needs all requested permissions"))
        screenshot(app, "trimmed grant notice")
    }

    func testMigrationGateRunsConfirmProgressSummaryToHome() {
        let app = launch(["-uiMigrationGate"])
        XCTAssertTrue(element(app, "screen.migration").waitForExistence(timeout: 15))
        XCTAssertEqual(app.staticTexts["migration.title"].label, "Ready to update your account.")
        screenshot(app, "migration confirm")

        app.buttons["migration.start"].tap()

        let continueButton = app.buttons["migration.continue"]
        XCTAssertTrue(continueButton.waitForExistence(timeout: 15), "migration finishes on summary screen")
        XCTAssertEqual(app.staticTexts["migration.title"].label, "Your account is up to date")
        XCTAssertTrue(app.staticTexts["migration.subtitle"].label.contains("1 skipped"))
        screenshot(app, "migration summary")

        continueButton.tap()
        XCTAssertTrue(element(app, "post.card").waitForExistence(timeout: 15), "lands on Home after acknowledging summary")
    }

    func testMigrationGateRecoversFromBlockedQuotaOnRetry() {
        let app = launch(["-uiMigrationGate", "-uiMigrationFail", "quota"])
        XCTAssertTrue(element(app, "screen.migration").waitForExistence(timeout: 15))
        app.buttons["migration.start"].tap()

        let retry = app.buttons["migration.retry"]
        XCTAssertTrue(retry.waitForExistence(timeout: 15), "quota block shows Retry")
        XCTAssertEqual(app.staticTexts["migration.title"].label, "Your homeserver is out of space")
        XCTAssertTrue(app.staticTexts["migration.subtitle"].label.contains("2.5 MB"))
        screenshot(app, "migration quota blocked")

        retry.tap()
        let continueButton = app.buttons["migration.continue"]
        XCTAssertTrue(continueButton.waitForExistence(timeout: 15))
        continueButton.tap()
        XCTAssertTrue(element(app, "post.card").waitForExistence(timeout: 15))
    }
}
