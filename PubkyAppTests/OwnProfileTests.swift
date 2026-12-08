import Foundation
import os
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author
private let parentID = "0035Q4D3H1SF0"
private let parent = "\(other):\(parentID)"

/// A clock the test moves by hand.
private final class TestClock: Sendable {
    private let time = OSAllocatedUnfairLock(initialState: Date(timeIntervalSince1970: 1_800_000_000))
    var now: Date { time.withLock { $0 } }
    func advance(_ seconds: TimeInterval) { time.withLock { $0 = $0.addingTimeInterval(seconds) } }
}

private func prepared(_ id: String, replyingTo parentComposite: String? = nil) -> PreparedPost {
    PreparedPost(
        id: id,
        path: "/pub/pubky.app/posts/\(id)",
        url: "pubky://\(viewer)/pub/pubky.app/posts/\(id)",
        json: "{}",
        content: "Just published",
        kind: .short,
        parentURI: parentComposite.map { postURI($0.split(separator: ":")[1].description, author: $0.split(separator: ":")[0].description) },
        parentCompositeID: parentComposite,
        tagLabels: [],
        authorPubky: viewer
    )
}

private let ownReplies = FeedFilter(author: viewer, authorReplies: true)

@MainActor
private struct Rig {
    let repository: NexusRepository
    let localPosts: LocalPostsModel
    let deleted: DeletedPostsModel
    let sdk = FakePubkySDKClient()
    let clock = TestClock()

    init() {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let clock = self.clock
        let localPosts = LocalPostsModel(viewer: viewer, repository: repository, now: { clock.now })
        self.repository = repository
        self.localPosts = localPosts
        deleted = DeletedPostsModel(
            service: SocialWriteService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret)), pubky: viewer),
            repository: repository,
            localPosts: localPosts,
            now: { clock.now }
        )
    }

    /// The viewer's profile in the cache, as opening it would leave it: `counts.posts` 1 and `counts.replies` 0 (the
    /// fixtures').
    func openOwnProfile() async throws {
        _ = try await repository.fetchUser(viewer, viewer: viewer)
    }
}

/// The own profile's Replies tab lists what the viewer just replied, like the Posts tab lists what they just posted.
@MainActor
struct OwnRepliesTabTests {
    @Test func theRepliesTabListsTheViewersLocalRepliesNewestFirstAndOnlyThere() async {
        let rig = Rig()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        rig.clock.advance(5)
        await rig.localPosts.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        rig.clock.advance(5)
        await rig.localPosts.record(prepared("0035Q4D3H1SF3", replyingTo: parent), writtenTags: [], author: nil)

        #expect(rig.localPosts.postsOnTop(for: ownReplies, excluding: []).map(\.details.id) == ["0035Q4D3H1SF3", "0035Q4D3H1SF1"], "replies only, newest first")
        #expect(rig.localPosts.rootPosts(for: ownReplies, excluding: []).map(\.details.id) == ["0035Q4D3H1SF3", "0035Q4D3H1SF1"], "under the name the list view calls")
        #expect(rig.localPosts.postsOnTop(for: FeedFilter(author: viewer), excluding: []).map(\.details.id) == ["0035Q4D3H1SF2"], "the Posts tab still lists only root posts")
        #expect(rig.localPosts.ownRootPosts(excluding: []).map(\.details.id) == ["0035Q4D3H1SF2"])
        #expect(rig.localPosts.postsOnTop(for: .default, excluding: []).map(\.details.id) == ["0035Q4D3H1SF2"], "a reply is not a root post of the home feed")
    }

