import CoreGraphics
import Foundation
import ImageIO
import os
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let author = NexusFixtures.author
private let collectionID = "0035QC0100010"
private let otherCollectionID = "0035QC0100012"
private let itemA = "0035Q4D3H1SF0"
private let itemB = "0035Q2WK2N3QG"
private let itemC = "0035Q1AAAAAAA"

/// A clock the test moves by hand.
private final class TestClock: Sendable {
    private let time = OSAllocatedUnfairLock(initialState: Date(timeIntervalSince1970: 1_800_000_000))
    var now: Date { time.withLock { $0 } }
    func advance(_ seconds: TimeInterval) { time.withLock { $0 = $0.addingTimeInterval(seconds) } }
}

private func uri(_ id: String, by owner: String = author) -> String { SocialWriteService.postURI(author: owner, id: id) }

private func postDir(_ id: String) -> String { "pubky://\(viewer)/pub/social/v1/posts/\(id)/" }
private func postURL(_ id: String) -> String { "pubky://\(viewer)/pub/social/v1/posts/\(id)/\(id).json" }

/// A v1 collection's `content`, with the members in the order given (`[{uri}]`).
private func content(name: String = "Reading list", description: String = "", items: [String] = [], cover: String? = nil, layout: String = "grid") -> String {
    var object: [String: Any] = ["name": name, "items": items.map { ["uri": $0] }, "layout": layout]
    if !description.isEmpty { object["description"] = description }
    if let cover { object["cover_image"] = cover }
    return String(decoding: try! JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]), as: UTF8.self)
}

/// A v1 collection post as the viewer's homeserver stores it.
private func storedJSON(_ content: String, lock: String? = nil) -> String {
    var object: [String: Any] = ["content": content, "kind": "collection"]
    if let lock { object["lock"] = lock }
    return String(decoding: try! JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]), as: UTF8.self)
}

/// A post's v1 URI (`/pub/social/v1/posts/{id}`), as a migrated user's envelope holds it.
private func v1URI(_ id: String, by owner: String = author) -> String { "pubky://\(owner)/pub/social/v1/posts/\(id)" }

/// A collection's `content` with items of any shape: v1 `{uri, note}` objects, strings, or junk.
private func v1Content(name: String = "Reading list", items: [Any]) -> String {
    let object: [String: Any] = ["name": name, "items": items, "layout": "grid"]
    return String(decoding: try! JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]), as: UTF8.self)
}

private func decoded(_ json: String) throws -> [String: Any] {
    try #require(try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
}

/// The envelope a PUT to the post's URL carries.
private func written(_ call: (method: String, url: String, content: String)?) throws -> CollectionRules.Envelope {
    let call = try #require(call)
    let post = try decoded(call.content)
    let content = try #require(post["content"] as? String)
    return try #require(CollectionRules.parse(content))
}

/// A post as a loaded Nexus list returns it, with the collections count Nexus reports.
private func post(_ id: String, by owner: String = author, kind: String = "short", content: String = "Hello", collections: Int? = nil) -> TimelinePost {
    var object = NexusFixtures.postJSON(id: id, author: owner, content: content, indexedAt: 1_800_000_000_500, kind: kind)
    if let collections {
        var counts = object["counts"] as? [String: Any] ?? [:]
        counts["collections"] = collections
        object["counts"] = counts
    }
    return TimelinePost(post: try! JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
}

/// One of the viewer's collections as a loaded list returns it.
private func collection(_ id: String = collectionID, content: String = content()) -> TimelinePost {
    post(id, by: viewer, kind: "collection", content: content)
}

/// A fake Nexus whose posts stream lists `listed` (the viewer's collections, and whatever else a test puts there), once
/// its first `failures` requests have failed.
private func responder(listing listed: [TimelinePost], failing failures: Int = 0) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
    let streamed = NexusFixtures.data(listed.map { try! JSONSerialization.jsonObject(with: JSONEncoder().encode($0.post)) })
    let fixtures = NexusFixtures.responder()
    let failed = OSAllocatedUnfairLock(initialState: 0)
    return { request in
        if request.url?.path.hasSuffix("/v1/stream/posts") == true {
            let fails = failed.withLock { count in
                defer { count += 1 }
                return count < failures
            }
            return fails ? .failure : .http(status: 200, body: streamed)
        }
        return fixtures(request)
    }
}

