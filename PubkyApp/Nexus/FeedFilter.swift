import Foundation

/// Reach section of the Figma "Pubky / Menu Slide" filter drawer (web `REACH`).
enum FeedReach: String, CaseIterable, Identifiable, Sendable, Codable {
    case network
    case following
    case friends
    case me
    case all

    var id: String { rawValue }

    var title: String {
        switch self {
        case .network: return "My network"
        case .following: return "Following"
        case .friends: return "Friends"
        case .me: return "Me"
        case .all: return "All"
        }
    }

    var source: StreamSource {
        switch self {
        case .network: return .wot
        case .following: return .following
        case .friends: return .friends
        case .me: return .author
        case .all: return .all
        }
    }
}

/// Sort section (web `SORT`).
enum FeedSort: String, CaseIterable, Identifiable, Sendable, Codable {
    case recent
    case popularity

    var id: String { rawValue }

    var title: String {
        switch self {
        case .recent: return "Recent"
        case .popularity: return "Popularity"
        }
    }

    var sorting: StreamSorting {
        switch self {
        case .recent: return .timeline
        case .popularity: return .engagement
        }
    }
}

/// Content section (web `CONTENT`, Nexus `kind`).
enum FeedKind: String, CaseIterable, Identifiable, Sendable, Codable {
    case all
    case posts
    case collections
    case articles
    case images
    case videos
    case links
    case files

    var id: String { rawValue }

    var title: String {
        switch self {
        case .all: return "All"
        case .posts: return "Posts"
        case .collections: return "Collections"
        case .articles: return "Articles"
        case .images: return "Images"
        case .videos: return "Videos"
        case .links: return "Links"
        case .files: return "Files"
        }
    }

    /// Nexus `kind` query value; `nil` means no filter.
    var kind: String? {
        switch self {
        case .all: return nil
        case .posts: return "short"
        case .collections: return "collection"
        case .articles: return "long"
        case .images: return "image"
        case .videos: return "video"
        case .links: return "link"
        case .files: return "file"
        }
    }
}

extension FeedReach {
    /// Nexus `reach` for hot tags / influencers; `nil` (all) omits the parameter. `me` is not a
    /// reach Nexus knows for these streams and falls back to all.
    var hotReachParameter: String? {
        switch self {
        case .network: return "wot"
        case .following: return "following"
        case .friends: return "friends"
        case .all, .me: return nil
        }
    }
}

/// Hot page filters (web `useHotStore`): reach and timeframe.
struct HotFilter: Equatable, Hashable, Sendable, Codable {
    var reach: FeedReach = .all
    var timeframe: HotTimeframe = .thisMonth

    static let `default` = HotFilter()

    var cacheKeyComponent: String { "\(reach.rawValue):\(timeframe.rawValue)" }

    /// Trending posts: engagement sort over the reach (web `useHotStreamId`).
    var postsFilter: FeedFilter {
        FeedFilter(reach: reach == .me ? .all : reach, sort: .popularity)
    }
}

/// The complete state of the filter drawer plus an optional tag scope (hashtag feeds).
struct FeedFilter: Equatable, Hashable, Sendable, Codable {
    var reach: FeedReach = .network
    var sort: FeedSort = .recent
    var kind: FeedKind = .all
    var tags: [String] = []
    /// When set, the feed is that user's posts regardless of `reach` (profile screens).
    var author: String? = nil
    /// With `author`: their replies (`source=author_replies`) instead of their posts.
    var authorReplies = false
    /// The viewer's bookmarks (`source=bookmarks&observer_id=viewer`) regardless of `reach`.
    var bookmarks = false

    static let `default` = FeedFilter()

    /// Popularity streams page by offset; timeline streams by `indexed_at` cursor.
    var pagesByOffset: Bool { sort == .popularity }

    var cacheKeyComponent: String {
        "\(bookmarks ? "bookmarks" : (author ?? reach.rawValue))\(authorReplies ? ":replies" : ""):\(sort.rawValue):\(kind.rawValue):\(tags.joined(separator: ","))"
    }

    func query(viewer: String) -> PostStreamQuery {
        var query = PostStreamQuery(source: bookmarks ? .bookmarks : (author == nil ? reach.source : (authorReplies ? .authorReplies : .author)))
        query.viewerID = viewer
        query.sorting = sort.sorting
        query.kind = kind.kind
        query.tags = tags
        if bookmarks {
            query.observerID = viewer
            return query
        }
        if let author {
            query.authorID = author
            return query
        }
        switch reach {
        case .network, .following, .friends:
            query.observerID = viewer
        case .me:
            query.authorID = viewer
        case .all:
            break
        }
        return query
    }
}

/// Which tab of the home feed bar shows as selected for the list's current filter: the drawer's own, a saved
/// feed's, or the drawer's for a filter that is neither (a feed that has since gone). Plain value logic, kept
/// out of the view so it is nonisolated (a `View`'s members are main-actor isolated) and testable.
enum FeedTabSelection: Equatable, Sendable {
    case drawer
    case feed(id: String)

    init(drawerFilter: FeedFilter, feeds: [CustomFeed], selected: FeedFilter) {
        if selected == drawerFilter {
            self = .drawer
        } else if let feed = feeds.first(where: { $0.filter == selected }) {
            self = .feed(id: feed.id)
        } else {
            self = .drawer
        }
    }
}
