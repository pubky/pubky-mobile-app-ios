import Foundation
import Testing
@testable import PubkyApp

/// Read-only checks against the real Nexus for one public account (`PUBKY_LIVE_ACCOUNT`). They
/// verify the assumptions the app bakes in, not a specific feed content: response shapes decode
/// without the lossy decoder dropping entries, server limits match `NexusPolicy`, paging cursors
/// behave, and every notification type is one we can render. Run by hand (scheme `PubkyAppLive`).
@Suite(.serialized)
struct NexusLiveContractTests {
    static let account = ProcessInfo.processInfo.environment["PUBKY_LIVE_ACCOUNT"] ?? "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"

    let http = URLSessionHTTPClient()
    let endpoints = NexusEndpoints(configuration: .production)
    var client: NexusClient { NexusClient(http: http) }
    var repository: NexusRepository { NexusRepository(client: client, endpoints: endpoints, cache: .inMemoryOnly()) }

    /// Raw element count so we can tell "the server sent 10" from "we decoded 10".
    private func rawCount(_ url: URL) async throws -> Int {
        let (data, _) = try await URLSession.shared.data(from: url)
        return (try JSONSerialization.jsonObject(with: data) as? [Any])?.count ?? -1
    }

    // MARK: Streams

    @Test(arguments: [FeedReach.all, .network, .following, .friends])
    func streamsDecodeEveryPost(reach: FeedReach) async throws {
        let filter = FeedFilter(reach: reach)
        let url = endpoints.postStream(filter.query(viewer: Self.account))
        let raw = try await rawCount(url)
        let decoded = try await client.getLossy(NexusPost.self, from: url)
        #expect(raw == decoded.count, "\(reach): lossy decoder dropped \(raw - decoded.count) post(s); check NexusPost against the payload")
        #expect(decoded.count > 0, "\(reach): the account's stream is empty; pick an account with activity")
    }

