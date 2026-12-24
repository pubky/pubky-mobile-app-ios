import Foundation

/// A post ready for rendering: the Nexus post plus the author details and attachment metadata
/// the card needs. `nil` author means Nexus has not indexed that profile (yet).
struct TimelinePost: Identifiable, Equatable, Sendable, Codable {
    let post: NexusPost
    let author: NexusUserDetails?
    let attachments: [NexusFileDetails]
    /// For reposts: the reposted post, hydrated one level deep (web `PostPreviewCard`). `nil` when
    /// the post is not a repost or the original is gone from Nexus.
    var original: EmbeddedPost? = nil

    var id: String { post.details.compositeID }
    var details: NexusPostDetails { post.details }

    /// A repost with no text and no attachments of its own.
    var isPlainRepost: Bool {
        post.relationships.reposted != nil && details.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && (details.attachments ?? []).isEmpty
    }

    /// The post a card's tags, reply and repost act on (web `getDisplayedPostId`, `PostMain`): the original of
    /// `viewer`'s own plain repost that is not a reply, which the web shows in the repost's place; else this post.
    /// Another user's plain repost keeps its own actions, as on the web. Nil, no actions at all, when that original is
    /// missing or `isDeleted`: the web shows only "deleted" or "not found" there. Nil too when it is a collection, shown
    /// as its own card with its own tags (`RepostPreviewCard`): the web's collection share has no actions. A repost that
    /// is itself deleted (Nexus's flag, `[DELETED]`, or a delete this session) is this post: it shows the placeholder and
    /// opens itself (web `isContentlessRepost`'s `!isPostDeleted`).
    func actionTarget(viewer: String?, isDeleted: (TimelinePost) -> Bool = { $0.isTombstone }) -> TimelinePost? {
        guard isPlainRepost, !isDeleted(self), post.relationships.replied == nil, let viewer, details.author == viewer else { return self }
        guard let original = original?.asTimelinePost, !isDeleted(original) else { return nil }
        guard original.details.kind != "collection" || PostRenderCache.shared.collection(original.details.content) == nil else { return nil }
        return original
    }
}

/// A post nested in another (the original of a repost). Same shape as `TimelinePost` minus the
/// nesting, so previews never recurse.
struct EmbeddedPost: Equatable, Sendable, Codable {
    let post: NexusPost
    let author: NexusUserDetails?
    let attachments: [NexusFileDetails]

    var asTimelinePost: TimelinePost { TimelinePost(post: post, author: author, attachments: attachments) }
}

extension EmbeddedPost {
    /// The post as nested in a repost of it: its own original is dropped, so previews never recurse.
    init(_ post: TimelinePost) {
        self.init(post: post.post, author: post.author, attachments: post.attachments)
    }
}

/// Who-to-follow and hot tags for the discovery drawer.
struct DiscoveryPage: Equatable, Sendable, Codable {
    var suggestions: [NexusUserDetails]
    var hotTags: [NexusHotTag]
}

/// One page of a stream, cached as a unit so the first screen renders without any request.
struct TimelinePage: Equatable, Sendable, Codable {
    var posts: [TimelinePost]
    /// `indexed_at` of the oldest post, used as the `end` cursor of the next page.
    var oldestIndexedAt: NexusTimestamp? { posts.map(\.details.indexedAt).min() }

    /// A page feeds `ForEach`, which needs unique ids, and Nexus does not promise them: a repeated post
    /// keeps its first occurrence. Decoding goes through the same rule, so older cache files are covered.
    init(posts: [TimelinePost]) {
        self.posts = posts.uniqued(by: \.id)
    }

    private enum CodingKeys: String, CodingKey { case posts }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.init(posts: try container.decode([TimelinePost].self, forKey: .posts))
    }
}

/// Reads from Nexus with a local-first cache in front. Every public method is pure IO plus cache
/// bookkeeping; state and presentation live in the models.
struct NexusRepository: Sendable {
    let client: NexusClient
    let endpoints: NexusEndpoints
    let cache: NexusCache
    /// Told which users the moderation account flagged, from every user decoded. Nil records nothing.
    let moderatedUsers: ModeratedUsers?
    /// Lists the viewer's private bookmarks from `/priv/social/v1/bookmarks/` (Nexus `/v1` has no bookmark stream).
    let bookmarkURIs: (@Sendable (String) async throws -> [String])?

