import Foundation
import Testing
@testable import PubkyApp

struct NexusModelsTests {
    @Test func decodesPostFromNexusShape() throws {
        let data = NexusFixtures.data(NexusFixtures.postJSON(id: "P1", content: "hi", indexedAt: 42, kind: "image", attachments: [NexusFixtures.fileURI], replies: 3, tags: [("pubky", 2)]))
        let post = try JSONDecoder().decode(NexusPost.self, from: data)
        #expect(post.details.compositeID == "\(NexusFixtures.author):P1")
        #expect(post.details.indexedAt == 42)
        #expect(post.details.attachments == [NexusFixtures.fileURI])
        #expect(post.counts.replies == 3)
        #expect(post.tags.first?.taggersCount == 2)
        #expect(post.relationships.replied == nil)
        #expect(post.bookmark == nil)
    }

    @Test func decodesFileURLsAsStringOrObject() throws {
        let asString = try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(NexusFixtures.fileJSON(urlsAsString: true)))
        let asObject = try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(NexusFixtures.fileJSON(urlsAsString: false)))
        #expect(asString.urls == asObject.urls)
        #expect(asString.urls.feed == "\(NexusFixtures.author)/0035Q2WK2N3QG/feed")

        // Non-image files carry null feed/small variants (seen on production for audio/mpeg).
        var audio = NexusFixtures.fileJSON(urlsAsString: true)
        audio["content_type"] = "audio/mpeg"
        audio["urls"] = "{\"main\":\"o/f/main\",\"feed\":null,\"small\":null}"
        let decodedAudio = try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(audio))
        #expect(decodedAudio.urls.feed == nil)
        #expect(decodedAudio.urls.feedOrMain == "o/f/main")
        #expect(asString.isImage)
        #expect(asString.createdAt == 1_789_504_886_490_000)
    }

    @Test func lossyArrayDropsOnlyTheBrokenElements() throws {
        let json = """
        [\(String(decoding: NexusFixtures.data(NexusFixtures.userJSON(id: "a", name: "A")), as: UTF8.self)), {"details": "broken"}, 42, \(String(decoding: NexusFixtures.data(NexusFixtures.userJSON(id: "b", name: "B")), as: UTF8.self))]
        """
        let users = try JSONDecoder().decode(LossyArray<NexusUser>.self, from: Data(json.utf8)).elements
        #expect(users.map(\.details.id) == ["a", "b"])
    }

    @Test func decodesUserAndOptionalSocialGraphStatus() throws {
        let user = try JSONDecoder().decode(NexusUser.self, from: NexusFixtures.data(NexusFixtures.userJSON(id: "u", name: "N")))
        #expect(user.details.id == "u")
        #expect(user.relationship.following)
        #expect(user.socialGraphStatus == nil)
    }

    @Test func timelinePostRoundTripsThroughCodable() throws {
        let post = try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(NexusFixtures.postJSON(id: "P", content: "c", indexedAt: 1)))
        let item = TimelinePost(post: post, author: nil, attachments: [])
        let data = try JSONEncoder().encode(TimelinePage(posts: [item]))
        #expect(try JSONDecoder().decode(TimelinePage.self, from: data).posts.first?.id == item.id)
    }
}

struct NexusEndpointsTests {
    let endpoints = NexusEndpoints(configuration: .production)

    @Test func streamURLEmitsOnlyPresentParameters() throws {
        var query = PostStreamQuery(source: .following)
        query.observerID = "obs"
        query.viewerID = "view"
        query.end = 123
        let url = endpoints.postStream(query)
        let items = try #require(URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems)
        #expect(url.path == "/v0/stream/posts")
        #expect(items.map(\.name) == ["source", "observer_id", "viewer_id", "sorting", "limit", "end"])
        var older = PostStreamQuery(source: .all)
        older.start = 999
        let olderItems = try #require(URLComponents(url: endpoints.postStream(older), resolvingAgainstBaseURL: false)?.queryItems)
        #expect(olderItems.first { $0.name == "start" }?.value == "999")
        #expect(items.first { $0.name == "source" }?.value == "following")
        #expect(items.first { $0.name == "limit" }?.value == "10")
    }

