import Foundation
import Observation
import os
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author
private let parentID = "0035Q4D3H1SF0"
private let parent = "\(other):\(parentID)"
private let otherParent = "\(other):0035Q4D3H1SF9"

/// A clock the test moves by hand.
private final class TestClock: Sendable {
    private let time = OSAllocatedUnfairLock(initialState: Date(timeIntervalSince1970: 1_800_000_000))
    var now: Date { time.withLock { $0 } }
    func advance(_ seconds: TimeInterval) { time.withLock { $0 = $0.addingTimeInterval(seconds) } }
}

private func prepared(_ id: String, content: String = "Hello", kind: PostKind = .note, replyingTo parentComposite: String? = nil, tags: [String] = []) -> PreparedPost {
    let url = SocialWriteService.postURI(author: viewer, id: id)
    return PreparedPost(
        id: id,
        path: "/pub/social/v1/posts/\(id)/\(id).json",
        url: url,
        json: "{}",
        content: content,
        kind: kind,
        parentURI: parentComposite.map { composite in
            let parts = composite.split(separator: ":").map(String.init)
            return SocialWriteService.postURI(author: parts[0], id: parts[1])
        },
        parentCompositeID: parentComposite,
        tagLabels: tags,
        authorPubky: viewer
    )
}

/// A post as a loaded Nexus list would return it.
private func nexusPost(_ id: String, author: String = viewer, replied: String? = nil) throws -> TimelinePost {
    let object = NexusFixtures.postJSON(id: id, author: author, content: "from nexus", indexedAt: 1_800_000_000_500, replied: replied)
    return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

@MainActor
private struct Rig {
    let model: LocalPostsModel
    let repository: NexusRepository
    let clock: TestClock

    init() {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let clock = TestClock()
        self.repository = repository
        self.clock = clock
        model = LocalPostsModel(viewer: viewer, repository: repository, now: { clock.now })
    }

    /// Whether the cache still holds `key` (every seeded value is an empty page).
    func isCached(_ key: String) async -> Bool {
        await repository.cache.read(TimelinePage.self, key: key) != nil
    }

    func seed(_ key: String) async {
        await repository.cache.write(TimelinePage(posts: []), key: key)
    }
}

private let userDetails = NexusUserDetails(id: viewer, name: "Satoshi", bio: "", image: nil, links: nil, status: nil, indexedAt: 1_757_000_000_000)

@MainActor
struct LocalPostsRecordingTests {
    @Test func recordSynthesizesWhatNexusWillReport() async throws {
        let rig = Rig()
        let post = prepared("0035Q4D3H1SF1", content: "Hello #pubky #nostr", tags: ["pubky", "nostr"])
        let local = await rig.model.record(post, writtenTags: ["pubky"], author: userDetails)

        #expect(local.id == "\(viewer):0035Q4D3H1SF1")
        #expect(local.author == userDetails)
        #expect(local.attachments.isEmpty && local.original == nil)
        let details = local.details
        #expect(details.id == "0035Q4D3H1SF1")
        #expect(details.content == "Hello #pubky #nostr")
        #expect(details.author == viewer)
        #expect(details.kind == "note")
        #expect(details.uri == "pubky://\(viewer)/pub/social/v1/posts/0035Q4D3H1SF1")
        #expect(details.attachments == nil)
        #expect(details.indexedAt == 1_800_000_000_000, "now in milliseconds")

        let counts = local.post.counts
        #expect(counts.replies == 0 && counts.reposts == 0)
        #expect(counts.tags == 1 && counts.uniqueTags == 1, "the tags that were written")
        #expect(local.post.tags == [NexusTag(label: "pubky", taggers: [viewer], taggersCount: 1, relationship: true)], "only the labels that landed")
        #expect(local.post.relationships == NexusPostRelationships(replied: nil, reposted: nil, mentioned: []))
        #expect(local.post.bookmark == nil)
        #expect(rig.model.post(local.id) == local)
    }

    @Test func aReplyLinksToItsParent() async {
        let rig = Rig()
        let local = await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        #expect(local.post.relationships.replied == "pubky://\(other)/pub/social/v1/posts/\(parentID)")
        #expect(local.author == nil)
    }

    @Test func aPostBuiltByThePostWriteServiceRoundTrips() async throws {
        let rig = Rig()
        let sdk = FakePubkySDKClient()
        let service = PostWriteService(service: SocialWriteService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret)), pubky: viewer))
        let post = try service.prepare(content: "  Hi #pubky https://youtu.be/dQw4w9WgXcQ  ", replyingTo: nil, explicitTags: ["art"])
        let outcome = try await service.publishAndTag(post)
        let local = await rig.model.record(post, writtenTags: outcome.written, author: userDetails)

        #expect(local.details.content == "Hi #pubky https://youtu.be/dQw4w9WgXcQ")
        #expect(local.details.kind == "video")
        #expect(local.post.tags.map(\.label) == ["art", "pubky"])
        #expect(rig.model.rootPosts(for: .default, excluding: []).map(\.id) == [post.compositeID])
    }

    @Test func recordingTheSameIdAgainReplacesIt() async {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", tags: ["a"]), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF1", tags: ["a"]), writtenTags: ["a"], author: nil)
        #expect(rig.model.entries.count == 1, "a retried publish is shown once")
        #expect(rig.model.post("\(viewer):0035Q4D3H1SF1")?.post.tags.count == 1)
    }

    @Test func recordingUpdatesObservers() async {
        let rig = Rig()
        let fired = OSAllocatedUnfairLock(initialState: false)
        withObservationTracking {
            _ = rig.model.rootPosts(for: .default, excluding: [])
        } onChange: {
            fired.withLock { $0 = true }
        }
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        #expect(fired.withLock { $0 }, "views reading the overlay refresh when a post is recorded")
    }
}