    init(
        client: NexusClient,
        endpoints: NexusEndpoints,
        cache: NexusCache,
        moderatedUsers: ModeratedUsers? = nil,
        bookmarkURIs: (@Sendable (String) async throws -> [String])? = nil
    ) {
        self.client = client
        self.endpoints = endpoints
        self.cache = cache
        self.moderatedUsers = moderatedUsers
        self.bookmarkURIs = bookmarkURIs
    }

    // MARK: Cache keys

    /// Every endpoint that takes `viewer_id` returns viewer-specific fields (`relationship`, the tag
    /// `relationship`, `bookmark`), so its key carries the viewer: one account never reads another's
    /// entry. `user` (details only), `notifications` (the viewer's own pubky) and the custom feeds are
    /// not viewer-dependent.
    enum Key {
        /// Stand-in for a request made without a viewer.
        private static func scope(_ viewer: String?) -> String { viewer ?? "-" }

        static func timeline(_ filter: FeedFilter, viewer: String) -> String { "timeline:\(filter.cacheKeyComponent):\(viewer)" }
        static func discovery(viewer: String) -> String { "discovery:\(viewer)" }
        static func post(_ compositeID: String, viewer: String?) -> String { "post:\(compositeID):\(scope(viewer))" }
        static func replies(_ compositeID: String, viewer: String?) -> String { "replies:\(compositeID):\(scope(viewer))" }
        static func collectionItems(_ compositeID: String, viewer: String?) -> String { "collection:\(compositeID):\(scope(viewer))" }
        static func hotTags(_ filter: HotFilter, viewer: String) -> String { "hot:tags:\(filter.cacheKeyComponent):\(viewer)" }
        static func hotUsers(_ filter: HotFilter, viewer: String) -> String { "hot:users:\(filter.cacheKeyComponent):\(viewer)" }
        static func notifications(_ pubky: String) -> String { "notifications:\(pubky)" }
        static func user(_ pubky: String) -> String { "user:\(pubky)" }
        static func userView(_ pubky: String, viewer: String?) -> String { "userview:\(pubky):\(scope(viewer))" }
        static func users(_ source: UserStreamSource, of pubky: String, viewer: String) -> String { "users:\(source.rawValue):\(pubky):\(viewer)" }
    }

    // MARK: Home timeline

    func cachedTimeline(_ filter: FeedFilter, viewer: String) async -> LocalFirstRead<TimelinePage> {
        let read = await cache.localFirst(TimelinePage.self, key: Key.timeline(filter, viewer: viewer), ttl: NexusPolicy.postTTL)
        return await recordingFiles(read, viewer: viewer, posts: { $0.posts })
    }

    /// First page. For the default following feed a cold cache is filled from `v1/bootstrap`.
    /// Bookmark feeds list `/priv/social/v1/bookmarks/` from the viewer's homeserver and hydrate via `v1/stream/posts/by_ids`.
    func fetchTimeline(_ filter: FeedFilter, viewer: String, useBootstrap: Bool) async throws(NexusError) -> TimelinePage {
        let key = Key.timeline(filter, viewer: viewer)
        if filter.bookmarks, let bookmarkURIs {
            let page = try await fetchBookmarkedTimeline(filter, viewer: viewer, bookmarkURIs: bookmarkURIs, skip: 0)
            await cache.write(page, key: key)
            return page
        }
        if useBootstrap, filter == FeedFilter(reach: .following), let page = try await bootstrapTimeline(viewer: viewer) {
            await cache.write(page, key: key)
            return page
        }
        let posts = try await client.getLossy(NexusPost.self, from: endpoints.postStream(filter.query(viewer: viewer)))
        let page = TimelinePage(posts: try await hydrate(posts, viewer: viewer))
        await cache.write(page, key: key)
        return page
    }

    /// Next page: `start = oldest - 1` for timeline sorts, `skip` offset for popularity.
    /// Not cached: the first page is the resumable unit.
    func fetchMoreTimeline(_ filter: FeedFilter, viewer: String, before: NexusTimestamp?, skip: Int) async throws(NexusError) -> [TimelinePost] {
        if filter.bookmarks, let bookmarkURIs {
            return try await fetchBookmarkedTimeline(filter, viewer: viewer, bookmarkURIs: bookmarkURIs, skip: skip).posts
        }
        var query = filter.query(viewer: viewer)
        if filter.pagesByOffset {
            query.skip = skip
        } else if let before {
            query.start = before - 1
        }
        let posts = try await client.getLossy(NexusPost.self, from: endpoints.postStream(query))
        return try await hydrate(posts, viewer: viewer)
    }

