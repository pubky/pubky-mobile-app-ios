import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let author = NexusFixtures.author

/// Nexus answers whatever its index holds, and nothing promises it never repeats an id. A repeated key must not
/// trap (`Dictionary(uniqueKeysWithValues:)`) and a repeated id must not reach a `ForEach`: the first occurrence
/// wins and the order is kept.
private func makeRepository(_ responder: @escaping @Sendable (URL, [String: String]) -> Data?) -> (NexusRepository, FakeHTTPClient) {
    let base = NexusFixtures.responder()
    let http = FakeHTTPClient { request in
        guard let url = request.url else { return base(request) }
        let query = Dictionary(
            (URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []).map { ($0.name, $0.value ?? "") },
            uniquingKeysWith: { first, _ in first }
        )
        if let body = responder(url, query) { return .http(status: 200, body: body) }
        return base(request)
    }
    return (NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly()), http)
}

private func post(_ id: String, _ content: String, author: String = author, indexedAt: Int64 = 1_789_000_000_000, attachments: [String] = [], replied: String? = nil) -> [String: Any] {
    NexusFixtures.postJSON(id: id, author: author, content: content, indexedAt: indexedAt, attachments: attachments, replied: replied)
}

private func id(_ postID: String, by owner: String = author) -> String { "\(owner):\(postID)" }

struct NexusBootstrapDuplicateTests {
    private var bootstrapJSON: Data {
        var secondFile = NexusFixtures.fileJSON()
        secondFile["name"] = "second.png"
        return NexusFixtures.data([
            "users": [
                NexusFixtures.userJSON(id: author, name: "First"),
                NexusFixtures.userJSON(id: author, name: "Second"),
                NexusFixtures.userJSON(id: viewer, name: "Satoshi"),
            ],
            "posts": [
                post("P1", "first", indexedAt: 30, attachments: [NexusFixtures.fileURI, NexusFixtures.fileURI]),
                post("P1", "second", indexedAt: 30),
                post("P2", "other", author: viewer, indexedAt: 20),
            ],
            "files": [NexusFixtures.fileJSON(), secondFile],
            "ids": ["stream": [id("P1"), id("P2", by: viewer), id("P1")], "influencers": [], "recommended": [], "hot_tags": []],
            "indexed": true,
        ] as [String: Any])
    }

    @Test func repeatedUsersFilesAndPostsDoNotTrapAndTheFirstWins() async throws {
        let (repository, _) = makeRepository { url, _ in url.path.hasSuffix("/v0/bootstrap/\(viewer)") ? bootstrapJSON : nil }
        let page = try await repository.fetchTimeline(FeedFilter(reach: .following), viewer: viewer, useBootstrap: true)

        #expect(page.posts.map(\.id) == [id("P1"), id("P2", by: viewer)], "the stream lists P1 twice; it renders once, in order")
        #expect(page.posts.first?.details.content == "first", "first post wins")
        #expect(page.posts.first?.author?.name == "First", "first author wins")
        #expect(page.posts.first?.attachments.map(\.name) == ["photo.png"], "one row for a file the post lists twice, and the first file wins")
        #expect(page.posts.last?.author?.name == "Satoshi")
    }

    @Test func theCachedAuthorsAreTheFirstOnesToo() async throws {
        let (repository, _) = makeRepository { url, _ in url.path.hasSuffix("/v0/bootstrap/\(viewer)") ? bootstrapJSON : nil }
        _ = try await repository.fetchTimeline(FeedFilter(reach: .following), viewer: viewer, useBootstrap: true)
        guard case .fresh(let details) = await repository.cache.localFirst(NexusUserDetails.self, key: NexusRepository.Key.user(author), ttl: .seconds(60)) else {
            Issue.record("expected the author cached")
            return
        }
        #expect(details.name == "First")
    }
}

struct NexusDuplicateResponseTests {
    @Test func aSearchThatRepeatsAKeyAnswersOnceEach() async throws {
        let (repository, _) = makeRepository { url, _ in
            if url.path.hasSuffix("/v0/search/posts/by_content") {
                return NexusFixtures.data([["post_key": id("P1"), "score": 2.0], ["post_key": id("P2"), "score": 1.5], ["post_key": id("P1"), "score": 1.0]])
            }
            if url.path.hasSuffix("/v0/stream/posts/by_ids") {
                return NexusFixtures.data([post("P1", "first"), post("P2", "two"), post("P1", "second")])
            }
            return nil
        }
        let posts = try await repository.searchPosts(query: "p", viewer: viewer)
        #expect(posts.map(\.id) == [id("P1"), id("P2")])
        #expect(posts.first?.details.content == "first")
    }