@MainActor
struct LocalPostsInjectionTests {
    @Test func rootPostsComeNewestFirstAndSkipWhatIsLoaded() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        rig.clock.advance(5)
        await rig.model.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        rig.clock.advance(5)
        await rig.model.record(prepared("0035Q4D3H1SF3"), writtenTags: [], author: nil)

        let all = rig.model.rootPosts(for: .default, excluding: [])
        #expect(all.map(\.details.id) == ["0035Q4D3H1SF3", "0035Q4D3H1SF2", "0035Q4D3H1SF1"])
        #expect(all.map(\.details.indexedAt) == all.map(\.details.indexedAt).sorted(by: >))

        let loaded = [try nexusPost("0035Q4D3H1SF2"), try nexusPost("0035Q4D3H1SF0", author: other)]
        #expect(rig.model.rootPosts(for: .default, excluding: loaded).map(\.details.id) == ["0035Q4D3H1SF3", "0035Q4D3H1SF1"], "a post the page already has is not shown twice")
    }

    @Test(arguments: FeedReach.allCases)
    func everyReachOfTheRecentFeedAdmitsThePost(reach: FeedReach) async {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        #expect(rig.model.rootPosts(for: FeedFilter(reach: reach), excluding: []).count == 1)
    }

    @Test func feedsThatCannotContainThePostGetNothing() async {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", tags: ["pubky"]), writtenTags: ["pubky"], author: nil)
        let refused: [(String, FeedFilter)] = [
            ("popularity", FeedFilter(reach: .all, sort: .popularity)),
            ("tag feed", FeedFilter(reach: .all, tags: ["pubky"])),
            ("bookmarks", FeedFilter(bookmarks: true)),
            ("videos only", FeedFilter(kind: .videos)),
            ("links only", FeedFilter(kind: .links)),
            ("images only", FeedFilter(kind: .images)),
            ("collections", FeedFilter(kind: .collections)),
            ("articles", FeedFilter(kind: .articles)),
            ("files", FeedFilter(kind: .files)),
            ("someone else's profile", FeedFilter(author: other)),
            ("own replies tab", FeedFilter(author: viewer, authorReplies: true)),
        ]
        for (name, filter) in refused {
            #expect(rig.model.rootPosts(for: filter, excluding: []).isEmpty, "\(name)")
        }
        let admitted: [(String, FeedFilter)] = [
            ("all content", FeedFilter(kind: .all)),
            ("posts", FeedFilter(kind: .posts)),
            ("own profile", FeedFilter(author: viewer)),
        ]
        for (name, filter) in admitted {
            #expect(rig.model.rootPosts(for: filter, excluding: []).count == 1, "\(name)")
        }
    }

    @Test func theContentFilterMatchesThePostsKind() async {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", kind: .link), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF2", kind: .video), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF3", kind: .short), writtenTags: [], author: nil)

        func ids(_ kind: FeedKind) -> [String] { rig.model.rootPosts(for: FeedFilter(kind: kind), excluding: []).map(\.details.id) }
        #expect(ids(.all) == ["0035Q4D3H1SF3", "0035Q4D3H1SF2", "0035Q4D3H1SF1"])
        #expect(ids(.posts) == ["0035Q4D3H1SF3"], "posts is Nexus kind short: a link post is not returned there either")
        #expect(ids(.videos) == ["0035Q4D3H1SF2"])
        #expect(ids(.links) == ["0035Q4D3H1SF1"])
        #expect(ids(.images).isEmpty)
    }

    @Test func repliesAreNotRootPosts() async {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        #expect(rig.model.rootPosts(for: .default, excluding: []).isEmpty)
        #expect(rig.model.ownRootPosts(excluding: []).isEmpty)
    }

    @Test func ownRootPostsAreTheProfilePostsTab() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        rig.clock.advance(1)
        await rig.model.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        #expect(rig.model.ownRootPosts(excluding: []).map(\.details.id) == ["0035Q4D3H1SF2", "0035Q4D3H1SF1"])
        #expect(rig.model.ownRootPosts(excluding: [try nexusPost("0035Q4D3H1SF2")]).map(\.details.id) == ["0035Q4D3H1SF1"])
    }

    @Test func repliesToAPostComeOldestFirstAndSkipWhatIsLoaded() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        rig.clock.advance(5)
        await rig.model.record(prepared("0035Q4D3H1SF2", replyingTo: otherParent), writtenTags: [], author: nil)
        rig.clock.advance(5)
        await rig.model.record(prepared("0035Q4D3H1SF3", replyingTo: parent), writtenTags: [], author: nil)

        #expect(rig.model.replies(to: parent, excluding: []).map(\.details.id) == ["0035Q4D3H1SF1", "0035Q4D3H1SF3"])
        #expect(rig.model.replies(to: otherParent, excluding: []).map(\.details.id) == ["0035Q4D3H1SF2"])
        #expect(rig.model.replies(to: "\(other):unknown", excluding: []).isEmpty)
        let loaded = [try nexusPost("0035Q4D3H1SF1", replied: "pubky://\(other)/pub/pubky.app/posts/\(parentID)")]
        #expect(rig.model.replies(to: parent, excluding: loaded).map(\.details.id) == ["0035Q4D3H1SF3"])
    }

    @Test func pendingRepliesAreTheLocalOnesTheLoadedListLacks() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF2", replyingTo: parent), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF3", replyingTo: otherParent), writtenTags: [], author: nil)

        #expect(rig.model.pendingReplyCount(for: parent, loadedReplies: nil) == 2, "nothing loaded yet: all are pending")
        #expect(rig.model.pendingReplyCount(for: parent, loadedReplies: []) == 2)
        #expect(rig.model.pendingReplyCount(for: parent, loadedReplies: [try nexusPost("0035Q4D3H1SF1")]) == 1)
        #expect(rig.model.pendingReplyCount(for: parent, loadedReplies: [try nexusPost("0035Q4D3H1SF1"), try nexusPost("0035Q4D3H1SF2")]) == 0)
        #expect(rig.model.pendingReplyCount(for: otherParent, loadedReplies: nil) == 1)
        #expect(rig.model.pendingReplyCount(for: "\(other):unknown", loadedReplies: nil) == 0)
    }
}