    /// Where Nexus has the last post of the page `fetchMoreTimeline` answers with for `before`, by time (`NexusPostKeys`).
    func lastPlaceInTimeline(_ filter: FeedFilter, viewer: String, before: NexusTimestamp) async throws(NexusError) -> NexusTimestamp? {
        var query = filter.query(viewer: viewer)
        query.start = before - 1
        return try await client.get(NexusPostKeys.self, from: endpoints.postKeys(query)).lastPostScore
    }

    /// Reads the viewer's private bookmarks from their homeserver and hydrates matching posts via `v1/stream/posts/by_ids`.
    private func fetchBookmarkedTimeline(
        _ filter: FeedFilter,
        viewer: String,
        bookmarkURIs: @Sendable (String) async throws -> [String],
        skip: Int
    ) async throws(NexusError) -> TimelinePage {
        let uris: [String]
        do {
            uris = try await bookmarkURIs(viewer)
        } catch {
            throw .network
        }
        let compositeIDs = Self.compositeIDs(fromPostURIs: uris).uniqued(by: \.self)
        guard !compositeIDs.isEmpty else { return TimelinePage(posts: []) }
        // Hydrate in batches (up to postsPerPage each), then filter by kind and page.
        var allPosts: [NexusPost] = []
        var offset = 0
        while offset < compositeIDs.count {
            let chunk = Array(compositeIDs[offset..<min(offset + NexusPolicy.postsPerPage, compositeIDs.count)])
            offset += NexusPolicy.postsPerPage
            let batch = try await client.postLossy(
                NexusPost.self,
                to: endpoints.postsByIDs,
                body: NexusPostsByIDsBody(postIDs: chunk, viewerID: viewer, includeAttachmentMetadata: false)
            )
            allPosts.append(contentsOf: batch)
        }
        let filtered = allPosts.filter { post in
            if filter.kind == .all { return post.details.kind != "collection" }
            guard let expected = filter.kind.kind else { return true }
            return PostKind(wireValue: expected) == PostKind(wireValue: post.details.kind)
        }
        .sorted { $0.details.indexedAt > $1.details.indexedAt }
        let pageSlice: [NexusPost]
        if skip >= filtered.count {
            pageSlice = []
        } else {
            pageSlice = Array(filtered[skip..<min(skip + NexusPolicy.postsPerPage, filtered.count)])
        }
        return TimelinePage(posts: try await hydrate(pageSlice, viewer: viewer))
    }

    // MARK: Users

    func cachedUser(_ pubky: String, viewer: String?) async -> LocalFirstRead<NexusUser> {
        await cache.localFirst(NexusUser.self, key: Key.userView(pubky, viewer: viewer), ttl: NexusPolicy.userTTL)
    }

    func fetchUser(_ pubky: String, viewer: String?) async throws(NexusError) -> NexusUser {
        let user = try await client.get(NexusUser.self, from: endpoints.userView(pubky, viewerID: viewer))
        await cache.write(user, key: Key.userView(pubky, viewer: viewer))
        await remember([user])
        return user
    }

    // MARK: User lists (profile followers / following / friends)

    func cachedUsers(_ source: UserStreamSource, of pubky: String, viewer: String) async -> LocalFirstRead<[NexusUser]> {
        await cache.localFirst([NexusUser].self, key: Key.users(source, of: pubky, viewer: viewer), ttl: NexusPolicy.userTTL)
    }

    /// First page of `v0/stream/users?source=…&user_id=…`, cached as the resumable unit.
    func fetchUsers(_ source: UserStreamSource, of pubky: String, viewer: String) async throws(NexusError) -> [NexusUser] {
        let users = try await client.getLossy(NexusUser.self, from: endpoints.userStream(source: source, userID: pubky, viewerID: viewer, limit: NexusPolicy.usersPerPage)).uniqued(by: \.details.id)
        await cache.write(users, key: Key.users(source, of: pubky, viewer: viewer))
        await remember(users)
        return users
    }

