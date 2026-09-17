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

/// `timeframe` accepted by hot tags and the influencers stream (`UserStreamTimeframe`).
enum HotTimeframe: String, CaseIterable, Identifiable, Sendable, Codable {
    case today
    case thisWeek = "this_week"
    case thisMonth = "this_month"
    case allTime = "all_time"

    var id: String { rawValue }

    var title: String {
        switch self {
        case .today: return "Today"
        case .thisWeek: return "This week"
        case .thisMonth: return "This month"
        case .allTime: return "All time"
        }
    }

    /// Web `TIMEFRAME_POST_COUNT_LABEL`.
    func postsLabel(_ count: Int) -> String {
        switch self {
        case .today: return "\(count) posts today."
        case .thisWeek: return "\(count) posts this week."
        case .thisMonth: return "\(count) posts this month."
        case .allTime: return "\(count) posts."
        }
    }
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

    /// `v0/stream/users?source=…&user_id=…` (recommended, influencers, followers, …). `reach` and
    /// `timeframe` scope the influencers source; `reach` needs `user_id`.
    func userStream(source: UserStreamSource, userID: String?, viewerID: String?, limit: Int, skip: Int? = nil, reach: String? = nil, timeframe: HotTimeframe? = nil) -> URL {
        var items = [URLQueryItem(name: "source", value: source.rawValue)]
        if let userID { items.append(URLQueryItem(name: "user_id", value: userID)) }
        if let viewerID { items.append(URLQueryItem(name: "viewer_id", value: viewerID)) }
        if let reach { items.append(URLQueryItem(name: "reach", value: reach)) }
        if let timeframe { items.append(URLQueryItem(name: "timeframe", value: timeframe.rawValue)) }
        items.append(URLQueryItem(name: "limit", value: String(limit)))
        if let skip { items.append(URLQueryItem(name: "skip", value: String(skip))) }
        return nexus("v0/stream/users", query: items)
    }

    /// `v0/tags/hot?limit=…&taggers_limit=…&timeframe=…&reach=…&user_id=…`.
    func hotTags(limit: Int, taggersLimit: Int? = nil, timeframe: HotTimeframe? = nil, reach: String? = nil, userID: String? = nil) -> URL {
        var items = [URLQueryItem(name: "limit", value: String(limit))]
        if let taggersLimit { items.append(URLQueryItem(name: "taggers_limit", value: String(taggersLimit))) }
        if let timeframe { items.append(URLQueryItem(name: "timeframe", value: timeframe.rawValue)) }
        if let reach, let userID {
            items.append(URLQueryItem(name: "reach", value: reach))
            items.append(URLQueryItem(name: "user_id", value: userID))
        }
        return nexus("v0/tags/hot", query: items)
    }

    // MARK: Search (web `search.api.ts`)

    /// `v0/search/tags/by_prefix/{prefix}` → labels.
    func searchTags(prefix: String, limit: Int) -> URL {
        nexus("v0/search/tags/by_prefix/\(prefix)", query: [URLQueryItem(name: "limit", value: String(limit))])
    }

    /// `v0/search/users/by_name/{prefix}` → user ids.
    func searchUsers(prefix: String, limit: Int) -> URL {
        nexus("v0/search/users/by_name/\(prefix)", query: [URLQueryItem(name: "limit", value: String(limit))])
    }

    /// `v0/search/users/by_tags?tags=a,b` → `{user_id, score}` hits, people tagged with those labels.
    func searchUsers(byTags tags: [String], limit: Int) -> URL {
        nexus("v0/search/users/by_tags", query: [URLQueryItem(name: "tags", value: tags.joined(separator: ",")), URLQueryItem(name: "limit", value: String(limit))])
    }

    /// `v0/search/posts/by_content?q=…` → `{post_key, score}` hits.
    func searchPosts(query: String, limit: Int, skip: Int? = nil) -> URL {
        var items = [URLQueryItem(name: "q", value: query), URLQueryItem(name: "limit", value: String(limit))]
        if let skip { items.append(URLQueryItem(name: "skip", value: String(skip))) }
        return nexus("v0/search/posts/by_content", query: items)
    }

    // MARK: Notifications

    /// `v0/user/{id}/notifications?limit=…&end=…` (descending by timestamp; `end` pages older).
    func notifications(_ pubky: String, limit: Int, end: NexusTimestamp? = nil) -> URL {
        var items = [URLQueryItem(name: "limit", value: String(limit))]
        if let end { items.append(URLQueryItem(name: "end", value: String(end))) }
        return nexus("v0/user/\(pubky)/notifications", query: items)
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
    /// Hot page: `DEFAULT_TAGS_LIMIT`, featured cards, tagger avatars per card, `DEFAULT_USERS_LIMIT`.
    /// Nexus caps `v0/tags/hot` at 40 (the web asks for 50 and gets a 400 as well).
    static let hotPageTagsCount = 40
    static let hotFeaturedTagsCount = 3
    static let hotTaggersPerTag = 3
    static let hotUsersCount = 10
    static let searchResultsPerSection = 10
    static let recentSearchesCount = 8
    static let notificationsPerPage = 20
    /// Hot/search/notification streams refresh like posts.
    static let hotTTL: Duration = .seconds(300)
}