@MainActor
struct LocalPostsLifecycleTests {
    @Test func reconcileForgetsOnlyThePostsNexusReturned() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF3", replyingTo: parent), writtenTags: [], author: nil)

        rig.model.reconcile(with: [try nexusPost("0035Q4D3H1SF2"), try nexusPost("0035Q4D3H1SF9"), try nexusPost("0035Q4D3H1SF1", author: other)])
        #expect(rig.model.rootPosts(for: .default, excluding: []).map(\.details.id) == ["0035Q4D3H1SF1"], "same id from another author is another post")
        #expect(rig.model.post("\(viewer):0035Q4D3H1SF2") == nil)

        rig.model.reconcile(with: [try nexusPost("0035Q4D3H1SF3")])
        #expect(rig.model.replies(to: parent, excluding: []).isEmpty)
        #expect(rig.model.pendingReplyCount(for: parent, loadedReplies: nil) == 0)
        #expect(rig.model.entries.map(\.post.details.id) == ["0035Q4D3H1SF1"])
    }

    @Test func reconcileWithNothingToDoLeavesTheEntriesAlone() async {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        let before = rig.model.entries
        rig.model.reconcile(with: [])
        #expect(rig.model.entries == before)
    }

    @Test func entriesExpireAfterFifteenMinutes() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        await rig.model.record(prepared("0035Q4D3H1SF2", replyingTo: parent), writtenTags: [], author: nil)
        #expect(LocalPostsModel.lifetime == 15 * 60)

        rig.clock.advance(15 * 60 - 1)
        #expect(rig.model.rootPosts(for: .default, excluding: []).count == 1)
        #expect(rig.model.ownRootPosts(excluding: []).count == 1)
        #expect(rig.model.replies(to: parent, excluding: []).count == 1)
        #expect(rig.model.pendingReplyCount(for: parent, loadedReplies: nil) == 1)
        #expect(rig.model.post("\(viewer):0035Q4D3H1SF1") != nil)

        rig.clock.advance(1)
        #expect(rig.model.rootPosts(for: .default, excluding: []).isEmpty, "Nexus has had its chance")
        #expect(rig.model.ownRootPosts(excluding: []).isEmpty)
        #expect(rig.model.replies(to: parent, excluding: []).isEmpty)
        #expect(rig.model.pendingReplyCount(for: parent, loadedReplies: nil) == 0)
        #expect(rig.model.post("\(viewer):0035Q4D3H1SF1") == nil)
        #expect(rig.model.entries.count == 2, "reading does not mutate")

        rig.model.reconcile(with: [])
        #expect(rig.model.entries.isEmpty, "reconcile drops them for good")
    }

    @Test func recordingDropsExpiredEntriesButKeepsFreshOnes() async {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        rig.clock.advance(10 * 60)
        await rig.model.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        rig.clock.advance(10 * 60)
        await rig.model.record(prepared("0035Q4D3H1SF3"), writtenTags: [], author: nil)
        #expect(rig.model.entries.map(\.post.details.id) == ["0035Q4D3H1SF2", "0035Q4D3H1SF3"])
    }
}

