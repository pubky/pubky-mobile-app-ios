import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let ana = NexusFixtures.author
private let ben = "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"
private let cat = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"

/// What the fake Nexus answers.
private struct Scenario: Sendable {
    /// The starter-pack ids, in Nexus's order.
    var ids = [ana, ben, cat]
    /// Whom the viewer follows, as `relationship.following` says.
    var followed: Set<String> = []
    /// The profile tags of each user, in order.
    var tags: [String: [String]] = [:]
}

private func userJSON(_ id: String, _ scenario: Scenario) -> [String: Any] {
    var object = NexusFixtures.userJSON(id: id, name: "User \(id.prefix(4))")
    object["relationship"] = ["following": scenario.followed.contains(id), "followed_by": false] as [String: Any]
    object["tags"] = (scenario.tags[id] ?? []).map { ["label": $0, "taggers": [ana], "taggers_count": 1, "relationship": false] as [String: Any] }
    return object
}

/// The starter-pack ids, `users/by_ids` (answered in the reverse of the order asked, so the model has to restore it)
/// and the influencers stream.
private func responder(_ scenario: Scenario) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
    { request in
        guard let path = request.url?.path else { return .http(status: 404, body: Data()) }
        if path.hasSuffix("/v1/stream/users/ids") {
            return .http(status: 200, body: NexusFixtures.data(scenario.ids))
        }
        if path.hasSuffix("/v1/stream/users/by_ids") {
            let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            let asked = body?["user_ids"] as? [String] ?? []
            return .http(status: 200, body: NexusFixtures.data(asked.reversed().map { userJSON($0, scenario) }))
        }
        if path.hasSuffix("/v1/stream/users") {
            return .http(status: 200, body: NexusFixtures.data(scenario.ids.map { userJSON($0, scenario) }))
        }
        return .http(status: 404, body: Data())
    }
}

@MainActor
private struct Rig {
    let http: FakeHTTPClient
    let sdk: FakePubkySDKClient
    let model: SuggestionsModel
    let follows: FollowModel

    init(_ scenario: Scenario = Scenario(), http: FakeHTTPClient? = nil) {
        let http = http ?? FakeHTTPClient(responder(scenario))
        let sdk = FakePubkySDKClient()
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        self.http = http
        self.sdk = sdk
        model = SuggestionsModel(viewer: viewer, nexus: repository)
        follows = FollowModel(service: SocialWriteService(sdk: sdk, store: store, pubky: viewer), repository: repository)
    }

    func requests(endingWith suffix: String) -> [URLRequest] {
        http.requests.filter { $0.url?.path.hasSuffix(suffix) == true }
    }

    /// The query of a request, by name.
    func query(_ request: URLRequest) -> [String: String] {
        let items = request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems } ?? []
        return Dictionary(items.compactMap { item in item.value.map { (item.name, $0) } }, uniquingKeysWith: { first, _ in first })
    }

    func body(_ request: URLRequest) -> [String: Any] {
        request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? [:]
    }

    /// The follows the homeserver saw, in order.
    var followPuts: [String] {
        sdk.writeCalls.filter { $0.method == "PUT" && $0.url.contains("/follows/") }.map {
            let last = String($0.url.split(separator: "/").last ?? "")
            return last.hasSuffix(".json") ? String(last.dropLast(5)) : last
        }
    }
}

/// The follow suggestions (web `useStarterPackSuggestions`, `useFollowAll`).
@MainActor
struct SuggestionsModelTests {
    // MARK: Loading

    @Test func interestsAskTheStarterPackThenHydrateInItsOrder() async throws {
        let rig = Rig(Scenario(tags: [ana: ["pubky", "Bitcoin", "music"]]))
        #expect(rig.model.phase == .idle)
        await rig.model.load(interests: ["music", "bitcoin"])

        let idsRequest = try #require(rig.requests(endingWith: "/v1/stream/users/ids").first)
        #expect(rig.query(idsRequest) == ["source": "starter_pack", "tags": "music,bitcoin", "viewer_id": viewer, "limit": "10"], "the tags in the order picked")
        let byIDs = try #require(rig.requests(endingWith: "/v1/stream/users/by_ids").first)
        #expect(byIDs.httpMethod == "POST")
        let body = rig.body(byIDs)
        #expect(body["user_ids"] as? [String] == [ana, ben, cat])
        #expect(body["viewer_id"] as? String == viewer && body["depth"] as? Int == 0)
        #expect(rig.http.requests.count == 2)

        #expect(rig.model.phase == .loaded)
        #expect(rig.model.suggestions.map(\.id) == [ana, ben, cat], "Nexus's order, though by_ids answered in another")
        #expect(rig.model.suggestions.first?.matchingTags == ["bitcoin", "music"], "the user's tags that are interests, in the user's order")
        #expect(rig.model.suggestions.last?.matchingTags.isEmpty == true)
    }