    /// `last_post_score` of `v1/stream/posts/keys` for the same query: the value Nexus sorts and cuts the page's last
    /// post by. Not always its `indexed_at`: an edit raises that one and leaves the post where it was in the list.
    private func lastPostScore(_ query: PostStreamQuery) async throws -> NexusTimestamp {
        struct Keys: Decodable {
            let lastPostScore: NexusTimestamp

            enum CodingKeys: String, CodingKey {
                case lastPostScore = "last_post_score"
            }
        }
        var components = try #require(URLComponents(url: endpoints.postStream(query), resolvingAgainstBaseURL: false))
        components.path += "/keys"
        let (data, _) = try await URLSession.shared.data(from: try #require(components.url))
        return try JSONDecoder().decode(Keys.self, from: data).lastPostScore
    }

    /// Pages by the first page's real position, not by a reported `indexed_at`, and compares with the same posts asked
    /// for in one piece: page two must be exactly what follows page one, however late a post in either was edited.
    @Test func timelinePagingReturnsStrictlyOlderPosts() async throws {
        let filter = FeedFilter(reach: .all)
        var query = filter.query(viewer: Self.account)
        let first = try await repository.fetchTimeline(filter, viewer: Self.account, useBootstrap: false)
        let position = try await lastPostScore(query)
        let oldest = try #require(first.oldestIndexedAt)
        #expect(oldest >= position, "a cursor taken from indexed_at would skip posts")
        let second = try await repository.fetchMoreTimeline(filter, viewer: Self.account, before: position, skip: first.posts.count)
        #expect(!second.isEmpty)
        #expect(Set(second.map(\.id)).isDisjoint(with: first.posts.map(\.id)))
        query.limit = 2 * NexusPolicy.postsPerPage
        let both = try await client.getLossy(NexusPost.self, from: endpoints.postStream(query))
        #expect((first.posts + second).map(\.id) == both.map(\.details.compositeID), "start=position-1 must continue the list")
    }

    @Test func popularityPagesByOffset() async throws {
        let filter = FeedFilter(reach: .all, sort: .popularity)
        let first = try await repository.fetchTimeline(filter, viewer: Self.account, useBootstrap: false)
        let second = try await repository.fetchMoreTimeline(filter, viewer: Self.account, before: nil, skip: first.posts.count)
        #expect(Set(second.map(\.id)).isDisjoint(with: first.posts.map(\.id)), "skip must not repeat the first page")
    }

    @Test func hydrationResolvesAuthorsAndAttachments() async throws {
        // Image posts, as many as Nexus gives in one page: migrated users' v1 media is among them (its rows are synthesised).
        let query = PostStreamQuery(source: .all, viewerID: Self.account, kind: FeedKind.images.kind, limit: NexusPolicy.streamMaxLimit)
        let page = TimelinePage(posts: try await repository.hydrate(try await client.getLossy(NexusPost.self, from: endpoints.postStream(query)), viewer: Self.account))
        #expect(page.posts.allSatisfy { $0.author != nil }, "every author should be indexed")
        for post in page.posts where !(post.details.attachments ?? []).isEmpty {
            #expect(!post.attachments.isEmpty, "attachments listed on \(post.id) but files/by_ids returned none")
        }
        for post in page.posts where post.post.relationships.reposted != nil {
            #expect(post.original != nil, "repost \(post.id) has no hydrated original")
        }
    }

    @Test func bootstrapHydratesRepostsAndAttachments() async throws {
        let page = try await repository.fetchTimeline(FeedFilter(reach: .following), viewer: Self.account, useBootstrap: true)
        #expect(!page.posts.isEmpty, "the account's following bootstrap stream is empty")
        #expect(page.posts.allSatisfy { $0.author != nil }, "every bootstrap author should be indexed")
        for post in page.posts where !(post.details.attachments ?? []).isEmpty {
            #expect(!post.attachments.isEmpty, "attachments listed on \(post.id) but bootstrap left them empty")
        }
        for post in page.posts where post.post.relationships.reposted != nil {
            #expect(post.original != nil, "bootstrap repost \(post.id) has no hydrated original")
        }
    }

    /// Migrated users' media (`/pub/social/v1/files/{hash}.{ext}`), which Nexus keeps no metadata for: the rows are
    /// synthesised from the URI and every variant they name answers 200 on the v1 static route. The author of such a post
    /// is migrated, and `PUBKY_LIVE_ACCOUNT` is not (it must stay off pubky.app until the app writes v1: a web sign-in
    /// would migrate it). Nothing is hard-coded: the post is found in the latest image posts.
    @Test func hydrationSynthesisesV1MediaThatNexusServes() async throws {
        let query = PostStreamQuery(source: .all, viewerID: Self.account, kind: FeedKind.images.kind, limit: NexusPolicy.streamMaxLimit)
        let posts = try await client.getLossy(NexusPost.self, from: endpoints.postStream(query))
        let v1Post = try #require(
            posts.first { ($0.details.attachments ?? []).contains { $0.contains("/pub/social/v1/files/") } },
            "no v1 image post in the latest \(NexusPolicy.streamMaxLimit) image posts"
        )
        let hydrated = try #require(try await repository.hydrate([v1Post], viewer: Self.account).first)
        let v1Files = hydrated.attachments.filter { SocialURI.isV1Address($0.uri) }
        #expect(!v1Files.isEmpty, "the v1 attachments of \(v1Post.details.compositeID) were dropped")
        for file in v1Files {
            #expect(file.size == 0 && file.name.contains("."), "a synthesised row: \(file.uri)")
            for variant in [file.urls.main, file.urls.feed, file.urls.small].compactMap({ $0 }) {
                let url = endpoints.fileURL(relativePath: variant)
                let (_, response) = try await URLSession.shared.data(from: url)
                #expect((response as? HTTPURLResponse)?.statusCode == 200, "\(url)")
            }
        }
    }

    @Test func byIDsAcceptsOurBatchSizes() async throws {
        let page = try await client.getLossy(NexusPost.self, from: endpoints.postStream(PostStreamQuery(source: .all, limit: NexusPolicy.byIDsChunk)))
        let ids = page.map(\.details.compositeID)
        let posts = try await client.postLossy(NexusPost.self, to: endpoints.postsByIDs, body: NexusPostsByIDsBody(postIDs: ids, viewerID: Self.account, includeAttachmentMetadata: false))
        #expect(posts.count == ids.count)
        let authors = Array(Set(page.map(\.details.author)))
        let users = try await client.postLossy(NexusUser.self, to: endpoints.usersByIDs, body: NexusUsersByIDsBody(userIDs: authors, viewerID: Self.account, depth: 0))
        #expect(users.count == authors.count)
    }

    // MARK: Users

    @Test func userViewAndListsDecode() async throws {
        let user = try await repository.fetchUser(Self.account, viewer: Self.account)
        #expect(user.details.id == Self.account)
        for source in [UserStreamSource.followers, .following, .friends] {
            let url = endpoints.userStream(source: source, userID: Self.account, viewerID: Self.account, limit: NexusPolicy.usersPerPage)
            let raw = try await rawCount(url)
            let users = try await client.getLossy(NexusUser.self, from: url)
            #expect(raw == users.count, "\(source): lossy decoder dropped users")
        }
    }

    // MARK: Hot and discovery