@MainActor
struct LocalPostsCacheTests {
    private typealias Key = NexusRepository.Key

    @Test func aRootPostDropsTheTimelinesThatCouldContainIt() async {
        let rig = Rig()
        let affected: [String] = [
            Key.timeline(FeedFilter(reach: .following), viewer: viewer),
            Key.timeline(FeedFilter(reach: .network), viewer: viewer),
            Key.timeline(FeedFilter(reach: .friends, kind: .posts), viewer: viewer),
            Key.timeline(FeedFilter(reach: .me), viewer: viewer),
            Key.timeline(FeedFilter(reach: .all), viewer: viewer),
            Key.timeline(FeedFilter(reach: .all, tags: ["pubky"]), viewer: viewer),
            Key.timeline(FeedFilter(reach: .following, kind: .posts, tags: ["nostr"]), viewer: viewer),
            Key.timeline(FeedFilter(author: viewer), viewer: viewer),
            Key.timeline(FeedFilter(kind: .posts, author: viewer), viewer: viewer),
            Key.userView(viewer, viewer: viewer),
        ]
        let untouched: [String] = [
            Key.timeline(FeedFilter(reach: .all, sort: .popularity), viewer: viewer),
            Key.timeline(FeedFilter(reach: .all, kind: .videos), viewer: viewer),
            Key.timeline(FeedFilter(reach: .all, tags: ["other"]), viewer: viewer),
            Key.timeline(FeedFilter(author: other), viewer: viewer),
            Key.timeline(FeedFilter(author: viewer, authorReplies: true), viewer: viewer),
            Key.timeline(FeedFilter(bookmarks: true), viewer: viewer),
            Key.timeline(FeedFilter(reach: .following), viewer: other),
            Key.post(parent, viewer: viewer),
            Key.replies(parent, viewer: viewer),
            Key.userView(other, viewer: viewer),
            Key.userView(viewer, viewer: other),
        ]
        for key in affected + untouched { await rig.seed(key) }

        await rig.model.record(prepared("0035Q4D3H1SF1", tags: ["pubky", "nostr"]), writtenTags: ["pubky", "nostr"], author: nil)

        for key in affected {
            let cached = await rig.isCached(key)
            #expect(!cached, "\(key) should be dropped")
        }
        for key in untouched {
            let cached = await rig.isCached(key)
            #expect(cached, "\(key) should stay")
        }
    }

    @Test func aVideoPostAlsoDropsTheVideosFeed() async {
        let rig = Rig()
        let videos = Key.timeline(FeedFilter(reach: .all, kind: .videos), viewer: viewer)
        let posts = Key.timeline(FeedFilter(reach: .all, kind: .posts), viewer: viewer)
        await rig.seed(videos)
        await rig.seed(posts)
        await rig.model.record(prepared("0035Q4D3H1SF1", kind: .video), writtenTags: [], author: nil)
        let videosCached = await rig.isCached(videos)
        let postsCached = await rig.isCached(posts)
        #expect(!videosCached)
        #expect(postsCached, "a video is not a short post")
    }

