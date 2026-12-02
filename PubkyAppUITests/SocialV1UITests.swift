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

        // The repost's original resolves through its v1 URI; scoped to the first repost card (v1) because the default
        // feed also carries a repost below it.
        let repostCard = app.descendants(matching: .any).matching(identifier: "post.card")
            .containing(NSPredicate(format: "label BEGINSWITH %@", "Repost by")).firstMatch
        let embed = repostCard.descendants(matching: .any).matching(identifier: "post.repostPreview").firstMatch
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
}