    @Test func noInterestsSuggestTheMostActiveThisMonth() async throws {
        let rig = Rig(Scenario(ids: [ana, ben]))
        await rig.model.load(interests: [])

        #expect(rig.requests(endingWith: "/v1/stream/users/ids").isEmpty, "no starter pack without interests")
        let request = try #require(rig.requests(endingWith: "/v1/stream/users").first)
        #expect(rig.query(request) == ["source": "influencers", "timeframe": "this_month", "viewer_id": viewer, "limit": "10"])
        #expect(rig.http.requests.count == 1)
        #expect(rig.model.suggestions.map(\.id) == [ana, ben])
        #expect(rig.model.suggestions.allSatisfy { $0.matchingTags.isEmpty })
    }

    @Test func theViewerAndFollowedUsersAreLeftOut() async throws {
        let rig = Rig(Scenario(ids: [viewer, ana, ben, cat], followed: [ben]))
        await rig.model.load(interests: ["bitcoin"])
        #expect(rig.model.suggestions.map(\.id) == [ana, cat])

        let influencers = Rig(Scenario(ids: [ana, ben, viewer, cat], followed: [ana]))
        await influencers.model.load(interests: [])
        #expect(influencers.model.suggestions.map(\.id) == [ben, cat], "the fallback stream is filtered the same way")
    }

    @Test func matchingTagsAreTheUsersInTheirOrderAtMostTwo() {
        let tags = ["pubky", "Bitcoin", "music", "bitcoin", "art"]
        #expect(SuggestionsModel.matchingTags(tags, interests: ["art", "bitcoin", "music"]) == ["bitcoin", "music"], "the user's order, two at most")
        #expect(SuggestionsModel.matchingTags(tags, interests: ["art", "bitcoin", "music"], max: 3) == ["bitcoin", "music", "art"])
        #expect(SuggestionsModel.matchingTags(tags, interests: ["BITCOIN"]) == ["bitcoin"], "canonical, once")
        #expect(SuggestionsModel.matchingTags(tags, interests: ["nostr"]).isEmpty)
        #expect(SuggestionsModel.matchingTags([], interests: ["bitcoin"]).isEmpty)
        #expect(SuggestionsModel.matchingTags(tags, interests: []).isEmpty)
    }

    @Test func theSameInterestsDoNotLoadAgain() async throws {
        let rig = Rig()
        await rig.model.load(interests: ["bitcoin", "music"])
        await rig.model.load(interests: ["bitcoin", "music"])
        #expect(rig.requests(endingWith: "/v1/stream/users/ids").count == 1)
        #expect(rig.model.phase == .loaded && rig.model.suggestions.count == 3)
    }

    @Test func newInterestsLoadAgain() async throws {
        let rig = Rig()
        await rig.model.load(interests: ["bitcoin"])
        await rig.model.load(interests: ["bitcoin", "music"])
        await rig.model.load(interests: ["music", "bitcoin"])
        let tags = rig.requests(endingWith: "/v1/stream/users/ids").map { rig.query($0)["tags"] }
        #expect(tags == ["bitcoin", "bitcoin,music", "music,bitcoin"], "the order is part of the request, so a new order loads again")
    }

    @Test func aFailedLoadIsFailedNotEmpty() async throws {
        let failing = FakeHTTPClient { _ in .failure }
        let rig = Rig(http: failing)
        await rig.model.load(interests: ["bitcoin"])
        #expect(rig.model.phase == .failed && rig.model.suggestions.isEmpty)

        await rig.model.load(interests: ["bitcoin"])
        #expect(failing.requests.count == 2, "a failed load is tried again, not remembered")
    }

    // MARK: Follow all

    @Test func followAllFollowsTheUnfollowedOneByOne() async throws {
        let rig = Rig(Scenario(ids: [ana, ben]))
        await rig.model.load(interests: ["bitcoin"])
        #expect(rig.model.unfollowed(rig.follows).count == 2)

        let summary = await rig.model.followAll(rig.follows)
        #expect(summary?.message == "Following 2 people" && summary?.isError == false)
        #expect(rig.followPuts == [ana, ben], "one PUT each, in the list's order")
        #expect(rig.follows.isFollowing(ana, nexus: false) && rig.follows.isFollowing(ben, nexus: false))
        #expect(rig.model.unfollowed(rig.follows).isEmpty)
        #expect(!rig.model.isFollowingAll && rig.model.progress.completed == 0 && rig.model.progress.total == 0)
    }