    /// Next page by offset; not cached.
    func fetchMoreUsers(_ source: UserStreamSource, of pubky: String, viewer: String, skip: Int) async throws(NexusError) -> [NexusUser] {
        let users = try await client.getLossy(NexusUser.self, from: endpoints.userStream(source: source, userID: pubky, viewerID: viewer, limit: NexusPolicy.usersPerPage, skip: skip)).uniqued(by: \.details.id)
        await remember(users)
        return users
    }

    /// A page of the profile's tags by offset (`v0/user/{id}/tags`); not cached.
    func fetchUserTags(_ pubky: String, viewer: String?, skip: Int) async throws(NexusError) -> [NexusTag] {
        try await client.getLossy(NexusTag.self, from: endpoints.userTags(pubky, viewerID: viewer, skip: skip, limit: NexusPolicy.userTagsPerPage)).uniqued(by: \.label)
    }

    /// A page of the post's tags by offset (`v0/post/{author}/{id}/tags`); not cached.
    func fetchPostTags(author: String, id: String, viewer: String?, skip: Int) async throws(NexusError) -> [NexusTag] {
        try await client.getLossy(NexusTag.self, from: endpoints.postTags(author: author, postID: id, viewerID: viewer, skip: skip, limit: NexusPolicy.postTagsPerPage)).uniqued(by: \.label)
    }

    /// Details for a set of users (taggers), cache-first with one `users/by_ids` call for the rest.
    func fetchUserDetails(_ pubkys: [String], viewer: String?) async throws(NexusError) -> [String: NexusUserDetails] {
        var found: [String: NexusUserDetails] = [:]
        var missing: [String] = []
        for pubky in Set(pubkys) {
            if case .fresh(let details) = await cache.localFirst(NexusUserDetails.self, key: Key.user(pubky), ttl: NexusPolicy.userTTL) {
                found[pubky] = details
            } else {
                missing.append(pubky)
            }
        }
        if !missing.isEmpty {
            let users = try await client.postLossy(NexusUser.self, to: endpoints.usersByIDs, body: NexusUsersByIDsBody(userIDs: missing.sorted(), viewerID: viewer, depth: 0)).uniqued(by: \.details.id)
            for user in users { found[user.details.id] = user.details }
            await remember(users)
        }
        return found
    }

    // MARK: Discovery (right drawer)

    func cachedDiscovery(viewer: String) async -> LocalFirstRead<DiscoveryPage> {
        await cache.localFirst(DiscoveryPage.self, key: Key.discovery(viewer: viewer), ttl: NexusPolicy.userTTL)
    }

    func fetchDiscovery(viewer: String) async throws(NexusError) -> DiscoveryPage {
        async let usersTask = client.getLossy(NexusUser.self, from: endpoints.userStream(source: .recommended, userID: viewer, viewerID: viewer, limit: NexusPolicy.suggestionsCount))
        async let tagsTask = client.getLossy(NexusHotTag.self, from: endpoints.hotTags(limit: NexusPolicy.hotTagsCount))
        let users: [NexusUser]
        let tags: [NexusHotTag]
        do {
            (users, tags) = try await (usersTask, tagsTask)
        } catch let error as NexusError {
            throw error
        } catch {
            throw NexusError.network
        }
        let page = DiscoveryPage(suggestions: users.map(\.details).uniqued(by: \.id), hotTags: tags.uniqued(by: \.label))
        await cache.write(page, key: Key.discovery(viewer: viewer))
        await remember(users.uniqued(by: \.details.id))
        return page
    }

    private func bootstrapTimeline(viewer: String) async throws(NexusError) -> TimelinePage? {
        let bootstrap: NexusBootstrap
        do {
            bootstrap = try await client.get(NexusBootstrap.self, from: endpoints.bootstrap(viewer))
        } catch .notFound {
            return nil
        }
        guard bootstrap.indexed else { return nil }

        // Nexus data can repeat a key (the same author twice, two posts sharing a file): first wins, never trap.
        let usersByID = Dictionary(bootstrap.users.map { ($0.details.id, $0.details) }, uniquingKeysWith: { first, _ in first })
        let filesByURI = Dictionary(bootstrap.files.map { ($0.uri, $0) }, uniquingKeysWith: { first, _ in first })
        await cache.recordFiles(Array(filesByURI.values), blobsOf: viewer)
        await remember(bootstrap.users.uniqued(by: \.details.id))
        let postsByID = Dictionary(bootstrap.posts.map { ($0.details.compositeID, $0) }, uniquingKeysWith: { first, _ in first })
        let ordered = bootstrap.ids.stream.uniqued(by: \.self).compactMap { postsByID[$0] }
        let posts = try await hydrate(ordered, viewer: viewer, knownUsers: usersByID, knownFiles: filesByURI, knownPosts: postsByID)
        return TimelinePage(posts: posts)
    }

