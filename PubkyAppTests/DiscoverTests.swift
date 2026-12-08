import Foundation
import Testing
@testable import PubkyApp

private func makeRepository(_ http: FakeHTTPClient, cache: NexusCache = .inMemoryOnly()) -> NexusRepository {
    NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: cache)
}

struct CustomFeedTests {
    @Test func parsesTheHomeserverEnvelopeIntoAFeedFilter() {
        let json = #"{"name":"Mining","icon":"pickaxe","created_at":1789000000000,"feed":{"tags":["mining","bitcoin"],"reach":"wot","sort":"popularity","layout":"columns","content":"image"}}"#
        let feed = CustomFeed.parse(id: "FEED1", json: json)
        #expect(feed?.name == "Mining")
        #expect(feed?.assetName == "IconPickaxe")
        #expect(feed?.filter.tags == ["mining", "bitcoin"])
        #expect(feed?.filter.reach == .network)
        #expect(feed?.filter.sort == .popularity)
        #expect(feed?.filter.kind == .images)
        #expect(feed?.createdAt == 1_789_000_000_000)
    }

    @Test func unknownValuesFallBackToDefaultsAndBadJSONIsDropped() {
        let feed = CustomFeed.parse(id: "x", json: #"{"name":"Odd","feed":{"reach":"galaxy","sort":"weird","content":"hologram"}}"#)
        #expect(feed?.filter == FeedFilter(reach: .all, sort: .recent, kind: .all))
        #expect(feed?.icon == nil && feed?.assetName == nil)
        #expect(CustomFeed.parse(id: "x", json: #"{"feed":{}}"#) == nil, "name is required")
        #expect(CustomFeed.parse(id: "x", json: "nope") == nil)
    }

    @Test func parseKeepsTheStoredConfig() throws {
        let json = #"{"name":"Odd","icon":"pickaxe","created_at":5,"feed":{"tags":["a","b"],"domain_tags":["x"],"reach":"followers","layout":"cards","sort":"popularity","content":"image"}}"#
        let feed = try #require(CustomFeed.parse(id: "FEED1", json: json))
        #expect(feed.config == CustomFeedConfig(tags: ["a", "b"], domainTags: ["x"], reach: "followers", layout: "cards", sort: "popularity", content: "image"), "every field as stored, the raw reach included")
        #expect(feed.filter.reach == .following, "the tab lists `followers` as Following")
        #expect(feed.filter.kind == .images)

        let bare = try #require(CustomFeed.parse(id: "FEED2", json: #"{"name":"Bare","feed":{}}"#))
        #expect(bare.config == CustomFeedConfig(tags: nil, domainTags: nil, reach: "", layout: "", sort: "", content: nil), "what the file lacks stays missing")
        #expect(bare.filter == FeedFilter(reach: .all, sort: .recent, kind: .all))

        let cached = try JSONDecoder().decode(CustomFeed.self, from: JSONEncoder().encode(feed))
        #expect(cached == feed, "the cache keeps the config")
        let old = #"{"id":"x","name":"Old","icon":null,"createdAt":1,"filter":{"reach":"all","sort":"recent","kind":"all","tags":[],"authorReplies":false,"bookmarks":false}}"#
        #expect((try? JSONDecoder().decode(CustomFeed.self, from: Data(old.utf8))) == nil, "an entry cached before the config was kept reads as a miss")
    }

    @Test func repositoryListsReadsSortsAndCaches() async throws {
        let sdk = FakePubkySDKClient()
        sdk.seedPublic(directory: CustomFeedsRepository.directory(for: SDKFixtures.pubky), files: NexusFixtures.customFeedFiles)
        let cache = NexusCache.inMemoryOnly()
        let repo = CustomFeedsRepository(sdk: sdk, cache: cache)
        let feeds = try await repo.fetch(SDKFixtures.pubky)
        #expect(feeds.map(\.name) == ["Mining", "Bitcoin"], "oldest first")
        guard case .fresh(let cached) = await repo.cached(SDKFixtures.pubky) else { Issue.record("expected cached feeds"); return }
        #expect(cached == feeds)

        let empty = try await CustomFeedsRepository(sdk: FakePubkySDKClient(), cache: .inMemoryOnly()).fetch(NexusFixtures.author)
        #expect(empty.isEmpty, "a missing feeds directory is an empty list")
    }
}

struct NotificationPresentationTests {
    private func notification(_ body: [String: Any], at timestamp: Int64 = 1) throws -> NexusNotification {
        try JSONDecoder().decode(NexusNotification.self, from: JSONSerialization.data(withJSONObject: ["timestamp": timestamp, "body": body]))
    }