    @Test func repliesQueryCarriesAuthorPostAndOrder() throws {
        var query = PostStreamQuery(source: .postReplies)
        query.authorID = "a"
        query.postID = "p"
        query.order = .ascending
        let items = try #require(URLComponents(url: endpoints.postStream(query), resolvingAgainstBaseURL: false)?.queryItems)
        #expect(items.first { $0.name == "source" }?.value == "post_replies")
        #expect(items.first { $0.name == "author_id" }?.value == "a")
        #expect(items.first { $0.name == "post_id" }?.value == "p")
        #expect(items.first { $0.name == "order" }?.value == "ascending")
    }

    @Test func postUserAndCDNURLs() {
        #expect(endpoints.postView(author: "a", postID: "p", viewerID: "v").absoluteString == "https://nexus.pubky.app/v0/post/a/p?viewer_id=v")
        #expect(endpoints.postView(author: "a", postID: "p", viewerID: nil).absoluteString == "https://nexus.pubky.app/v0/post/a/p")
        #expect(endpoints.userDetails("u").absoluteString == "https://nexus.pubky.app/v0/user/u/details")
        #expect(endpoints.bootstrap("u").absoluteString == "https://nexus.pubky.app/v0/bootstrap/u")
        #expect(endpoints.usersByIDs.absoluteString == "https://nexus.pubky.app/v0/stream/users/by_ids")
        #expect(endpoints.avatarURL(pubky: "u", indexedAt: 7).absoluteString == "https://nexus.pubky.app/static/avatar/u?v=7")
        #expect(endpoints.fileURL(relativePath: "owner/file/feed").absoluteString == "https://nexus.pubky.app/static/files/owner/file/feed")
    }
}

struct NexusCacheTests {
    final class Clock: @unchecked Sendable {
        var now = Date(timeIntervalSince1970: 1_000_000)
    }

    @Test func freshThenStaleByTTL() async {
        let clock = Clock()
        let cache = NexusCache.inMemoryOnly(now: { clock.now })
        await cache.write(["a"], key: "k")

        guard case .fresh(let v1) = await cache.localFirst([String].self, key: "k", ttl: .seconds(60)) else { Issue.record("expected fresh"); return }
        #expect(v1 == ["a"])

        clock.now = clock.now.addingTimeInterval(61)
        guard case .stale(let v2) = await cache.localFirst([String].self, key: "k", ttl: .seconds(60)) else { Issue.record("expected stale"); return }
        #expect(v2 == ["a"])

        await cache.remove(key: "k")
        guard case .miss = await cache.localFirst([String].self, key: "k", ttl: .seconds(60)) else { Issue.record("expected miss"); return }
    }

    @Test func persistsToDiskAcrossInstances() async {
        let directory = FileManager.default.temporaryDirectory.appending(path: "nexus-cache-test-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }
        let first = NexusCache(directory: directory)
        await first.write(TimelinePage(posts: []), key: "page")

        let second = NexusCache(directory: directory)
        let entry = await second.read(TimelinePage.self, key: "page")
        #expect(entry?.value == TimelinePage(posts: []))
    }
}

struct NexusRepositoryTests {
    private func makeRepository(http: FakeHTTPClient) -> NexusRepository {
        NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    }

    private func requestPaths(_ http: FakeHTTPClient) -> [String] {
        http.requests.compactMap { $0.url?.path }
    }

    @Test func fetchTimelineHydratesAuthorsAndFilesAndCaches() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repo = makeRepository(http: http)

        let page = try await repo.fetchTimeline(FeedFilter(reach: .following), viewer: SDKFixtures.pubky, useBootstrap: true)
        #expect(page.posts.count == 6)
        #expect(page.posts[0].author?.name == "Fixture Author")
        #expect(page.posts[1].attachments.first?.urls.feed == "\(NexusFixtures.author)/0035Q2WK2N3QG/feed")
        #expect(page.posts[2].author?.name == "Satoshi")