@MainActor
private struct Rig {
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let http: FakeHTTPClient
    let repository: NexusRepository
    let clock: TestClock
    let localPosts: LocalPostsModel
    let deletedPosts: DeletedPostsModel
    let ownList: HomeTimelineModel
    let model: LocalCollectionsModel
    let directory = FileManager.default.temporaryDirectory.appending(path: "LocalCollectionsModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    /// `listed` are the posts of the viewer's collections feed once it is loaded (`load()`), after `failingLoads` failed loads.
    init(listed: [TimelinePost] = [], failingLoads: Int = 0) {
        let clock = TestClock()
        let http = FakeHTTPClient(responder(listing: listed, failing: failingLoads))
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.wellFormedSessionSecret))
        let writes = SocialWriteService(sdk: sdk, store: store, pubky: viewer)
        let localPosts = LocalPostsModel(viewer: viewer, repository: repository, now: { clock.now })
        let deletedPosts = DeletedPostsModel(service: writes, repository: repository, localPosts: localPosts, now: { clock.now })
        var feed = FeedFilter.default
        feed.author = viewer
        feed.kind = .collections
        let ownList = HomeTimelineModel(repository: repository, viewer: viewer, filter: feed)
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: viewer)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        sdk.storeWrites(toURLsContaining: "/pub/social/v1/posts/")
        let media = MediaWriteService(writes: writes, transport: transport, preparer: ImagePreparer(outputDirectory: directory.appending(path: "out", directoryHint: .isDirectory)), sleep: { _ in })
        self.http = http
        self.repository = repository
        self.clock = clock
        self.localPosts = localPosts
        self.deletedPosts = deletedPosts
        self.ownList = ownList
        model = LocalCollectionsModel(viewer: viewer, ownList: ownList, writes: CollectionWriteService(service: writes, media: media), repository: repository, localPosts: localPosts, deletedPosts: deletedPosts, now: { clock.now })
    }

    func load() async { await ownList.onAppear() }

    /// How many times the viewer's collections feed was asked for.
    var streamRequests: Int { http.requests.filter { $0.url?.path.hasSuffix("/v1/stream/posts") == true }.count }

    /// What the viewer's homeserver has for a collection.
    func serve(_ content: String, id: String = collectionID, lock: String? = nil) {
        sdk.setPublicFile(storedJSON(content, lock: lock), at: postURL(id))
    }

    func jpeg() throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let context = CGContext(data: nil, width: 64, height: 48, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(red: 0, green: 0.5, blue: 1, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 64, height: 48))
        let data = NSMutableData()
        let destination = CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        _ = CGImageDestinationFinalize(destination)
        let url = directory.appending(path: "cover-\(UUID().uuidString).jpg")
        try (data as Data).write(to: url)
        return url
    }
}

@MainActor
struct LocalCollectionsModelTests {
    // MARK: Membership writes

    @Test func addingReadsTheCollectionFreshAndPutsItUnderItsID() async throws {
        let rig = Rig()
        let lock = "pubky://\(viewer)/pub/lock/1"
        rig.serve(content(items: [uri(itemB)]), lock: lock)
        let snapshot = collection()
        let item = post(itemA)

        let outcome = await rig.model.toggle(item, in: snapshot)

        #expect(outcome == .added("Post added to collection."))
        #expect(rig.sdk.publicReadCalls == [postDir(collectionID), postURL(collectionID)], "the homeserver's copy, not Nexus's")
        let put = try #require(rig.sdk.writeCalls.last)
        #expect(put.method == "PUT" && put.url.hasPrefix(postDir(collectionID)) && put.url.hasSuffix(".json"), "a new version leaf under the same post id")
        #expect(try written(put).items == [uri(itemA), uri(itemB)], "the new member first, the rest as the homeserver had them")
        #expect(try decoded(put.content)["lock"] as? String == lock, "the lock stays")
        #expect(try decoded(put.content)["kind"] as? String == "collection")
        #expect(rig.model.contains(item, in: snapshot))
        #expect(!rig.model.isPending(item, in: snapshot))
        #expect(rig.model.addedItems[item.id] == item)
    }

    @Test func removingTakesOnlyThatMemberOff() async throws {
        let rig = Rig()
        rig.serve(content(items: [uri(itemA), uri(itemB)]))
        let snapshot = collection(content: content(items: [uri(itemA), uri(itemB)]))

        let outcome = await rig.model.toggle(post(itemA), in: snapshot)

        #expect(outcome == .removed("Post removed from collection."))
        #expect(try written(rig.sdk.writeCalls.last).items == [uri(itemB)])
        #expect(!rig.model.contains(post(itemA), in: snapshot))
        #expect(rig.model.contains(post(itemB), in: snapshot))
    }

    @Test func anItemAlreadyThereSendsNothing() async {
        let rig = Rig()
        rig.serve(content(items: [uri(itemA)]))
        let stale = collection()
        let item = post(itemA, collections: 2)

        let outcome = await rig.model.toggle(item, in: stale)

        #expect(outcome == .added("Post added to collection."), "the row now shows the homeserver's state")
        #expect(rig.sdk.writeCalls.isEmpty, "the fresh read already had it: no PUT")
        #expect(rig.model.contains(item, in: stale))
        #expect(rig.model.displayedCollectionsCount(for: item) == 2, "and no delta")
    }