    @Test func mapsTypesToCopyAndDestinations() throws {
        let a = NexusFixtures.author
        let follow = NotificationPresentation(try notification(["type": "follow", "followed_by": a]), actorName: "Sarah", viewer: SDKFixtures.pubky)
        #expect(follow.text == "Sarah followed you")
        #expect(follow.destination == .profile(pubky: a))

        let reply = NotificationPresentation(try notification(["type": "reply", "replied_by": a, "reply_uri": "pubky://\(a)/pub/pubky.app/posts/R1", "parent_post_uri": "pubky://\(SDKFixtures.pubky)/pub/pubky.app/posts/P1", "post_kind": "long"]), actorName: "John", viewer: SDKFixtures.pubky)
        #expect(reply.text == "John replied to your article")
        #expect(reply.destination == .post(author: SDKFixtures.pubky, id: "P1"), "replies open the parent thread")

        let deleted = NotificationPresentation(try notification(["type": "post_deleted", "deleted_by": a]), actorName: nil, viewer: SDKFixtures.pubky)
        #expect(deleted.text.hasSuffix("deleted a post"))
        #expect(deleted.destination == nil)

        let tagProfile = NotificationPresentation(try notification(["type": "tag_profile", "tagged_by": a, "tag_label": "x"]), actorName: "Anna", viewer: SDKFixtures.pubky)
        #expect(tagProfile.destination == .profile(pubky: SDKFixtures.pubky))

        let unknown = NotificationPresentation(try notification(["type": "invite_code"]), actorName: nil, viewer: SDKFixtures.pubky)
        #expect(unknown.text.contains("invite code"), "unknown types still render")
    }

    @MainActor
    @Test func modelLoadsHydratesActorsAndTracksUnread() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let suite = "NotificationsTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)
        defer { defaults?.removePersistentDomain(forName: suite) }
        let model = NotificationsModel(repository: makeRepository(http), pubky: SDKFixtures.pubky, defaults: defaults)
        await model.onAppear()
        #expect(model.phase == .loaded)
        #expect(model.items.count == 3)
        #expect(model.unreadCount == 3)
        #expect(model.actors[NexusFixtures.author]?.name == "Fixture Author")
        model.markSeen()
        #expect(model.unreadCount == 0)

        let again = NotificationsModel(repository: makeRepository(http), pubky: SDKFixtures.pubky, defaults: defaults)
        await again.onAppear()
        #expect(again.unreadCount == 0, "last seen persists")
        again.typeFilter = "follow"
        #expect(again.visible.count == 1)
    }
}

