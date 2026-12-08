import Foundation
import os
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author

/// A clock the test moves by hand.
private final class TestClock: Sendable {
    private let time = OSAllocatedUnfairLock(initialState: Date(timeIntervalSince1970: 1_800_000_000))
    var now: Date { time.withLock { $0 } }
    func advance(_ seconds: TimeInterval) { time.withLock { $0 = $0.addingTimeInterval(seconds) } }
}

/// A post as a loaded Nexus list would return it: `saved` is the snapshot's `bookmark` (Bookmarks' lists carry it,
/// Home's `bookmark: nil` snapshot of the same post does not).
private func post(_ id: String, kind: String = "short", saved: Bool = false, author: String = other) -> TimelinePost {
    var object = NexusFixtures.postJSON(id: id, author: author, content: "Hello", indexedAt: 1_800_000_000_500, kind: kind)
    if saved { object["bookmark"] = ["id": "2GN0JCHX9NYXPECQDS8KSMSE7M", "indexed_at": 1_800_000_000_000] }
    return TimelinePost(post: try! JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

/// The viewer's profile as Nexus counts it, with `bookmarks` bookmarks.
private func viewerProfile(bookmarks: Int) -> NexusUser {
    var object = NexusFixtures.userJSON(id: viewer, name: "Satoshi")
    var counts = object["counts"] as? [String: Any] ?? [:]
    counts["bookmarks"] = bookmarks
    object["counts"] = counts
    return try! JSONDecoder().decode(NexusUser.self, from: NexusFixtures.data(object))
}

private let allBookmarks = BookmarkModel.bookmarksFilter(kind: .all)
private let followedCollections = BookmarkModel.bookmarksFilter(kind: .collections)

@MainActor
private struct Rig {
    let sdk: FakePubkySDKClient
    let repository: NexusRepository
    let clock: TestClock
    let model: BookmarkModel

    init() {
        let sdk = FakePubkySDKClient()
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let clock = TestClock()
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        self.sdk = sdk
        self.repository = repository
        self.clock = clock
        model = BookmarkModel(service: SocialWriteService(sdk: sdk, store: store, pubky: viewer), repository: repository, now: { clock.now })
    }

    /// The viewer's profile in the cache, with the count a hold would start from.
    func cacheViewer(bookmarks: Int) async {
        await repository.cache.write(viewerProfile(bookmarks: bookmarks), key: NexusRepository.Key.userView(viewer, viewer: viewer))
    }

    func isCached<Value: Codable & Sendable>(_ type: Value.Type, _ key: String) async -> Bool {
        await repository.cache.read(type, key: key) != nil
    }

    func shownCount(reported: Int) -> Int { model.displayedBookmarkCount(reported: reported) }
}

@MainActor
struct BookmarkModelTests {
    // MARK: Writes

    @Test func bookmarkingPutsTheSpecsObjectAtItsURL() async throws {
        let rig = Rig()
        let saved = post("0035Q4D3H1SF0")
        let outcome = await rig.model.toggle(saved)

        #expect(outcome == .added("Post saved to bookmarks"))
        let call = try #require(rig.sdk.writeCalls.last)
        let uri = "pubky://\(other)/pub/social/v1/posts/0035Q4D3H1SF0"
        let expected = try v1CreateBookmark(author: viewer, target: uri)
        #expect(call.method == "PUT")
        #expect(call.url == expected.url)
        #expect(call.url.hasPrefix("pubky://\(viewer)/priv/social/v1/bookmarks/"))
        let json = try JSONSerialization.jsonObject(with: Data(call.content.utf8)) as? [String: Any]
        #expect(json != nil)
        #expect(rig.sdk.writeCalls.count == 1)
    }

    @Test func unbookmarkingDeletesTheSameURL() async throws {
        let rig = Rig()
        let saved = post("0035Q4D3H1SF0")
        _ = await rig.model.toggle(saved)
        let put = try #require(rig.sdk.writeCalls.last)

        let outcome = await rig.model.toggle(saved)
        #expect(outcome == .removed("Post removed from bookmarks"))
        let delete = try #require(rig.sdk.writeCalls.last)
        #expect(delete.method == "DELETE")
        #expect(delete.url == put.url, "the id hashes the post's URI, so specs rebuilds the URL to delete")

        let listed = post("0035Q4D3H1SF1", saved: true)
        _ = await rig.model.toggle(listed)
        #expect(rig.sdk.writeCalls.last?.method == "DELETE", "a post Nexus lists as bookmarked is removed, not saved again")
    }

    @Test func theNewStateShowsBeforeTheWriteFinishes() async {
        let rig = Rig()
        let saved = post("0035Q4D3H1SF0")
        rig.sdk.holdWrites()

        let task = Task { await rig.model.toggle(saved) }
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.isBookmarked(saved), "saved at once, before the homeserver answered")
        #expect(rig.model.isPending(saved))

        rig.sdk.releaseWrites()
        let outcome = await task.value
        #expect(outcome == .added("Post saved to bookmarks"))
        #expect(rig.model.isBookmarked(saved))
        #expect(!rig.model.isPending(saved))
    }

    @Test func aRefusedWriteIsUndoneWithTheWebMessage() async {
        let rig = Rig()
        rig.sdk.setWriteFailure("Request failed: 500")

        let saved = post("0035Q4D3H1SF0")
        #expect(await rig.model.toggle(saved) == .failed("Could not add bookmark"))
        #expect(!rig.model.isBookmarked(saved), "back to how it was")
        #expect(rig.model.entries.isEmpty)
        #expect(!rig.model.isPending(saved))
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).isEmpty, "a refused save is not listed")

        let listed = post("0035Q4D3H1SF1", saved: true)
        #expect(await rig.model.toggle(listed) == .failed("Could not remove bookmark"))
        #expect(rig.model.isBookmarked(listed), "the remove twin: still saved")
        #expect(rig.model.entries.isEmpty)
        #expect(!rig.model.hides(listed, in: allBookmarks))

        rig.sdk.setWriteFailure(nil)
        #expect(await rig.model.toggle(saved) == .added("Post saved to bookmarks"), "and it can be tried again")
    }

    @Test func aSecondToggleWhilePendingIsIgnored() async {
        let rig = Rig()
        let saved = post("0035Q4D3H1SF0")
        rig.sdk.holdWrites()

        let first = Task { await rig.model.toggle(saved) }
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(await rig.model.toggle(saved) == .ignored)
        #expect(rig.model.isBookmarked(saved), "the ignored toggle changed nothing")

        rig.sdk.releaseWrites()
        _ = await first.value
        #expect(rig.sdk.writeCalls.count == 1, "one request for the two taps")
        #expect(rig.model.isBookmarked(saved))
    }

    @Test func aStaleCardKeepsTheViewersChoice() async {
        let rig = Rig()
        let fromBookmarks = post("0035Q4D3H1SF0", saved: true)
        let fromHome = post("0035Q4D3H1SF0", saved: false)
        #expect(rig.model.isBookmarked(fromBookmarks) && !rig.model.isBookmarked(fromHome), "the two snapshots disagree")

        _ = await rig.model.toggle(fromHome)
        #expect(rig.sdk.writeCalls.last?.method == "PUT")
        #expect(rig.model.isBookmarked(fromBookmarks) && rig.model.isBookmarked(fromHome), "after the toggle both read saved")

        _ = await rig.model.toggle(fromHome)
        #expect(rig.sdk.writeCalls.last?.method == "DELETE", "Home's snapshot has no bookmark, but the viewer's choice is saved: it removes")
        #expect(!rig.model.isBookmarked(fromBookmarks) && !rig.model.isBookmarked(fromHome), "Bookmarks' snapshot still carries a bookmark; no list clears the choice")

        _ = await rig.model.toggle(fromBookmarks)
        #expect(rig.sdk.writeCalls.last?.method == "PUT", "the viewer's choice is unsaved, so Bookmarks' snapshot saves it again")
        #expect(rig.sdk.writeCalls.count == 3)
    }

    // MARK: Lists

    @Test func bookmarksHidesARemovedPostUnlessASheetHoldsIt() async {
        let rig = Rig()
        let listed = post("0035Q4D3H1SF0", saved: true)
        let kept = post("0035Q4D3H1SF1", saved: true)
        #expect(rig.model.visible([listed, kept], in: allBookmarks) == [listed, kept])

        rig.model.retain(listed.id)
        _ = await rig.model.toggle(listed)
        #expect(!rig.model.hides(listed, in: allBookmarks), "the card does not move while its sheet is open")
        #expect(rig.model.visible([listed, kept], in: allBookmarks) == [listed, kept])

        rig.model.release(listed.id)
        #expect(rig.model.hides(listed, in: allBookmarks), "it leaves when the sheet closes")
        #expect(rig.model.visible([listed, kept], in: allBookmarks) == [kept])
        #expect(!rig.model.hides(listed, in: FeedFilter.default), "only a bookmarks list drops it")
        #expect(rig.model.visible([listed], in: FeedFilter.default) == [listed])

        let neverToggled = post("0035Q4D3H1SF2", saved: false)
        #expect(!rig.model.hides(neverToggled, in: allBookmarks), "a row the viewer never toggled is Nexus's to list, whatever its snapshot says")
        #expect(rig.model.visible([neverToggled], in: allBookmarks) == [neverToggled])
    }

    @Test func aPostJustSavedStaysOnTopWhileASheetHoldsIt() async {
        let rig = Rig()
        let first = post("0035Q4D3H1SF0")
        let second = post("0035Q4D3H1SF1")
        _ = await rig.model.toggle(first)
        rig.clock.advance(1)
        rig.model.retain(second.id)
        _ = await rig.model.toggle(second)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).map(\.id) == [second.id, first.id])

        _ = await rig.model.toggle(second)
        #expect(!rig.model.isBookmarked(second))
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).map(\.id) == [second.id, first.id], "unsaved in its own sheet: the row stays in its place")

        rig.clock.advance(BookmarkModel.lifetime + 60)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).map(\.id) == [second.id], "a sheet holds its post whatever its age; the other one's time is up")

        rig.model.release(second.id)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).isEmpty, "gone once the sheet closes")
    }

    @Test func bookmarksPutsAPostJustSavedOnTopUntilNexusListsIt() async {
        let rig = Rig()
        let older = post("0035Q4D3H1SF0")
        let newer = post("0035Q4D3H1SF1")
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).isEmpty)

        _ = await rig.model.toggle(older)
        rig.clock.advance(5)
        _ = await rig.model.toggle(newer)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).map(\.id) == [newer.id, older.id], "newest save first")
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: [older]).map(\.id) == [newer.id], "Nexus lists the older one: the loaded copy takes over")
        #expect(rig.model.addedOnTop(for: followedCollections, excluding: []).isEmpty, "a post is not a followed collection")
        #expect(rig.model.addedOnTop(for: FeedFilter.default, excluding: []).isEmpty, "only bookmarks lists get it")

        _ = await rig.model.toggle(newer)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).map(\.id) == [older.id], "unsaved and no sheet holds it: off the top")
    }

    @Test func bookmarksLeavesCollectionsToFollowedCollections() async {
        let rig = Rig()
        let collection = post("0035Q0C0LLECT", kind: "collection", saved: true)
        let regular = post("0035Q4D3H1SF0", saved: true)
        #expect(rig.model.hides(collection, in: allBookmarks), "a bookmarked collection is not in the Bookmarks feed")
        #expect(!rig.model.hides(collection, in: followedCollections))
        #expect(rig.model.visible([collection, regular], in: allBookmarks) == [regular])
        #expect(rig.model.visible([collection], in: followedCollections) == [collection])

        let followed = post("0035Q0C0LLEC2", kind: "collection")
        _ = await rig.model.toggle(followed, copy: .collection)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).isEmpty)
        #expect(rig.model.addedOnTop(for: followedCollections, excluding: []).map(\.id) == [followed.id])

        _ = await rig.model.toggle(collection, copy: .collection)
        #expect(rig.model.hides(collection, in: followedCollections), "unfollowed: it leaves Followed Collections")
    }

    @Test func aPostJustSavedLeavesTheTopOnceListedOrAfterFifteenMinutes() async {
        let rig = Rig()
        let saved = post("0035Q4D3H1SF0")
        _ = await rig.model.toggle(saved)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).count == 1)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: [saved]).isEmpty, "listed by Nexus")

        rig.clock.advance(BookmarkModel.lifetime - 1)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).count == 1)
        rig.clock.advance(1)
        #expect(rig.model.addedOnTop(for: allBookmarks, excluding: []).isEmpty, "Nexus has had its time")
        #expect(rig.model.isBookmarked(saved), "the choice itself stays for the session")
        #expect(rig.model.isBookmarked(post("0035Q4D3H1SF0")), "also for a snapshot that never heard of it")
    }

    // MARK: Count

    @Test func theBookmarkCountHoldsTheViewersTogglesForTheLifetime() async {
        let rig = Rig()
        await rig.cacheViewer(bookmarks: 10)
        #expect(rig.shownCount(reported: 10) == 10, "no toggle yet: Nexus's")

        let saved = post("0035Q4D3H1SF0")
        _ = await rig.model.toggle(saved)
        #expect(rig.shownCount(reported: 10) == 11)
        #expect(rig.shownCount(reported: 99) == 11, "whatever Nexus reports meanwhile, even once a list shows the post saved")

        rig.clock.advance(BookmarkModel.lifetime - 1)
        #expect(rig.shownCount(reported: 11) == 11)
        rig.clock.advance(1)
        #expect(rig.shownCount(reported: 12) == 12, "past the lifetime Nexus's count shows")
    }

    @Test func aRefusedToggleTakesItsCountBack() async {
        let rig = Rig()
        await rig.cacheViewer(bookmarks: 10)
        rig.sdk.setWriteFailure("Request failed: 500")
        _ = await rig.model.toggle(post("0035Q4D3H1SF0"))
        #expect(rig.shownCount(reported: 99) == 10, "the 1 is back off the hold")

        rig.sdk.setWriteFailure(nil)
        _ = await rig.model.toggle(post("0035Q4D3H1SF0"))
        #expect(rig.shownCount(reported: 99) == 11)
        _ = await rig.model.toggle(post("0035Q4D3H1SF1", saved: true))
        #expect(rig.shownCount(reported: 99) == 10, "a removal counts −1")
    }

    @Test func aCollectionMovesNothing() async {
        let rig = Rig()
        await rig.cacheViewer(bookmarks: 10)
        _ = await rig.model.toggle(post("0035Q0C0LLECT", kind: "collection"), copy: .collection)
        #expect(rig.model.countHold == nil, "following a collection is not a bookmark")
        #expect(rig.shownCount(reported: 10) == 10)
    }

    @Test func aToggleAfterNexusCaughtUpOrTheHoldEndedStillCounts() async {
        let rig = Rig()
        await rig.cacheViewer(bookmarks: 10)
        let a = post("0035Q4D3H1SF0")
        let b = post("0035Q4D3H1SF1")
        let c = post("0035Q4D3H1SF2")

        _ = await rig.model.toggle(a)
        #expect(rig.shownCount(reported: 11) == 11, "Nexus already counted a")
        _ = await rig.model.toggle(b)
        #expect(rig.shownCount(reported: 11) == 12, "b still counts: Nexus's 11 does not end the hold")
        _ = await rig.model.toggle(a)
        #expect(rig.shownCount(reported: 12) == 11, "a removed")
        _ = await rig.model.toggle(a)
        #expect(rig.shownCount(reported: 12) == 12, "a saved again")

        rig.clock.advance(BookmarkModel.lifetime)
        #expect(rig.shownCount(reported: 12) == 12, "the hold ended")
        await rig.cacheViewer(bookmarks: 12)
        _ = await rig.model.toggle(c)
        #expect(rig.shownCount(reported: 12) == 13, "a new hold from the count cached then")
    }

    @Test func twoTogglesStartedTogetherBothCount() async {
        let rig = Rig()
        await rig.cacheViewer(bookmarks: 10)
        rig.sdk.holdWrites()

        let first = Task { await rig.model.toggle(post("0035Q4D3H1SF0")) }
        let second = Task { await rig.model.toggle(post("0035Q4D3H1SF1")) }
        await rig.sdk.waitUntilWritesHeld(2)
        #expect(rig.shownCount(reported: 10) == 12, "the second adds to the hold the first started")

        rig.sdk.releaseWrites()
        _ = await first.value
        _ = await second.value
        #expect(rig.shownCount(reported: 10) == 12)
    }

    @Test func withNoCachedCountNothingIsShownFromTheHold() async {
        let rig = Rig()
        _ = await rig.model.toggle(post("0035Q4D3H1SF0"))
        #expect(rig.model.countHold != nil, "the toggle started a hold")
        #expect(rig.model.countHold?.base == nil)
        #expect(rig.shownCount(reported: 7) == 7, "there is no count to add the toggle to")
    }

    // MARK: Collections and caches

    @Test func aCollectionIsFollowedWithTheHeroCopy() async {
        let rig = Rig()
        let collection = post("0035Q0C0LLECT", kind: "collection")
        #expect(await rig.model.toggle(collection, copy: .collection) == .added("You are now following this collection."))
        #expect(rig.model.isBookmarked(collection))
        #expect(await rig.model.toggle(collection, copy: .collection) == .removed("You've unfollowed this collection"))
        #expect(!rig.model.isBookmarked(collection))

        rig.sdk.setWriteFailure("Request failed: 500")
        #expect(await rig.model.toggle(collection, copy: .collection) == .failed("Could not add bookmark"), "a failure reads the same for every entry point")
    }

    @Test func anAcceptedWriteDropsTheCachesThatShowIt() async {
        let rig = Rig()
        typealias Key = NexusRepository.Key
        let saved = post("0035Q4D3H1SF0")
        let keys = [Key.post(saved.id, viewer: viewer), Key.timeline(allBookmarks, viewer: viewer), Key.timeline(followedCollections, viewer: viewer)]
        let untouched = Key.timeline(FeedFilter(reach: .following), viewer: viewer)
        for key in keys + [untouched] { await rig.repository.cache.write(TimelinePage(posts: []), key: key) }
        await rig.cacheViewer(bookmarks: 3)

        rig.sdk.setWriteFailure("Request failed: 500")
        _ = await rig.model.toggle(saved)
        for key in keys + [untouched] { #expect(await rig.isCached(TimelinePage.self, key), "a refused write drops nothing") }
        #expect(await rig.isCached(NexusUser.self, Key.userView(viewer, viewer: viewer)))

        rig.sdk.setWriteFailure(nil)
        _ = await rig.model.toggle(saved)
        for key in keys { #expect(!(await rig.isCached(TimelinePage.self, key)), "\(key) shows the old bookmark") }
        #expect(!(await rig.isCached(NexusUser.self, Key.userView(viewer, viewer: viewer))), "the profile's bookmarks count")
        #expect(await rig.isCached(TimelinePage.self, untouched), "other feeds keep theirs")
    }

    @Test func bookmarksReadFromHomeserverAndHydrateViaPostsByIDs() async throws {
        let sdk = FakePubkySDKClient()
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        let service = SocialWriteService(sdk: sdk, store: store, pubky: viewer)
        let targetURI = SocialWriteService.postURI(author: other, id: "0035Q4D3H1SF0")
        let bookmark = try v1CreateBookmark(author: viewer, target: targetURI)
        sdk.setPublicFile(bookmark.json, at: bookmark.url)

        let uris = try await service.fetchBookmarkedURIs()
        #expect(uris == [targetURI], "private bookmark listing decodes inline target URI")

        let http = FakeHTTPClient(NexusFixtures.responder())
        let repo = NexusRepository(
            client: NexusClient(http: http),
            endpoints: NexusEndpoints(configuration: .production),
            cache: .inMemoryOnly(),
            bookmarkURIs: { _ in try await service.fetchBookmarkedURIs() }
        )
        let page = try await repo.fetchTimeline(FeedFilter(bookmarks: true), viewer: viewer, useBootstrap: false)
        #expect(page.posts.map(\.id) == ["\(other):0035Q4D3H1SF0"])
        #expect(http.requests.contains { $0.url?.path.hasSuffix("/v1/stream/posts/by_ids") == true })
        #expect(!http.requests.contains { $0.url?.query?.contains("source=bookmarks") == true }, "Nexus v1 has no bookmarks stream")
    }
}