    @Test func peopleSearchesDoNotRepeatAPerson() async throws {
        let (repository, _) = makeRepository { url, _ in
            if url.path.hasSuffix("/v0/search/users/by_tags") {
                return NexusFixtures.data([["user_id": author, "score": 5], ["user_id": viewer, "score": 4], ["user_id": author, "score": 3]])
            }
            if url.path.contains("/v0/search/users/by_name/") { return NexusFixtures.data([author, author, viewer]) }
            return nil
        }
        #expect(try await repository.searchUsers(byTags: ["pubky"], viewer: viewer).map(\.id) == [author, viewer])
        #expect(try await repository.searchUsers(prefix: "f", viewer: viewer).map(\.id) == [author, viewer])
        #expect(try await repository.userDetails(ordered: [viewer, viewer, author], viewer: viewer).map(\.id) == [viewer, author])
    }

    @Test func userListsHotTagsAndSuggestionsDoNotRepeat() async throws {
        let (repository, _) = makeRepository { url, query in
            if url.path.hasSuffix("/v0/stream/users") {
                return NexusFixtures.data([
                    NexusFixtures.userJSON(id: author, name: "First"),
                    NexusFixtures.userJSON(id: viewer, name: "Satoshi"),
                    NexusFixtures.userJSON(id: author, name: "Second"),
                ])
            }
            if url.path.hasSuffix("/v0/tags/hot") {
                return NexusFixtures.data([
                    ["label": "bitcoin", "taggers_id": [author], "tagged_count": 16, "taggers_count": 4],
                    ["label": "bitcoin", "taggers_id": [author], "tagged_count": 1, "taggers_count": 1],
                ])
            }
            return nil
        }
        let followers = try await repository.fetchUsers(.followers, of: viewer, viewer: viewer)
        #expect(followers.map(\.details.id) == [author, viewer])
        #expect(followers.first?.details.name == "First")
        #expect(try await repository.fetchMoreUsers(.followers, of: viewer, viewer: viewer, skip: 2).map(\.details.id) == [author, viewer])
        #expect(try await repository.fetchHotUsers(.default, viewer: viewer).map(\.details.id) == [author, viewer])
        #expect(try await repository.fetchHotTags(.default, viewer: viewer).map(\.taggedCount) == [16])

        let discovery = try await repository.fetchDiscovery(viewer: viewer)
        #expect(discovery.suggestions.map(\.id) == [author, viewer])
        #expect(discovery.hotTags.map(\.label) == ["bitcoin"])
    }

    @Test func repeatedNotificationsCollapseButDistinctOnesSharingAMillisecondStay() async throws {
        let tag = { (postID: String) -> [String: Any] in
            ["timestamp": 1_789_600_000_000, "body": ["type": "tag_post", "tagged_by": author, "tag_label": "pubky", "post_uri": "pubky://\(viewer)/pub/pubky.app/posts/\(postID)", "post_kind": "short"]]
        }
        let body = NexusFixtures.data([tag("P1"), tag("P2"), tag("P1")])
        let (repository, _) = makeRepository { url, _ in url.path.hasSuffix("/notifications") ? body : nil }
        let items = try await repository.fetchNotifications(viewer)
        #expect(items.count == 2, "the repeated notification is dropped; two posts tagged in the same millisecond both stay")
        #expect(Set(items.map(\.id)).count == 2)
    }
}

struct TimelinePageDuplicateTests {
    @Test func aPageKeepsTheFirstOfARepeatedPost() throws {
        let first = try decoded(post("P1", "first"))
        let second = try decoded(post("P1", "second"))
        let other = try decoded(post("P2", "other"))
        let page = TimelinePage(posts: [first, other, second])
        #expect(page.posts.map(\.details.content) == ["first", "other"])
    }

    @Test func aCachePageWrittenBeforeTheRuleDecodesUnique() throws {
        let item = try decoded(post("P1", "first"))
        let encoder = JSONEncoder()
        let single = try encoder.encode(item)
        let json = "{\"posts\":[\(String(decoding: single, as: UTF8.self)),\(String(decoding: single, as: UTF8.self))]}"
        let page = try JSONDecoder().decode(TimelinePage.self, from: Data(json.utf8))
        #expect(page.posts.count == 1)
    }

