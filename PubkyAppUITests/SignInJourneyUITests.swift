import XCTest

/// Journeys driven by the `-uiFixture <name>` launch argument (debug builds only). Main actor, like every
/// `XCUIApplication` and `XCUIElement` API it calls; the other UI test classes are too.
@MainActor
final class SignInJourneyUITests: XCTestCase {
    private func launch(_ fixture: String) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-uiFixture", fixture]
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ id: String) -> XCUIElement {
        app.descendants(matching: .any)[id]
    }

    private func text(_ app: XCUIApplication, containing fragment: String) -> XCUIElement {
        app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", fragment)).firstMatch
    }

    func testSignedOutShowsSignInScreen() {
        let app = launch("signedOut")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "screen.signIn").exists)
        XCTAssertFalse(element(app, "signIn.notice").exists)
    }

    func testWaitingForRingAndCancel() {
        let app = launch("waiting")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(element(app, "screen.waiting").waitForExistence(timeout: 10))
        element(app, "waiting.cancel").tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Sign-in cancelled"].exists)
    }

    func testRingUnavailableShowsStoreLink() {
        let app = launch("error")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "signIn.ringStoreLink").exists)
        XCTAssertTrue(app.staticTexts["Pubky Ring isn't available"].exists)
    }

    func testBitkitButtonSitsBesideRing() {
        let app = launch("signedOut")
        XCTAssertTrue(element(app, "signIn.bitkitButton").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "signIn.button").exists)
    }

    func testRingStillSaysPubkyRingWhileWaiting() {
        let app = launch("waiting")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(app.staticTexts["Waiting for Pubky Ring"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Approve the request in Pubky Ring, then come back to this app."].exists)
    }

    func testWaitingForBitkitAndCancel() {
        let app = launch("waiting")
        XCTAssertTrue(element(app, "signIn.bitkitButton").waitForExistence(timeout: 10))
        element(app, "signIn.bitkitButton").tap()
        XCTAssertTrue(app.staticTexts["Waiting for Bitkit"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Approve the request in Bitkit, then come back to this app."].exists)
        element(app, "waiting.cancel").tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Sign-in cancelled"].exists)
    }

    func testBitkitUnavailableShowsItsNoticeWithNoStoreLink() {
        let app = launch("error")
        XCTAssertTrue(element(app, "signIn.bitkitButton").waitForExistence(timeout: 10))
        element(app, "signIn.bitkitButton").tap()
        XCTAssertTrue(element(app, "signIn.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Bitkit isn't available"].exists)
        XCTAssertFalse(element(app, "signIn.ringStoreLink").exists)
    }

    func testAuthenticatedJourneyThroughFakeBitkitLandsOnHome() {
        let app = launch("authenticated")
        XCTAssertTrue(element(app, "signIn.bitkitButton").waitForExistence(timeout: 10))
        element(app, "signIn.bitkitButton").tap()
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 15))
        XCTAssertTrue(text(app, containing: "Hello from the fixture feed").waitForExistence(timeout: 10))
    }

    func testRestoringState() {
        let app = launch("restoring")
        XCTAssertTrue(element(app, "screen.restoring").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Restoring your session…"].exists)
        XCTAssertFalse(element(app, "signIn.button").exists)
    }

    func testAuthenticatedJourneyThroughFakeRingLandsOnHome() {
        let app = launch("authenticated")
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
        element(app, "signIn.button").tap()
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 15))
        XCTAssertTrue(text(app, containing: "Hello from the fixture feed").waitForExistence(timeout: 10))
    }

    func testRestoredSessionShowsHomeThenProfileAndSignOut() {
        let app = launch("restored")
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 10))

        element(app, "home.profile").tap()
        XCTAssertTrue(element(app, "screen.profile").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Satoshi"].waitForExistence(timeout: 10))
        XCTAssertTrue(text(app, containing: "Hello from the fixture feed").waitForExistence(timeout: 10), "overview shows the latest posts")
        XCTAssertTrue(app.staticTexts["Tagged as"].exists)

        element(app, "profile.tab.followers").tap()
        XCTAssertTrue(app.staticTexts["Metamick"].waitForExistence(timeout: 10))
        element(app, "profile.tab.following").tap()
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 10))
        element(app, "profile.tab.friends").tap()
        XCTAssertTrue(app.staticTexts["No friends yet"].waitForExistence(timeout: 10))
        element(app, "profile.tab.tagged").tap()
        XCTAssertTrue(app.staticTexts["seems-human"].waitForExistence(timeout: 10))

        element(app, "profile.tab.overview").tap()
        XCTAssertTrue(element(app, "profile.signOut").waitForExistence(timeout: 10))
        element(app, "profile.signOut").tap()
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
    }

    func testFilterDrawerChangesReach() {
        let app = launch("restored")
        XCTAssertTrue(element(app, "home.filters").waitForExistence(timeout: 15))
        element(app, "home.filters").tap()
        XCTAssertTrue(element(app, "drawer.filters").waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Reach"].exists)
        element(app, "filter.Popularity").tap()
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 10))
    }

    func testDiscoveryDrawerShowsSuggestionsAndHotTags() {
        let app = launch("restored")
        XCTAssertTrue(element(app, "home.discovery").waitForExistence(timeout: 15))
        element(app, "home.discovery").tap()
        XCTAssertTrue(element(app, "drawer.discovery").waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Who to follow"].exists)
        XCTAssertTrue(app.staticTexts["Hot tags"].exists)
        XCTAssertTrue(app.staticTexts["Metamick"].waitForExistence(timeout: 10))
    }

    func testHotTagOpensTagFeedAndAuthorOpensProfile() {
        let app = launch("restored")
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 15))
        // Post tag chips toggle your own tag (like the web); tag feeds open from Hot, Search and profiles.
        app.buttons["Hot"].tap()
        XCTAssertTrue(element(app, "hot.card.1").waitForExistence(timeout: 10))
        element(app, "hot.card.1").tap()
        XCTAssertTrue(element(app, "screen.tagFeed").waitForExistence(timeout: 10))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.buttons["Home"].tap()

        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 10))
        app.buttons["Open profile of Fixture Author"].firstMatch.tap()
        XCTAssertTrue(element(app, "screen.userProfile").waitForExistence(timeout: 10))
    }

    func testPostDetailShowsReplies() {
        let app = launch("restored")
        XCTAssertTrue(text(app, containing: "Hello from the fixture feed").waitForExistence(timeout: 15))
        // The reply pill opens the reply composer now; the card itself opens the thread.
        // The first words: the middle of this two-line text can land on the mention link.
        text(app, containing: "Hello from the fixture feed").coordinate(withNormalizedOffset: CGVector(dx: 0.1, dy: 0.25)).tap()
        XCTAssertTrue(element(app, "screen.postDetail").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["First reply."].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Second reply."].exists)
    }

    func testCollectionCardOpensItsPosts() {
        let app = launch("restored")
        XCTAssertTrue(element(app, "home.profile").waitForExistence(timeout: 15))
        element(app, "home.profile").tap()
        XCTAssertTrue(element(app, "profile.tab.collections").waitForExistence(timeout: 10))
        element(app, "profile.tab.collections").tap()
        XCTAssertTrue(app.staticTexts["Lightning Leaders"].waitForExistence(timeout: 10))
        app.staticTexts["Lightning Leaders"].tap()
        XCTAssertTrue(element(app, "collection.items").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Posts (2)"].exists)
        XCTAssertTrue(text(app, containing: "A picture is worth a thousand words").waitForExistence(timeout: 10))
    }

    func testSettingsTabsMuteAndUnmute() {
        let app = launch("restored")
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 15))

        // Mute the fixture author from their profile; their posts leave the feed.
        app.buttons["Open profile of Fixture Author"].firstMatch.tap()
        XCTAssertTrue(element(app, "profile.mute").waitForExistence(timeout: 10))
        element(app, "profile.mute").tap()
        app.buttons["Home"].tap()
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 10))
        XCTAssertFalse(text(app, containing: "Hello from the fixture feed").waitForExistence(timeout: 2))

        // Settings: tabs, a toggle, then unmute from the Muted users tab.
        app.buttons["Settings"].tap()
        XCTAssertTrue(element(app, "screen.settings").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Account"].exists)
        XCTAssertFalse(app.buttons.containing(NSPredicate(format: "label CONTAINS[c] %@", "Download data")).firstMatch.exists, "no non-functional placeholder button on Account")
        element(app, "settings.tab.notifications").tap()
        XCTAssertTrue(app.staticTexts["Platform notifications"].waitForExistence(timeout: 5))
        element(app, "settings.tab.privacy").tap()
        XCTAssertTrue(app.staticTexts["Privacy and Safety"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.switches["Show confirmation before redirecting"].exists)
        XCTAssertTrue(app.switches["Blur censored posts or profile pictures"].exists)
        XCTAssertFalse(app.switches.containing(NSPredicate(format: "label CONTAINS[c] %@", "Require PIN")).firstMatch.exists, "no disabled placeholder toggles on Privacy")
        element(app, "settings.tab.mutedUsers").tap()
        XCTAssertTrue(app.staticTexts["Muted users"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 10))
        element(app, "settings.unmuteAll").tap()
        XCTAssertTrue(app.staticTexts["You haven't muted anyone."].waitForExistence(timeout: 5))
        element(app, "settings.tab.help").tap()
        XCTAssertTrue(app.staticTexts["FAQ"].waitForExistence(timeout: 5))

        // Account tab signs out.
        element(app, "settings.tab.account").tap()
        XCTAssertTrue(element(app, "profile.signOut").waitForExistence(timeout: 5))
        element(app, "profile.signOut").tap()
        XCTAssertTrue(element(app, "signIn.button").waitForExistence(timeout: 10))
    }

    func testHotSearchNotificationsAndCustomFeeds() {
        let app = launch("restored")
        XCTAssertTrue(element(app, "screen.home").waitForExistence(timeout: 15))

        // Custom feeds from the homeserver appear as tabs and apply their filter.
        XCTAssertTrue(element(app, "home.feed.FEED0000000000000000000004").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Mining"].exists)
        element(app, "home.feed.FEED0000000000000000000004").tap()
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 10))

        // Hot: featured cards, then the users tab.
        app.buttons["Hot"].tap()
        XCTAssertTrue(element(app, "screen.hot").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "hot.card.1").waitForExistence(timeout: 10))
        XCTAssertTrue(text(app, containing: "posts this month").exists)
        element(app, "hot.tab.users").tap()
        XCTAssertTrue(app.staticTexts["Metamick"].waitForExistence(timeout: 10))

        // Search: type, see tags, people and posts.
        app.buttons["Search"].tap()
        XCTAssertTrue(element(app, "search.field").waitForExistence(timeout: 10))
        element(app, "search.field").tap()
        element(app, "search.field").typeText("bit")
        XCTAssertTrue(app.staticTexts["People"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["bitcoin"].firstMatch.exists)
        XCTAssertTrue(text(app, containing: "Hello from the fixture feed").exists)

        // Tapping a tag result turns it into a chip; typing another and pressing Return adds a second.
        app.buttons["Tag bitcoin, 0"].firstMatch.tap()
        XCTAssertTrue(element(app, "search.removeTag.bitcoin").waitForExistence(timeout: 10))
        XCTAssertTrue(element(app, "search.tagPosts").waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts.containing(NSPredicate(format: "label CONTAINS[c] %@", "Save as feed")).firstMatch.exists, "no non-functional Save placeholder in tag search")
        XCTAssertFalse(app.staticTexts["Save"].exists, "no non-functional Save placeholder in tag search")
        element(app, "search.field").tap()
        element(app, "search.field").typeText("keys\n")
        XCTAssertTrue(element(app, "search.removeTag.keys").waitForExistence(timeout: 10))
        element(app, "search.removeTag.bitcoin").tap()
        XCTAssertFalse(element(app, "search.removeTag.bitcoin").exists)
        element(app, "search.clear").tap()
        XCTAssertTrue(app.staticTexts["RECENT SEARCHES"].waitForExistence(timeout: 5))

        // Notifications badge and list on the own profile.
        if app.buttons["Continue"].exists { app.buttons["Continue"].tap() }
        XCTAssertTrue(element(app, "home.profile").waitForExistence(timeout: 10))
        element(app, "home.profile").tap()
        XCTAssertTrue(element(app, "profile.tab.notifications").waitForExistence(timeout: 10))
        element(app, "profile.tab.notifications").tap()
        XCTAssertTrue(element(app, "profile.notifications").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Notifications (3)"].waitForExistence(timeout: 10))
        XCTAssertTrue(text(app, containing: "Fixture Author followed you").waitForExistence(timeout: 10))
    }

    func testFollowAndUnfollowFromProfileAndLists() {
        let app = launch("restored")
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 15))
        app.buttons["Open profile of Fixture Author"].firstMatch.tap()
        let author = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy"
        let follow = element(app, "follow.\(author)")
        XCTAssertTrue(follow.waitForExistence(timeout: 10))
        XCTAssertEqual(follow.label, "Following", "fixture relationship says the viewer follows")
        follow.tap()
        XCTAssertTrue(app.descendants(matching: .any).matching(identifier: "follow.\(author)").matching(NSPredicate(format: "label == 'Follow'")).firstMatch.waitForExistence(timeout: 5), "unfollowed optimistically")
        follow.tap()
        XCTAssertEqual(element(app, "follow.\(author)").label, "Following")

        // The same state shows in the followers list on the own profile.
        element(app, "home.profile").tap()
        XCTAssertTrue(element(app, "profile.tab.following").waitForExistence(timeout: 10))
        element(app, "profile.tab.following").tap()
        XCTAssertTrue(element(app, "follow.\(author)").waitForExistence(timeout: 10))
        XCTAssertEqual(element(app, "follow.\(author)").label, "Following")
    }

    func testTaggingAPostAndAProfile() {
        let app = launch("restored")
        XCTAssertTrue(app.staticTexts["Fixture Author"].waitForExistence(timeout: 15))

        // Toggle an existing tag on the first post: count goes 21 → 22 and the chip highlights.
        app.buttons["Tag bitcoin, 21"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Tag bitcoin, 22"].firstMatch.waitForExistence(timeout: 5))
        app.buttons["Tag bitcoin, 22"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Tag bitcoin, 21"].firstMatch.waitForExistence(timeout: 5))

        // Add a new tag through the "+" field; specs lower-cases it.
        element(app, "tag.add").firstMatch.tap()
        XCTAssertTrue(element(app, "tag.addField").waitForExistence(timeout: 5))
        element(app, "tag.addField").typeText("Pubky-iOS\n")
        XCTAssertTrue(app.buttons["Tag pubky-ios, 1"].waitForExistence(timeout: 5))

        // Tag a profile from "Tagged as".
        app.buttons["Open profile of Fixture Author"].firstMatch.tap()
        XCTAssertTrue(element(app, "screen.userProfile").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Tagged as"].waitForExistence(timeout: 10))
        app.buttons["Tag seems-human, 1"].firstMatch.tap()
        XCTAssertTrue(app.buttons["Tag seems-human, 2"].firstMatch.waitForExistence(timeout: 5))
    }

    func testCollectionsScreenAndBookmarks() {
        let app = launch("restored")
        XCTAssertTrue(app.buttons["Collections"].waitForExistence(timeout: 15))
        app.buttons["Collections"].tap()
        XCTAssertTrue(element(app, "screen.collections").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["My Collections"].exists)
        XCTAssertTrue(app.staticTexts["Followed Collections"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Discover Collections"].exists)
        XCTAssertTrue(app.staticTexts["Lightning Leaders"].firstMatch.waitForExistence(timeout: 10))
        element(app, "collections.bookmarks").tap()
        XCTAssertTrue(element(app, "screen.bookmarks").waitForExistence(timeout: 10))
        XCTAssertTrue(text(app, containing: "A picture is worth a thousand words").waitForExistence(timeout: 10))
    }
}