    // MARK: Post detail

    func cachedPost(_ compositeID: String, viewer: String?) async -> LocalFirstRead<TimelinePost> {
        let read = await cache.localFirst(TimelinePost.self, key: Key.post(compositeID, viewer: viewer), ttl: NexusPolicy.postTTL)
        return await recordingFiles(read, viewer: viewer, posts: { [$0] })
    }

    func fetchPost(author: String, postID: String, viewer: String?) async throws(NexusError) -> TimelinePost {
        let post = try await client.get(NexusPost.self, from: endpoints.postView(author: author, postID: postID, viewerID: viewer))
        guard let hydrated = try await hydrate([post], viewer: viewer).first else { throw NexusError.decoding("empty hydration") }
        await cache.write(hydrated, key: Key.post(hydrated.id, viewer: viewer))
        return hydrated
    }

    func cachedReplies(_ compositeID: String, viewer: String?) async -> LocalFirstRead<TimelinePage> {
        let read = await cache.localFirst(TimelinePage.self, key: Key.replies(compositeID, viewer: viewer), ttl: NexusPolicy.postTTL)
        return await recordingFiles(read, viewer: viewer, posts: { $0.posts })
    }

    func fetchReplies(author: String, postID: String, viewer: String?) async throws(NexusError) -> TimelinePage {
        var query = PostStreamQuery(source: .postReplies)
        query.authorID = author
        query.postID = postID
        query.viewerID = viewer
        query.limit = NexusPolicy.streamMaxLimit
        query.order = .ascending
        let posts = try await client.getLossy(NexusPost.self, from: endpoints.postStream(query))
        let page = TimelinePage(posts: try await hydrate(posts, viewer: viewer))
        await cache.write(page, key: Key.replies("\(author):\(postID)", viewer: viewer))
        return page
    }

    // MARK: Hot (web `HotTagsCardsSection`, `HotTagsOverview`, `HotActiveUsers`)

    func cachedHotTags(_ filter: HotFilter, viewer: String) async -> LocalFirstRead<[NexusHotTag]> {
        await cache.localFirst([NexusHotTag].self, key: Key.hotTags(filter, viewer: viewer), ttl: NexusPolicy.hotTTL)
    }

    func fetchHotTags(_ filter: HotFilter, viewer: String) async throws(NexusError) -> [NexusHotTag] {
        let url = endpoints.hotTags(limit: NexusPolicy.hotPageTagsCount, taggersLimit: NexusPolicy.hotTaggersPerTag, timeframe: filter.timeframe, reach: filter.reach.hotReachParameter, userID: viewer)
        let tags = try await client.getLossy(NexusHotTag.self, from: url).uniqued(by: \.label)
        await cache.write(tags, key: Key.hotTags(filter, viewer: viewer))
        return tags
    }

    func cachedHotUsers(_ filter: HotFilter, viewer: String) async -> LocalFirstRead<[NexusUser]> {
        await cache.localFirst([NexusUser].self, key: Key.hotUsers(filter, viewer: viewer), ttl: NexusPolicy.hotTTL)
    }

    /// `source=influencers` scoped by reach and timeframe.
    func fetchHotUsers(_ filter: HotFilter, viewer: String) async throws(NexusError) -> [NexusUser] {
        let url = endpoints.userStream(source: .influencers, userID: viewer, viewerID: viewer, limit: NexusPolicy.hotUsersCount, reach: filter.reach.hotReachParameter, timeframe: filter.timeframe)
        let users = try await client.getLossy(NexusUser.self, from: url).uniqued(by: \.details.id)
        await cache.write(users, key: Key.hotUsers(filter, viewer: viewer))
        await remember(users)
        return users
    }

    // MARK: Search (web `search.api.ts`; results are ids, hydrated here)

