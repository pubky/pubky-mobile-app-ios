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

private func signedIn() -> InMemorySessionStore {
    InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
}

private func own(_ id: String, content: String = "Mine", replies: Int = 0, reposts: Int = 0, tags: [(String, Int)] = [], replied: String? = nil) -> TimelinePost {
    fixturePost(id, author: viewer, content: content, replies: replies, reposts: reposts, tags: tags, replied: replied.map { postURI($0.split(separator: ":")[1].description, author: $0.split(separator: ":")[0].description) })
}

@MainActor
private struct Rig {
    let sdk: FakePubkySDKClient
    let repository: NexusRepository
    let localPosts: LocalPostsModel
    let tags: TagModel
    let model: DeletedPostsModel
    let clock = TestClock()

    init() {
        let sdk = FakePubkySDKClient()
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let clock = self.clock
        let localPosts = LocalPostsModel(viewer: viewer, repository: repository, now: { clock.now })
        self.sdk = sdk
        self.repository = repository
        self.localPosts = localPosts
        let service = SocialWriteService(sdk: sdk, store: signedIn(), pubky: viewer)
        let tags = TagModel(service: service, repository: repository)
        self.tags = tags
        model = DeletedPostsModel(service: service, repository: repository, localPosts: localPosts, tags: tags, now: { clock.now })
    }

    func seed(_ key: String) async { await repository.cache.write(TimelinePage(posts: []), key: key) }
    func isCached(_ key: String) async -> Bool { await repository.cache.read(TimelinePage.self, key: key) != nil }
}

struct DeletePostWriteTests {
    @Test func deletingSendsADELETEToTheViewersPostURL() async throws {
        let sdk = FakePubkySDKClient()
        try await SocialWriteService(sdk: sdk, store: signedIn(), pubky: viewer).deletePost(id: "0035Q4D3H1SF2")
        let call = try #require(sdk.writeCalls.last)
        #expect(call.method == "DELETE")
        #expect(call.url == "pubky://\(viewer)/pub/pubky.app/posts/0035Q4D3H1SF2")
        #expect(sdk.writeCalls.count == 1, "one request: attachments and tags are left alone")
    }

    @Test func deletingV1PostDeletesLegacyThenVersionsOldestFirst() async throws {
        let sdk = FakePubkySDKClient()
        let id = "0035Q4D3H1SF2"
        let v1 = "pubky://\(viewer)/pub/social/v1/posts/\(id)/0035Q4D3H1SF2.json"
        let v2 = "pubky://\(viewer)/pub/social/v1/posts/\(id)/0035Q4D3H1SF4.json"
        sdk.setPublicFile("{}", at: v2)
        sdk.setPublicFile("{}", at: v1)

        try await SocialWriteService(sdk: sdk, store: signedIn(), pubky: viewer).deletePost(id: id)
        let deletes = sdk.writeCalls.filter { $0.method == "DELETE" }.map(\.url)
        #expect(deletes == [
            "pubky://\(viewer)/pub/pubky.app/posts/\(id)",
            v1,
            v2,
        ], "legacy copy first, then v1 versions oldest-first")
    }

    @Test func failuresAreClassified() async {
        let sdk = FakePubkySDKClient()
        await #expect(throws: SocialWriteError.notSignedIn) {
            try await SocialWriteService(sdk: sdk, store: InMemorySessionStore(), pubky: viewer).deletePost(id: "0035Q4D3H1SF2")
        }
        #expect(sdk.writeCalls.isEmpty, "no session, no request")

        sdk.setWriteFailure("Request failed: 403")
        await #expect(throws: SocialWriteError.homeserver("Request failed: 403")) {
            try await SocialWriteService(sdk: sdk, store: signedIn(), pubky: viewer).deletePost(id: "0035Q4D3H1SF2")
        }
    }
}

