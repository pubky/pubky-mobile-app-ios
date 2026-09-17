import Foundation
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
        #expect(call.url == "pubky://\(viewer)/pub/pubky.app/follows/\(target)")
        let json = try JSONSerialization.jsonObject(with: Data(call.content.utf8)) as? [String: Any]
        #expect(json?["created_at"] as? NSNumber != nil, "pubky-app-specs stamps created_at")
    }

    @Test func unfollowDeletesTheSameURL() async throws {
        let sdk = FakePubkySDKClient()
        try await SocialWriteService(sdk: sdk, store: signedInStore(), pubky: viewer).unfollow(target)
        #expect(sdk.writeCalls.last?.method == "DELETE")
        #expect(sdk.writeCalls.last?.url == "pubky://\(viewer)/pub/pubky.app/follows/\(target)")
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
        guard case .fresh = await repo.cachedUser(target) else { Issue.record("expected cached user"); return }

        #expect(model.isFollowing(target, nexus: false) == false)
        await model.toggle(target, nexus: false)
        #expect(model.isFollowing(target, nexus: false), "local write wins over Nexus's stale false")
        #expect(!model.isPending(target))
        #expect(model.lastError == nil)
        guard case .miss = await repo.cachedUser(target) else { Issue.record("target user view should be invalidated"); return }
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