    func searchTags(prefix: String) async throws(NexusError) -> [String] {
        try await client.get([String].self, from: endpoints.searchTags(prefix: prefix, limit: NexusPolicy.searchResultsPerSection))
    }

    /// Ids of users whose display name starts with `prefix`.
    func searchUserIDs(prefix: String, limit: Int = NexusPolicy.searchResultsPerSection) async throws(NexusError) -> [String] {
        try await client.get([String].self, from: endpoints.searchUsers(prefix: prefix, limit: limit))
    }

    /// Ids of users whose pubky starts with `prefix`.
    func searchUserIDs(byID prefix: String, limit: Int = NexusPolicy.searchResultsPerSection) async throws(NexusError) -> [String] {
        try await client.get([String].self, from: endpoints.searchUsers(byID: prefix, limit: limit))
    }

    func searchUsers(prefix: String, viewer: String, limit: Int = NexusPolicy.searchResultsPerSection) async throws(NexusError) -> [NexusUserDetails] {
        try await userDetails(ordered: try await searchUserIDs(prefix: prefix, limit: limit), viewer: viewer)
    }

    func searchUsers(byID prefix: String, viewer: String, limit: Int = NexusPolicy.searchResultsPerSection) async throws(NexusError) -> [NexusUserDetails] {
        try await userDetails(ordered: try await searchUserIDs(byID: prefix, limit: limit), viewer: viewer)
    }

    /// Details in the order of `ids`; ids Nexus has no profile for are dropped.
    func userDetails(ordered ids: [String], viewer: String?) async throws(NexusError) -> [NexusUserDetails] {
        let ids = ids.uniqued(by: \.self)
        guard !ids.isEmpty else { return [] }
        let found = try await fetchUserDetails(ids, viewer: viewer)
        return ids.compactMap { found[$0] }
    }

    /// People tagged with all of `tags`, best score first.
    func searchUsers(byTags tags: [String], viewer: String) async throws(NexusError) -> [NexusUserDetails] {
        let hits = try await client.getLossy(NexusUserTagSearchHit.self, from: endpoints.searchUsers(byTags: tags, limit: NexusPolicy.searchResultsPerSection))
        return try await userDetails(ordered: hits.map(\.userID), viewer: viewer)
    }

    func searchPosts(query: String, viewer: String) async throws(NexusError) -> [TimelinePost] {
        let hits = try await client.getLossy(NexusContentSearchHit.self, from: endpoints.searchPosts(query: query, limit: NexusPolicy.searchResultsPerSection))
        let ids = hits.map(\.postKey).uniqued(by: \.self)
        guard !ids.isEmpty else { return [] }
        let posts = try await client.postLossy(NexusPost.self, to: endpoints.postsByIDs, body: NexusPostsByIDsBody(postIDs: ids, viewerID: viewer, includeAttachmentMetadata: false))
        let byID = Dictionary(posts.map { ($0.details.compositeID, $0) }, uniquingKeysWith: { first, _ in first })
        return try await hydrate(ids.compactMap { byID[$0] }, viewer: viewer)
    }

    // MARK: Notifications

    func cachedNotifications(_ pubky: String) async -> LocalFirstRead<[NexusNotification]> {
        await cache.localFirst([NexusNotification].self, key: Key.notifications(pubky), ttl: NexusPolicy.hotTTL)
    }

    /// Newest page, cached; `start` pages older, from that timestamp on (itself included), and is not cached.
    func fetchNotifications(_ pubky: String, start: NexusTimestamp? = nil) async throws(NexusError) -> [NexusNotification] {
        let items = try await client.getLossy(NexusNotification.self, from: endpoints.notifications(pubky, limit: NexusPolicy.notificationsPerPage, start: start)).uniqued(by: \.id)
        if start == nil { await cache.write(items, key: Key.notifications(pubky)) }
        return items
    }

    // MARK: Collections

    func cachedCollectionItems(_ compositeID: String, viewer: String?) async -> LocalFirstRead<TimelinePage> {
        let read = await cache.localFirst(TimelinePage.self, key: Key.collectionItems(compositeID, viewer: viewer), ttl: NexusPolicy.postTTL)
        return await recordingFiles(read, viewer: viewer, posts: { $0.posts })
    }