    @Test func aReplyDropsTheParentAndItsRepliesButNotTheHomeFeeds() async {
        let rig = Rig()
        let affected: [String] = [
            Key.post(parent, viewer: viewer),
            Key.replies(parent, viewer: viewer),
            Key.timeline(FeedFilter(author: viewer, authorReplies: true), viewer: viewer),
            Key.userView(viewer, viewer: viewer),
        ]
        let untouched: [String] = [
            Key.post(otherParent, viewer: viewer),
            Key.replies(otherParent, viewer: viewer),
            Key.post(parent, viewer: other),
            Key.replies(parent, viewer: other),
            Key.timeline(FeedFilter(reach: .following), viewer: viewer),
            Key.timeline(FeedFilter(author: viewer), viewer: viewer),
        ]
        for key in affected + untouched { await rig.seed(key) }

        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)

        for key in affected {
            let cached = await rig.isCached(key)
            #expect(!cached, "\(key) should be dropped")
        }
        for key in untouched {
            let cached = await rig.isCached(key)
            #expect(cached, "\(key) should stay")
        }
    }
}

/// The parent as a loaded list or the post detail has it, with `replies` counted by Nexus.
private func parentPost(replies: Int) throws -> TimelinePost {
    let object = NexusFixtures.postJSON(id: parentID, author: other, content: "parent", indexedAt: 1_800_000_000_500, replies: replies)
    return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

@MainActor
struct LocalPostsReplyCountTests {
    @Test func withNoLocalRepliesItIsWhatNexusReports() async throws {
        let rig = Rig()
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 4)) == 4)
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: otherParent), writtenTags: [], author: nil, parentReplyCount: 0)
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 4)) == 4, "a reply to another post changes nothing")
    }

    @Test func aReplyNexusHasNotCountedYetAddsOne() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 2)) == 3)
    }

    @Test func aReplyNexusAlreadyCountedIsNotCountedTwice() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        // Nexus indexed the reply and bumped the count, but no list returned it yet, so the entry is still here.
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 3)) == 3, "old code would say 4")
    }

    @Test func severalRepliesCountOnceEachWhicheverNexusHasIndexed() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        rig.clock.advance(5)
        await rig.model.record(prepared("0035Q4D3H1SF2", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)

        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 2)) == 4, "none indexed")
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 3)) == 4, "one indexed")
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 4)) == 4, "both indexed")
    }

    @Test func theBaselineIsTheEarliestLocalReplys() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        rig.clock.advance(5)
        // The second composer was opened from a fresher card that already counted the first reply.
        await rig.model.record(prepared("0035Q4D3H1SF2", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 3)
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 3)) == 4)
    }

    @Test func otherPeoplesRepliesNexusCountedStayCounted() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 6)) == 6, "never below what Nexus reports")
    }

    @Test func itIsOnlyOnePostsCount() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        let object = NexusFixtures.postJSON(id: "0035Q4D3H1SF9", author: other, content: "another", indexedAt: 1_800_000_000_500, replies: 5)
        let another = TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
        #expect(rig.model.displayedReplyCount(for: another) == 5)
    }

    @Test func itIsNexusAgainOnceTheReplyIsReconciledOrExpired() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        await rig.model.record(prepared("0035Q4D3H1SF2", replyingTo: otherParent), writtenTags: [], author: nil, parentReplyCount: 0)

        rig.model.reconcile(with: [try nexusPost("0035Q4D3H1SF1")])
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 3)) == 3, "the list has it: Nexus's number")

        await rig.model.record(prepared("0035Q4D3H1SF3", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 3)
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 3)) == 4)
        rig.clock.advance(LocalPostsModel.lifetime)
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 3)) == 3, "expired: Nexus has had its chance")
    }

    @Test func withoutABaselineItFallsBackToWhatNexusReportsPlusTheLocalReplies() async throws {
        let rig = Rig()
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil)
        #expect(rig.model.displayedReplyCount(for: try parentPost(replies: 2)) == 3)
    }

    @Test func recordingUpdatesObserversOfTheCount() async throws {
        let rig = Rig()
        let post = try parentPost(replies: 2)
        let fired = OSAllocatedUnfairLock(initialState: false)
        withObservationTracking {
            _ = rig.model.displayedReplyCount(for: post)
        } onChange: {
            fired.withLock { $0 = true }
        }
        await rig.model.record(prepared("0035Q4D3H1SF1", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        #expect(fired.withLock { $0 }, "a card showing the count refreshes when the reply is recorded")
    }
}

/// A plain repost of the parent: no text, its embed pointing at it.
private func repostOfParent(_ id: String) -> PreparedPost {
    var post = prepared(id, content: "")
    post.repostedURI = SocialWriteService.postURI(author: other, id: parentID)
    return post
}

/// The parent as a card has it, with `reposts` counted by Nexus.
private func originalPost(reposts: Int) -> TimelinePost {
    fixturePost(parentID, author: other, content: "original", reposts: reposts)
}

@MainActor
struct LocalPostsRepostCountTests {
    @Test func onlyAPlainRepostsLocalCopyLeavesItsTagsToTheOriginal() {
        let plain = repostOfParent("0035Q4D3H1SF1")
        var photo = repostOfParent("0035Q4D3H1SF2")
        photo.attachments = ["pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SG1"]
        let at = Date(timeIntervalSince1970: 1_800_000_000)
        #expect(LocalPostsModel.synthesize(plain, writtenTags: ["art"], author: nil, indexedAt: at).post.tags.isEmpty, "they went on the original")
        let tags = LocalPostsModel.synthesize(photo, writtenTags: ["art"], author: nil, indexedAt: at).post.tags
        #expect(tags.map(\.label) == ["art"], "a repost with a photo keeps its own")
    }

    @Test func aRepostCountsOnItsOriginalAtOnceAndOnce() async throws {
        let rig = Rig()
        #expect(rig.model.displayedRepostCount(for: originalPost(reposts: 2)) == 2)
        await rig.model.record(repostOfParent("0035Q4D3H1SF1"), writtenTags: [], author: nil, original: EmbeddedPost(originalPost(reposts: 2)))
        #expect(rig.model.displayedRepostCount(for: originalPost(reposts: 2)) == 3, "web: the original's reposts + 1")
        #expect(rig.model.displayedRepostCount(for: originalPost(reposts: 3)) == 3, "Nexus indexed it: not counted twice")
        #expect(rig.model.displayedRepostCount(for: fixturePost("0035Q4D3H1SF9", author: other, reposts: 5)) == 5, "only the original's")
    }

    @Test func aDeletedOrExpiredRepostNoLongerCounts() async throws {
        let rig = Rig()
        await rig.model.record(repostOfParent("0035Q4D3H1SF1"), writtenTags: [], author: nil, original: EmbeddedPost(originalPost(reposts: 2)))
        rig.model.markDeleted("\(viewer):0035Q4D3H1SF1")
        #expect(rig.model.displayedRepostCount(for: originalPost(reposts: 2)) == 2)
        rig.model.unmarkDeleted("\(viewer):0035Q4D3H1SF1")
        rig.clock.advance(LocalPostsModel.lifetime)
        #expect(rig.model.displayedRepostCount(for: originalPost(reposts: 2)) == 2, "expired: Nexus has had its chance")
    }

    @Test func aRepostDropsItsOriginalsCachedPost() async {
        let rig = Rig()
        let original = NexusRepository.Key.post(parent, viewer: viewer)
        let unrelated = NexusRepository.Key.post(otherParent, viewer: viewer)
        await rig.seed(original)
        await rig.seed(unrelated)
        await rig.model.record(repostOfParent("0035Q4D3H1SF1"), writtenTags: ["pubky"], author: nil, original: EmbeddedPost(originalPost(reposts: 0)))
        let originalCached = await rig.isCached(original)
        let unrelatedCached = await rig.isCached(unrelated)
        #expect(!originalCached, "its count and tags changed")
        #expect(unrelatedCached)
    }
}

// MARK: - Photos

/// Uploaded files, each written to a test directory as its sanitized copy would be.
private struct Uploads {
    let directory = FileManager.default.temporaryDirectory.appending(path: "LocalPostsModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    func make(_ ids: [String]) throws -> [UploadedAttachment] {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return try ids.enumerated().map { index, id in
            let name = String(format: "%032x.jpg", index + 1)
            let url = directory.appending(path: name)
            try Data(repeating: UInt8(index), count: 100 + index).write(to: url)
            return UploadedAttachment(
                image: PreparedImage(fileURL: url, fileName: name, contentType: "image/jpeg", byteCount: 100 + index),
                blobURI: "pubky://\(viewer)/pub/pubky.app/blobs/BLOB\(index)",
                fileURI: "pubky://\(viewer)/pub/pubky.app/files/\(id)",
                blobExistedBefore: false
            )
        }
    }

    func exists(_ attachment: UploadedAttachment) -> Bool {
        FileManager.default.fileExists(atPath: attachment.image.fileURL.path(percentEncoded: false))
    }
}

