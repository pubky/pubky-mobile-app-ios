import Foundation
import Testing
@testable import PubkyApp

/// An account Nexus ingested before reading its profile, as production answers for it (`v0/user/{id}/details` and
/// `v0/user/{id}`, captured 2026-11-06): the name is the id, and the bio, links, status and image are null.
enum NexusStubUser {
    static let id = "68rkfi1d78baobycj6w4b7dga43o8qtnuhubban5at6qywrieb5y"
    static let details = #"{"name":"68rkfi1d78baobycj6w4b7dga43o8qtnuhubban5at6qywrieb5y","bio":null,"id":"68rkfi1d78baobycj6w4b7dga43o8qtnuhubban5at6qywrieb5y","links":null,"status":null,"image":null,"indexed_at":1784731163493,"deleted":false,"epoch":"v0"}"#
    static let user = #"{"details":\#(details),"counts":{"tagged":0,"tags":0,"unique_tags":0,"posts":0,"replies":0,"collections":0,"following":0,"followers":1,"friends":0,"bookmarks":0},"tags":[],"relationship":{"following":false,"followed_by":false},"social_graph_status":"networked"}"#
}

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

    @Test func decodesANexusStubsNullBioAsEmpty() throws {
        let details = try JSONDecoder().decode(NexusUserDetails.self, from: Data(NexusStubUser.details.utf8))
        #expect(details.bio == "")
        #expect(details.id == NexusStubUser.id)
        #expect(details.name == NexusStubUser.id)
        #expect(details.image == nil)
        #expect(details.links == nil)
        #expect(details.status == nil)
        #expect(details.indexedAt == 1_784_731_163_493)
    }

    @Test func userDetailsDecodesItsOtherFieldsAsBefore() throws {
        let json = #"{"id":"u","name":"N","bio":"B","image":"pubky://i","links":[{"title":"Site","url":"https://pubky.app"}],"status":"S","indexed_at":7}"#
        let details = try JSONDecoder().decode(NexusUserDetails.self, from: Data(json.utf8))
        let expected = NexusUserDetails(id: "u", name: "N", bio: "B", image: "pubky://i", links: [.init(title: "Site", url: "https://pubky.app")], status: "S", indexedAt: 7)
        #expect(details == expected)

        for incomplete in [#"{"name":"N","indexed_at":7}"#, #"{"id":"u","indexed_at":7}"#, #"{"id":"u","name":"N"}"#] {
            let decoded = try? JSONDecoder().decode(NexusUserDetails.self, from: Data(incomplete.utf8))
            #expect(decoded == nil, "the id, name and timestamp stay required")
        }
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
        #expect(url.path == "/v1/stream/posts")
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
        #expect(endpoints.postView(author: "a", postID: "p", viewerID: "v").absoluteString == "https://nexus.pubky.app/v1/post/a/p?viewer_id=v")
        #expect(endpoints.postView(author: "a", postID: "p", viewerID: nil).absoluteString == "https://nexus.pubky.app/v1/post/a/p")
        #expect(endpoints.userDetails("u").absoluteString == "https://nexus.pubky.app/v1/user/u/details")
        #expect(endpoints.bootstrap("u").absoluteString == "https://nexus.pubky.app/v1/bootstrap/u")
        #expect(endpoints.usersByIDs.absoluteString == "https://nexus.pubky.app/v1/stream/users/by_ids")
        #expect(endpoints.avatarURL(pubky: "u", indexedAt: 7).absoluteString == "https://nexus.pubky.app/static/avatar/u?v=7")
        #expect(endpoints.fileURL(relativePath: "owner/file/feed").absoluteString == "https://nexus.pubky.app/static/files/owner/file/feed")
    }

    @Test func postTagsURLPagesAsTheViewer() {
        #expect(endpoints.postTags(author: "a", postID: "p", viewerID: "v", skip: 20, limit: 20).absoluteString == "https://nexus.pubky.app/v1/post/a/p/tags?skip_tags=20&limit_tags=20&viewer_id=v")
        #expect(endpoints.postTags(author: "a", postID: "p", viewerID: nil, skip: 0, limit: 20).absoluteString == "https://nexus.pubky.app/v1/post/a/p/tags?skip_tags=0&limit_tags=20")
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
        #expect(paths.contains { $0.hasSuffix("/v1/bootstrap/\(SDKFixtures.pubky)") }, "cold following feed tries bootstrap first")
        #expect(paths.filter { $0.hasSuffix("/v1/stream/users/by_ids") }.count == 1, "authors are hydrated in one batch")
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

    @Test func fetchUserLoadsANexusStubAndCachesIt() async throws {
        let repo = makeRepository(http: FakeHTTPClient(status: 200, body: Data(NexusStubUser.user.utf8)))
        let user = try await repo.fetchUser(NexusStubUser.id, viewer: SDKFixtures.pubky)
        #expect(user.details.id == NexusStubUser.id)
        #expect(user.details.bio == "")
        #expect(user.counts.followers == 1)
        #expect(user.socialGraphStatus == "networked")

        guard case .fresh(let cached) = await repo.cachedUser(NexusStubUser.id, viewer: SDKFixtures.pubky) else { Issue.record("expected fresh cache"); return }
        #expect(cached == user, "the cached copy re-encodes the empty bio and reads it back")
    }

    @Test func usersByIDsKeepsANexusStubInTheList() async throws {
        let other = String(decoding: NexusFixtures.data(NexusFixtures.userJSON(id: NexusFixtures.author, name: "Fixture Author")), as: UTF8.self)
        let http = FakeHTTPClient(status: 200, body: Data("[\(NexusStubUser.user),\(other)]".utf8))
        let repo = makeRepository(http: http)

        let details = try await repo.fetchUserDetails([NexusStubUser.id, NexusFixtures.author], viewer: SDKFixtures.pubky)
        #expect(details[NexusStubUser.id]?.bio == "")
        #expect(details[NexusFixtures.author]?.name == "Fixture Author")
        #expect(requestPaths(http).contains { $0.hasSuffix("/v1/stream/users/by_ids") })
    }

    @Test func aPostByANexusStubKeepsItsAuthor() async throws {
        let posts = NexusFixtures.data([NexusFixtures.postJSON(id: "P1", author: NexusStubUser.id, content: "hi", indexedAt: 1)])
        let users = Data("[\(NexusStubUser.user)]".utf8)
        let repo = makeRepository(http: FakeHTTPClient { request in
            guard let path = request.url?.path else { return .http(status: 404, body: Data()) }
            if path.hasSuffix("/v1/stream/posts") { return .http(status: 200, body: posts) }
            if path.hasSuffix("/v1/stream/users/by_ids") { return .http(status: 200, body: users) }
            return .http(status: 404, body: Data())
        })

        let page = try await repo.fetchTimeline(FeedFilter(reach: .all), viewer: SDKFixtures.pubky, useBootstrap: false)
        #expect(page.posts.first?.author?.id == NexusStubUser.id)
    }

    /// `NexusBootstrap.users` is a plain array: one user that fails to decode fails the whole home feed.
    @Test func aNexusStubDoesNotFailTheBootstrap() async throws {
        let post = String(decoding: NexusFixtures.data(NexusFixtures.postJSON(id: "P1", author: NexusStubUser.id, content: "hi", indexedAt: 1)), as: UTF8.self)
        let body = #"{"users":[\#(NexusStubUser.user)],"posts":[\#(post)],"files":[],"ids":{"stream":["\#(NexusStubUser.id):P1"],"influencers":[],"recommended":[],"hot_tags":[]},"indexed":true}"#
        let repo = makeRepository(http: FakeHTTPClient(status: 200, body: Data(body.utf8)))

        let page = try await repo.fetchTimeline(FeedFilter(reach: .following), viewer: SDKFixtures.pubky, useBootstrap: true)
        #expect(page.posts.first?.author?.id == NexusStubUser.id)
    }

    @Test func bootstrapHydratesRepostOriginalsAndMissingZeroXFiles() async throws {
        let hash = "AKSZ57W2RFKHV1EHK007FQQ8TW"
        let v1Image = "pubky://\(NexusFixtures.author)/pub/social/v1/files/\(hash).png"
        let inBootstrapOriginal = NexusFixtures.postJSON(id: "0035Q0INB00T0", content: "In bootstrap", indexedAt: 10)
        let missingOriginal = NexusFixtures.postJSON(id: "0035Q0M1SS1NG", content: "Fetched original", indexedAt: 20, kind: "image", attachments: [v1Image])
        let repostOfInBootstrap = NexusFixtures.postJSON(id: "0035Q0REP0ST1", author: SDKFixtures.pubky, content: "", indexedAt: 30, reposted: "pubky://\(NexusFixtures.author)/pub/pubky.app/posts/0035Q0INB00T0")
        let repostOfMissing = NexusFixtures.postJSON(id: "0035Q0REP0ST2", author: SDKFixtures.pubky, content: "", indexedAt: 40, reposted: "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q0M1SS1NG")
        let zeroXImagePost = NexusFixtures.postJSON(id: "0035Q0Z3R0X00", content: "0.x photo", indexedAt: 50, kind: "image", attachments: [NexusFixtures.fileURI])

        let bootstrapBody = NexusFixtures.data([
            "users": [
                NexusFixtures.userJSON(id: NexusFixtures.author, name: "Fixture Author"),
                NexusFixtures.userJSON(id: SDKFixtures.pubky, name: "Satoshi"),
            ],
            "posts": [zeroXImagePost, repostOfMissing, repostOfInBootstrap, inBootstrapOriginal],
            "files": [],
            "ids": [
                "stream": [
                    "\(NexusFixtures.author):0035Q0Z3R0X00",
                    "\(SDKFixtures.pubky):0035Q0REP0ST2",
                    "\(SDKFixtures.pubky):0035Q0REP0ST1",
                ],
                "influencers": [],
                "recommended": [],
                "hot_tags": [],
            ],
            "indexed": true,
        ])

        let missingOriginalBody = NexusFixtures.data([missingOriginal])
        let fileBody = NexusFixtures.data([NexusFixtures.fileJSON()])
        let http = FakeHTTPClient { request in
            let path = request.url?.path ?? ""
            if path.hasSuffix("/v1/bootstrap/\(SDKFixtures.pubky)") { return .http(status: 200, body: bootstrapBody) }
            if path.hasSuffix("/v1/stream/posts/by_ids") { return .http(status: 200, body: missingOriginalBody) }
            if path.hasSuffix("/v0/files/by_ids") { return .http(status: 200, body: fileBody) }
            return .http(status: 404, body: Data())
        }
        let repo = makeRepository(http: http)

        let page = try await repo.fetchTimeline(FeedFilter(reach: .following), viewer: SDKFixtures.pubky, useBootstrap: true)
        #expect(page.posts.count == 3)
        #expect(page.posts[0].attachments.map(\.uri) == [NexusFixtures.fileURI], "missing 0.x file is fetched via files/by_ids")
        #expect(page.posts[1].original?.post.details.id == "0035Q0M1SS1NG", "v1 repost original missing from bootstrap is fetched")
        #expect(page.posts[1].original?.author?.name == "Fixture Author")
        #expect(page.posts[1].original?.attachments.map(\.uri) == [v1Image])
        #expect(page.posts[2].original?.post.details.id == "0035Q0INB00T0", "repost original present in bootstrap is reused")

        let postRequests = http.requests.filter { $0.url?.path.hasSuffix("/v1/stream/posts/by_ids") == true }
        #expect(postRequests.count == 1)
        let sentPostIDs = try JSONSerialization.jsonObject(with: try #require(postRequests.first?.httpBody)) as? [String: Any]
        #expect(sentPostIDs?["post_ids"] as? [String] == ["\(NexusFixtures.author):0035Q0M1SS1NG"], "only the missing original is requested")
        #expect(!requestPaths(http).contains { $0.hasSuffix("/v1/stream/users/by_ids") }, "bootstrap authors are reused without a user request")
    }

    @Test func bootstrapMakesNoExtraRequestsWhenAllDataIsPresent() async throws {
        let hash = "AKSZ57W2RFKHV1EHK007FQQ8TW"
        let v1Image = "pubky://\(NexusFixtures.author)/pub/social/v1/files/\(hash).jpg"
        let zeroXPost = NexusFixtures.postJSON(id: "0035Q0Z3R0X00", content: "0.x", indexedAt: 2, kind: "image", attachments: [NexusFixtures.fileURI])
        let v1Post = NexusFixtures.postJSON(id: "0035Q0V1P0ST0", content: "v1", indexedAt: 1, kind: "image", attachments: [v1Image])
        let bootstrapBody = NexusFixtures.data([
            "users": [NexusFixtures.userJSON(id: NexusFixtures.author, name: "Fixture Author")],
            "posts": [zeroXPost, v1Post],
            "files": [NexusFixtures.fileJSON()],
            "ids": [
                "stream": ["\(NexusFixtures.author):0035Q0Z3R0X00", "\(NexusFixtures.author):0035Q0V1P0ST0"],
                "influencers": [],
                "recommended": [],
                "hot_tags": [],
            ],
            "indexed": true,
        ])
        let http = FakeHTTPClient(status: 200, body: bootstrapBody)
        let repo = makeRepository(http: http)

        let page = try await repo.fetchTimeline(FeedFilter(reach: .following), viewer: SDKFixtures.pubky, useBootstrap: true)
        #expect(page.posts.count == 2)
        #expect(page.posts[0].attachments.map(\.uri) == [NexusFixtures.fileURI])
        #expect(page.posts[1].attachments.map(\.uri) == [v1Image])
        #expect(http.requests.count == 1, "one bootstrap request and no extra hydration round trips")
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
            if url.path.hasSuffix("/v1/stream/posts"), query.contains(where: { $0.name == "start" || $0.name == "skip" }) {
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
        let popularityRequest = http.requests.compactMap { $0.url }.last { $0.path.hasSuffix("/v1/stream/posts") }
            .flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }
        #expect(popularityRequest?.queryItems?.first { $0.name == "sorting" }?.value == "total_engagement")
    }
}