    @Test func aMissingCollectionIsNotFound() async {
        let rig = Rig()
        let outcome = await rig.model.toggle(post(itemA), in: collection())
        #expect(outcome == .failed("Collection not found"), "a 404")
        #expect(rig.sdk.writeCalls.isEmpty)
        #expect(!rig.model.isPending(post(itemA), in: collection()))

        rig.serve(PostTombstone.content)
        #expect(await rig.model.toggle(post(itemA), in: collection()) == .failed("Collection not found"), "a deleted one")

        rig.sdk.setReadFailure(.status(500))
        #expect(await rig.model.toggle(post(itemA), in: collection()) == .failed("Failed to update collection."), "any other read failure")
    }

    @Test func aBrokenEnvelopeIsInvalid() async {
        let rig = Rig()
        rig.serve("not an envelope")
        #expect(await rig.model.toggle(post(itemA), in: collection()) == .failed("Collection content is invalid"))
        rig.serve(#"{"items":[]}"#)
        #expect(await rig.model.toggle(post(itemA), in: collection()) == .failed("Collection content is invalid"), "no name")
        #expect(rig.sdk.writeCalls.isEmpty)
    }

    @Test func aV1EnvelopePreservesCuratorNotesWhenAdding() async throws {
        let rig = Rig()
        rig.serve(v1Content(items: [["uri": v1URI(itemB), "note": "keep me"]]))
        let outcome = await rig.model.toggle(post(itemA), in: collection())
        #expect(outcome == .added("Post added to collection."))
        let envelope = try written(rig.sdk.writeCalls.last)
        #expect(envelope.entries == [
            CollectionRules.Item(uri: v1URI(itemA), note: nil),
            CollectionRules.Item(uri: v1URI(itemB), note: "keep me"),
        ], "existing curator notes survive adding a new item")
    }

    // MARK: Reading v1 envelopes

    @Test func membershipIsByCompositeIDInEitherSpellingAndShape() {
        let rig = Rig()
        let snapshot = collection(content: v1Content(items: [v1URI(itemA), ["uri": v1URI(itemB), "note": "a note"], 42, ["note": "no uri"]]))
        #expect(rig.model.contains(post(itemA), in: snapshot), "a v1 string item")
        #expect(rig.model.contains(post(itemB), in: snapshot), "a v1 object item")
        #expect(!rig.model.contains(post(itemC), in: snapshot))
        #expect(rig.model.items(of: snapshot, loaded: [post(itemB), post(itemA)]).map(\.details.id) == [itemA, itemB], "in envelope order")
    }

    @Test func removingDropsAV1OrLegacyMember() async throws {
        let rig = Rig()
        let v1Envelope = content(items: [v1URI(itemA), uri(itemB)])
        rig.serve(v1Envelope)
        let v1Snapshot = collection(content: v1Envelope)

        let v1Outcome = await rig.model.toggle(post(itemA), in: v1Snapshot)
        #expect(v1Outcome == .removed("Post removed from collection."))
        #expect(try written(rig.sdk.writeCalls.last).items == [uri(itemB)])
        #expect(!rig.model.contains(post(itemA), in: v1Snapshot))

        let legacyV0 = "pubky://\(author)/pub/pubky.app/posts/\(itemA)"
        let legacyEnvelope = content(items: [legacyV0, uri(itemB)])
        rig.serve(legacyEnvelope, id: otherCollectionID)
        let legacySnapshot = collection(otherCollectionID, content: legacyEnvelope)

        let legacyOutcome = await rig.model.toggle(post(itemA), in: legacySnapshot)
        #expect(legacyOutcome == .removed("Post removed from collection."))
        #expect(try written(rig.sdk.writeCalls.last).items == [uri(itemB)])
        #expect(!rig.model.contains(post(itemA), in: legacySnapshot))
    }

    @Test func aRefusedPUTChangesNothing() async {
        let rig = Rig()
        rig.serve(content())
        let snapshot = collection()
        let item = post(itemA, collections: 1)
        rig.sdk.setWriteFailure("Request failed: 500")

        let outcome = await rig.model.toggle(item, in: snapshot)

        #expect(outcome == .failed("Failed to update collection."))
        #expect(!rig.model.contains(item, in: snapshot))
        #expect(rig.model.edits.isEmpty && rig.model.addedItems.isEmpty)
        #expect(rig.model.displayedCollectionsCount(for: item) == 1)
        #expect(!rig.model.isPending(item, in: snapshot))
    }

    @Test func aToggleShowsAsRunningWhileItsWriteIsInFlight() async {
        let rig = Rig()
        rig.serve(content())
        let snapshot = collection()
        let item = post(itemA)
        rig.sdk.holdWrites()

        let task = Task { await rig.model.toggle(item, in: snapshot) }
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.isPending(item, in: snapshot))
        #expect(await rig.model.toggle(item, in: snapshot) == .ignored, "the same toggle while it runs")
        #expect(!rig.model.isPending(post(itemB), in: snapshot), "another post's row is its own")

        rig.sdk.releaseWrites()
        _ = await task.value
        #expect(!rig.model.isPending(item, in: snapshot))
        #expect(rig.sdk.writeCalls.count == 1)
    }

    @Test func twoTogglesOnOneCollectionKeepBothItems() async throws {
        let rig = Rig()
        rig.serve(content())
        let snapshot = collection()
        rig.sdk.holdWrites()

        let first = Task { await rig.model.toggle(post(itemA), in: snapshot) }
        await rig.sdk.waitUntilWritesHeld(1)
        let second = Task { await rig.model.toggle(post(itemB), in: snapshot) }
        // The second toggle must not read the collection while the first write is in flight: it waits for the lock. This
        // gives it every chance to (a bounded number of turns, so a correct model never depends on it).
        for _ in 0..<200 { await Task.yield() }
        #expect(rig.sdk.publicReadCalls == [postDir(collectionID), postURL(collectionID)], "only the first toggle has read the collection so far")
        rig.sdk.releaseWrites()
        _ = await first.value
        _ = await second.value

        #expect(rig.sdk.writeCalls.count == 2)
        #expect(try written(rig.sdk.writeCalls.first).items == [uri(itemA)])
        #expect(try written(rig.sdk.writeCalls.last).items == [uri(itemB), uri(itemA)], "the second read the first's result, so it kept it")
        #expect(rig.model.contains(post(itemA), in: snapshot) && rig.model.contains(post(itemB), in: snapshot))
    }

    @Test func everySnapshotShowsTheEnvelopeLastWritten() async throws {
        let rig = Rig()
        rig.serve(content())
        let stale = collection()
        let item = post(itemA)
        _ = await rig.model.toggle(item, in: stale)

        // A fresh snapshot, as a list that Nexus has caught up with would return it, and a stale one from a list that
        // has not.
        let fresh = collection(content: content(items: [uri(itemA)]))
        for snapshot in [stale, fresh] {
            #expect(CollectionRules.parse(rig.model.content(of: snapshot))?.items == [uri(itemA)])
            #expect(rig.model.contains(item, in: snapshot))
        }
        #expect(rig.model.content(of: collection(otherCollectionID)) == collection(otherCollectionID).details.content, "another collection is Nexus's")

        _ = await rig.model.toggle(item, in: fresh)
        for snapshot in [stale, fresh] {
            #expect(!rig.model.contains(item, in: snapshot), "a removal shows on both, whichever snapshot made it")
        }
    }

    @Test func anAcceptedWriteDropsTheCachesThatShowIt() async {
        let rig = Rig()
        typealias Key = NexusRepository.Key
        rig.serve(content())
        let snapshot = collection()
        let item = post(itemA)
        let keys = [
            Key.post(item.id, viewer: viewer), Key.post(snapshot.id, viewer: viewer), Key.collectionItems(snapshot.id, viewer: viewer),
            Key.timeline(FeedFilter(kind: .collections, author: viewer), viewer: viewer), Key.timeline(FeedFilter(author: viewer), viewer: viewer),
        ]
        let untouched = Key.timeline(FeedFilter(reach: .following), viewer: viewer)
        for key in keys + [untouched] { await rig.repository.cache.write(TimelinePage(posts: []), key: key) }

        rig.sdk.setWriteFailure("Request failed: 500")
        _ = await rig.model.toggle(item, in: snapshot)
        for key in keys { #expect(await rig.repository.cache.read(TimelinePage.self, key: key) != nil, "a refused write drops nothing") }

        rig.sdk.setWriteFailure(nil)
        _ = await rig.model.toggle(item, in: snapshot)
        for key in keys { #expect(await rig.repository.cache.read(TimelinePage.self, key: key) == nil, "\(key) shows the old membership") }
        #expect(await rig.repository.cache.read(TimelinePage.self, key: untouched) != nil)
    }

    // MARK: Counts

    @Test func theCollectionsCountFollowsTheViewer() async {
        let rig = Rig()
        rig.serve(content())
        let snapshot = collection()
        let stale = post(itemA, collections: 2)
        #expect(rig.model.displayedCollectionsCount(for: stale) == 2)

        _ = await rig.model.toggle(stale, in: snapshot)
        let fresh = post(itemA, collections: 3)
        #expect(rig.model.displayedCollectionsCount(for: stale) == 3, "the snapshot's count + 1")
        #expect(rig.model.displayedCollectionsCount(for: fresh) == 3, "a fresh snapshot that already counts it shows the same, not 4")
        #expect(rig.model.displayedCollectionsCount(for: post(itemA, collections: 9)) == 3, "whatever Nexus reports meanwhile")

        rig.clock.advance(LocalCollectionsModel.countLifetime - 1)
        #expect(rig.model.displayedCollectionsCount(for: stale) == 3)
        rig.clock.advance(1)
        #expect(rig.model.displayedCollectionsCount(for: stale) == 2, "then Nexus's")
        #expect(rig.model.displayedCollectionsCount(for: fresh) == 3)
        #expect(rig.model.displayedCollectionsCount(for: post(itemB)) == 0, "no count from Nexus is none")
    }

    @Test func aWriteAfterNexusCaughtUpOrTheHoldEndedStillCounts() async {
        let rig = Rig()
        rig.serve(content())
        rig.serve(content(), id: otherCollectionID)
        let first = collection()
        let second = collection(otherCollectionID)
        let item = post(itemA)

        _ = await rig.model.toggle(item, in: first)
        #expect(rig.model.displayedCollectionsCount(for: item) == 1)
        let caughtUp = post(itemA, collections: 1)
        #expect(rig.model.displayedCollectionsCount(for: caughtUp) == 1, "Nexus counted it too: not 2")

        _ = await rig.model.toggle(caughtUp, in: first)
        #expect(rig.model.displayedCollectionsCount(for: caughtUp) == 0, "removed: the snapshot's 1 − 1")
        _ = await rig.model.toggle(caughtUp, in: first)
        #expect(rig.model.displayedCollectionsCount(for: caughtUp) == 1)

        rig.clock.advance(LocalCollectionsModel.countLifetime)
        #expect(rig.model.displayedCollectionsCount(for: caughtUp) == 1, "the hold ended: Nexus's 1")
        _ = await rig.model.toggle(caughtUp, in: second)
        #expect(rig.model.displayedCollectionsCount(for: caughtUp) == 2, "a new hold from what shows now")
    }

    @Test func aFreshReadThatAlreadyHasTheChangeCountsNothing() async {
        let rig = Rig()
        rig.serve(content(items: [uri(itemA)]))
        let item = post(itemA, collections: 1)
        _ = await rig.model.toggle(item, in: collection())
        #expect(rig.model.countChanges.isEmpty)
        #expect(rig.model.displayedCollectionsCount(for: item) == 1)

        rig.serve(content())
        _ = await rig.model.toggle(item, in: collection(content: content(items: [uri(itemA)])))
        #expect(rig.model.countChanges.isEmpty, "a removal of a member that is not there counts nothing either")
    }

    // MARK: Creating

    @Test func creatingACollectionWithAPostCountsIt() async throws {
        let rig = Rig()
        let item = post(itemA, collections: 4)
        let result = await rig.model.create(name: "Reading list", description: "", layout: .grid, cover: nil, with: [item])

        #expect(result.outcome == .created("Collection created"))
        #expect(result.post != nil)
        #expect(rig.model.displayedCollectionsCount(for: item) == 5)
        #expect(!rig.model.isCreating)
    }

    @Test func creatingPutsACollectionPostAndShowsItAtOnce() async throws {
        let rig = Rig(listed: [collection()])
        await rig.load()
        let result = await rig.model.create(name: "  New one ", description: "About it", layout: .visual, cover: nil, with: [post(itemA), post(itemB)])
        let created = try #require(result.post)

        let put = try #require(rig.sdk.writeCalls.last)
        #expect(put.method == "PUT")
        #expect(put.url == postURL(created.details.id), "a new post of the viewer's")
        let json = try decoded(put.content)
        #expect(json["kind"] as? String == "collection")
        let envelope = try written(put)
        #expect(envelope == CollectionRules.Envelope(name: "New one", description: "About it", items: [uri(itemA), uri(itemB)], coverImage: nil, layout: .visual))

        #expect(created.details.kind == "collection" && created.details.author == viewer)
        #expect(CollectionRules.parse(created.details.content) == envelope)
        #expect(rig.localPosts.rootPosts(for: FeedFilter(author: viewer), excluding: []).map(\.id) == [created.id], "the viewer's own feed shows it")
        #expect(rig.model.ownCollections.map(\.id) == [created.id, "\(viewer):\(collectionID)"], "new collections come first")
        #expect(rig.model.isInOwnCollection(post(itemA)) && rig.model.isInOwnCollection(post(itemB)))
        #expect(!rig.model.isInOwnCollection(post(itemC)))
    }

    @Test func aRefusedCreateSendsNothingAndSaysWhy() async {
        let rig = Rig()
        let blank = await rig.model.create(name: "   ", description: "", layout: .grid, cover: nil, with: [])
        #expect(blank.outcome == .failed("Collection name is required"))
        #expect(blank.post == nil && rig.sdk.writeCalls.isEmpty)

        rig.sdk.setWriteFailure("Failed to put: Request failed: Server responded with an error: 401 Unauthorized - No session")
        #expect(await rig.model.create(name: "A", description: "", layout: .grid, cover: nil, with: []).outcome == .failed("Session expired. Please sign in."))
        rig.sdk.setWriteFailure("Request failed: 500")
        #expect(await rig.model.create(name: "A", description: "", layout: .grid, cover: nil, with: []).outcome == .failed("Failed to create collection."))
        #expect(rig.model.created.isEmpty && rig.model.ownCollections.isEmpty)
        #expect(!rig.model.isCreating)
    }

    @Test func aNewCollectionStaysListedWhenAnotherListCatchesUp() async throws {
        let rig = Rig(listed: [])
        await rig.load()
        let result = await rig.model.create(name: "New one", description: "", layout: .grid, cover: nil, with: [post(itemA)])
        let created = try #require(result.post)

        rig.localPosts.reconcile(with: [created])
        #expect(rig.localPosts.rootPosts(for: FeedFilter(author: viewer), excluding: []).isEmpty, "Home returned it, so the local copy is forgotten")
        #expect(rig.ownList.posts.isEmpty, "while the collections list has not reloaded")
        #expect(rig.model.ownCollections.map(\.id) == [created.id], "still listed")
        #expect(rig.model.isInOwnCollection(post(itemA)), "and still holds its member")
    }

    @Test func onlyTheViewersCollectionsAreListedAndNewOnesComeFirst() async throws {
        let theirs = post("0035QC0100018", by: author, kind: "collection", content: content(name: "Theirs"))
        let rig = Rig(listed: [collection(), theirs])
        await rig.load()
        #expect(rig.ownList.posts.count == 2, "the fake lists everything whoever wrote it")
        #expect(rig.model.ownCollections.map(\.id) == ["\(viewer):\(collectionID)"], "only the viewer's own")

        let created = try #require(await rig.model.create(name: "New one", description: "", layout: .grid, cover: nil, with: []).post)
        #expect(rig.model.ownCollections.map(\.id) == [created.id, "\(viewer):\(collectionID)"])
        let again = try #require(await rig.model.create(name: "Newer", description: "", layout: .list, cover: nil, with: []).post)
        #expect(rig.model.ownCollections.map(\.id) == [again.id, created.id, "\(viewer):\(collectionID)"], "newest first")
    }

    @Test func creatingWithACoverUploadsItFirstAndKeepsItsFile() async throws {
        let rig = Rig()
        let cover = try rig.jpeg()
        let result = await rig.model.create(name: "Pictures", description: "", layout: .grid, cover: cover, with: [])
        let created = try #require(result.post)

        #expect(rig.transport.putCalls.count == 1, "the cover's v1 file upload")
        #expect(rig.sdk.writeCalls.map(\.method) == ["PUT"], "only the collection post PUT goes through sdk.writeCalls in v1")
        let envelope = try #require(CollectionRules.parse(created.details.content))
        let coverURI = try #require(envelope.coverImage)
        #expect(coverURI.hasPrefix("pubky://\(viewer)/pub/social/v1/files/"), "the v1 file URI")
        let uploadedFilename = try #require(rig.transport.putCalls.first?.upload.v1Filename)
        #expect(coverURI == "pubky://\(viewer)/pub/social/v1/files/\(uploadedFilename)")
        let localCover = try #require(rig.localPosts.localFileURL(for: coverURI), "cards draw the uploaded file for a while")
        #expect(FileManager.default.fileExists(atPath: localCover.path))
    }

    @Test func aFailedCoverUploadSendsNoPost() async throws {
        let rig = Rig()
        rig.transport.scriptPuts([.failure(.http(status: 500, contentType: nil, bodyPrefix: ""))])
        let result = await rig.model.create(name: "Pictures", description: "", layout: .grid, cover: try rig.jpeg(), with: [])

        #expect(result.outcome == .failed("Failed to upload collection cover image"))
        #expect(result.post == nil)
        #expect(!rig.sdk.writeCalls.contains { $0.url.contains("/posts/") }, "no post for a cover that did not go up")
        #expect(rig.model.created.isEmpty)
    }

    @Test func noSessionIsSessionExpired() async {
        let rig = Rig()
        let service = SocialWriteService(sdk: rig.sdk, store: InMemorySessionStore(), pubky: viewer)
        let signedOut = LocalCollectionsModel(viewer: viewer, ownList: rig.ownList, writes: CollectionWriteService(service: service, media: MediaWriteService(writes: service, transport: rig.transport)), repository: rig.repository, localPosts: rig.localPosts, deletedPosts: rig.deletedPosts)
        let result = await signedOut.create(name: "A", description: "", layout: .grid, cover: nil, with: [])
        #expect(result.outcome == .failed("Session expired. Please sign in."))
        #expect(rig.sdk.writeCalls.isEmpty)
        #expect(await signedOut.toggle(post(itemA), in: collection()) == .failed("Failed to update collection."))
    }

    // MARK: Loading

    @Test func saveRetriesTheViewersCollectionsWhenTheirLoadFailed() async {
        let rig = Rig(listed: [collection()], failingLoads: 2)
        await rig.load()
        #expect(rig.ownList.phase == .failed(.network), "the session's load failed")

        #expect(await rig.model.loadOwnList() == false, "the sheet tries again, and says so when that fails too")
        #expect(await rig.model.loadOwnList(), "the next sheet tries again")
        #expect(rig.ownList.phase == .loaded)
        #expect(rig.model.ownCollections.map(\.id) == [collection().id])
        let requests = rig.streamRequests
        #expect(await rig.model.loadOwnList())
        #expect(rig.streamRequests == requests, "a loaded list is not loaded again")
    }

    @Test(.timeLimit(.minutes(1))) func saveWaitsOnALoadOfItsOwnWhileTheSessionsLoadRuns() async {
        let rig = Rig(listed: [collection()], failingLoads: 1)
        // Only the session's request is held: the sheet's own goes through.
        let first = OSAllocatedUnfairLock(initialState: true)
        rig.http.hold { request in
            request.url?.path.hasSuffix("/v1/stream/posts") == true && first.withLock { isFirst in
                defer { isFirst = false }
                return isFirst
            }
        }
        let session = Task { await rig.load() }
        await rig.http.waitUntilHeld(1)
        #expect(rig.ownList.phase == .loading, "the session's load is still running")

        #expect(await rig.model.loadOwnList() == false, "the sheet loads them itself, and says so when that fails")
        rig.http.releaseHeld()
        await session.value
        #expect(rig.ownList.phase == .failed(.network), "the session's request was cancelled, not answered: the failure is the sheet's")
        #expect(await rig.model.loadOwnList(), "the next sheet tries again")
    }

    // MARK: A collection's page

    @Test func aCollectionsPageListsAnItemJustAdded() async {
        let rig = Rig()
        rig.serve(content(items: [uri(itemB)]))
        let snapshot = collection(content: content(items: [uri(itemB)]))
        let loaded = [post(itemB)]
        #expect(rig.model.items(of: snapshot, loaded: loaded).map(\.id) == ["\(author):\(itemB)"])

        _ = await rig.model.toggle(post(itemA), in: snapshot)
        #expect(rig.model.items(of: snapshot, loaded: loaded).map(\.id) == ["\(author):\(itemA)", "\(author):\(itemB)"], "the new one first, from the posts the viewer added")

        _ = await rig.model.toggle(post(itemB), in: snapshot)
        #expect(rig.model.items(of: snapshot, loaded: loaded).map(\.id) == ["\(author):\(itemA)"], "a removed one is gone")
    }

    @Test func aPostASheetIsOpenOnStaysOnTheCollectionsPageUntilItCloses() async {
        let rig = Rig()
        rig.serve(content(items: [uri(itemA), uri(itemB), uri(itemC)]))
        let snapshot = collection(content: content(items: [uri(itemA), uri(itemB), uri(itemC)]))
        let loaded = [post(itemA), post(itemB), post(itemC)]

        rig.model.retain(loaded[1].id)
        _ = await rig.model.toggle(loaded[1], in: snapshot)
        #expect(rig.model.items(of: snapshot, loaded: loaded).map(\.id) == loaded.map(\.id), "the card stays in its place while its sheet is open")

        rig.model.release(loaded[1].id)
        #expect(rig.model.items(of: snapshot, loaded: loaded).map(\.id) == [loaded[0].id, loaded[2].id])
    }

    @Test func aPostAddedThisSessionStaysOnThePageWhileItsSheetIsOpen() async {
        let rig = Rig()
        rig.serve(content(items: [uri(itemB)]))
        rig.serve(content(), id: otherCollectionID)
        let snapshot = collection(content: content(items: [uri(itemB)]))
        let loaded = [post(itemB)]
        let added = post(itemA)
        _ = await rig.model.toggle(added, in: snapshot)
        _ = await rig.model.toggle(post(itemC), in: collection(otherCollectionID))

        rig.model.retain(added.id)
        rig.model.retain(post(itemC).id)
        _ = await rig.model.toggle(added, in: snapshot)
        #expect(rig.model.items(of: snapshot, loaded: loaded).map(\.id) == [added.id, loaded[0].id], "the card stays first, where the add put it, while its sheet is open; one added to another collection is not this page's")

        rig.model.release(added.id)
        #expect(rig.model.items(of: snapshot, loaded: loaded).map(\.id) == [loaded[0].id])
    }

    @Test func anEnvelopeWeCannotReadLeavesThePageAsLoaded() {
        let rig = Rig()
        let broken = collection(content: "not an envelope")
        let loaded = [post(itemA)]
        #expect(rig.model.items(of: broken, loaded: loaded) == loaded)
    }

    // MARK: Deleting

    @Test func deletingTheOnlyCollectionHoldingAPostUnsavesIt() async throws {
        let holding = collection(content: content(items: [uri(itemA)]))
        let rig = Rig(listed: [holding])
        await rig.load()
        rig.serve(content(items: [uri(itemA)]))
        let item = post(itemA, collections: 1)
        let listed = try #require(rig.model.ownCollections.first)
        #expect(rig.model.isInOwnCollection(item))

        await rig.model.delete(listed, items: [item])

        let call = try #require(rig.sdk.writeCalls.last)
        #expect(call.method == "DELETE" && call.url == postURL(collectionID))
        #expect(!rig.model.isInOwnCollection(item), "no collection of the viewer's holds it any more")
        #expect(rig.model.ownCollections.isEmpty)
        #expect(rig.model.deletedCollections == [listed.id])
        #expect(rig.model.displayedCollectionsCount(for: item) == 0, "the snapshot's 1 − 1")
    }

    @Test func aDeletedCollectionTakesOneOffTheMembersItsPageKnows() async throws {
        let holding = collection(content: content(items: [uri(itemA), uri(itemB), uri(itemC)]))
        let rig = Rig(listed: [holding])
        await rig.load()
        rig.serve(content(items: [uri(itemA), uri(itemB), uri(itemC)]))
        let a = post(itemA, collections: 2)
        let b = post(itemB, collections: 1)
        let unrelated = post("0035Q0ART1CLE", collections: 5)

        await rig.model.delete(try #require(rig.model.ownCollections.first), items: [a, b, unrelated])

        #expect(rig.model.displayedCollectionsCount(for: a) == 1)
        #expect(rig.model.displayedCollectionsCount(for: b) == 0)
        #expect(rig.model.displayedCollectionsCount(for: unrelated) == 5, "not a member")
        #expect(rig.model.displayedCollectionsCount(for: post(itemC, collections: 4)) == 4, "a member the page has no snapshot of is Nexus's to count")
    }

    @Test func aDeletedCollectionStaysGoneWhenAnotherListCatchesUpFirst() async throws {
        let holding = collection(content: content(items: [uri(itemA)]))
        let rig = Rig(listed: [holding])
        await rig.load()
        rig.serve(content(items: [uri(itemA)]))
        let item = post(itemA)
        let listed = try #require(rig.model.ownCollections.first)
        await rig.model.delete(listed, items: [item])
        #expect(!rig.deletedPosts.entries.isEmpty)

        // Home returns the tombstone before the collections list reloads: `DeletedPostsModel` forgets its entry.
        let tombstone = post(collectionID, by: viewer, kind: "collection", content: PostTombstone.content)
        rig.deletedPosts.reconcile(with: [tombstone])
        #expect(rig.deletedPosts.entries.isEmpty)
        #expect(rig.ownList.posts.map(\.id) == [listed.id], "while the collections list still holds the live copy")

        #expect(rig.model.ownCollections.isEmpty, "the collection stays out of the viewer's list")
        let rows = PostSaveRows.make(post: item, collections: rig.model.ownCollections, isDeleted: { rig.deletedPosts.isDeleted($0) }, content: { rig.model.content(of: $0) })
        #expect(rows.isEmpty, "and out of Save post")
        #expect(!rig.model.isInOwnCollection(item), "so its member reads unsaved")
    }

    @Test func aRefusedDeletionChangesNothing() async throws {
        let holding = collection(content: content(items: [uri(itemA)]))
        let rig = Rig(listed: [holding])
        await rig.load()
        rig.serve(content(items: [uri(itemA)]))
        let a = post(itemA, collections: 1)
        let listed = try #require(rig.model.ownCollections.first)
        _ = await rig.model.toggle(post(itemB), in: listed)
        let created = try #require(await rig.model.create(name: "New one", description: "", layout: .grid, cover: nil, with: []).post)
        let before = (rig.model.edits, rig.model.created, rig.model.ownCollections, rig.model.displayedCollectionsCount(for: a))

        rig.sdk.setWriteFailure("Failed to delete: Request failed: Server responded with an error: 503 Service Unavailable - x")
        await rig.model.delete(listed, items: [a])
        await rig.model.delete(created, items: [])

        #expect(rig.model.edits == before.0 && rig.model.created == before.1 && rig.model.ownCollections == before.2)
        #expect(rig.model.displayedCollectionsCount(for: a) == before.3)
        #expect(rig.model.deletedCollections.isEmpty)
        #expect(rig.deletedPosts.lastError != nil, "the existing write-error banner reports it")
        #expect(rig.deletedPosts.entries.isEmpty, "the optimistic delete was rolled back")
    }

    @Test func aDeleteWaitsForAMembershipWriteInFlight() async {
        let rig = Rig(listed: [collection()])
        await rig.load()
        rig.serve(content())
        let listed = rig.model.ownCollections[0]
        rig.sdk.holdReads()

        let toggling = Task { await rig.model.toggle(post(itemA), in: listed) }
        await rig.sdk.waitUntilReadsHeld(1)
        let deleting = Task { await rig.model.delete(listed, items: []) }
        // The delete must not run while the toggle's write is in flight: it waits for the lock. This gives it every chance to
        // (a bounded number of turns, so a correct model never depends on it).
        for _ in 0..<200 { await Task.yield() }
        #expect(rig.sdk.writeCalls.isEmpty, "the toggle is still reading and the delete waits for it: nothing has been sent")
        rig.sdk.releaseReads()
        _ = await toggling.value
        await deleting.value

        #expect(rig.sdk.writeCalls.first?.method == "PUT", "the toggle's PUT came before the DELETEs")
        #expect(rig.sdk.writeCalls.dropFirst().allSatisfy { $0.method == "DELETE" }, "the DELETEs came after the PUT, so a late PUT cannot bring the collection back")
        #expect(rig.sdk.writeCalls.contains { $0.method == "DELETE" && $0.url == postURL(collectionID) })
        #expect(await rig.model.toggle(post(itemB), in: listed) == .failed("Collection not found"), "a membership write queued behind the delete reads a 404")
    }
}