@MainActor
struct LocalPostsPhotosTests {
    private func photoPost(_ id: String, files: [UploadedAttachment]) -> PreparedPost {
        var post = prepared(id, content: "Look", kind: .image)
        post.attachments = files.map(\.fileURI)
        return post
    }

    @Test func aPostWithPhotosListsThemAsNexusWill() async throws {
        let rig = Rig()
        let uploads = Uploads()
        let files = try uploads.make(["0035Q4D3H1SG1", "0035Q4D3H1SG2"])
        let local = await rig.model.record(photoPost("0035Q4D3H1SF1", files: files), writtenTags: [], author: userDetails, attachments: files)

        #expect(local.details.kind == "image")
        #expect(local.details.attachments == files.map(\.fileURI), "the URIs the post points at, in order")
        #expect(local.attachments.map(\.uri) == files.map(\.fileURI))
        let first = try #require(local.attachments.first)
        #expect(first.id == "0035Q4D3H1SG1")
        #expect(first.name == files[0].image.fileName && first.contentType == "image/jpeg" && first.size == 100)
        #expect(first.src == files[0].blobURI && first.ownerID == viewer && first.isImage)
        #expect(first.urls == NexusFileURLs(main: "\(viewer)/0035Q4D3H1SG1/main", feed: "\(viewer)/0035Q4D3H1SG1/feed", small: "\(viewer)/0035Q4D3H1SG1/small"))
        #expect(first.indexedAt == local.details.indexedAt)
        #expect(rig.model.post(local.id)?.attachments == local.attachments, "a detail opened from the feed has them too")
    }

