import Foundation

/// Stream sources accepted by `v0/stream/posts` (`StreamSource` on the web).
enum StreamSource: String, Sendable {
    case all
    case following
    case followers
    case friends
    case wot
    case bookmarks
    case postReplies = "post_replies"
    case author
    case authorReplies = "author_replies"
    case collection
}

enum StreamSorting: String, Sendable {
    case timeline
    case engagement = "total_engagement"
}

enum UserStreamSource: String, Sendable {
    case recommended
    case influencers
    case followers
    case following
    case friends
}

enum StreamOrder: String, Sendable {
    case ascending
    case descending
}

/// Query parameters for a post stream. Only non-nil values are emitted.
struct PostStreamQuery: Equatable, Sendable {
    var source: StreamSource
    var observerID: String?
    var viewerID: String?
    var authorID: String?
    var postID: String?
    var sorting: StreamSorting = .timeline
    var order: StreamOrder?
    var kind: String?
    var tags: [String] = []
    var limit: Int = NexusPolicy.postsPerPage
    var skip: Int?
    /// Timeline streams are descending: `start` is the newest `indexed_at` to return (inclusive),
    /// `end` the oldest. Paging older uses `start = oldest - 1`, like the web app's
    /// `setStreamPagination`; fetching newer uses `end = newest + 1`.
    var start: NexusTimestamp?
    var end: NexusTimestamp?

    var queryItems: [URLQueryItem] {
        var items = [URLQueryItem(name: "source", value: source.rawValue)]
        func add(_ name: String, _ value: String?) {
            if let value, !value.isEmpty { items.append(URLQueryItem(name: name, value: value)) }
        }
        add("observer_id", observerID)
        add("viewer_id", viewerID)
        add("author_id", authorID)
        add("post_id", postID)
        add("sorting", sorting.rawValue)
        add("order", order?.rawValue)
        add("kind", kind)
        add("tags", tags.isEmpty ? nil : tags.joined(separator: ","))
        add("limit", String(limit))
        add("skip", skip.map(String.init))
        add("start", start.map(String.init))
        add("end", end.map(String.init))
        return items
    }
}

/// URL builders for the Nexus API and CDN, mirroring the web app's `*.api.ts` files.
struct NexusEndpoints: Sendable {
    let configuration: AppConfiguration

    private func nexus(_ path: String, query: [URLQueryItem] = []) -> URL {
        var url = configuration.nexusURL
        for segment in path.split(separator: "/") {
            url.append(component: String(segment))
        }
        guard !query.isEmpty, var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return url
        }
        components.queryItems = query
        return components.url ?? url
    }

    private func viewerQuery(_ viewerID: String?) -> [URLQueryItem] {
        viewerID.map { [URLQueryItem(name: "viewer_id", value: $0)] } ?? []
    }

    // MARK: Streams

    func postStream(_ query: PostStreamQuery) -> URL {
        nexus("v0/stream/posts", query: query.queryItems)
    }

    var postsByIDs: URL { nexus("v0/stream/posts/by_ids") }

    /// `v0/stream/users?source=…&user_id=…` (recommended, influencers, followers, …).
    func userStream(source: UserStreamSource, userID: String?, viewerID: String?, limit: Int, skip: Int? = nil) -> URL {
        var items = [URLQueryItem(name: "source", value: source.rawValue)]
        if let userID { items.append(URLQueryItem(name: "user_id", value: userID)) }
        if let viewerID { items.append(URLQueryItem(name: "viewer_id", value: viewerID)) }
        items.append(URLQueryItem(name: "limit", value: String(limit)))
        if let skip { items.append(URLQueryItem(name: "skip", value: String(skip))) }
        return nexus("v0/stream/users", query: items)
    }

    /// `v0/tags/hot?limit=…`.
    func hotTags(limit: Int) -> URL {
        nexus("v0/tags/hot", query: [URLQueryItem(name: "limit", value: String(limit))])
    }
    var usersByIDs: URL { nexus("v0/stream/users/by_ids") }
    var filesByIDs: URL { nexus("v0/files/by_ids") }

    // MARK: Posts

    func postView(author: String, postID: String, viewerID: String?) -> URL {
        nexus("v0/post/\(author)/\(postID)", query: viewerQuery(viewerID))
    }

    // MARK: Users

    func userView(_ pubky: String, viewerID: String?) -> URL {
        nexus("v0/user/\(pubky)", query: viewerQuery(viewerID))
    }

    func userDetails(_ pubky: String) -> URL {
        nexus("v0/user/\(pubky)/details")
    }

    func bootstrap(_ pubky: String) -> URL {
        nexus("v0/bootstrap/\(pubky)")
    }

    // MARK: CDN

    /// `{cdn}/avatar/{pubky}?v={indexed_at}`.
    func avatarURL(pubky: String, indexedAt: NexusTimestamp) -> URL {
        var components = URLComponents(
            url: configuration.cdnURL.appending(path: "avatar").appending(component: pubky),
            resolvingAgainstBaseURL: false
        )
        components?.queryItems = [URLQueryItem(name: "v", value: String(indexedAt))]
        return components?.url ?? configuration.cdnURL
    }

    /// `{cdn}/files/{owner}/{fileId}/{variant}`; Nexus hands back that relative path in `urls`.
    func fileURL(relativePath: String) -> URL {
        var url = configuration.cdnURL.appending(path: "files")
        for segment in relativePath.split(separator: "/") {
            url.append(component: String(segment))
        }
        return url
    }
}

/// Product-wide read policy, mirroring `src/config/nexus.ts` and the runtime TTL defaults.
enum NexusPolicy {
    static let postsPerPage = 10
    /// `NEXUS_USERS_PER_PAGE`: followers / following / friends lists.
    static let usersPerPage = 10
    static let streamMaxLimit = 50
    /// Ids per `*/by_ids` request when resolving collection members.
    static let byIDsChunk = 20
    /// `ttlPostMs`: posts and post streams.
    static let postTTL: Duration = .seconds(300)
    /// `ttlUserMs`.
    static let userTTL: Duration = .seconds(600)
    /// "Who to follow" entries in the discovery drawer (Figma shows three).
    static let suggestionsCount = 3
    static let hotTagsCount = 3
}