    @Test(.timeLimit(.minutes(1))) func followAllRunsOneFollowAtATime() async throws {
        let rig = Rig(Scenario(ids: [ana, ben]))
        await rig.model.load(interests: ["bitcoin"])
        rig.sdk.holdWrites()
        let running = Task { await rig.model.followAll(rig.follows) }

        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.followPuts == [ana], "the second follow waits for the first")
        #expect(rig.model.isFollowingAll && rig.model.progress.completed == 0 && rig.model.progress.total == 2)
        rig.sdk.releaseNextWrite()
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.followPuts == [ana, ben])
        #expect(rig.model.progress.completed == 1)
        rig.sdk.releaseWrites()
        let summary = await running.value
        #expect(summary?.message == "Following 2 people")
    }

    @Test func followAllWithAFailureSaysHowMany() async throws {
        let rig = Rig(Scenario(ids: [ana, ben]))
        await rig.model.load(interests: ["bitcoin"])
        rig.sdk.failNextWrites(1, forURLsContaining: "/follows/\(ben)")
        let summary = await rig.model.followAll(rig.follows)

        #expect(summary?.message == "Followed 1 of 2 people, 1 failed" && summary?.isError == false, "a warning, not an error")
        #expect(rig.follows.isFollowing(ana, nexus: false) && !rig.follows.isFollowing(ben, nexus: false), "the refused follow was rolled back")
        #expect(rig.follows.lastError == nil, "one summary, not a banner for the follow that failed")
        #expect(rig.model.unfollowed(rig.follows).map(\.id) == [ben])
    }

    @Test func followAllFailingEverywhere() async throws {
        let rig = Rig(Scenario(ids: [ana, ben]))
        await rig.model.load(interests: ["bitcoin"])
        rig.sdk.setWriteFailure("Request failed: 503")
        let summary = await rig.model.followAll(rig.follows)

        #expect(summary?.message == "Failed to follow suggested people" && summary?.isError == true)
        #expect(rig.model.unfollowed(rig.follows).count == 2 && rig.follows.lastError == nil)
        #expect(!rig.model.isFollowingAll)
    }

    @Test func followAllSkipsTheAlreadyFollowed() async throws {
        let rig = Rig(Scenario(ids: [ana, ben]))
        await rig.model.load(interests: ["bitcoin"])
        await rig.follows.toggle(ana, nexus: false)
        #expect(rig.model.unfollowed(rig.follows).map(\.id) == [ben], "the follow made on its card counts")

        let summary = await rig.model.followAll(rig.follows)
        #expect(summary?.message == "Following 1 person")
        #expect(rig.followPuts == [ana, ben], "ana once, from her card; Follow all only did ben")
    }

    @Test func followAllWithNothingToFollowDoesNothing() async throws {
        let rig = Rig(Scenario(ids: [ana]))
        #expect(await rig.model.followAll(rig.follows) == nil, "nothing loaded")
        await rig.model.load(interests: ["bitcoin"])
        await rig.follows.toggle(ana, nexus: false)
        let writes = rig.sdk.writeCalls.count
        #expect(await rig.model.followAll(rig.follows) == nil)
        #expect(rig.sdk.writeCalls.count == writes)
    }

    @Test func aFollowedCardStaysListed() async throws {
        let rig = Rig(Scenario(ids: [ana, ben]))
        await rig.model.load(interests: ["bitcoin"])
        await rig.follows.toggle(ana, nexus: false)
        _ = await rig.model.followAll(rig.follows)
        #expect(rig.model.suggestions.map(\.id) == [ana, ben], "the list is filtered when it loads, not as people are followed")
    }

    @Test func followAllSummaryIsTheWebsCopy() {
        #expect(SuggestionsModel.followAllSummary(followed: 1, failed: 0) == ("Following 1 person", false))
        #expect(SuggestionsModel.followAllSummary(followed: 2, failed: 0) == ("Following 2 people", false))
        #expect(SuggestionsModel.followAllSummary(followed: 1, failed: 1) == ("Followed 1 of 2 people, 1 failed", false))
        #expect(SuggestionsModel.followAllSummary(followed: 3, failed: 2) == ("Followed 3 of 5 people, 2 failed", false))
        #expect(SuggestionsModel.followAllSummary(followed: 0, failed: 2) == ("Failed to follow suggested people", true))
    }
}