@MainActor
struct HotAndSearchModelTests {
    @Test func hotLoadsTagsUsersAndPostsForTheFilter() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let model = HotModel(repository: makeRepository(http), viewer: SDKFixtures.pubky)
        await model.onAppear()
        #expect(model.tagsPhase == .loaded)
        #expect(model.featured.map(\.label) == ["bitcoin", "keys", "pubky"])
        #expect(model.usersPhase == .loaded)
        #expect(model.users.count == 2)
        #expect(model.posts.filter.sort == .popularity)
        let hot = http.requests.compactMap(\.url).first { $0.path.hasSuffix("/v1/tags/hot") }
        let items = hot.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems } ?? []
        #expect(items.contains(URLQueryItem(name: "timeframe", value: "this_month")))
        #expect(!items.contains { $0.name == "reach" }, "reach=all omits the parameter")

        await model.apply(filter: HotFilter(reach: .friends, timeframe: .today))
        let latest = http.requests.compactMap(\.url).last { $0.path.hasSuffix("/v1/tags/hot") }
        let latestItems = latest.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems } ?? []
        #expect(latestItems.contains(URLQueryItem(name: "reach", value: "friends")))
        #expect(latestItems.contains(URLQueryItem(name: "timeframe", value: "today")))
    }

    /// Hot tags and influencers answer with a label / a name that says which timeframe asked.
    private static func hotNexus() -> FakeHTTPClient {
        FakeHTTPClient { request in
            guard let url = request.url else { return .http(status: 404, body: Data()) }
            let timeframe = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "timeframe" }?.value ?? ""
            if url.path.hasSuffix("/v1/tags/hot") {
                return .http(status: 200, body: NexusFixtures.data([["label": "tag-\(timeframe)", "taggers_id": [], "tagged_count": 1, "taggers_count": 1]]))
            }
            if url.path.hasSuffix("/v1/stream/users"), url.query?.contains("influencers") == true {
                return .http(status: 200, body: NexusFixtures.data([NexusFixtures.userJSON(id: NexusFixtures.author, name: "user-\(timeframe)")]))
            }
            return NexusFixtures.responder()(request)
        }
    }

    @Test(.timeLimit(.minutes(1))) func hotResultsForAFilterTheUserLeftDoNotOverwriteTheNewOnes() async {
        let http = Self.hotNexus()
        let model = HotModel(repository: makeRepository(http), viewer: SDKFixtures.pubky)
        // The default filter's tags and users are still out when the user picks "Today".
        http.hold { $0.url?.query?.contains("timeframe=this_month") == true }
        let first = Task { await model.onAppear() }
        await http.waitUntilHeld(2)

        await model.apply(filter: HotFilter(reach: .all, timeframe: .today))
        #expect(model.tags.map(\.label) == ["tag-today"])
        #expect(model.users.map(\.details.name) == ["user-today"])

        http.releaseHeld()
        await first.value
        #expect(model.tags.map(\.label) == ["tag-today"], "the answer for the filter that was left is dropped")
        #expect(model.users.map(\.details.name) == ["user-today"])
        #expect(model.tagsPhase == .loaded && model.usersPhase == .loaded)
        #expect(model.filter.timeframe == .today)
    }

    @Test func searchGroupsTagsPeopleAndPostsAndRemembersQueries() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let suite = "SearchTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)
        defer { defaults?.removePersistentDomain(forName: suite) }
        let model = SearchModel(repository: makeRepository(http), viewer: SDKFixtures.pubky, defaults: defaults)
        model.query = "Bit"
        await model.submit()
        let results = model.results
        #expect(results?.tags == ["bitcoin"], "tag prefixes are matched lower-cased")
        #expect(results?.people.map(\.name) == ["Fixture Author"])
        #expect(results?.posts.map(\.details.id) == ["0035Q4D3H1SF0"])
        #expect(model.recent == ["Bit"])

        model.query = "keys"
        await model.submit()
        model.query = "bit"
        await model.submit()
        #expect(model.recent == ["bit", "keys"], "case-insensitive dedupe, newest first")
        #expect(SearchModel(repository: makeRepository(http), viewer: SDKFixtures.pubky, defaults: defaults).recent == ["bit", "keys"])

        model.query = ""
        model.queryChanged()
        #expect(model.results == nil)
    }

    @Test func tagModeCollectsChipsAndLoadsPeopleCollectionsAndPosts() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let model = SearchModel(repository: makeRepository(http), viewer: SDKFixtures.pubky, defaults: nil)
        await model.addTag("#Bitcoin")
        #expect(model.selectedTags == ["bitcoin"], "chips are lower-case without the hash")
        #expect(model.isTagMode)
        #expect(model.query.isEmpty, "the field clears after adding a chip")
        #expect(model.tagPeople.map(\.name) == ["Fixture Author"])
        #expect(model.tagCollections.map(\.details.kind) == ["collection"])
        #expect(model.tagPosts?.phase == .loaded)
        let stream = http.requests.compactMap(\.url).last { $0.path.hasSuffix("/v1/stream/posts") && URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems?.contains { $0.name == "kind" } == false }
        #expect(URLComponents(url: stream!, resolvingAgainstBaseURL: false)?.queryItems?.contains(URLQueryItem(name: "tags", value: "bitcoin")) == true)
        #expect(model.recent == ["#bitcoin"])

        model.query = "keys"
        await model.submit()
        #expect(model.selectedTags == ["bitcoin", "keys"], "in tag mode, Return adds another chip")
        let combined = http.requests.compactMap(\.url).last { $0.path.hasSuffix("/v1/search/users/by_tags") }
        #expect(URLComponents(url: combined!, resolvingAgainstBaseURL: false)?.queryItems?.contains(URLQueryItem(name: "tags", value: "bitcoin,keys")) == true)

        await model.addTag("bitcoin")
        #expect(model.selectedTags == ["bitcoin", "keys"], "duplicates are ignored")
        await model.removeTag("bitcoin")
        #expect(model.selectedTags == ["keys"])
        await model.removeTag("keys")
        #expect(!model.isTagMode && model.tagPosts == nil, "removing the last chip leaves tag mode")
    }
}

