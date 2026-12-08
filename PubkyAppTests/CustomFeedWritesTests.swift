import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let miningID = "FEED0000000000000000000004"
private let bitcoinID = "FEED0000000000000000000008"

/// A new feed's draft: the form's defaults with a name and tags.
private func draft(_ name: String = "Bitcoin news", tags: [String] = ["bitcoin"], change: (inout CustomFeedDraft) -> Void = { _ in }) -> CustomFeedDraft {
    var draft = CustomFeedDraft.defaults
    draft.name = name
    draft.tags = tags
    change(&draft)
    return draft
}

private func feedURL(_ id: String) -> String { "pubky://\(viewer)/priv/social/v1/feeds/\(id).json" }
private func publicFeedURL(_ id: String) -> String { "pubky://\(viewer)/pub/social/v1/feeds/\(id).json" }

private func object(_ json: String) throws -> [String: Any] {
    try #require(try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
}

@MainActor
private struct Rig {
    let sdk: FakePubkySDKClient
    let repository: CustomFeedsRepository
    let service: SocialWriteService
    let model: CustomFeedsModel

    /// The fixture's two feeds on the homeserver (`seeded`), and writes that show up in its listings (`stored`: the
    /// fake homeserver then lists what was PUT, and forgets what was DELETEd).
    init(seeded: Bool = true, stored: Bool = true) {
        let sdk = FakePubkySDKClient()
        if seeded { sdk.seedPublic(directory: CustomFeedsRepository.directory(for: viewer), files: NexusFixtures.customFeedFiles) }
        if stored { sdk.storeWrites(toURLsContaining: "/feeds/") }
        let repository = CustomFeedsRepository(sdk: sdk, cache: .inMemoryOnly())
        let service = SocialWriteService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret)), pubky: viewer)
        self.sdk = sdk
        self.repository = repository
        self.service = service
        model = CustomFeedsModel(repository: repository, pubky: viewer, writes: FeedWriteService(service: service))
    }

    /// The feeds the cache holds, or nil.
    func cached() async -> [CustomFeed]? {
        await repository.cache.read([CustomFeed].self, key: CustomFeedsRepository.Key.feeds(viewer))?.value
    }
}

@MainActor
struct CustomFeedWritesTests {
    @Test func creatingPutsTheSpecsFeedAtItsHashURL() async throws {
        let rig = Rig()
        await rig.model.onAppear()
        let result = await rig.model.create(draft("Bitcoin news", tags: [" Bitcoin "]))
        let feed = try result.get()

        let call = try #require(rig.sdk.writeCalls.last)
        let expected = try v1CreateFeed(author: viewer, name: "Bitcoin news", icon: "activity", config: V1FeedConfig(tags: ["bitcoin"], domainTags: nil, reach: "all", layout: "columns", sort: "recent", content: nil))
        #expect(call.method == "PUT")
        #expect(call.url == expected.url, "the id hashes the config")
        #expect(call.url == feedURL(feed.id))
        #expect(rig.sdk.writeCalls.count == 1)

        let json = try object(call.content)
        #expect(json["name"] as? String == "Bitcoin news")
        #expect(json["icon"] as? String == "activity")
        let stored = try #require(json["feed"] as? [String: Any])
        #expect(stored["tags"] as? [String] == ["bitcoin"])
        #expect(stored["reach"] as? String == "all")
        #expect(stored["sort"] as? String == "recent")
        #expect(stored["layout"] as? String == "columns")
        #expect(stored["domain_tags"] == nil)

        #expect(feed.name == "Bitcoin news")
        #expect(feed.config.tags == ["bitcoin"])
        #expect(rig.model.feeds.map(\.id) == [miningID, bitcoinID, feed.id], "the new tab comes last")
    }