    /// The collection's member posts in envelope order, from `posts/by_ids` (the envelope is the
    /// source of truth for membership and ordering, like the web's `sortPostIdsByMembership`).
    func fetchCollectionItems(_ collection: CollectionContent, compositeID: String, viewer: String?) async throws(NexusError) -> TimelinePage {
        let ids = Self.compositeIDs(fromPostURIs: collection.items)
        var found: [String: NexusPost] = [:]
        for chunk in stride(from: 0, to: ids.count, by: NexusPolicy.byIDsChunk).map({ Array(ids[$0..<min($0 + NexusPolicy.byIDsChunk, ids.count)]) }) {
            let posts = try await client.postLossy(NexusPost.self, to: endpoints.postsByIDs, body: NexusPostsByIDsBody(postIDs: chunk, viewerID: viewer, includeAttachmentMetadata: false))
            for post in posts where found[post.details.compositeID] == nil { found[post.details.compositeID] = post }
        }
        let ordered = ids.compactMap { found[$0] }
        let page = TimelinePage(posts: try await hydrate(ordered, viewer: viewer))
        await cache.write(page, key: Key.collectionItems(compositeID, viewer: viewer))
        return page
    }

    /// A post URI of either layout → `author:id`: `pubky://{author}/pub/pubky.app/posts/{id}`, the v1
    /// `…/pub/social/v1/posts/{id}` and a v1 version `…/posts/{id}/{editId}.json` (`SocialURI.compositeID`), dropping
    /// malformed URIs and duplicates while keeping order (web `collectionItemsToPostIds`).
    static func compositeIDs(fromPostURIs uris: [String]) -> [String] {
        var seen = Set<String>()
        return uris.compactMap { uri -> String? in
            guard let id = SocialURI.compositeID(uri, domain: .posts) else { return nil }
            return seen.insert(id).inserted ? id : nil
        }
    }

    // MARK: Hydration

    /// Attaches author details, attachment metadata and repost originals. Entries already in `knownUsers`, `knownFiles`
    /// or `knownPosts` (e.g. from `v0/bootstrap`) are reused without extra requests; missing users come from the cache
    /// when fresh or one `users/by_ids` call, missing 0.x files from `files/by_ids`, and missing repost originals from
    /// `posts/by_ids`.
    func hydrate(
        _ posts: [NexusPost],
        viewer: String?,
        knownUsers: [String: NexusUserDetails] = [:],
        knownFiles: [String: NexusFileDetails] = [:],
        knownPosts: [String: NexusPost] = [:]
    ) async throws(NexusError) -> [TimelinePost] {
        let posts = posts.uniqued(by: \.details.compositeID)
        var hydrated = try await hydrateShallow(posts, viewer: viewer, knownUsers: knownUsers, knownFiles: knownFiles)
        let originalIDs = Self.compositeIDs(fromPostURIs: posts.compactMap(\.relationships.reposted))
        guard !originalIDs.isEmpty else { return hydrated }

        var originalPosts: [NexusPost] = []
        var missingOriginalIDs: [String] = []
        for id in originalIDs {
            if let known = knownPosts[id] {
                originalPosts.append(known)
            } else {
                missingOriginalIDs.append(id)
            }
        }
        for chunk in stride(from: 0, to: missingOriginalIDs.count, by: NexusPolicy.byIDsChunk).map({ Array(missingOriginalIDs[$0..<min($0 + NexusPolicy.byIDsChunk, missingOriginalIDs.count)]) }) {
            let fetched = try await client.postLossy(NexusPost.self, to: endpoints.postsByIDs, body: NexusPostsByIDsBody(postIDs: chunk, viewerID: viewer, includeAttachmentMetadata: false))
            originalPosts.append(contentsOf: fetched)
        }
        var originals: [String: EmbeddedPost] = [:]
        for item in try await hydrateShallow(originalPosts.uniqued(by: \.details.compositeID), viewer: viewer, knownUsers: knownUsers, knownFiles: knownFiles) {
            originals[item.id] = EmbeddedPost(post: item.post, author: item.author, attachments: item.attachments)
        }
        for index in hydrated.indices {
            guard let uri = hydrated[index].post.relationships.reposted, let id = Self.compositeIDs(fromPostURIs: [uri]).first else { continue }
            hydrated[index].original = originals[id]
        }
        return hydrated
    }