    @Test func aPublishedVideoShowsFromItsUploadedFile() async throws {
        let rig = Rig()
        let uploads = Uploads()
        try FileManager.default.createDirectory(at: uploads.directory, withIntermediateDirectories: true)
        let url = uploads.directory.appending(path: "clip.mp4")
        try Data(repeating: 7, count: 64).write(to: url)
        let video = UploadedAttachment(
            image: PreparedImage(fileURL: url, fileName: "Clip.mp4", contentType: "video/mp4", byteCount: 64),
            blobURI: "pubky://\(viewer)/pub/pubky.app/blobs/BLOBVIDEO",
            fileURI: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SG1",
            blobExistedBefore: false
        )
        var post = prepared("0035Q4D3H1SF1", content: "Watch", kind: .video)
        post.attachments = [video.fileURI]

        let local = await rig.model.record(post, writtenTags: [], author: nil, attachments: [video])

        #expect(rig.model.localFileURL(for: video.fileURI) == url, "the card plays the uploaded file")
        let shown = try #require(rig.model.shownAttachments(for: local).first)
        #expect(shown.contentType == "video/mp4" && shown.isVideo && shown.name == "Clip.mp4")
        #expect(shown.urls == NexusFileURLs(main: "\(viewer)/0035Q4D3H1SG1/main", feed: nil, small: nil), "a video has no feed or small variant")
    }

    @Test func eachFileShowsFromItsLocalCopy() async throws {
        let rig = Rig()
        let files = try Uploads().make(["0035Q4D3H1SG1", "0035Q4D3H1SG2"])
        await rig.model.record(photoPost("0035Q4D3H1SF1", files: files), writtenTags: [], author: nil, attachments: files)
        #expect(rig.model.localFileURL(for: files[0].fileURI) == files[0].image.fileURL)
        #expect(rig.model.localFileURL(for: files[1].fileURI) == files[1].image.fileURL)
        #expect(rig.model.localFileURL(for: "pubky://\(other)/pub/pubky.app/files/0035Q4D3H1SG1") == nil, "someone else's file")
    }