    @Test func theDraftIsNormalizedLikeTheWeb() throws {
        var messy = CustomFeedDraft.defaults
        messy.name = "  Mining  "
        messy.icon = " Pickaxe "
        messy.tags = [" Bitcoin ", "bitcoin", "", "PUBKY", "   "]
        messy.domainTags = ["Zed", "alpha", "ALPHA", " "]
        messy.reach = "wot"
        let input = CustomFeedRules.specsInput(messy)
        #expect(input.name == "Mining")
        #expect(input.icon == "pickaxe")
        #expect(input.tags == ["bitcoin", "pubky"], "trimmed, lower-cased, empty and repeated ones dropped, in order")
        #expect(input.domainTags == ["alpha", "zed"], "sorted")

        var bare = CustomFeedDraft.defaults
        bare.name = "Bare"
        bare.domainTags = ["pubky"]
        bare.reach = "wot"
        let prepared = try SocialWriteService(sdk: FakePubkySDKClient(), store: InMemorySessionStore(), pubky: viewer).feedObject(bare)
        let stored = try #require(try object(prepared.json)["feed"] as? [String: Any])
        #expect(stored["tags"] == nil || stored["tags"] is NSNull, "v1 omits or nulls empty tags")
        #expect(stored["domain_tags"] as? [String] == ["pubky"])
        #expect(CustomFeedRules.specsInput(CustomFeedDraft.defaults).domainTags == nil, "no profile tags: the key is left out")

        for icon in ["", "   ", "Bad Icon", "-house", "a--b", "pick_axe", String(repeating: "a", count: 51)] {
            #expect(CustomFeedRules.sanitizeIcon(icon) == "activity", "'\(icon)' falls back")
        }
        #expect(CustomFeedRules.sanitizeIcon(nil) == "activity")
        #expect(CustomFeedRules.sanitizeIcon("Circle-Play") == "circle-play")
        #expect(CustomFeedRules.sanitizeIcon(String(repeating: "a", count: 50)) == String(repeating: "a", count: 50))
    }

    @Test func tagScopeIsCheckedLikeTheWeb() async {
        let rig = Rig()
        let many = (1...6).map { "tag\($0)" }
        func failure(_ draft: CustomFeedDraft) -> CustomFeedRules.Failure? {
            do throws(CustomFeedRules.Failure) { try CustomFeedRules.validateTagScope(draft) } catch { return error }
            return nil
        }
        #expect(failure(draft(tags: [])) == .noTags)
        #expect(failure(draft(tags: ["  ", ""])) == .noTags, "tags that normalise away are none")
        #expect(failure(draft(tags: many)) == .tooManyTags)
        #expect(failure(draft(tags: [], change: { $0.domainTags = many; $0.reach = "wot" })) == .tooManyTags)
        #expect(failure(draft(tags: ["a"], change: { $0.domainTags = ["pubky"] })) == .profileTagsReach, "reach All takes no profile tags")
        #expect(failure(draft(tags: ["a"], change: { $0.domainTags = ["pubky"]; $0.reach = "followers" })) == .profileTagsReach)
        #expect(failure(draft(tags: [], change: { $0.domainTags = ["pubky"]; $0.reach = "wot" })) == nil, "Tagged as may have only profile tags")
        #expect(failure(draft(tags: ["a", "A", "b", "c", "d", "e"])) == nil, "five once repeats are dropped")
        #expect(CustomFeedRules.Failure.noTags.message == "At least one tag is required")
        #expect(CustomFeedRules.Failure.tooManyTags.message == "Maximum 5 tags allowed")
        #expect(CustomFeedRules.Failure.profileTagsReach.message == "Profile tags are not supported for this feed reach")

        let refused = await rig.model.create(draft(tags: []))
        #expect(refused == .failure(.rules(.noTags)))
        #expect(rig.sdk.writeCalls.isEmpty, "nothing is sent for a draft the rules refuse")
        #expect(rig.model.feeds.isEmpty)
    }

    @Test func aNameOrIconChangeKeepsTheFeedInPlace() async throws {
        let rig = Rig(seeded: false)
        let created = try await rig.model.create(draft("Bitcoin news", tags: ["bitcoin"])).get()
        let other = try await rig.model.create(draft("Other", tags: ["other"])).get()
        let writesBefore = rig.sdk.writeCalls.count

        var renamed = CustomFeedDraft(feed: created)
        renamed.name = "Renamed"
        renamed.icon = "pickaxe"
        let updated = try await rig.model.update(created, to: renamed).get()

        #expect(updated.id == created.id, "the id hashes the config only")
        let calls = Array(rig.sdk.writeCalls.dropFirst(writesBefore))
        #expect(calls.map(\.method) == ["PUT"], "one PUT and no DELETE")
        #expect(calls.first?.url == feedURL(created.id))
        #expect(rig.model.feeds.map(\.id) == [created.id, other.id], "the tab keeps its place")
        #expect(rig.model.feeds.first?.name == "Renamed")
        #expect(rig.model.feeds.first?.icon == "pickaxe")
    }

