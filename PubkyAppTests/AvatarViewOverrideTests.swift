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

/// What `AvatarView` draws for the viewer after a save, while Nexus is stale (web `AvatarWithFallback`). Render-free:
/// the decision function alone.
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

    @Test func theViewersInitialFollowsTheSavedName() {
        #expect(AvatarView.initialName(name: "Nexus Name", pubky: viewer, viewer: viewer, entry: entry(.unchanged)) == "Saved")
        #expect(AvatarView.initialName(name: "Nexus Name", pubky: viewer, viewer: viewer, entry: nil) == "Nexus Name", "no save yet")
        #expect(AvatarView.initialName(name: "Their Name", pubky: other, viewer: viewer, entry: entry(.unchanged)) == "Their Name")
        #expect(AvatarView.initialName(name: "Somebody", pubky: nil, viewer: viewer, entry: entry(.unchanged)) == "Somebody", "a site that does not say whose")
    }

    @MainActor
    @Test func aCardShowsTheViewersSavedName() async throws {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let localProfile = LocalProfileModel(viewer: viewer, repository: repository)
        let json = try SocialWriteService(sdk: FakePubkySDKClient(), store: InMemorySessionStore(), pubky: viewer)
            .profileObject(name: "Saved", bio: "", image: nil, links: [], status: nil).json
        await localProfile.record(json: json, avatar: .unchanged)

        let nexusViewer = NexusUserDetails(id: viewer, name: "Nexus Name", bio: "", image: nil, links: nil, status: nil, indexedAt: 0)
        let someoneElse = NexusUserDetails(id: other, name: "Their Name", bio: "", image: nil, links: nil, status: nil, indexedAt: 0)
        #expect(PostCardView.shownAuthor(nexusViewer, localProfile: localProfile)?.name == "Saved", "Nexus has not caught up")
        #expect(PostCardView.shownAuthor(someoneElse, localProfile: localProfile)?.name == "Their Name")
        #expect(PostCardView.shownAuthor(nexusViewer, localProfile: nil)?.name == "Nexus Name")
        #expect(PostCardView.shownAuthor(nil, localProfile: localProfile) == nil)
    }

    @Test func otherUsersAndUnknownOnesAreUntouched() {
        let theirs = URL(string: "https://cdn.pubky.app/avatar/\(other)?v=1")!
        #expect(AvatarView.source(url: theirs, pubky: other, viewer: viewer, entry: entry(.replaced(file))) == .remote(theirs))
        #expect(AvatarView.source(url: nil, pubky: other, viewer: viewer, entry: entry(.deleted)) == .initial)
        #expect(AvatarView.source(url: theirs, pubky: nil, viewer: viewer, entry: entry(.replaced(file))) == .remote(theirs), "a site that does not say whose")
        #expect(AvatarView.source(url: cdn, pubky: viewer, viewer: nil, entry: entry(.deleted)) == .remote(cdn), "no local profile")
    }

    /// Web `--avatar-zoom-size`: `min(362px, 90vw)`.
    @Test func theEnlargedAvatarIs90PercentOfTheWidthUpTo362Points() {
        #expect(AvatarZoomView.size(forWidth: 320) == 288)
        #expect(AvatarZoomView.size(forWidth: 430) == 362)
    }
}
