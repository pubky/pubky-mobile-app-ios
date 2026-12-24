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

    /// `path` is fixed route text, split on `/`. `segment` is user-typed text appended as exactly
    /// one path segment: a `/` inside it must not open another one, so it goes through
    /// `encodePathSegment` instead of the route split.
    private func nexus(_ path: String, segment: String? = nil, query: [URLQueryItem] = []) -> URL {
        var url = configuration.nexusURL
        for part in path.split(separator: "/") {
            url.append(component: String(part))
        }
        guard segment != nil || !query.isEmpty, var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return url
        }
        if let segment {
            components.percentEncodedPath += "/" + Self.encodePathSegment(segment)
        }
        if !query.isEmpty {
            components.queryItems = query
        }
        return components.url ?? url
    }

    /// Characters JavaScript's `encodeURIComponent` leaves alone. `CharacterSet.alphanumerics` is
    /// Unicode-wide and would leave `é` unescaped, so the ASCII set is spelled out.
    private static let pathSegmentAllowed = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()")

    /// Web `encodePathSegment` (`encodeURIComponent`): spaces, `/`, `+`, non-ASCII and emoji are
    /// percent-encoded as UTF-8, so the request path is the same bytes the web app sends. A segment
    /// made only of dots would otherwise be read as a path traversal by the HTTP stack.
    static func encodePathSegment(_ segment: String) -> String {
        if !segment.isEmpty, segment.allSatisfy({ $0 == "." }) {
            return String(repeating: "%2E", count: segment.count)
        }
        return segment.addingPercentEncoding(withAllowedCharacters: pathSegmentAllowed) ?? ""
    }

    private func viewerQuery(_ viewerID: String?) -> [URLQueryItem] {
        viewerID.map { [URLQueryItem(name: "viewer_id", value: $0)] } ?? []
    }

    // MARK: Streams

    func postStream(_ query: PostStreamQuery) -> URL {
        nexus("v1/stream/posts", query: query.queryItems)
    }

    /// The ids of the page `postStream` answers with, and where Nexus has the last of them (`NexusPostKeys`).
    func postKeys(_ query: PostStreamQuery) -> URL {
        nexus("v1/stream/posts/keys", query: query.queryItems)
    }

    var postsByIDs: URL { nexus("v1/stream/posts/by_ids") }

    /// `v1/stream/users?source=…&user_id=…` (recommended, influencers, followers, …). `reach` and
    /// `timeframe` scope the influencers source; `reach` needs `user_id`.
    func userStream(source: UserStreamSource, userID: String?, viewerID: String?, limit: Int, skip: Int? = nil, reach: String? = nil, timeframe: HotTimeframe? = nil) -> URL {
        var items = [URLQueryItem(name: "source", value: source.rawValue)]
        if let userID { items.append(URLQueryItem(name: "user_id", value: userID)) }
        if let viewerID { items.append(URLQueryItem(name: "viewer_id", value: viewerID)) }
        if let reach { items.append(URLQueryItem(name: "reach", value: reach)) }
        if let timeframe { items.append(URLQueryItem(name: "timeframe", value: timeframe.rawValue)) }
        items.append(URLQueryItem(name: "limit", value: String(limit)))
        if let skip { items.append(URLQueryItem(name: "skip", value: String(skip))) }
        return nexus("v1/stream/users", query: items)
    }

    /// `v1/tags/hot?limit=…&taggers_limit=…&timeframe=…&reach=…&user_id=…`.
    func hotTags(limit: Int, taggersLimit: Int? = nil, timeframe: HotTimeframe? = nil, reach: String? = nil, userID: String? = nil) -> URL {
        var items = [URLQueryItem(name: "limit", value: String(limit))]
        if let taggersLimit { items.append(URLQueryItem(name: "taggers_limit", value: String(taggersLimit))) }
        if let timeframe { items.append(URLQueryItem(name: "timeframe", value: timeframe.rawValue)) }
        if let reach, let userID {
            items.append(URLQueryItem(name: "reach", value: reach))
            items.append(URLQueryItem(name: "user_id", value: userID))
        }
        return nexus("v1/tags/hot", query: items)
    }

    // MARK: Search (web `search.api.ts`)

    /// `v1/search/tags/by_prefix/{prefix}` → labels.
    func searchTags(prefix: String, limit: Int) -> URL {
        nexus("v1/search/tags/by_prefix", segment: prefix, query: [URLQueryItem(name: "limit", value: String(limit))])
    }

    /// `v1/search/users/by_name/{prefix}` → user ids. Display names hold spaces and non-ASCII, so
    /// the prefix is one percent-encoded path segment.
    func searchUsers(prefix: String, limit: Int) -> URL {
        nexus("v1/search/users/by_name", segment: prefix, query: [URLQueryItem(name: "limit", value: String(limit))])
    }

    /// `v1/search/users/by_id/{prefix}` → user ids starting with `prefix` (web `searchApi.byUser`).
    func searchUsers(byID prefix: String, limit: Int) -> URL {
        nexus("v1/search/users/by_id", segment: prefix, query: [URLQueryItem(name: "limit", value: String(limit))])
    }

    /// `v1/search/users/by_tags?tags=a,b` → `{user_id, score}` hits, people tagged with those labels.
    func searchUsers(byTags tags: [String], limit: Int) -> URL {
        nexus("v1/search/users/by_tags", query: [URLQueryItem(name: "tags", value: tags.joined(separator: ",")), URLQueryItem(name: "limit", value: String(limit))])
    }

    /// `v1/search/posts/by_content?q=…` → `{post_key, score}` hits.
    func searchPosts(query: String, limit: Int, skip: Int? = nil) -> URL {
        var items = [URLQueryItem(name: "q", value: query), URLQueryItem(name: "limit", value: String(limit))]
        if let skip { items.append(URLQueryItem(name: "skip", value: String(skip))) }
        return nexus("v1/search/posts/by_content", query: items)
    }

    // MARK: Notifications

    /// `v1/user/{id}/notifications?limit=…&start=…` (descending by timestamp; `start` pages older: it is the newest
    /// timestamp to return, itself included. `end` is the oldest, which Nexus answers with the newest page again).
    func notifications(_ pubky: String, limit: Int, start: NexusTimestamp? = nil) -> URL {
        var items = [URLQueryItem(name: "limit", value: String(limit))]
        if let start { items.append(URLQueryItem(name: "start", value: String(start))) }
        return nexus("v1/user/\(pubky)/notifications", query: items)
    }

    var usersByIDs: URL { nexus("v1/stream/users/by_ids") }
    /// Kept on `/v0/` for legacy 0.x files; v1 media URIs resolve directly to `/v1/static/files/`.
    var filesByIDs: URL { nexus("v0/files/by_ids") }

    // MARK: Posts

    func postView(author: String, postID: String, viewerID: String?) -> URL {
        nexus("v1/post/\(author)/\(postID)", query: viewerQuery(viewerID))
    }

    /// `v1/post/{author}/{id}/tags?skip_tags=…&limit_tags=…&viewer_id=…`: the post's tags. The post view only carries
    /// the first five (web `NexusPostService.getPostTags`).
    func postTags(author: String, postID: String, viewerID: String?, skip: Int, limit: Int) -> URL {
        nexus("v1/post/\(author)/\(postID)/tags", query: [URLQueryItem(name: "skip_tags", value: String(skip)), URLQueryItem(name: "limit_tags", value: String(limit))] + viewerQuery(viewerID))
    }

    // MARK: Users

    func userView(_ pubky: String, viewerID: String?) -> URL {
        nexus("v1/user/\(pubky)", query: viewerQuery(viewerID))
    }

    func userDetails(_ pubky: String) -> URL {
        nexus("v1/user/\(pubky)/details")
    }

    /// `v1/user/{id}/tags?skip_tags=…&limit_tags=…&viewer_id=…`: the profile's tags, most tagged first. The user
    /// view only carries the first five (web `NexusUserService.tags`).
    func userTags(_ pubky: String, viewerID: String?, skip: Int, limit: Int) -> URL {
        nexus("v1/user/\(pubky)/tags", query: [URLQueryItem(name: "skip_tags", value: String(skip)), URLQueryItem(name: "limit_tags", value: String(limit))] + viewerQuery(viewerID))
    }

    func bootstrap(_ pubky: String) -> URL {
        nexus("v1/bootstrap/\(pubky)")
    }

    // MARK: Onboarding

    /// `v1/stream/users/ids?source=starter_pack&tags=a,b&viewer_id=…&limit=…`: the ids of people to follow for these
    /// interests, in the order the tags were picked (web `userStreamApi.starterPack`). Nexus leaves out `viewerID` and
    /// everyone they follow.
    func starterPackUserIDs(tags: [String], viewerID: String, limit: Int) -> URL {
        nexus("v1/stream/users/ids", query: [
            URLQueryItem(name: "source", value: "starter_pack"),
            URLQueryItem(name: "tags", value: tags.joined(separator: ",")),
            URLQueryItem(name: "viewer_id", value: viewerID),
            URLQueryItem(name: "limit", value: String(limit)),
        ])
    }

    /// `v1/ingest/{pubky}` (PUT), which asks Nexus to index a pubky it does not know (web `bootstrapApi.ingest`). The
    /// pubky is one encoded path segment.
    func ingest(_ pubky: String) -> URL {
        nexus("v1/ingest", segment: pubky)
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

    /// `{cdn}/files/{owner}/{fileId}/{variant}`; Nexus hands back that relative path in `urls`. The form of the file id
    /// picks the route (web `filesApi.getFileUrl`): a v1 file's `{hash}.{ext}` has a dot and is served under
    /// `v1StaticURL` (the bare hash, or the 0.x route, answers 400); a 0.x id has none.
    func fileURL(relativePath: String) -> URL {
        let segments = relativePath.split(separator: "/")
        let isV1 = segments.count > 1 && segments[1].contains(".")
        var url = (isV1 ? v1StaticURL : configuration.cdnURL).appending(path: "files")
        for segment in segments {
            url.append(component: String(segment))
        }
        return url
    }

    /// Where Nexus serves v1 media: the CDN without its trailing `static`, plus `v1/static` (web `getV1CdnUrl`),
    /// `https://nexus.pubky.app/v1/static` in production.
    var v1StaticURL: URL {
        var base = configuration.cdnURL.absoluteString
        while base.hasSuffix("/") { base.removeLast() }
        if base.hasSuffix("/static") { base.removeLast("/static".count) }
        return URL(string: base)?.appending(path: Self.v1StaticPath) ?? configuration.cdnURL
    }

    /// Web `NEXUS_V1_STATIC_PATH`.
    static let v1StaticPath = "v1/static"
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
    /// `USER_TAGS_PER_PAGE`: the Tagged tab's tags per request.
    static let userTagsPerPage = 20
    /// A post's tags per request in its card's expanded tags. The web's `POST_TAGS_PER_PAGE` is 3; here the first page
    /// replaces the five the post view carries, so a page must not be shorter than them.
    static let postTagsPerPage = 20
    /// Hot/search/notification streams refresh like posts.
    static let hotTTL: Duration = .seconds(300)
}