    @Test func aConfigChangeMovesTheFeedAndDeletesTheOldFile() async throws {
        let rig = Rig()
        await rig.model.onAppear()
        let mining = try #require(rig.model.feeds.first { $0.id == miningID })

        var changed = CustomFeedDraft(feed: mining)
        changed.tags = ["mining", "hashrate"]
        let updated = try await rig.model.update(mining, to: changed).get()

        #expect(updated.id != miningID, "a changed config is a new file")
        let calls = rig.sdk.writeCalls
        #expect(calls.map(\.method) == ["PUT", "DELETE", "DELETE"], "the new file first, then old public and private copies")
        try #require(calls.count == 3)
        #expect(calls[0].url == feedURL(updated.id))
        #expect(calls[1].url == publicFeedURL(miningID))
        #expect(calls[2].url == feedURL(miningID))
        #expect(rig.model.feeds.map(\.id) == [bitcoinID, updated.id], "the old tab is gone and the new one is last")
        #expect(rig.model.feeds.last?.config.tags == ["hashrate", "mining"], "v1 feed specs sort tags")
    }

    @Test func aFailedDeleteOfTheOldFileStillSucceeds() async throws {
        let rig = Rig()
        await rig.model.onAppear()
        let mining = try #require(rig.model.feeds.first { $0.id == miningID })
        rig.sdk.setWriteFailure("Request failed: 500", forURLsContaining: miningID)

        var changed = CustomFeedDraft(feed: mining)
        changed.sort = "popularity"
        let result = await rig.model.update(mining, to: changed)

        let updated = try result.get()
        #expect(rig.sdk.writeCalls.map(\.method) == ["PUT", "DELETE"], "the DELETE was tried")
        #expect(rig.model.feeds.map(\.id) == [bitcoinID, updated.id], "and its failure is only logged")
    }

    @Test func aRefusedPUTChangesNothing() async throws {
        let rig = Rig()
        await rig.model.onAppear()
        let before = rig.model.feeds
        let cachedBefore = await rig.cached()
        rig.sdk.setWriteFailure("Request failed: 500")

        let created = await rig.model.create(draft())
        #expect(created == .failure(.write(.homeserver("Request failed: 500"))))
        let mining = try #require(before.first)
        var edit = CustomFeedDraft(feed: mining)
        edit.tags = ["other"]
        let updated = await rig.model.update(mining, to: edit)
        #expect(updated == .failure(.write(.homeserver("Request failed: 500"))))

        #expect(rig.model.feeds == before, "the list is as it was")
        #expect(await rig.cached() == cachedBefore, "and so is the cache")
        #expect(rig.sdk.writeCalls.map(\.method) == ["PUT", "PUT"], "no DELETE after a PUT that failed")
    }

    @Test func deletingRemovesTheTabOnlyWhenTheHomeserverAccepts() async throws {
        let rig = Rig()
        await rig.model.onAppear()
        let mining = try #require(rig.model.feeds.first { $0.id == miningID })

        rig.sdk.setWriteFailure("Request failed: 500")
        let refused = await rig.model.delete(mining)
        guard case .failure(let error) = refused else { Issue.record("expected the delete to be refused"); return }
        #expect(error == .write(.homeserver("Request failed: 500")))
        #expect(rig.model.feeds.map(\.id) == [miningID, bitcoinID], "still there")

        rig.sdk.setWriteFailure(nil)
        let deleted = await rig.model.delete(mining)
        guard case .success = deleted else { Issue.record("expected the delete to work"); return }
        #expect(rig.model.feeds.map(\.id) == [bitcoinID])
        #expect(rig.sdk.writeCalls.last?.method == "DELETE")
        #expect(rig.sdk.writeCalls.last?.url == feedURL(miningID))
        #expect(await rig.cached()?.map(\.id) == [bitcoinID])
    }