@MainActor
struct DeletedPostsModelTests {
    @Test func predictsLikeTheWebsIsPostLinked() {
        func outcome(replies: Int = 0, reposts: Int = 0, tags: Int = 0) -> DeletedPostsModel.Outcome {
            DeletedPostsModel.predictedOutcome(for: NexusPostCounts(tags: tags, uniqueTags: tags, replies: replies, reposts: reposts))
        }
        #expect(outcome() == .removed, "nothing points at it: Nexus drops it")
        #expect(outcome(replies: 1) == .tombstone)
        #expect(outcome(reposts: 1) == .tombstone)
        #expect(outcome(tags: 1) == .tombstone)
    }

    @Test func deletingAnUnlinkedPostHidesItAndSendsTheDelete() async throws {
        let rig = Rig()
        let post = own("0035Q4D3H1SF2")
        #expect(rig.model.canDelete(post))
        #expect(rig.model.visible([post]) == [post])

        await rig.model.delete(post)

        let call = try #require(rig.sdk.writeCalls.last)
        #expect(call.method == "DELETE" && call.url == "pubky://\(viewer)/pub/pubky.app/posts/0035Q4D3H1SF2")
        #expect(rig.model.entries[post.id]?.outcome == .removed)
        #expect(rig.model.hides(post))
        #expect(rig.model.isDeleted(post))
        #expect(rig.model.visible([post, own("0035Q4D3H1SF4")]).map(\.id) == ["\(viewer):0035Q4D3H1SF4"], "gone from lists, the rest keeps its order")
        #expect(rig.model.confirmedCount == 1)
        #expect(rig.model.lastError == nil)
        #expect(!rig.model.isPending(post.id))
        #expect(!rig.model.canDelete(post), "it cannot be deleted twice")
    }

    @Test func aLinkedPostTurnsIntoATombstoneInsteadOfDisappearing() async {
        let rig = Rig()
        for post in [own("0035Q4D3H1SF2", replies: 2), own("0035Q4D3H1SF4", reposts: 1), own("0035Q4D3H1SF6", tags: [("keeper", 1)])] {
            await rig.model.delete(post)
            #expect(rig.model.entries[post.id]?.outcome == .tombstone)
            #expect(!rig.model.hides(post), "a tombstone stays in the list, as Nexus keeps it")
            #expect(rig.model.isDeleted(post), "and its card shows the placeholder")
            #expect(rig.model.visible([post]) == [post])
        }
        #expect(rig.sdk.writeCalls.count == 3, "the DELETE is sent either way: Nexus decides")
    }

    /// A reply, a repost or a tag the viewer wrote, which Nexus has not counted yet: the web's local counts include it
    /// (`isPostLinked`), so it keeps the post as a tombstone.
    enum Connection: Sendable, CaseIterable {
        case reply, repost, tag
    }

    @Test(arguments: Connection.allCases)
    func aConnectionNexusHasNotIndexedYetMakesATombstone(connection: Connection) async {
        let rig = Rig()
        let post = own("0035Q4D3H1SF2")
        switch connection {
        case .reply:
            await rig.localPosts.record(prepared("0035Q4D3H1SF4", replyingTo: post.id), writtenTags: [], author: nil, parentReplyCount: 0)
        case .repost:
            var repost = prepared("0035Q4D3H1SF4")
            repost.repostedURI = SocialWriteService.postURI(author: viewer, id: "0035Q4D3H1SF2")
            await rig.localPosts.record(repost, writtenTags: [], author: nil, original: EmbeddedPost(post))
        case .tag:
            rig.tags.showWritten(["keeper"], on: SocialWriteService.postURI(author: viewer, id: "0035Q4D3H1SF2"))
        }

        await rig.model.delete(post)
        #expect(rig.model.entries[post.id]?.outcome == .tombstone, "\(connection)")
        #expect(!rig.model.hides(post), "it stays in the list, as the placeholder")
    }

    @Test func aReplyOfSomeoneElsesKeepsThePostEvenAfterTheViewerDeletedAReplyOfTheirOwn() async {
        let rig = Rig()
        let parentPost = own("0035Q4D3H1SF2")
        await rig.model.delete(own("0035Q4D3H1SF4", replied: parentPost.id))

        // Nexus has processed the delete; one reply is left, someone else's, and no local reply remains.
        let refreshed = own("0035Q4D3H1SF2", replies: 1)
        await rig.model.delete(refreshed)
        #expect(rig.model.entries[refreshed.id]?.outcome == .tombstone, "the count must not be read one low")
    }

