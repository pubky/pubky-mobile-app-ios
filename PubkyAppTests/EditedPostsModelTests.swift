import Foundation
import os
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author
private let postID = "0035Q4D3H1SF0"

/// A clock the test moves by hand.
private final class TestClock: Sendable {
    private let time = OSAllocatedUnfairLock(initialState: Date(timeIntervalSince1970: 1_800_000_000))
    var now: Date { time.withLock { $0 } }
    func advance(_ seconds: TimeInterval) { time.withLock { $0 = $0.addingTimeInterval(seconds) } }
}

/// The edit moment, in the epoch milliseconds Nexus reports `indexed_at` in.
private let editedAt: Int64 = 1_800_000_000_000

/// A post as a loaded Nexus list returns it.
private func nexusPost(_ id: String = postID, author: String = viewer, content: String, indexedAt: Int64, reposted: String? = nil, original: EmbeddedPost? = nil, lock: String? = nil) throws -> TimelinePost {
    var object = NexusFixtures.postJSON(id: id, author: author, content: content, indexedAt: indexedAt, reposted: reposted)
    if let lock, var details = object["details"] as? [String: Any] {
        details["lock"] = lock
        object["details"] = details
    }
    return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [], original: original)
}

private func edit(_ id: String = postID, content: String, kind: PostKind = .short) -> PreparedPost {
    PreparedPost(
        id: id,
        path: "/pub/pubky.app/posts/\(id)",
        url: "pubky://\(viewer)/pub/pubky.app/posts/\(id)",
        json: "{}",
        content: content,
        kind: kind,
        parentURI: nil,
        parentCompositeID: nil,
        tagLabels: [],
        authorPubky: viewer
    )
}

@MainActor
private struct Rig {
    let model: EditedPostsModel
    let repository: NexusRepository
    let clock = TestClock()

    init() {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let clock = self.clock
        self.repository = repository
        model = EditedPostsModel(viewer: viewer, repository: repository, now: { clock.now })
    }
}

@MainActor
struct EditedPostsModelTests {
    @Test func anAcceptedEditShowsInsteadOfNexussCopy() async throws {
        let rig = Rig()
        let copy = try nexusPost(content: "old text", indexedAt: editedAt - 60_000, lock: "pubky://\(other)/pub/locks/abc")
        #expect(rig.model.shown(copy) == copy, "nothing recorded yet")

        let returned = await rig.model.record(edit(content: "new text"), editing: copy)
        let shown = rig.model.shown(copy)
        #expect(shown.details.content == "new text")
        #expect(returned == shown, "record answers with the original as it shows now")
        #expect(shown.details.lock == copy.details.lock, "the rest of the post, the lock link included, is the copy's")
        #expect(shown.details.id == copy.details.id && shown.details.indexedAt == copy.details.indexedAt && shown.post.counts == copy.post.counts)
        #expect(shown.id == copy.id)
    }

    @Test func nexusReindexingThePostEndsTheOverlay() async throws {
        let rig = Rig()
        let copy = try nexusPost(content: "old text", indexedAt: editedAt - 60_000)
        await rig.model.record(edit(content: "new text"), editing: copy)

        let reindexed = try nexusPost(content: "new text, as Nexus has it", indexedAt: editedAt + 1)
        #expect(rig.model.shown(reindexed) == reindexed, "a copy indexed after the edit is Nexus's answer")
        let another = try nexusPost(content: "edited again elsewhere", indexedAt: editedAt + 90_000)
        #expect(rig.model.shown(another) == another, "also when it is another client's later edit")
        #expect(rig.model.shown(try nexusPost(content: "old text", indexedAt: editedAt)).details.content == "new text", "a copy indexed at the edit moment is still the old one")
    }

    @Test func aFreshPostsFirstIndexingDoesNotUndoTheEdit() async throws {
        let rig = Rig()
        // The viewer published at 1_799_999_500 s; the card shows the local copy, indexed then. The edit is accepted later.
        let local = try nexusPost(content: "text as published", indexedAt: editedAt - 500_000)
        await rig.model.record(edit(content: "edited text"), editing: local)

        // Nexus's first copy of the post: the old text, indexed after the publish but before the edit.
        let firstIndexing = try nexusPost(content: "text as published", indexedAt: editedAt - 200_000)
        #expect(rig.model.shown(firstIndexing).details.content == "edited text", "compared with the edit time, not with the copy the composer opened on")
    }

    @Test func aSecondEditIsNotUndoneByTheFirst() async throws {
        let rig = Rig()
        let copy = try nexusPost(content: "old text", indexedAt: editedAt - 60_000)
        await rig.model.record(edit(content: "first edit"), editing: copy)

        // Nexus indexes edit 1 between the edits; the viewer edits again from that copy.
        rig.clock.advance(30)
        let afterFirst = try nexusPost(content: "first edit", indexedAt: editedAt + 20_000)
        rig.clock.advance(30)
        await rig.model.record(edit(content: "second edit"), editing: afterFirst)

        #expect(rig.model.shown(afterFirst).details.content == "second edit", "Nexus's copy of edit 1 is older than edit 2")
        #expect(rig.model.shown(copy).details.content == "second edit", "so is the copy before both")
        #expect(rig.model.entries.count == 1, "one entry per post")
    }

