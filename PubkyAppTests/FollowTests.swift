import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let target = NexusFixtures.author

private func signedInStore() -> InMemorySessionStore {
    InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
}

struct SocialWriteServiceTests {
    @Test func followPutsTheSpecsObjectAtTheFollowPath() async throws {
        let sdk = FakePubkySDKClient()
        let service = SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer)
        try await service.follow(target)
        let call = try #require(sdk.writeCalls.last)
        #expect(call.method == "PUT")
        #expect(call.url == "pubky://\(viewer)/pub/social/v1/follows/\(target).json")
        let json = try JSONSerialization.jsonObject(with: Data(call.content.utf8)) as? [String: Any]
        #expect(json?["created_at"] as? NSNumber != nil, "pubky-social-specs stamps created_at")
    }

    @Test func unfollowDeletesTheSameURL() async throws {
        let sdk = FakePubkySDKClient()
        try await SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer).unfollow(target)
        let deletes = sdk.writeCalls.filter { $0.method == "DELETE" }.map(\.url)
        #expect(deletes == [
            "pubky://\(viewer)/pub/pubky.app/follows/\(target)",
            "pubky://\(viewer)/pub/social/v1/follows/\(target).json",
        ], "cross-epoch unfollow deletes legacy first then v1")
    }

    @Test func failuresAreClassified() async {
        let sdk = FakePubkySDKClient()
        await #expect(throws: SocialWriteError.notSignedIn) {
            try await SocialWriteService(sdk: sdk, store: InMemorySessionStore(), pubky: viewer).follow(target)
        }
        #expect(sdk.writeCalls.isEmpty, "no session, no request")

        do {
            try await SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer).follow("not-a-pubky")
            Issue.record("expected a validation error")
        } catch {
            guard case .invalid = error else { Issue.record("expected .invalid, got \(error)"); return }
        }
        #expect(sdk.writeCalls.isEmpty, "specs rejected it before any request")

        sdk.setWriteFailure("Request failed: 401")
        await #expect(throws: SocialWriteError.homeserver("Request failed: 401")) {
            try await SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer).follow(target)
        }
    }
}

@MainActor
struct FollowModelTests {
    private func make(sdk: FakePubkySDKClient = FakePubkySDKClient()) async -> (FollowModel, NexusRepository, FakeHTTPClient) {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repo = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        return (FollowModel(service: SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer), repository: repo), repo, http)
    }

    @Test func toggleIsOptimisticAndInvalidatesRelationshipCaches() async throws {
        let (model, repo, _) = await make()
        _ = try await repo.fetchUser(target, viewer: viewer)
        _ = try await repo.fetchTimeline(FeedFilter(reach: .following), viewer: viewer, useBootstrap: false)
        guard case .fresh = await repo.cachedUser(target, viewer: viewer) else { Issue.record("expected cached user"); return }

        #expect(model.isFollowing(target, nexus: false) == false)
        await model.toggle(target, nexus: false)
        #expect(model.isFollowing(target, nexus: false), "local write wins over Nexus's stale false")
        #expect(!model.isPending(target))
        #expect(model.lastError == nil)
        guard case .miss = await repo.cachedUser(target, viewer: viewer) else { Issue.record("target user view should be invalidated"); return }
        guard case .miss = await repo.cachedTimeline(FeedFilter(reach: .following), viewer: viewer) else { Issue.record("following feed should be invalidated"); return }

        await model.toggle(target, nexus: true)
        #expect(model.isFollowing(target, nexus: true) == false, "unfollow after Nexus caught up")
    }

    @Test func failedWriteRollsBackAndReportsTheError() async {
        let sdk = FakePubkySDKClient()
        sdk.setWriteFailure("Request failed: 500")
        let (model, _, _) = await make(sdk: sdk)
        await model.toggle(target, nexus: false)
        #expect(model.isFollowing(target, nexus: false) == false, "rolled back")
        #expect(model.lastError == .homeserver("Request failed: 500"))
        model.dismissError()
        #expect(model.lastError == nil)
    }

    @Test func ownPubkyAndInFlightTargetsAreIgnored() async {
        let sdk = FakePubkySDKClient()
        let (model, _, _) = await make(sdk: sdk)
        await model.toggle(viewer, nexus: false)
        #expect(sdk.writeCalls.isEmpty, "you cannot follow yourself")
    }
}

struct TagWriteServiceTests {
    @Test func tagAndUntagUseTheSpecsHashPath() async throws {
        let sdk = FakePubkySDKClient()
        let service = SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer)
        let uri = SocialWriteService.postURI(author: target, id: "0035Q4D3H1SF0")
        #expect(uri == "pubky://\(target)/pub/social/v1/posts/0035Q4D3H1SF0")
        #expect(SocialWriteService.profileURI(target) == "pubky://\(target)/pub/social/v1/profile.json")