private func isPostSearch(_ request: URLRequest) -> Bool { request.url?.path.hasSuffix("/v1/search/posts/by_content") == true }
private func isAnySearch(_ request: URLRequest) -> Bool { request.url?.path.contains("/v1/search/") == true }

@MainActor
struct SearchModelTests {
    private func makeModel(_ http: FakeHTTPClient, sleep: @escaping DebounceSleep) -> SearchModel {
        SearchModel(repository: makeRepository(http), viewer: SDKFixtures.pubky, defaults: nil, sleep: sleep)
    }

    /// `SearchView` calls `queryChanged()` whenever `query` changes, `recall` setting it from code included.
    @Test(.timeLimit(.minutes(1))) func recallingARecentSearchSearchesOnce() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let model = makeModel(http) { _ in }
        await model.recall("bit")
        #expect(model.results?.query == "bit")

        model.queryChanged()
        await model.awaitIdle()
        #expect(http.requests.filter(isPostSearch).count == 1, "the field's report of the change schedules nothing")
        #expect(!model.isSearching)
    }

    @Test(.timeLimit(.minutes(1))) func theFieldReportingARecalledQueryLeavesTheSearchInFlightAlone() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let model = makeModel(http) { _ in }
        http.hold(matching: isPostSearch)
        let recalling = Task { await model.recall("bit") }
        await http.waitUntilHeld(1)
        #expect(model.isSearching)

        model.queryChanged()
        #expect(model.isSearching, "not cancelled, not restarted")
        http.releaseHeld()
        await recalling.value
        await model.awaitIdle()
        #expect(model.results?.posts.map(\.details.id) == ["0035Q4D3H1SF0"])
        #expect(model.error == nil)
        #expect(http.requests.filter(isPostSearch).count == 1)
    }

    @Test(.timeLimit(.minutes(1))) func typingStillSearchesAfterTheDebounceAndCoalescesKeystrokes() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let sleeper = ManualSleeper()
        let model = makeModel(http, sleep: sleeper.sleep)
        for text in ["b", "bi", "bit"] {
            model.query = text
            model.queryChanged()
        }
        await sleeper.waitUntilRequested(3)
        #expect(sleeper.requested == Array(repeating: SearchModel.debounce, count: 3))
        #expect(sleeper.waiting == 1, "the earlier keystrokes' waits were cancelled")
        #expect(http.requests.filter(isAnySearch).isEmpty, "nothing is searched inside the debounce window")

        sleeper.fire()
        await model.awaitIdle()
        #expect(http.requests.filter(isPostSearch).count == 1, "one search, for the last text")
        #expect(model.results?.query == "bit")

        // Typing on and deleting back to the searched text searches again: the keystroke in between superseded it.
        model.query = "bitc"
        model.queryChanged()
        model.query = "bit"
        model.queryChanged()
        await sleeper.waitUntilRequested(5)
        sleeper.fire()
        await model.awaitIdle()
        #expect(http.requests.filter(isPostSearch).count == 2)
    }

    /// Typing while a lookup is out cancels it; `NexusError.cancelled` is not a failure to report.
    @Test(.timeLimit(.minutes(1))) func aSearchThatIsReplacedIsNotANetworkError() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let model = makeModel(http) { _ in }
        http.hold(matching: isAnySearch)
        model.query = "bit"
        model.queryChanged()
        await http.waitUntilHeld(1)

        // Return replaces the search that typing started, for the same text.
        let submitting = Task { await model.submit() }
        await http.waitUntilHeld(3)
        http.releaseHeld()
        await submitting.value
        await model.awaitIdle()

        #expect(model.error == nil, "the replaced search's cancelled lookups are not a failure")
        #expect(model.results?.query == "bit")
        #expect(model.results?.posts.map(\.details.id) == ["0035Q4D3H1SF0"])
        #expect(!model.isSearching)
    }

    @Test(.timeLimit(.minutes(1))) func aSearchThatFailsForRealStillShowsTheError() async {
        let model = makeModel(FakeHTTPClient { _ in .failure }) { _ in }
        model.query = "bit"
        await model.submit()
        #expect(model.error == .network)
        #expect(!model.isSearching)
    }
}
