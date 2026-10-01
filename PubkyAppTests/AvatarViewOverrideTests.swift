import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author
private let cdn = URL(string: "https://cdn.pubky.app/avatar/\(viewer)?v=1757000000000")!
private let file = URL(filePath: "/tmp/PubkyMedia/0123456789abcdef0123456789abcdef.jpg")

private func entry(_ avatar: LocalProfileModel.Avatar) -> LocalProfileModel.Entry {
    LocalProfileModel.Entry(name: "Saved", bio: "", links: [], image: nil, avatar: avatar)
}

/// What `AvatarView` draws for the viewer after a save, while Nexus is stale (lean upload plan §1.3; web
/// `AvatarWithFallback`). Render-free: the decision function alone.
struct AvatarViewOverrideTests {
    @Test func theViewersSavedPictureWins() {
        #expect(AvatarView.source(url: cdn, pubky: viewer, viewer: viewer, entry: entry(.replaced(file))) == .local(file))
        #expect(AvatarView.source(url: cdn, pubky: viewer, viewer: viewer, entry: entry(.deleted)) == .initial)
        #expect(AvatarView.source(url: cdn, pubky: viewer, viewer: viewer, entry: entry(.unchanged)) == .remote(cdn))
        #expect(AvatarView.source(url: cdn, pubky: viewer, viewer: viewer, entry: nil) == .remote(cdn), "no save yet")
        #expect(AvatarView.source(url: nil, pubky: viewer, viewer: viewer, entry: nil) == .initial)
    }

    @Test func aFirstAvatarShowsBeforeNexusHasAURL() {
        #expect(AvatarView.source(url: nil, pubky: viewer, viewer: viewer, entry: entry(.replaced(file))) == .local(file))
    }

    @Test func aRemovedAvatarIsGoneWhileNexusStillHasIt() {
        #expect(AvatarView.source(url: cdn, pubky: viewer, viewer: viewer, entry: entry(.deleted)) == .initial)
    }

    @Test func otherUsersAndUnknownOnesAreUntouched() {
        let theirs = URL(string: "https://cdn.pubky.app/avatar/\(other)?v=1")!
        #expect(AvatarView.source(url: theirs, pubky: other, viewer: viewer, entry: entry(.replaced(file))) == .remote(theirs))
        #expect(AvatarView.source(url: nil, pubky: other, viewer: viewer, entry: entry(.deleted)) == .initial)
        #expect(AvatarView.source(url: theirs, pubky: nil, viewer: viewer, entry: entry(.replaced(file))) == .remote(theirs), "a site that does not say whose")
        #expect(AvatarView.source(url: cdn, pubky: viewer, viewer: nil, entry: entry(.deleted)) == .remote(cdn), "no local profile")
    }
}