    @Test func otherListsNeverGetTheViewersReplies() async {
        let rig = Rig()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        let refused: [(String, FeedFilter)] = [
            ("someone else's replies", FeedFilter(author: other, authorReplies: true)),
            ("popularity", FeedFilter(sort: .popularity, author: viewer, authorReplies: true)),
            ("a tag scope", FeedFilter(tags: ["pubky"], author: viewer, authorReplies: true)),
            ("replies without an author", FeedFilter(authorReplies: true)),
            ("a kind the reply is not", FeedFilter(kind: .links, author: viewer, authorReplies: true)),
        ]
        for (name, filter) in refused {
            #expect(rig.localPosts.postsOnTop(for: filter, excluding: []).isEmpty, "\(name)")
        }
    }

    @Test func aLoadedReplyIsNotListedTwiceAndADeletedOneIsGone() async throws {
        let rig = Rig()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        await rig.localPosts.record(prepared("0035Q4D3H1SF2", replyingTo: parent), writtenTags: [], author: nil)
        let loaded = [fixturePost("0035Q4D3H1SF1", author: viewer, replied: postURI(parentID))]
        #expect(rig.localPosts.postsOnTop(for: ownReplies, excluding: loaded).map(\.details.id) == ["0035Q4D3H1SF2"])

        let reply = try #require(rig.localPosts.postsOnTop(for: ownReplies, excluding: []).first)
        await rig.deleted.delete(reply)
        #expect(rig.localPosts.postsOnTop(for: ownReplies, excluding: loaded).isEmpty, "deleted replies leave the tab")
    }
}

/// The profile's numbers agree with the lists under them: a post or reply the viewer just published counts at once
/// (once), and one they just deleted does not.
@MainActor
struct OwnProfileCountsTests {
    @Test func aPostCountsOnTopOfTheProfileNexusHadAndNotTwiceOnceNexusIndexedIt() async throws {
        let rig = Rig()
        try await rig.openOwnProfile()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        #expect(rig.localPosts.entries.first?.viewerCounts == LocalPostsModel.ProfileCounts(posts: 1, replies: 0), "what Nexus counted before it")

        #expect(rig.localPosts.displayedOwnPostCount(reported: 1) == 2, "Nexus has not indexed it yet")
        #expect(rig.localPosts.displayedOwnPostCount(reported: 2) == 2, "Nexus indexed it before any list returned it: counted once")
        #expect(rig.localPosts.displayedOwnPostCount(reported: 5) == 5, "Nexus has more than that (another device)")
        #expect(rig.localPosts.displayedOwnReplyCount(reported: 0) == 0, "a root post is not a reply")
    }

    @Test func repliesCountInTheirOwnNumber() async throws {
        let rig = Rig()
        try await rig.openOwnProfile()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        #expect(rig.localPosts.displayedOwnReplyCount(reported: 0) == 1)
        #expect(rig.localPosts.displayedOwnReplyCount(reported: 1) == 1)
        #expect(rig.localPosts.displayedOwnPostCount(reported: 1) == 1, "and leave the post count alone")
    }

    @Test func severalLocalPostsAddUpFromTheEarliestBaseline() async throws {
        let rig = Rig()
        try await rig.openOwnProfile()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        rig.clock.advance(5)
        await rig.localPosts.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        #expect(rig.localPosts.displayedOwnPostCount(reported: 1) == 3)
        #expect(rig.localPosts.displayedOwnPostCount(reported: 2) == 3, "Nexus indexed one")
        #expect(rig.localPosts.displayedOwnPostCount(reported: 3) == 3, "Nexus indexed both")
    }

    @Test func withoutACachedProfileTheLocalPostsSimplyAddUp() async {
        let rig = Rig()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        #expect(rig.localPosts.entries.first?.viewerCounts == nil)
        #expect(rig.localPosts.displayedOwnPostCount(reported: 7) == 8)
    }

    @Test func anExpiredOrReconciledPostStopsCounting() async throws {
        let rig = Rig()
        try await rig.openOwnProfile()
        await rig.localPosts.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        rig.clock.advance(LocalPostsModel.lifetime)
        #expect(rig.localPosts.displayedOwnPostCount(reported: 1) == 1, "Nexus's count is the truth again")

        await rig.localPosts.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        #expect(rig.localPosts.displayedOwnPostCount(reported: 1) == 2)
        rig.localPosts.reconcile(with: [fixturePost("0035Q4D3H1SF2", author: viewer)])
        #expect(rig.localPosts.displayedOwnPostCount(reported: 2) == 2)
    }