    @Test func hotTagsRespectTheServerLimit() async throws {
        let ok = endpoints.hotTags(limit: NexusPolicy.hotPageTagsCount, taggersLimit: NexusPolicy.hotTaggersPerTag, timeframe: .thisMonth)
        let tags = try await client.getLossy(NexusHotTag.self, from: ok)
        #expect(tags.count > NexusPolicy.hotFeaturedTagsCount)
        let tooMany = endpoints.hotTags(limit: NexusPolicy.hotPageTagsCount + 1, taggersLimit: NexusPolicy.hotTaggersPerTag, timeframe: .thisMonth)
        await #expect(throws: NexusError.self, "limit \(NexusPolicy.hotPageTagsCount + 1) should be rejected; if it isn't, the cap moved") {
            _ = try await client.getLossy(NexusHotTag.self, from: tooMany)
        }
    }

    @Test func influencersAndRecommendedDecode() async throws {
        let hot = try await repository.fetchHotUsers(HotFilter(reach: .all, timeframe: .thisMonth), viewer: Self.account)
        #expect(!hot.isEmpty)
        let discovery = try await repository.fetchDiscovery(viewer: Self.account)
        #expect(discovery.hotTags.count == NexusPolicy.hotTagsCount)
    }

    /// The onboarding's follow suggestions (web `userStreamApi.starterPack`, pubky-nexus #1024): the production Nexus has
    /// to serve `source=starter_pack`, or the step shows "Suggestions are unavailable". Asked without a viewer, so it
    /// is about the route and not about whom the account follows.
    @Test func starterPackIDsDecodeForPopularTags() async throws {
        let withViewer = endpoints.starterPackUserIDs(tags: ["bitcoin", "pubky"], viewerID: Self.account, limit: OnboardingPolicy.suggestionsLimit)
        var components = try #require(URLComponents(url: withViewer, resolvingAgainstBaseURL: false))
        components.queryItems = components.queryItems?.filter { $0.name != "viewer_id" }
        let url = try #require(components.url)
        let (data, response) = try await URLSession.shared.data(from: url)
        #expect((response as? HTTPURLResponse)?.statusCode == 200, "source=starter_pack is not served: \(url)")
        let ids = try JSONDecoder().decode([String].self, from: data)
        #expect(ids.count <= OnboardingPolicy.suggestionsLimit)
    }

    // MARK: Search

    @Test func searchEndpointsAnswer() async throws {
        let tags = try await repository.searchTags(prefix: "bit")
        #expect(tags.contains { $0.hasPrefix("bit") })
        let people = try await repository.searchUsers(prefix: "sat", viewer: Self.account)
        #expect(!people.isEmpty)
        let posts = try await repository.searchPosts(query: "bitcoin", viewer: Self.account)
        #expect(!posts.isEmpty)
        let byTags = try await repository.searchUsers(byTags: ["bitcoin"], viewer: Self.account)
        #expect(!byTags.isEmpty)
    }

    /// Mention autocomplete: `by_id` matches a pubky prefix (any case), and prefixes with spaces or
    /// a `/` reach the server as one path segment (a raw `/` is a 404).
    @Test func mentionSearchesAnswer() async throws {
        let prefix = String(Self.account.prefix(6))
        let byID = try await repository.searchUserIDs(byID: prefix, limit: MentionRules.userLimit)
        #expect(byID.contains(Self.account), "by_id/\(prefix) should find the account")
        let upper = try await repository.searchUserIDs(byID: prefix.uppercased(), limit: MentionRules.userLimit)
        #expect(upper.contains(Self.account), "by_id is case-insensitive")
        let hydrated = try await repository.searchUsers(byID: prefix, viewer: Self.account)
        #expect(hydrated.contains { $0.id == Self.account })

        let named = try await repository.searchUsers(prefix: "a b/c é🚀", viewer: Self.account)
        #expect(named.isEmpty, "an unmatched name with spaces, a slash and non-ASCII answers 200 with no ids")
    }

    // MARK: Notifications

    @Test func notificationsDecodeAndUseKnownTypes() async throws {
        let known: Set<String> = ["follow", "unfollow", "lost_friend", "new_friend", "tag_post", "tag_profile", "untag_post", "untag_profile", "reply", "repost", "mention", "post_deleted", "post_edited"]
        let url = endpoints.notifications(Self.account, limit: NexusPolicy.notificationsPerPage)
        let raw = try await rawCount(url)
        let items = try await client.getLossy(NexusNotification.self, from: url)
        #expect(raw == items.count, "lossy decoder dropped notifications")
        let unknown = Set(items.map(\.body.type)).subtracting(known)
        #expect(unknown.isEmpty, "unknown notification types: \(unknown.sorted()); add copy and an icon in NotificationPresentation")
        #expect(items.allSatisfy { $0.body.type == "post_deleted" || $0.actor != nil }, "an actor is expected on every type but deletions")
    }
}