    @Test func theLocalCopyOutlivesNexusListingThePostButNotTheLifetime() async throws {
        let rig = Rig()
        let uploads = Uploads()
        let files = try uploads.make(["0035Q4D3H1SG1"])
        await rig.model.record(photoPost("0035Q4D3H1SF1", files: files), writtenTags: [], author: nil, attachments: files)

        rig.model.reconcile(with: [try nexusPost("0035Q4D3H1SF1")])
        #expect(rig.model.entries.isEmpty, "Nexus lists the post")
        #expect(rig.model.localFileURL(for: files[0].fileURI) != nil, "its CDN copies may lag: still the local file")
        #expect(uploads.exists(files[0]))

        rig.clock.advance(LocalPostsModel.lifetime)
        #expect(rig.model.localFileURL(for: files[0].fileURI) == nil, "time is up")
        rig.model.reconcile(with: [])
        #expect(!uploads.exists(files[0]), "and the file is deleted")
        #expect(rig.model.localFiles.isEmpty)
    }

    @Test func aPostNexusListsBeforeItsFileRecordsKeepsItsLocalFiles() async throws {
        let rig = Rig()
        let files = try Uploads().make(["0035Q4D3H1SG1", "0035Q4D3H1SG2"])
        let local = await rig.model.record(photoPost("0035Q4D3H1SF1", files: files), writtenTags: [], author: nil, attachments: files)

        // Nexus lists the post, pointing at its files, before it has indexed them.
        let object = NexusFixtures.postJSON(id: "0035Q4D3H1SF1", author: viewer, content: "Look", indexedAt: 1_800_000_000_500, kind: "image", attachments: files.map(\.fileURI))
        let listed = TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
        rig.model.reconcile(with: [listed])
        #expect(rig.model.entries.isEmpty, "the entry goes")
        #expect(rig.model.shownAttachments(for: listed) == local.attachments, "but the card still has the files to show, in order")
        #expect(rig.model.shownAttachments(for: try nexusPost("0035Q4D3H1SF2")).isEmpty, "another post has none")

        let nexusFile = try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(NexusFixtures.fileJSON()))
        let indexed = TimelinePost(post: listed.post, author: nil, attachments: [nexusFile])
        #expect(rig.model.shownAttachments(for: indexed) == local.attachments, "once Nexus has its files too, the local ones still win")

        rig.clock.advance(LocalPostsModel.lifetime)
        #expect(rig.model.shownAttachments(for: listed).isEmpty, "time is up: Nexus has had its chance")
        #expect(rig.model.shownAttachments(for: indexed) == [nexusFile], "and its files are the ones shown")
    }

    @Test func aPostNexusListsWithSomeOfItsFilesShowsAllItsLocalOnes() async throws {
        let rig = Rig()
        let files = try Uploads().make(["0035Q4D3H1SG1", "0035Q4D3H1SG2", "0035Q4D3H1SG3", "0035Q4D3H1SG4"])
        let local = await rig.model.record(photoPost("0035Q4D3H1SF1", files: files), writtenTags: [], author: nil, attachments: files)

        // Nexus lists the post with the records of 2 of its 4 files.
        let object = NexusFixtures.postJSON(id: "0035Q4D3H1SF1", author: viewer, content: "Look", indexedAt: 1_800_000_000_500, kind: "image", attachments: files.map(\.fileURI))
        let indexed = try zip(files.prefix(2), ["0035Q4D3H1SG1", "0035Q4D3H1SG2"]).map { file, id in
            try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(NexusFixtures.fileJSON(uri: file.fileURI, owner: viewer, id: id)))
        }
        let listed = TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: indexed)
        rig.model.reconcile(with: [listed])
        #expect(rig.model.shownAttachments(for: listed) == local.attachments, "all 4, in order, as on the web")
    }

    @Test func recordingAgainDeletesExpiredFiles() async throws {
        let rig = Rig()
        let uploads = Uploads()
        let old = try uploads.make(["0035Q4D3H1SG1"])
        await rig.model.record(photoPost("0035Q4D3H1SF1", files: old), writtenTags: [], author: nil, attachments: old)
        rig.clock.advance(LocalPostsModel.lifetime + 1)

        let new = try Uploads().make(["0035Q4D3H1SG2"])
        await rig.model.record(photoPost("0035Q4D3H1SF2", files: new), writtenTags: [], author: nil, attachments: new)
        #expect(!uploads.exists(old[0]))
        #expect(rig.model.localFiles.keys.sorted() == [new[0].fileURI])
    }

    @Test func aTextPostHasNoAttachments() async {
        let rig = Rig()
        let local = await rig.model.record(prepared("0035Q4D3H1SF1"), writtenTags: [], author: nil)
        #expect(local.details.attachments == nil && local.attachments.isEmpty)
        #expect(rig.model.localFiles.isEmpty)
    }
}