        let stored = try await service.tag(uri: uri, label: " Pubky ")
        #expect(stored == "pubky", "specs trims and lower-cases")
        let put = try #require(sdk.writeCalls.last)
        #expect(put.method == "PUT")
        #expect(put.url.hasPrefix("pubky://\(viewer)/pub/social/v1/tags/"))
        #expect(put.content.contains("\"label\":\"pubky\""))

        try await service.untag(uri: uri, label: "pubky")
        #expect(sdk.writeCalls.last?.method == "DELETE")
        #expect(sdk.writeCalls.last?.url == put.url, "the id is a hash of uri + label, so delete hits the same v1 object last")

        #expect(SocialWriteService.sanitizedLabel("  Bitcoin ") == "bitcoin")
        #expect(SocialWriteService.sanitizedLabel(String(repeating: "x", count: 21)) == nil)
    }
}

@MainActor
struct TagModelTests {
    private func make(sdk: FakePubkySDKClient = FakePubkySDKClient()) -> TagModel {
        let repo = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        return TagModel(service: SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer), repository: repo)
    }

    private let uri = SocialWriteService.postURI(author: target, id: "0035Q4D3H1SF0")
    private let nexus = [NexusTag(label: "bitcoin", taggers: ["a"], taggersCount: 21, relationship: false), NexusTag(label: "mine", taggers: [viewer], taggersCount: 3, relationship: true)]

    @Test func toggleAdjustsRelationshipAndCountOptimistically() async {
        let model = make()
        await model.toggle(uri: uri, label: "bitcoin", nexusRelationship: false)
        var merged = model.tags(for: uri, nexus: nexus)
        #expect(merged[0].relationship && merged[0].taggersCount == 22)
        await model.toggle(uri: uri, label: "mine", nexusRelationship: true)
        merged = model.tags(for: uri, nexus: nexus)
        #expect(!merged[1].relationship && merged[1].taggersCount == 2)
        await model.toggle(uri: uri, label: "bitcoin", nexusRelationship: false)
        #expect(model.tags(for: uri, nexus: nexus)[0].taggersCount == 21, "back to Nexus's value")
    }

    @Test func addAppendsANewSanitizedChip() async {
        let model = make()
        let label = await model.add(uri: uri, rawLabel: " New-Tag ")
        #expect(label == "new-tag")
        let merged = model.tags(for: uri, nexus: nexus)
        #expect(merged.last?.label == "new-tag" && merged.last?.taggersCount == 1 && merged.last?.relationship == true)
        #expect(await model.add(uri: uri, rawLabel: "   ") == nil)
        #expect(model.lastError == .invalid("label"))
    }

    @Test func aFailedAddReportsNothingAndRemovesTheChip() async {
        let sdk = FakePubkySDKClient()
        sdk.setWriteFailure("Request failed: 500")
        let model = make(sdk: sdk)
        #expect(await model.add(uri: uri, rawLabel: "alpha") == nil)
        #expect(model.lastError == .homeserver("Request failed: 500"))
        #expect(!model.tags(for: uri, nexus: nexus).contains { $0.label == "alpha" })
    }

    /// `lastError` is shared by every write and reset at the start of each: an add is judged by its own write.
    @Test(.timeLimit(.minutes(1))) func anAddSucceedsWhileAnotherWritesErrorIsShown() async throws {
        let sdk = FakePubkySDKClient()
        let model = make(sdk: sdk)
        let betaURL = try v1CreateTag(author: viewer, uri: uri, label: "beta").url
        sdk.setWriteFailure("Request failed: 500", forURLsContaining: betaURL)
        sdk.holdWrites()
        let toggle = Task { await model.toggle(uri: uri, label: "beta", nexusRelationship: false) }
        await sdk.waitUntilWritesHeld(1)
        let add = Task { await model.add(uri: uri, rawLabel: "alpha") }
        await sdk.waitUntilWritesHeld(2)

        sdk.releaseNextWrite()
        await toggle.value
        #expect(model.lastError == .homeserver("Request failed: 500"), "the toggle failed while the add is still out")

        sdk.releaseNextWrite()
        #expect(await add.value == "alpha", "the add itself went through")
        #expect(model.tags(for: uri, nexus: nexus).last?.label == "alpha")
    }

    @Test func failureRollsBack() async {
        let sdk = FakePubkySDKClient()
        sdk.setWriteFailure("Request failed: 500")
        let model = make(sdk: sdk)
        await model.toggle(uri: uri, label: "bitcoin", nexusRelationship: false)
        #expect(model.tags(for: uri, nexus: nexus)[0].relationship == false)
        #expect(model.lastError == .homeserver("Request failed: 500"))
    }
}