    /// Authors and attachments only; no nested originals.
    private func hydrateShallow(
        _ posts: [NexusPost],
        viewer: String?,
        knownUsers: [String: NexusUserDetails] = [:],
        knownFiles: [String: NexusFileDetails] = [:]
    ) async throws(NexusError) -> [TimelinePost] {
        guard !posts.isEmpty else { return [] }

        var authors: [String: NexusUserDetails] = [:]
        var missingAuthors: [String] = []
        for pubky in Set(posts.map(\.details.author)) {
            if let known = knownUsers[pubky] {
                authors[pubky] = known
            } else if case .fresh(let details) = await cache.localFirst(NexusUserDetails.self, key: Key.user(pubky), ttl: NexusPolicy.userTTL) {
                authors[pubky] = details
            } else {
                missingAuthors.append(pubky)
            }
        }
        if !missingAuthors.isEmpty {
            let users = try await client.postLossy(
                NexusUser.self,
                to: endpoints.usersByIDs,
                body: NexusUsersByIDsBody(userIDs: missingAuthors.sorted(), viewerID: viewer, depth: 0)
            ).uniqued(by: \.details.id)
            for user in users { authors[user.details.id] = user.details }
            await remember(users)
        }

        // v1 media has no metadata node in Nexus (`files/by_ids` answers nothing for it): `attachments(of:in:)` builds
        // its row from the URI, so only the 0.x URIs not already provided (e.g. by bootstrap) are asked for.
        let uris = Array(Set(posts.flatMap { $0.details.attachments ?? [] }))
            .filter { !SocialURI.isV1Address($0) && knownFiles[$0] == nil }
            .sorted()
        var files = knownFiles
        if !uris.isEmpty {
            let fetched = try await client.postLossy(NexusFileDetails.self, to: endpoints.filesByIDs, body: NexusFilesByIDsBody(uris: uris)).uniqued(by: \.uri)
            for file in fetched { files[file.uri] = file }
            await cache.recordFiles(fetched, blobsOf: viewer)
        }

        return posts.map { post in
            TimelinePost(post: post, author: authors[post.details.author], attachments: Self.attachments(of: post, in: files))
        }
    }

    /// The files of `posts` and of their reposted originals into the file table.
    private func recordFiles(of posts: [TimelinePost], viewer: String?) async {
        await cache.recordFiles(posts.flatMap { $0.attachments + ($0.original?.attachments ?? []) }, blobsOf: viewer)
    }

    /// A cache hit teaches the file table what the fetch that stored it did.
    private func recordingFiles<Value: Sendable>(_ read: LocalFirstRead<Value>, viewer: String?, posts: (Value) -> [TimelinePost]) async -> LocalFirstRead<Value> {
        switch read {
        case .fresh(let value), .stale(let value): await recordFiles(of: posts(value), viewer: viewer)
        case .miss: break
        }
        return read
    }

    /// Caches each user's details, and tells `moderatedUsers` which of them the moderation account flagged. Every user the
    /// repository decodes goes through here, except the onboarding's follow suggestions (`OnboardingNexus`, drawn before
    /// `MainView`, so unblurred): avatars are drawn from details alone, which carry no tags, and whole pages come back
    /// from the cache without a user read, so the flags are kept apart from both.
    private func remember(_ users: [NexusUser]) async {
        for user in users { await cache.write(user.details, key: Key.user(user.details.id)) }
        guard let moderatedUsers else { return }
        let rules = ModerationRules(configuration: endpoints.configuration)
        let flags = Dictionary(users.map { ($0.details.id, rules.isModerated($0.tags)) }, uniquingKeysWith: { first, _ in first })
        await moderatedUsers.record(flags)
    }

    /// The post's files in order, one per URI (an author can list the same file twice; the cards key rows by URI). A v1
    /// URI Nexus gave no details for is synthesised from the URI (`NexusFileDetails.v1Media`, web `toV1FileDetails`);
    /// one the data model refuses is dropped, like any URI without details.
    private static func attachments(of post: NexusPost, in files: [String: NexusFileDetails]) -> [NexusFileDetails] {
        (post.details.attachments ?? []).uniqued(by: \.self).compactMap { uri in
            files[uri] ?? (SocialURI.isV1Address(uri) ? NexusFileDetails.v1Media(uri: uri) : nil)
        }
    }
}