    @Test func aReplyPublishedAfterOneWasDeletedKeepsThePost() async {
        let rig = Rig()
        let parentPost = own("0035Q4D3H1SF2")
        await rig.model.delete(own("0035Q4D3H1SF4", replied: parentPost.id))

        // Nexus has processed the delete (no replies left); the viewer replies again before the entry expires.
        await rig.localPosts.record(prepared("0035Q4D3H1SF6", replyingTo: parentPost.id), writtenTags: [], author: nil, parentReplyCount: 0)
        await rig.model.delete(own("0035Q4D3H1SF2"))
        #expect(rig.model.entries[parentPost.id]?.outcome == .tombstone)
    }

    @Test func theOverlayIsInPlaceWhileTheWriteIsInFlightAndRollsBackOnFailure() async throws {
        let rig = Rig()
        let post = own("0035Q4D3H1SF2")
        rig.sdk.holdWrites()
        rig.sdk.setWriteFailure("Request failed: 503")

        let task = Task { await rig.model.delete(post) }
        #expect(await rig.sdk.waitForHeldWrites(1))
        #expect(rig.model.hides(post), "hidden at once, before the homeserver answered")
        #expect(rig.model.isPending(post.id))
        #expect(rig.model.confirmedCount == 0)

        rig.sdk.releaseWrites()
        _ = await task.value
        #expect(!rig.model.hides(post) && !rig.model.isDeleted(post), "restored")
        #expect(rig.model.entries.isEmpty)
        #expect(rig.model.lastError == .homeserver("Request failed: 503"))
        #expect(rig.model.confirmedCount == 0, "no success haptic for a delete that did not happen")
        #expect(!rig.model.isPending(post.id))
        #expect(rig.model.canDelete(post), "and it can be tried again")

        rig.model.dismissError()
        #expect(rig.model.lastError == nil)
    }

    @Test func aRetryAfterAFailureWorks() async {
        let rig = Rig()
        let post = own("0035Q4D3H1SF2")
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.delete(post)
        #expect(rig.model.lastError != nil)

        rig.sdk.setWriteFailure(nil)
        await rig.model.delete(post)
        #expect(rig.model.lastError == nil, "the notice is cleared by the next attempt")
        #expect(rig.model.hides(post))
        #expect(rig.model.confirmedCount == 1)
    }

    @Test func onlyTheViewersOwnPostsCanBeDeleted() async {
        let rig = Rig()
        let theirs = fixturePost("0035Q4D3H1SF2")
        let collection = fixturePost("0035Q0C0LLECT", author: viewer, content: NexusFixtures.collectionContent, kind: "collection")
        let tombstone = fixturePost("0035Q4D3H1SF4", author: viewer, content: PostTombstone.content)
        #expect(!rig.model.canDelete(theirs))
        #expect(rig.model.canDelete(collection) == FeatureFlags.collectionWrites, "the viewer's own collection, behind its flag")
        #expect(!rig.model.canDelete(tombstone))
        #expect(rig.model.canDelete(fixturePost("0035Q0ART1CLE", author: viewer, content: NexusFixtures.articleContent, kind: "long")), "an article is a post")

        for post in [theirs, tombstone] { await rig.model.delete(post) }
        #expect(rig.sdk.writeCalls.isEmpty, "nothing was sent")
        #expect(rig.model.entries.isEmpty)
    }