        let paths = requestPaths(http)
        #expect(paths.contains { $0.hasSuffix("/v0/bootstrap/\(SDKFixtures.pubky)") }, "cold following feed tries bootstrap first")
        #expect(paths.filter { $0.hasSuffix("/v0/stream/users/by_ids") }.count == 1, "authors are hydrated in one batch")
        #expect(paths.filter { $0.hasSuffix("/v0/files/by_ids") }.count == 2, "one batch for the page, one for the reposted originals")

        guard case .fresh(let cached) = await repo.cachedTimeline(FeedFilter(reach: .following), viewer: SDKFixtures.pubky) else { Issue.record("expected fresh cache"); return }
        #expect(cached == page)
    }

    @Test func hydrationReusesFreshUserCache() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repo = makeRepository(http: http)
        _ = try await repo.fetchTimeline(FeedFilter(reach: .all), viewer: SDKFixtures.pubky, useBootstrap: false)
        let before = requestPaths(http).filter { $0.hasSuffix("/users/by_ids") }.count

        _ = try await repo.fetchMoreTimeline(FeedFilter(reach: .all), viewer: SDKFixtures.pubky, before: 1, skip: 3)
        #expect(requestPaths(http).filter { $0.hasSuffix("/users/by_ids") }.count == before, "no user request when all authors are cached")
    }

    @Test func fetchPostAndRepliesCache() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repo = makeRepository(http: http)
        let post = try await repo.fetchPost(author: NexusFixtures.author, postID: "0035Q4D3H1SF0", viewer: SDKFixtures.pubky)
        #expect(post.post.counts.replies == 2)
        guard case .fresh = await repo.cachedPost(post.id, viewer: SDKFixtures.pubky) else { Issue.record("expected cached post"); return }

        let replies = try await repo.fetchReplies(author: NexusFixtures.author, postID: "0035Q4D3H1SF0", viewer: SDKFixtures.pubky)
        #expect(replies.posts.map(\.details.content) == ["First reply.", "Second reply."])
        guard case .fresh = await repo.cachedReplies(post.id, viewer: SDKFixtures.pubky) else { Issue.record("expected cached replies"); return }
    }

    @Test func notFoundAndNetworkErrorsAreTyped() async {
        let repo = makeRepository(http: FakeHTTPClient(status: 404, body: Data()))
        await #expect(throws: NexusError.notFound) { try await repo.fetchPost(author: "a", postID: "p", viewer: nil) }

        let offline = makeRepository(http: FakeHTTPClient { _ in .failure })
        await #expect(throws: NexusError.network) { try await offline.fetchTimeline(FeedFilter(reach: .all), viewer: "v", useBootstrap: false) }
    }
}

