import Foundation

/// A post ready for rendering: the Nexus post plus the author details and attachment metadata
/// the card needs. `nil` author means Nexus has not indexed that profile (yet).
struct TimelinePost: Identifiable, Equatable, Sendable, Codable {
    let post: NexusPost
    let author: NexusUserDetails?
    let attachments: [NexusFileDetails]

    var id: String { post.details.compositeID }
    var details: NexusPostDetails { post.details }
}

/// One page of a stream, cached as a unit so the first screen renders without any request.
struct TimelinePage: Equatable, Sendable, Codable {
    var posts: [TimelinePost]
    /// `indexed_at` of the oldest post, used as the `end` cursor of the next page.
    var oldestIndexedAt: NexusTimestamp? { posts.map(\.details.indexedAt).min() }
}

/// Home feed reach, the subset of `StreamSource` the home screen offers (web `REACH`).
enum HomeReach: String, CaseIterable, Identifiable, Sendable {
    case following
    case friends
    case all

    var id: String { rawValue }

    var title: String {
        switch self {
        case .following: return "Following"
        case .friends: return "Friends"
        case .all: return "All"
        }
    }

    var source: StreamSource {
        switch self {
        case .following: return .following
        case .friends: return .friends
        case .all: return .all
        }
    }
}

/// Reads from Nexus with a local-first cache in front. Every public method is pure IO plus cache
/// bookkeeping; state and presentation live in the models.
struct NexusRepository: Sendable {
    let client: NexusClient
    let endpoints: NexusEndpoints
    let cache: NexusCache

    init(client: NexusClient, endpoints: NexusEndpoints, cache: NexusCache) {
        self.client = client
        self.endpoints = endpoints
        self.cache = cache
    }

    // MARK: Cache keys

    enum Key {
        static func timeline(reach: HomeReach, viewer: String) -> String { "timeline:\(reach.rawValue):\(viewer)" }
        static func post(_ compositeID: String) -> String { "post:\(compositeID)" }
        static func replies(_ compositeID: String) -> String { "replies:\(compositeID)" }
        static func user(_ pubky: String) -> String { "user:\(pubky)" }
    }

    // MARK: Home timeline

    func cachedTimeline(reach: HomeReach, viewer: String) async -> LocalFirstRead<TimelinePage> {
        await cache.localFirst(TimelinePage.self, key: Key.timeline(reach: reach, viewer: viewer), ttl: NexusPolicy.postTTL)
    }

    /// First page. For the following feed a cold cache is filled from `v0/bootstrap`, which
    /// returns posts, authors and files in one round trip.
    func fetchTimeline(reach: HomeReach, viewer: String, useBootstrap: Bool) async throws(NexusError) -> TimelinePage {
        let key = Key.timeline(reach: reach, viewer: viewer)
        if reach == .following, useBootstrap, let page = try await bootstrapTimeline(viewer: viewer) {
            await cache.write(page, key: key)
            return page
        }
        let posts = try await client.get([NexusPost].self, from: endpoints.postStream(timelineQuery(reach: reach, viewer: viewer)))
        let page = TimelinePage(posts: try await hydrate(posts, viewer: viewer))
        await cache.write(page, key: key)
        return page
    }

    /// Posts older than `before`. Not cached: the first page is the resumable unit.
    func fetchOlderTimeline(reach: HomeReach, viewer: String, before: NexusTimestamp) async throws(NexusError) -> [TimelinePost] {
        var query = timelineQuery(reach: reach, viewer: viewer)
        query.end = before
        let posts = try await client.get([NexusPost].self, from: endpoints.postStream(query))
        return try await hydrate(posts, viewer: viewer)
    }

    private func timelineQuery(reach: HomeReach, viewer: String) -> PostStreamQuery {
        var query = PostStreamQuery(source: reach.source)
        query.viewerID = viewer
        if reach != .all { query.observerID = viewer }
        return query
    }