    // MARK: A listing that started before a write

    @Test func aListingThatStartedBeforeAWriteDoesNotUndoIt() async throws {
        // The fake homeserver does not list what is PUT here: its listing is the one from before the write.
        let rig = Rig(stored: false)
        await rig.model.onAppear()
        #expect(rig.model.feeds.count == 2)
        rig.sdk.holdReads()

        let refreshing = Task { await rig.model.refresh() }
        await rig.sdk.waitUntilReadsHeld(1)
        let created = try await rig.model.create(draft("Late", tags: ["late"])).get()
        rig.sdk.releaseReads()
        await refreshing.value

        #expect(rig.model.feeds.map(\.id).contains(created.id), "the stale listing did not take the new feed away")
        #expect(rig.model.feeds.count == 3)
        #expect(await rig.cached()?.map(\.id).contains(created.id) == true, "and the cache the listing wrote was put right")
        let fresh = CustomFeedsModel(repository: rig.repository, pubky: viewer)
        await fresh.onAppear()
        #expect(fresh.feeds.map(\.id).contains(created.id), "a new model's first load shows it")
    }

    @Test func aListingOf404StartedBeforeAWriteDoesNotUndoItEither() async throws {
        let rig = Rig(seeded: false, stored: false)
        await rig.model.onAppear()
        #expect(rig.model.feeds.isEmpty)
        rig.sdk.holdReads()

        let refreshing = Task { await rig.model.refresh() }
        await rig.sdk.waitUntilReadsHeld(1)
        let created = try await rig.model.create(draft("First", tags: ["first"])).get()
        rig.sdk.releaseReads()
        await refreshing.value

        #expect(rig.model.feeds.map(\.id) == [created.id])
        #expect(await rig.cached()?.map(\.id) == [created.id], "the empty list the 404 cached is replaced")
        #expect(rig.model.phase == .loaded)
    }

    @Test func theWrittenListIsCached() async throws {
        let rig = Rig()
        await rig.model.onAppear()
        let created = try await rig.model.create(draft()).get()
        #expect(await rig.cached()?.map(\.id) == [miningID, bitcoinID, created.id])
        guard case .fresh(let cached) = await rig.repository.cached(viewer) else { Issue.record("expected the written list"); return }
        #expect(cached == rig.model.feeds)
    }

    // MARK: Upsert by the written id

    @Test func creatingTheSameFeedTwiceKeepsOneTab() async throws {
        let rig = Rig(seeded: false)
        let first = try await rig.model.create(draft("One", tags: ["same"])).get()
        let second = try await rig.model.create(draft("Two", tags: ["same"])).get()
        #expect(first.id == second.id, "the same config is the same file")
        #expect(rig.model.feeds.count == 1)
        #expect(rig.model.feeds.first?.name == "Two", "the second write's name")
    }

    @Test func anEditLandingOnAnotherFeedsIDLeavesOneTab() async throws {
        let rig = Rig(seeded: false)
        let a = try await rig.model.create(draft("A", tags: ["a"])).get()
        let b = try await rig.model.create(draft("B", tags: ["b"])).get()
        #expect(rig.model.feeds.map(\.id) == [a.id, b.id])

        var edit = CustomFeedDraft(feed: b)
        edit.tags = ["a"]
        edit.name = "B as A"
        let landed = try await rig.model.update(b, to: edit).get()

        #expect(landed.id == a.id, "the edit hashes to A's file")
        #expect(rig.model.feeds.map(\.id) == [a.id], "B's old row is gone and there is one row under the new id")
        #expect(rig.model.feeds.first?.name == "B as A", "the row is the feed as written")
        #expect(rig.sdk.writeCalls.map(\.method) == ["PUT", "PUT", "PUT", "DELETE", "DELETE"], "one PUT for the edit and public+private DELETEs for the old feed")
    }

    @Test func withoutAWriterNothingIsWritten() async {
        let model = CustomFeedsModel(repository: CustomFeedsRepository(sdk: FakePubkySDKClient(), cache: .inMemoryOnly()), pubky: viewer)
        #expect(await model.create(draft()) == .failure(.write(.notSignedIn)))
    }
}