    @Test func aDeletedPostTakesOneOffAndAPostKeptAsATombstoneDoesNot() async {
        let rig = Rig()
        #expect(rig.deleted.ownPostCount(10) == 10)
        await rig.deleted.delete(fixturePost("0035Q4D3H1SF2", author: viewer))
        #expect(rig.deleted.ownPostCount(10) == 9)
        #expect(rig.deleted.ownReplyCount(10) == 10, "a root post is not a reply")
        await rig.deleted.delete(fixturePost("0035Q4D3H1SF4", author: viewer, tags: [("keeper", 1)]))
        #expect(rig.deleted.ownPostCount(10) == 9, "Nexus keeps it as a tombstone: still counted")
        await rig.deleted.delete(fixturePost("0035Q4D3H1SF6", author: viewer, replied: postURI(parentID)))
        #expect(rig.deleted.ownReplyCount(10) == 9)
        #expect(rig.deleted.ownPostCount(0) == 0, "never below zero")

        rig.clock.advance(DeletedPostsModel.lifetime)
        #expect(rig.deleted.ownPostCount(10) == 10, "an expired entry no longer applies")
        #expect(rig.deleted.ownReplyCount(10) == 10)
    }

    @Test func aFailedDeleteLeavesTheCountsAlone() async {
        let rig = Rig()
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.deleted.delete(fixturePost("0035Q4D3H1SF1", author: viewer))
        #expect(rig.deleted.ownPostCount(10) == 10)
    }

    /// The count after the viewer published a post and deleted it again, whether Nexus has not indexed the post yet,
    /// has indexed it but not the delete, or has processed both.
    @Test(arguments: [
        (nexusPosts: 1, note: "post not indexed yet"),
        (nexusPosts: 2, note: "post indexed, delete not yet"),
        (nexusPosts: 1, note: "delete processed"),
    ])
    func aPostPublishedThenDeletedLeavesTheCountWhereItWas(nexusPosts: Int, note: String) async throws {
        let rig = Rig()
        try await rig.openOwnProfile()
        await rig.localPosts.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        let local = try #require(rig.localPosts.postsOnTop(for: FeedFilter(author: viewer), excluding: []).first)
        await rig.deleted.delete(local)

        let shown = rig.localPosts.displayedOwnPostCount(reported: nexusPosts)
        #expect(rig.deleted.ownPostCount(shown) == 1, "\(note)")
    }

    @Test func onlyTheViewersOwnProfileIsAdjusted() async throws {
        let rig = Rig()
        try await rig.openOwnProfile()
        await rig.localPosts.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        await rig.deleted.delete(fixturePost("0035Q4D3H1SF8", author: viewer))
        let counts = NexusUserCounts(tagged: 0, tags: 0, uniqueTags: 0, posts: 1, replies: 0, collections: 0, following: 0, followers: 0, friends: 0, bookmarks: 0)

        let own = ProfileScreenModel(repository: rig.repository, pubky: viewer, viewer: viewer)
        let theirs = ProfileScreenModel(repository: rig.repository, pubky: other, viewer: viewer)
        #expect(own.displayedCounts(counts, localPosts: rig.localPosts, deletedPosts: rig.deleted).posts == 1, "+1 just published, -1 just deleted")
        #expect(own.displayedCounts(counts, localPosts: rig.localPosts, deletedPosts: nil).posts == 2)
        #expect(own.displayedCounts(counts, localPosts: nil, deletedPosts: nil).posts == 1, "no overlay in the environment: Nexus's")
        #expect(theirs.displayedCounts(counts, localPosts: rig.localPosts, deletedPosts: rig.deleted).posts == 1, "somebody else's profile is Nexus's")
    }
}