    private func decoded(_ object: [String: Any]) throws -> TimelinePost {
        TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
    }
}

@MainActor
struct DuplicateStreamModelTests {
    private func streamResponder(first: [[String: Any]], older: [[String: Any]] = []) -> @Sendable (URL, [String: String]) -> Data? {
        let firstPage = NexusFixtures.data(first)
        let olderPage = NexusFixtures.data(older)
        return { url, query in
            guard url.path.hasSuffix("/v0/stream/posts"), query["source"] != "post_replies" else { return nil }
            return query["start"] != nil || query["skip"] != nil ? olderPage : firstPage
        }
    }

    @Test func aFirstPageWithARepeatedPostRendersItOnce() async throws {
        let (repository, _) = makeRepository(streamResponder(first: [post("P1", "first"), post("P2", "two"), post("P1", "second")]))
        let page = try await repository.fetchTimeline(FeedFilter(reach: .all), viewer: viewer, useBootstrap: false)
        #expect(page.posts.map(\.id) == [id("P1"), id("P2")])
        #expect(page.posts.first?.details.content == "first")

        let model = HomeTimelineModel(repository: repository, viewer: viewer, filter: FeedFilter(reach: .all))
        await model.onAppear()
        #expect(model.posts.map(\.id) == [id("P1"), id("P2")], "the model shows what the repository hands over")
        #expect(Set(model.posts.map(\.id)).count == model.posts.count)
    }

    @Test func aPagedPageThatRepeatsItselfOrTheListAppendsEachPostOnce() async throws {
        // A full first page, so the model asks for a second one.
        let firstPage = (0..<NexusPolicy.postsPerPage).map { post("F\(String(format: "%02d", $0))", "first page \($0)", indexedAt: Int64(1_000 - $0)) }
        let (repository, _) = makeRepository(streamResponder(
            first: firstPage,
            older: [post("F09", "again", indexedAt: 991), post("N1", "new", indexedAt: 500), post("N1", "new again", indexedAt: 500)]
        ))
        let model = HomeTimelineModel(repository: repository, viewer: viewer, filter: FeedFilter(reach: .all))
        await model.onAppear()
        #expect(model.posts.count == NexusPolicy.postsPerPage)
        await model.loadMore()
        #expect(model.posts.count == NexusPolicy.postsPerPage + 1)
        #expect(model.posts.last?.details.content == "new")
        #expect(Set(model.posts.map(\.id)).count == model.posts.count)
    }

    @Test func repliesAndCollectionItemsThatRepeatRenderOnce() async throws {
        let parent = post("0035Q4D3H1SF0", "parent")
        let reply = { (content: String) in post("R1", content, author: viewer, replied: "pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0") }
        let replies = NexusFixtures.data([reply("first"), reply("second"), post("R2", "other", author: viewer)])
        let parentBody = NexusFixtures.data(parent)
        let (repository, _) = makeRepository { url, query in
            if url.path.hasSuffix("/v0/stream/posts"), query["source"] == "post_replies" { return replies }
            if url.path.hasSuffix("/v0/post/\(author)/0035Q4D3H1SF0") { return parentBody }
            return nil
        }
        let model = PostDetailModel(repository: repository, author: author, postID: "0035Q4D3H1SF0", viewer: viewer)
        await model.onAppear()
        #expect(model.replies.map(\.id) == [id("R1", by: viewer), id("R2", by: viewer)])
        #expect(model.replies.first?.details.content == "first")

        let collection = CollectionContent(name: "C", description: "", items: [
            "pubky://\(author)/pub/pubky.app/posts/P1", "pubky://\(author)/pub/pubky.app/posts/P2", "pubky://\(author)/pub/pubky.app/posts/P1",
        ], coverImage: nil)
        let (collections, _) = makeRepository { url, _ in
            url.path.hasSuffix("/v0/stream/posts/by_ids") ? NexusFixtures.data([post("P1", "first"), post("P2", "two"), post("P1", "second"), post("P2", "again")]) : nil
        }
        let items = try await collections.fetchCollectionItems(collection, compositeID: id("C"), viewer: viewer)
        #expect(items.posts.map(\.id) == [id("P1"), id("P2")])
        #expect(items.posts.map(\.details.content) == ["first", "two"])
    }
}