    @Test func aCollectionCanBeDeletedWithCollectionWrites() async throws {
        #expect(FeatureFlags.collectionWrites, "the flag is on, in Debug and Release alike")
        let rig = Rig()
        let collection = fixturePost("0035QC0100010", author: viewer, content: NexusFixtures.collectionContent, kind: "collection")
        let theirs = fixturePost("0035QC0100012", author: other, content: NexusFixtures.collectionContent, kind: "collection")
        #expect(rig.model.canDelete(collection))
        #expect(rig.model.canDelete(collection, collectionWrites: true))
        #expect(!rig.model.canDelete(collection, collectionWrites: false), "with the flag off a collection is not deletable")
        #expect(rig.model.canDelete(own("0035Q4D3H1SF2"), collectionWrites: false), "a post is, flag or not")
        #expect(!rig.model.canDelete(theirs), "somebody else's collection is not the viewer's to delete")

        let accepted = await rig.model.delete(collection)

        #expect(accepted)
        let call = try #require(rig.sdk.writeCalls.last)
        #expect(call.method == "DELETE" && call.url == "pubky://\(viewer)/pub/pubky.app/posts/0035QC0100010", "the same DELETE as a post")
        #expect(rig.model.hides(collection), "gone from lists at once: nothing points at it")
        #expect(rig.model.isDeleted(collection))
        #expect(!rig.model.canDelete(collection), "and it cannot be deleted twice")
        #expect(await rig.model.delete(theirs) == false)
        #expect(rig.sdk.writeCalls.count == 1)
    }

    @Test func aDeletedCollectionIsAnnouncedAsACollection() async {
        let rig = Rig()
        #expect(rig.model.lastConfirmedKind == nil)
        #expect(await rig.model.delete(own("0035Q4D3H1SF2")))
        #expect(rig.model.lastConfirmedKind == "short", "a post is announced as a post")

        let collection = fixturePost("0035QC0100010", author: viewer, content: NexusFixtures.collectionContent, kind: "collection")
        rig.sdk.setWriteFailure("Request failed: 503")
        #expect(await rig.model.delete(collection) == false, "a refused delete says so")
        #expect(rig.model.lastConfirmedKind == "short", "and announces nothing")
        #expect(rig.model.confirmedCount == 1)

        rig.sdk.setWriteFailure(nil)
        #expect(await rig.model.delete(collection))
        #expect(rig.model.lastConfirmedKind == "collection", "MainView says \"Your collection has been deleted\"")
        #expect(rig.model.confirmedCount == 2)
    }

    @Test func aDeletedCollectionShowsTheCollectionPlaceholder() {
        let rig = Rig()
        #expect(PostTombstone.collectionMessage == "This collection has been deleted by its author.")
        let collection = fixturePost("0035QC0100010", author: viewer, content: PostTombstone.content, kind: "collection")
        let post = fixturePost("0035Q4D3H1SF2", author: viewer, content: PostTombstone.content)
        #expect(rig.model.isDeleted(collection), "a collection Nexus keeps with [DELETED] is a tombstone")
        #expect(PostTombstone.message(for: collection) == PostTombstone.collectionMessage)
        #expect(PostTombstone.message(for: post) == PostTombstone.message, "a post keeps its own")
        #expect(PostTombstone.message == "This post has been deleted by its author.")
    }

    @Test func aTombstoneFromNexusIsDeletedWithoutAnEntry() {
        let rig = Rig()
        let tombstone = fixturePost("0035Q4D3H1SF2", content: PostTombstone.content)
        #expect(rig.model.isDeleted(tombstone))
        #expect(!rig.model.hides(tombstone), "it is shown, as a placeholder")
    }

    // MARK: Reply counts

    @Test func deletingAReplyTakesOneOffTheParentsCount() async {
        let rig = Rig()
        let reply = own("0035Q4D3H1SF2", replied: parent)
        #expect(rig.model.replyCount(3, ofPost: parent) == 3)

        await rig.model.delete(reply)
        #expect(rig.model.replyCount(3, ofPost: parent) == 2)
        #expect(rig.model.replyCount(3, ofPost: "\(other):0035Q4D3H1SF8") == 3, "another post's count is untouched")
        #expect(rig.model.replyCount(0, ofPost: parent) == 0, "never below zero")

        await rig.model.delete(own("0035Q4D3H1SF4", replied: parent))
        #expect(rig.model.replyCount(3, ofPost: parent) == 1, "one per deleted reply")
    }

    @Test func aReplyKeptAsATombstoneStaysInTheCount() async {
        let rig = Rig()
        await rig.model.delete(own("0035Q4D3H1SF2", replies: 1, replied: parent))
        #expect(rig.model.replyCount(3, ofPost: parent) == 3, "it is still in the thread")
    }