    @Test func aTombstoneWinsOverTheEdit() async throws {
        let rig = Rig()
        let copy = try nexusPost(content: "old text", indexedAt: editedAt - 60_000)
        await rig.model.record(edit(content: "new text"), editing: copy)

        for indexedAt in [editedAt - 30_000, editedAt] {
            let deleted = try nexusPost(content: PostTombstone.content, indexedAt: indexedAt)
            let shown = rig.model.shown(deleted)
            #expect(shown.details.content == PostTombstone.content, "a deleted post stays deleted, indexed at \(indexedAt)")
            #expect(shown.isTombstone)
        }

        // The same as the original of a repost.
        let reposted = "pubky://\(viewer)/pub/pubky.app/posts/\(postID)"
        let deletedOriginal = EmbeddedPost(try nexusPost(content: PostTombstone.content, indexedAt: editedAt - 30_000))
        let repost = try nexusPost("0035Q4D3H1SF9", author: other, content: "", indexedAt: editedAt - 10_000, reposted: reposted, original: deletedOriginal)
        let shownRepost = rig.model.shown(repost)
        #expect(shownRepost.original?.isTombstone == true)
        #expect(shownRepost == repost)
    }

    @Test func theOverlayEndsAfterFifteenMinutes() async throws {
        let rig = Rig()
        let copy = try nexusPost(content: "old text", indexedAt: editedAt - 60_000)
        await rig.model.record(edit(content: "new text"), editing: copy)

        rig.clock.advance(EditedPostsModel.lifetime - 1)
        #expect(rig.model.shown(copy).details.content == "new text")
        rig.clock.advance(1)
        #expect(rig.model.shown(copy) == copy, "Nexus has had its chance")
    }

    @Test func aRepostShowsItsEditedOriginal() async throws {
        let rig = Rig()
        let original = try nexusPost(content: "old text", indexedAt: editedAt - 60_000)
        await rig.model.record(edit(content: "new text"), editing: original)

        let uri = "pubky://\(viewer)/pub/pubky.app/posts/\(postID)"
        let repost = try nexusPost("0035Q4D3H1SF9", author: other, content: "my quote", indexedAt: editedAt - 10_000, reposted: uri, original: EmbeddedPost(original))
        let shown = rig.model.shown(repost)
        #expect(shown.original?.post.details.content == "new text", "the embedded original shows the edit")
        #expect(shown.details.content == "my quote", "the repost's own text is its own")
        #expect(shown.original?.post.details.id == original.details.id)

        let reindexed = EmbeddedPost(try nexusPost(content: "indexed after", indexedAt: editedAt + 5))
        let reindexedRepost = try nexusPost("0035Q4D3H1SF9", author: other, content: "my quote", indexedAt: editedAt - 10_000, reposted: uri, original: reindexed)
        #expect(rig.model.shown(reindexedRepost) == reindexedRepost, "an original Nexus indexed after the edit is left alone")
    }

    @Test func otherPostsAreReturnedAsTheyAre() async throws {
        let rig = Rig()
        let copy = try nexusPost(content: "old text", indexedAt: editedAt - 60_000)
        await rig.model.record(edit(content: "new text"), editing: copy)

        let someoneElses = try nexusPost(author: other, content: "theirs", indexedAt: editedAt - 60_000)
        #expect(rig.model.shown(someoneElses) == someoneElses, "the same id under another author")
        let anotherPost = try nexusPost("0035Q4D3H1SF7", content: "mine, unedited", indexedAt: editedAt - 60_000)
        #expect(rig.model.shown(anotherPost) == anotherPost)
    }

    @Test func recordingDropsTheCachedCopies() async throws {
        let rig = Rig()
        let copy = try nexusPost(content: "old text", indexedAt: editedAt - 60_000)
        let postKey = NexusRepository.Key.post("\(viewer):\(postID)", viewer: viewer)
        let listingKey = try #require(LocalPostsModel.listingKeys(viewer: viewer, kind: "short", parentCompositeID: nil, tagLabels: [], sorts: [.recent]).first { $0.contains("timeline") })
        let unrelated = NexusRepository.Key.post("\(viewer):0035Q4D3H1SF7", viewer: viewer)
        for key in [postKey, listingKey, unrelated] { await rig.repository.cache.write(TimelinePage(posts: [copy]), key: key) }

        await rig.model.record(edit(content: "new text"), editing: copy)
        #expect(await rig.repository.cache.read(TimelinePage.self, key: postKey) == nil, "the post's own cached copy")
        #expect(await rig.repository.cache.read(TimelinePage.self, key: listingKey) == nil, "and a timeline that lists it")
        #expect(await rig.repository.cache.read(TimelinePage.self, key: unrelated) != nil, "another post's stays")
    }
}