@MainActor
struct HomeTimelineModelTests {
    private func make(http: FakeHTTPClient, cache: NexusCache = .inMemoryOnly()) -> (HomeTimelineModel, NexusRepository) {
        let repo = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: cache)
        return (HomeTimelineModel(repository: repo, viewer: SDKFixtures.pubky), repo)
    }

    @Test func coldStartLoadsThenShowsPosts() async {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let (model, _) = make(http: http)
        #expect(model.phase == .idle)
        await model.onAppear()
        #expect(model.phase == .loaded)
        #expect(model.posts.count == 6)
        #expect(model.reachedEnd, "fewer than a page means the end")
    }

    @Test func freshCacheHitMakesNoRequest() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let (warm, repo) = make(http: http)
        await warm.onAppear()
        let requests = http.requests.count

        let (model, _) = (HomeTimelineModel(repository: repo, viewer: SDKFixtures.pubky), repo)
        await model.onAppear()
        #expect(model.posts.count == 6)
        #expect(http.requests.count == requests, "a fresh cache hit is never refreshed")
    }

    @Test func staleCacheShowsImmediatelyThenRefreshes() async {
        final class Clock: @unchecked Sendable { var now = Date() }
        let clock = Clock()
        let http = FakeHTTPClient(NexusFixtures.responder())
        let cache = NexusCache.inMemoryOnly(now: { clock.now })
        let (warm, repo) = make(http: http, cache: cache)
        await warm.onAppear()

        clock.now = clock.now.addingTimeInterval(600)
        let requests = http.requests.count
        let model = HomeTimelineModel(repository: repo, viewer: SDKFixtures.pubky)
        await model.onAppear()
        #expect(model.posts.count == 6)
        #expect(http.requests.count > requests, "stale cache triggers a refresh")
        #expect(!model.isRefreshing)
    }

    @Test func failureWithoutCacheIsReported() async {
        let (model, _) = make(http: FakeHTTPClient { _ in .failure })
        await model.onAppear()
        #expect(model.phase == .failed(.network))
        #expect(model.posts.isEmpty)
    }

    @Test func switchingReachReloadsAndPagingDedupes() async {
        let http = FakeHTTPClient { request in
            let url = request.url!
            let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            if url.path.hasSuffix("/v0/stream/posts"), query.contains(where: { $0.name == "start" || $0.name == "skip" }) {
                // Older page: one duplicate and one new post.
                return .http(status: 200, body: NexusFixtures.data([
                    NexusFixtures.postJSON(id: "0035Q1AAAAAAA", author: SDKFixtures.pubky, content: "dup", indexedAt: 1_789_400_000_000),
                    NexusFixtures.postJSON(id: "0035Q0OLDER00", content: "older", indexedAt: 1_789_300_000_000),
                ]))
            }
            return NexusFixtures.responder()(request)
        }
        let (model, _) = make(http: http)
        await model.onAppear()
        await model.apply(filter: FeedFilter(reach: .all))
        #expect(model.filter.reach == .all)
        #expect(model.posts.count == 6)

        await model.apply(filter: FeedFilter(reach: .friends, sort: .popularity))
        #expect(model.filter.sort == .popularity)
        #expect(model.posts.count == 6)
        let popularityRequest = http.requests.compactMap { $0.url }.last { $0.path.hasSuffix("/v0/stream/posts") }
            .flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }
        #expect(popularityRequest?.queryItems?.first { $0.name == "sorting" }?.value == "total_engagement")
    }
}

#if DEBUG
struct StagingNexusConfigurationTests {
    @Test func onlyTheLaunchArgumentWithoutAFixtureSelectsStagingNexus() {
        #expect(AppConfiguration.usesStagingNexus(launchArguments: ["PubkyApp", "-stagingNexus"]))
        #expect(!AppConfiguration.usesStagingNexus(launchArguments: ["PubkyApp"]))
        #expect(!AppConfiguration.usesStagingNexus(launchArguments: ["PubkyApp", "-stagingNexus", "-uiFixture", "signedOut"]))
        #expect(!AppConfiguration.usesStagingNexus(launchArguments: ["PubkyApp", "-uiFixture", "unknown", "-stagingNexus"]), "a fixture name no fixture has")
    }

    @Test func stagingMovesOnlyNexusAndItsCDN() {
        let staging = AppConfiguration.stagingNexus, production = AppConfiguration.production
        let endpoints = NexusEndpoints(configuration: staging)
        #expect(endpoints.userDetails("u").absoluteString == "https://nexus.staging.pubky.app/v0/user/u/details")
        #expect(endpoints.ingest("u").absoluteString == "https://nexus.staging.pubky.app/v0/ingest/u")
        #expect(endpoints.avatarURL(pubky: "u", indexedAt: 7).absoluteString == "https://nexus.staging.pubky.app/static/avatar/u?v=7")
        #expect(staging.webURL == production.webURL)
        #expect(staging.appHosts == production.appHosts)
        #expect(staging.moderationID == production.moderationID)
        #expect(staging.moderatedTags == production.moderatedTags)
        #expect(staging.homegateURL == production.homegateURL)
        #expect(staging.homeserver == production.homeserver)
    }
}
#endif