    private func bootstrapTimeline(viewer: String) async throws(NexusError) -> TimelinePage? {
        let bootstrap: NexusBootstrap
        do {
            bootstrap = try await client.get(NexusBootstrap.self, from: endpoints.bootstrap(viewer))
        } catch .notFound {
            return nil
        }
        guard bootstrap.indexed else { return nil }

        let usersByID = Dictionary(uniqueKeysWithValues: bootstrap.users.map { ($0.details.id, $0.details) })
        let filesByURI = Dictionary(uniqueKeysWithValues: bootstrap.files.map { ($0.uri, $0) })
        for details in usersByID.values {
            await cache.write(details, key: Key.user(details.id))
        }
        let postsByID = Dictionary(uniqueKeysWithValues: bootstrap.posts.map { ($0.details.compositeID, $0) })
        let ordered = bootstrap.ids.stream.compactMap { postsByID[$0] }
        let posts = ordered.map { post in
            TimelinePost(
                post: post,
                author: usersByID[post.details.author],
                attachments: (post.details.attachments ?? []).compactMap { filesByURI[$0] }
            )
        }
        return TimelinePage(posts: posts)
    }

    // MARK: Post detail

    func cachedPost(_ compositeID: String) async -> LocalFirstRead<TimelinePost> {
        await cache.localFirst(TimelinePost.self, key: Key.post(compositeID), ttl: NexusPolicy.postTTL)
    }

    func fetchPost(author: String, postID: String, viewer: String?) async throws(NexusError) -> TimelinePost {
        let post = try await client.get(NexusPost.self, from: endpoints.postView(author: author, postID: postID, viewerID: viewer))
        guard let hydrated = try await hydrate([post], viewer: viewer).first else { throw NexusError.decoding("empty hydration") }
        await cache.write(hydrated, key: Key.post(hydrated.id))
        return hydrated
    }

    func cachedReplies(_ compositeID: String) async -> LocalFirstRead<TimelinePage> {
        await cache.localFirst(TimelinePage.self, key: Key.replies(compositeID), ttl: NexusPolicy.postTTL)
    }

    func fetchReplies(author: String, postID: String, viewer: String?) async throws(NexusError) -> TimelinePage {
        var query = PostStreamQuery(source: .postReplies)
        query.authorID = author
        query.postID = postID
        query.viewerID = viewer
        query.limit = NexusPolicy.streamMaxLimit
        query.order = .ascending
        let posts = try await client.get([NexusPost].self, from: endpoints.postStream(query))
        let page = TimelinePage(posts: try await hydrate(posts, viewer: viewer))
        await cache.write(page, key: Key.replies("\(author):\(postID)"))
        return page
    }

    // MARK: Hydration

    /// Attaches author details and attachment metadata. Users come from the cache when fresh,
    /// otherwise from one `users/by_ids` call; files from one `files/by_ids` call.
    func hydrate(_ posts: [NexusPost], viewer: String?) async throws(NexusError) -> [TimelinePost] {
        guard !posts.isEmpty else { return [] }

        var authors: [String: NexusUserDetails] = [:]
        var missingAuthors: [String] = []
        for pubky in Set(posts.map(\.details.author)) {
            if case .fresh(let details) = await cache.localFirst(NexusUserDetails.self, key: Key.user(pubky), ttl: NexusPolicy.userTTL) {
                authors[pubky] = details
            } else {
                missingAuthors.append(pubky)
            }
        }
        if !missingAuthors.isEmpty {
            let users = try await client.post(
                [NexusUser].self,
                to: endpoints.usersByIDs,
                body: NexusUsersByIDsBody(userIDs: missingAuthors.sorted(), viewerID: viewer, depth: 0)
            )
            for user in users {
                authors[user.details.id] = user.details
                await cache.write(user.details, key: Key.user(user.details.id))
            }
        }

        let uris = Array(Set(posts.flatMap { $0.details.attachments ?? [] })).sorted()
        var files: [String: NexusFileDetails] = [:]
        if !uris.isEmpty {
            let fetched = try await client.post([NexusFileDetails].self, to: endpoints.filesByIDs, body: NexusFilesByIDsBody(uris: uris))
            for file in fetched { files[file.uri] = file }
        }

        return posts.map { post in
            TimelinePost(
                post: post,
                author: authors[post.details.author],
                attachments: (post.details.attachments ?? []).compactMap { files[$0] }
            )
        }
    }
}