    @Test func aFailedDeleteLeavesTheCountAlone() async {
        let rig = Rig()
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.delete(own("0035Q4D3H1SF2", replied: parent))
        #expect(rig.model.replyCount(3, ofPost: parent) == 3)
    }

    // MARK: The viewer's own local copies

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

    @Test func aJustPublishedPostIsRemovedFromTheLocalOverlayAndComesBackOnFailure() async {
        let rig = Rig()
        let local = await rig.localPosts.record(prepared("0035Q4D3H1SF2"), writtenTags: [], author: nil)
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).map(\.id) == [local.id])

        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.delete(local)
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).map(\.id) == [local.id], "the refused delete put it back")
        #expect(rig.localPosts.post(local.id) == local)

        rig.sdk.setWriteFailure(nil)
        await rig.model.delete(local)
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).isEmpty, "gone from the feed")
        #expect(rig.localPosts.ownRootPosts(excluding: []).isEmpty, "and from the own profile")
        #expect(rig.localPosts.post(local.id) == nil, "and it no longer seeds a detail")
    }

    @Test func aLocalPostKeptAsATombstoneStaysInTheOverlay() async {
        let rig = Rig()
        let local = await rig.localPosts.record(prepared("0035Q4D3H1SF2"), writtenTags: ["keeper"], author: nil)
        #expect(local.post.counts.tags == 1)
        await rig.model.delete(local)
        #expect(rig.model.entries[local.id]?.outcome == .tombstone, "a tag on it links it")
        #expect(rig.localPosts.rootPosts(for: .default, excluding: []).map(\.id) == [local.id], "still listed, and its card shows the placeholder")
    }

    /// The reply count of a parent after the viewer published a reply and deleted it again, whether Nexus has
    /// not indexed the reply yet, has indexed it but not the delete, or has processed both.
    @Test(arguments: [
        (nexusReplies: 2, note: "reply not indexed yet"),
        (nexusReplies: 3, note: "reply indexed, delete not yet"),
        (nexusReplies: 2, note: "delete processed"),
    ])
    func aPublishedThenDeletedReplyLeavesTheParentsCountWhereItWas(nexusReplies: Int, note: String) async {
        let rig = Rig()
        let parentPost = fixturePost(parentID, replies: 2)
        _ = await rig.localPosts.record(prepared("0035Q4D3H1SF2", replyingTo: parent), writtenTags: [], author: nil, parentReplyCount: 2)
        let reply = rig.localPosts.replies(to: parent, excluding: [])[0]
        #expect(rig.localPosts.displayedReplyCount(for: parentPost) == 3, "the reply counts at once")

        await rig.model.delete(reply)
        #expect(rig.localPosts.replies(to: parent, excluding: []).isEmpty, "gone from the thread")

        let shown = rig.localPosts.displayedReplyCount(for: fixturePost(parentID, replies: nexusReplies))
        #expect(rig.model.replyCount(shown, ofPost: parent) == 2, "\(note)")
    }

    // MARK: Reconciling with Nexus

    @Test func aTombstoneFromNexusEndsTheEntry() async {
        let rig = Rig()
        let post = own("0035Q4D3H1SF2", replies: 1)
        await rig.model.delete(post)
        #expect(rig.model.entries.count == 1)

        rig.model.reconcile(with: [own("0035Q4D3H1SF2", replies: 1)])
        #expect(rig.model.entries.count == 1, "Nexus still returns the live post: the overlay keeps applying")

        rig.model.reconcile(with: [own("0035Q4D3H1SF2", content: PostTombstone.content, replies: 1)])
        #expect(rig.model.entries.isEmpty, "Nexus caught up")
        #expect(rig.model.isDeleted(own("0035Q4D3H1SF2", content: PostTombstone.content)), "and its own tombstone is shown")
    }

    @Test func nexusTombstoneFlagEndsTheEntry() async {
        let rig = Rig()
        await rig.model.delete(own("0035Q4D3H1SF2", replies: 1))
        #expect(rig.model.entries.count == 1)

        let flagged = fixturePost("0035Q4D3H1SF2", author: viewer, content: "", replies: 1, deleted: true)
        rig.model.reconcile(with: [flagged])
        #expect(rig.model.entries.isEmpty, "Nexus caught up, with the flag instead of [DELETED]")
        #expect(rig.model.isDeleted(flagged))
    }

    @Test func aWrongPredictionIsCorrectedWhenNexusReturnsATombstone() async {
        let rig = Rig()
        let post = own("0035Q4D3H1SF2")
        await rig.model.delete(post)
        #expect(rig.model.hides(post), "predicted a removal")

        rig.model.reconcile(with: [own("0035Q4D3H1SF2", content: PostTombstone.content)])
        #expect(rig.model.entries.isEmpty)
        #expect(!rig.model.hides(own("0035Q4D3H1SF2", content: PostTombstone.content)), "Nexus kept a tombstone after all: it is listed")
    }

    @Test func entriesExpireLikeThePublishOverlay() async {
        let rig = Rig()
        let post = own("0035Q4D3H1SF2")
        await rig.model.delete(post)
        rig.clock.advance(DeletedPostsModel.lifetime - 1)
        #expect(rig.model.hides(post))
        #expect(rig.model.replyCount(3, ofPost: parent) == 3)

        rig.clock.advance(1)
        #expect(!rig.model.hides(post), "checked when read: it stops applying on the next render")
        #expect(!rig.model.isDeleted(post))

        rig.model.reconcile(with: [])
        #expect(rig.model.entries.isEmpty, "and is dropped for good on the next reconcile")
    }

    @Test func expiredEntriesDoNotCountTowardTheParent() async {
        let rig = Rig()
        await rig.model.delete(own("0035Q4D3H1SF2", replied: parent))
        #expect(rig.model.replyCount(3, ofPost: parent) == 2)
        rig.clock.advance(DeletedPostsModel.lifetime)
        #expect(rig.model.replyCount(3, ofPost: parent) == 3)
    }

    // MARK: Caches

    @Test func aSuccessfulDeleteDropsTheCachesThatWouldStillShowThePost() async {
        let rig = Rig()
        typealias Key = NexusRepository.Key
        let post = own("0035Q4D3H1SF2", tags: [("keeper", 1)])
        let keys = [
            Key.post(post.id, viewer: viewer),
            Key.replies(post.id, viewer: viewer),
            Key.userView(viewer, viewer: viewer),
            Key.timeline(.default, viewer: viewer),
            Key.timeline(FeedFilter(reach: .all, sort: .recent, kind: .posts), viewer: viewer),
            Key.timeline(FeedFilter(reach: .all, sort: .recent, tags: ["keeper"]), viewer: viewer),
            Key.timeline(HotFilter.default.postsFilter, viewer: viewer),
            Key.timeline(FeedFilter(author: viewer), viewer: viewer),
        ]
        let untouched = [
            Key.timeline(FeedFilter(reach: .all, sort: .recent, kind: .videos), viewer: viewer),
            Key.post("\(other):0035Q4D3H1SF0", viewer: viewer),
        ]
        for key in keys + untouched { await rig.seed(key) }

        await rig.model.delete(post)
        for key in keys { #expect(await !rig.isCached(key), "\(key)") }
        for key in untouched { #expect(await rig.isCached(key), "\(key)") }
    }

    @Test func aDeletedReplyDropsItsParentsCaches() async {
        let rig = Rig()
        typealias Key = NexusRepository.Key
        let keys = [Key.post(parent, viewer: viewer), Key.replies(parent, viewer: viewer), Key.timeline(FeedFilter(author: viewer, authorReplies: true), viewer: viewer)]
        for key in keys { await rig.seed(key) }

        await rig.model.delete(own("0035Q4D3H1SF2", replied: parent))
        for key in keys { #expect(await !rig.isCached(key), "\(key)") }
    }

    @Test func aFailedDeleteKeepsTheCaches() async {
        let rig = Rig()
        let key = NexusRepository.Key.timeline(.default, viewer: viewer)
        await rig.seed(key)
        rig.sdk.setWriteFailure("Request failed: 503")
        await rig.model.delete(own("0035Q4D3H1SF2"))
        #expect(await rig.isCached(key), "nothing changed on the homeserver")
    }
}
