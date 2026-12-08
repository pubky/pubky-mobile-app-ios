import Foundation

/// A saved feed's filters exactly as the homeserver file stores them (`PubkyAppFeedConfig` in pubky-app-specs): the
/// raw values, so an edit writes back what another client made, including what iOS cannot filter by.
struct CustomFeedConfig: Equatable, Hashable, Sendable, Codable {
    /// Nil when the file has none.
    var tags: [String]?
    var domainTags: [String]?
    /// The spec value (`wot`, `followers`, or anything another client wrote).
    var reach: String
    /// The spec value (`columns`, `wide`, `visual`, `list`, `cards`); empty when the file has none.
    var layout: String
    var sort: String
    /// A post kind (`short`, `image`, …), nil for all.
    var content: String?

    /// What the home tab lists. Unknown reach/sort/content values fall back to the web's defaults (`all`, `recent`, any
    /// kind) rather than dropping the feed, and `followers` lists as Following. The layout and the profile tags are not
    /// part of a filter.
    var filter: FeedFilter {
        var filter = FeedFilter()
        filter.tags = tags ?? []
        switch reach.lowercased() {
        case "following", "followers": filter.reach = .following
        case "friends": filter.reach = .friends
        case "wot": filter.reach = .network
        case "me": filter.reach = .me
        default: filter.reach = .all
        }
        filter.sort = sort.lowercased() == "popularity" ? .popularity : .recent
        if let rawContent = content, let postKind = PostKind(wireValue: rawContent) {
            filter.kind = FeedKind.allCases.first { $0.kind.flatMap(PostKind.init(wireValue:)) == postKind } ?? .all
        } else {
            filter.kind = .all
        }
        return filter
    }
}

/// A saved feed from `pubky://{owner}/pub/pubky.app/feeds/{id}` (`PubkyAppFeed` in pubky-app-specs):
/// `{name, icon?, feed: {tags, domain_tags?, reach, sort, content, layout}, created_at}`. Written by `FeedWriteService`.
struct CustomFeed: Identifiable, Equatable, Sendable, Codable {
    /// The file's name in `feeds/`: the hash of `config` for a feed any client wrote through specs.
    let id: String
    let name: String
    /// Lucide icon name in kebab-case (feeds older than specs 0.7 have none).
    let icon: String?
    let config: CustomFeedConfig
    let createdAt: Int64

    /// What the home tab lists (`CustomFeedConfig.filter`).
    var filter: FeedFilter { config.filter }

    /// Parses the homeserver JSON, keeping the stored config as it is.
    static func parse(id: String, json: String) -> CustomFeed? {
        guard let data = json.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let name = object["name"] as? String,
              let stored = object["feed"] as? [String: Any]
        else { return nil }
        func strings(_ key: String) -> [String]? {
            (stored[key] as? [Any])?.compactMap { $0 as? String }
        }
        let config = CustomFeedConfig(
            tags: strings("tags"),
            domainTags: strings("domain_tags"),
            reach: stored["reach"] as? String ?? "",
            layout: stored["layout"] as? String ?? "",
            sort: stored["sort"] as? String ?? "",
            content: stored["content"] as? String
        )
        let createdAt = (object["created_at"] as? NSNumber)?.int64Value ?? 0
        return CustomFeed(id: id, name: name, icon: object["icon"] as? String, config: config, createdAt: createdAt)
    }

    /// The `Icon<PascalCase>` asset name for `icon`, e.g. `pickaxe` → `IconPickaxe`.
    var assetName: String? {
        guard let icon, !icon.isEmpty else { return nil }
        return "Icon" + icon.split(separator: "-").map { $0.prefix(1).uppercased() + $0.dropFirst() }.joined()
    }
}

/// Reads the signed-in user's private v1 feeds from `/priv/social/v1/feeds/` through the held session, with the
/// Nexus cache in front so the tabs render offline.
struct CustomFeedsRepository: Sendable {
    let sdk: PubkySDKClient
    let holder: SessionHolder?
    let cache: NexusCache

    init(sdk: PubkySDKClient, holder: SessionHolder? = nil, cache: NexusCache) {
        self.sdk = sdk
        self.holder = holder
        self.cache = cache
    }

    enum Key {
        static func feeds(_ pubky: String) -> String { "feeds:\(pubky)" }
    }

    static func directory(for pubky: String) -> String { "pubky://\(pubky)/priv/social/v1/feeds/" }

    func cached(_ pubky: String) async -> LocalFirstRead<[CustomFeed]> {
        await cache.localFirst([CustomFeed].self, key: Key.feeds(pubky), ttl: NexusPolicy.userTTL)
    }

    /// Lists `/priv/social/v1/feeds/` through the held session and reads each file; unreadable or malformed entries are
    /// skipped. A missing directory (no feeds yet) is an empty list, not an error.
    func fetch(_ pubky: String) async throws(CustomFeedsError) -> [CustomFeed] {
        let dir = Self.directory(for: pubky)
        let urls: [String]
        if let holder {
            do {
                urls = try await holder.perform(owner: pubky) { session in
                    try await session.listAll(path: dir)
                }
            } catch {
                guard !Task.isCancelled else { throw .cancelled }
                throw .transport(String(describing: error))
            }
            guard !Task.isCancelled else { throw .cancelled }
        } else {
            let listing: Result<[String], PublicReadError>
            do throws(PublicReadError) {
                listing = .success(try await sdk.listPublic(url: dir))
            } catch {
                listing = .failure(error)
            }
            guard !Task.isCancelled else { throw .cancelled }
            switch listing {
            case .success(let listed):
                urls = listed
            case .failure(.notFound):
                await cache.write([CustomFeed](), key: Key.feeds(pubky))
                return []
            case .failure(let failure):
                throw .transport(String(describing: failure))
            }
        }
        var feeds: [CustomFeed] = []
        for url in urls {
            guard !Task.isCancelled else { throw .cancelled }
            let json: String?
            if let holder {
                json = try? await holder.perform(owner: pubky) { session in
                    try await session.getText(path: url)
                }
            } else {
                json = try? await sdk.getPublic(url: url)
            }
            guard let json else { continue }
            let leaf = url.split(separator: "/").last.map(String.init) ?? url
            let id = leaf.hasSuffix(".json") ? String(leaf.dropLast(5)) : leaf
            if let feed = CustomFeed.parse(id: id, json: json) { feeds.append(feed) }
        }
        guard !Task.isCancelled else { throw .cancelled }
        feeds.sort { $0.createdAt < $1.createdAt }
        await cache.write(feeds, key: Key.feeds(pubky))
        return feeds
    }
}

enum CustomFeedsError: Error, Equatable, Sendable {
    case transport(String)
    /// The calling task was cancelled: not a failure, and nothing was cached.
    case cancelled
}
