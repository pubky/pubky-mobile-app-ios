import Foundation
import PubkyAppSpecsKit

// Nexus API response types, mirroring the web app's `src/core/services/nexus/nexus.types.ts`.
// Keys are spelled out explicitly so the wire format is visible at a glance and independent of a
// decoder strategy. `NexusUserDetails` lives in `Profile/UserProfile.swift`.

/// Epoch milliseconds, as Nexus reports `indexed_at`.
typealias NexusTimestamp = Int64

extension Sequence {
    /// The elements with repeated ids dropped, keeping the first occurrence of each and the order. Lists
    /// Nexus returns feed `ForEach`, where a repeated id is undefined behaviour, so the repository never
    /// hands one on.
    func uniqued<ID: Hashable>(by id: (Element) -> ID) -> [Element] {
        var seen = Set<ID>()
        return filter { seen.insert(id($0)).inserted }
    }
}

// MARK: Posts

struct NexusPostDetails: Codable, Equatable, Sendable {
    let id: String
    let content: String
    let indexedAt: NexusTimestamp
    let author: String
    /// Post kind as a string (`short`, `long`, `image`, `video`, `link`, `file`, `collection`).
    let kind: String
    let uri: String
    /// `pubky://` file URIs; `nil` or empty when the post has no attachments.
    let attachments: [String]?
    /// The `pubky://` URL of the lock server that gates this post, when it is a lock post (web `lock` in
    /// `nexus.types.ts`). Kept so an edit writes it back.
    var lock: String? = nil
    /// Nexus's tombstone flag: a deleted post Nexus keeps (replies, reposts or tags point at it) now comes as
    /// `deleted: true` with empty content, where it used to come as `[DELETED]` (`PostTombstone`). Optional, so rows
    /// cached before it decode.
    var deleted: Bool? = nil

    enum CodingKeys: String, CodingKey {
        case id, content, author, kind, uri, attachments, lock, deleted
        case indexedAt = "indexed_at"
    }

    /// `author:postId`, the composite id the web app uses everywhere.
    var compositeID: String { "\(author):\(id)" }
}

struct NexusPostCounts: Codable, Equatable, Sendable {
    let tags: Int
    let uniqueTags: Int
    let replies: Int
    let reposts: Int
    /// How many collections hold the post (pubky-nexus#1067); nil from a Nexus that does not report it, and in older
    /// cached rows.
    var collections: Int? = nil

    enum CodingKeys: String, CodingKey {
        case tags, replies, reposts, collections
        case uniqueTags = "unique_tags"
    }
}

struct NexusTag: Codable, Equatable, Sendable {
    let label: String
    let taggers: [String]
    let taggersCount: Int
    /// Legacy `/v0` field omitted on Nexus `/v1` (`taggers.contains(viewer)` replaces it).
    let relationship: Bool

    init(label: String, taggers: [String], taggersCount: Int, relationship: Bool = false) {
        self.label = label
        self.taggers = taggers
        self.taggersCount = taggersCount
        self.relationship = relationship
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        label = try container.decode(String.self, forKey: .label)
        taggers = try container.decode([String].self, forKey: .taggers)
        taggersCount = try container.decode(Int.self, forKey: .taggersCount)
        relationship = try container.decodeIfPresent(Bool.self, forKey: .relationship) ?? false
    }

    /// Whether `viewer` applied this tag (works on `/v1`, which omits `relationship`, and legacy `/v0` fixtures).
    func isTagged(by viewer: String) -> Bool {
        relationship || taggers.contains(viewer)
    }

    enum CodingKeys: String, CodingKey {
        case label, taggers, relationship
        case taggersCount = "taggers_count"
    }
}

struct NexusPostRelationships: Codable, Equatable, Sendable {
    /// URI of the post this one replies to.
    let replied: String?
    /// URI of the post this one reposts.
    let reposted: String?
    let mentioned: [String]
}

/// What `v1/stream/posts/keys` says about a page of posts. A list paged by time is ordered and cut by the `indexed_at` a
/// post had when it was first indexed. An edit raises the one the post reports and leaves it in its place, which only
/// `lastPostScore` tells: the last post's, nil for a page without posts.
struct NexusPostKeys: Decodable, Equatable, Sendable {
    let lastPostScore: NexusTimestamp?

    enum CodingKeys: String, CodingKey {
        case lastPostScore = "last_post_score"
    }
}

struct NexusBookmark: Codable, Equatable, Sendable {
    let id: String
    let indexedAt: NexusTimestamp

    enum CodingKeys: String, CodingKey {
        case id
        case indexedAt = "indexed_at"
    }
}

struct NexusPost: Codable, Equatable, Sendable {
    let details: NexusPostDetails
    let counts: NexusPostCounts
    let tags: [NexusTag]
    let relationships: NexusPostRelationships
    let bookmark: NexusBookmark?
}

// MARK: Users

struct NexusUserCounts: Codable, Equatable, Sendable {
    let tagged: Int
    let tags: Int
    let uniqueTags: Int
    let posts: Int
    let replies: Int
    let collections: Int
    let following: Int
    let followers: Int
    let friends: Int
    /// Omitted on Nexus `/v1` (bookmarks are private under `/priv/social/v1/bookmarks/`); defaults to `0`.
    let bookmarks: Int

    init(
        tagged: Int,
        tags: Int,
        uniqueTags: Int,
        posts: Int,
        replies: Int,
        collections: Int,
        following: Int,
        followers: Int,
        friends: Int,
        bookmarks: Int = 0
    ) {
        self.tagged = tagged
        self.tags = tags
        self.uniqueTags = uniqueTags
        self.posts = posts
        self.replies = replies
        self.collections = collections
        self.following = following
        self.followers = followers
        self.friends = friends
        self.bookmarks = bookmarks
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        tagged = try container.decode(Int.self, forKey: .tagged)
        tags = try container.decode(Int.self, forKey: .tags)
        uniqueTags = try container.decode(Int.self, forKey: .uniqueTags)
        posts = try container.decode(Int.self, forKey: .posts)
        replies = try container.decode(Int.self, forKey: .replies)
        collections = try container.decode(Int.self, forKey: .collections)
        following = try container.decode(Int.self, forKey: .following)
        followers = try container.decode(Int.self, forKey: .followers)
        friends = try container.decode(Int.self, forKey: .friends)
        bookmarks = try container.decodeIfPresent(Int.self, forKey: .bookmarks) ?? 0
    }

    enum CodingKeys: String, CodingKey {
        case tagged, tags, posts, replies, collections, following, followers, friends, bookmarks
        case uniqueTags = "unique_tags"
    }
}

struct NexusUserRelationship: Codable, Equatable, Sendable {
    let following: Bool
    let followedBy: Bool

    enum CodingKeys: String, CodingKey {
        case following
        case followedBy = "followed_by"
    }
}

struct NexusUser: Codable, Equatable, Sendable {
    let details: NexusUserDetails
    let counts: NexusUserCounts
    let tags: [NexusTag]
    let relationship: NexusUserRelationship
    /// `new`, `networked`, `established`, or `nil`/absent when Nexus has no ranking.
    let socialGraphStatus: String?

    enum CodingKeys: String, CodingKey {
        case details, counts, tags, relationship
        case socialGraphStatus = "social_graph_status"
    }
}

// MARK: Files

/// CDN variants. Nexus returns these as paths relative to `{cdn}/files/`, and (on current
/// builds) as a JSON-encoded string rather than an object; both encodings are accepted.
/// Only images have `feed`/`small` variants; other files carry `null` there.
struct NexusFileURLs: Codable, Equatable, Sendable {
    let main: String
    let feed: String?
    let small: String?

    init(main: String, feed: String?, small: String?) {
        self.main = main
        self.feed = feed
        self.small = small
    }

    /// The feed-sized rendition, falling back to the original.
    var feedOrMain: String { feed ?? main }
    var smallOrMain: String { small ?? main }
}

struct NexusFileDetails: Codable, Equatable, Sendable {
    let id: String
    let name: String
    let src: String
    /// MIME type, e.g. `image/png`.
    let contentType: String
    let size: Int64
    let createdAt: Int64
    let indexedAt: NexusTimestamp
    let ownerID: String
    let uri: String
    let urls: NexusFileURLs

    enum CodingKeys: String, CodingKey {
        case id, name, src, size, uri, urls
        case contentType = "content_type"
        case createdAt = "created_at"
        case indexedAt = "indexed_at"
        case ownerID = "owner_id"
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        name = try container.decode(String.self, forKey: .name)
        src = try container.decode(String.self, forKey: .src)
        contentType = try container.decode(String.self, forKey: .contentType)
        size = try container.decode(Int64.self, forKey: .size)
        createdAt = try container.decode(Int64.self, forKey: .createdAt)
        indexedAt = try container.decode(NexusTimestamp.self, forKey: .indexedAt)
        ownerID = try container.decode(String.self, forKey: .ownerID)
        uri = try container.decode(String.self, forKey: .uri)
        if let object = try? container.decode(NexusFileURLs.self, forKey: .urls) {
            urls = object
        } else {
            let encoded = try container.decode(String.self, forKey: .urls)
            urls = try JSONDecoder().decode(NexusFileURLs.self, from: Data(encoded.utf8))
        }
    }

    init(id: String, name: String, src: String, contentType: String, size: Int64, createdAt: Int64, indexedAt: NexusTimestamp, ownerID: String, uri: String, urls: NexusFileURLs) {
        self.id = id
        self.name = name
        self.src = src
        self.contentType = contentType
        self.size = size
        self.createdAt = createdAt
        self.indexedAt = indexedAt
        self.ownerID = ownerID
        self.uri = uri
        self.urls = urls
    }

    var isImage: Bool { contentType.hasPrefix("image/") }

    /// The file's size for a file row ("1.2 MB"), or nil when it is unknown: Nexus keeps no metadata for a v1 file, so
    /// its synthesised row has size 0 (`v1Media(uri:)`).
    var sizeLabel: String? {
        size > 0 ? ByteCountFormatter.string(fromByteCount: size, countStyle: .file) : nil
    }

    /// What a v1 public media URI alone says about the file, as a row (web `FileNormalizer.toV1FileDetails`): Nexus keeps
    /// no metadata for v1 files (`files/by_ids` answers nothing for them). The type comes from the extension, the name is
    /// the filename, size and timestamps are 0, and the variants are relative paths for `NexusEndpoints.fileURL` (`feed`
    /// and `small` exist for images only). Nil for anything but v1 public media the data model accepts.
    static func v1Media(uri: String) -> NexusFileDetails? {
        guard SocialURI.isV1Address(uri), let filename = v1MediaFilename(uri: uri),
              let id = SocialURI.compositeID(uri, domain: .files), let owner = SocialURI.parse(uri)?.authority
        else { return nil }
        let contentType = mediaTypeForFilename(filename: filename)
        let path = "\(owner)/\(filename)"
        let isImage = contentType.hasPrefix("image/")
        return NexusFileDetails(
            id: id,
            name: filename,
            src: uri,
            contentType: contentType,
            size: 0,
            createdAt: 0,
            indexedAt: 0,
            ownerID: owner,
            uri: uri,
            urls: NexusFileURLs(main: "\(path)/main", feed: isImage ? "\(path)/feed" : nil, small: isImage ? "\(path)/small" : nil)
        )
    }
}

// MARK: Bootstrap

struct NexusHotTag: Codable, Equatable, Sendable {
    let label: String
    let taggersID: [String]
    let taggedCount: Int
    let taggersCount: Int

    enum CodingKeys: String, CodingKey {
        case label
        case taggersID = "taggers_id"
        case taggedCount = "tagged_count"
        case taggersCount = "taggers_count"
    }
}

struct NexusBootstrapList: Codable, Equatable, Sendable {
    /// Composite post ids for the user's home stream.
    let stream: [String]
    let influencers: [String]
    let recommended: [String]
    let hotTags: [NexusHotTag]

    enum CodingKeys: String, CodingKey {
        case stream, influencers, recommended
        case hotTags = "hot_tags"
    }
}

struct NexusBootstrap: Decodable, Equatable, Sendable {
    let users: [NexusUser]
    let posts: [NexusPost]
    /// Omitted on Nexus `/v1/bootstrap/{pubky}`; defaults to empty.
    let files: [NexusFileDetails]
    let ids: NexusBootstrapList
    /// Whether Nexus has indexed this user yet.
    let indexed: Bool

    enum CodingKeys: String, CodingKey {
        case users, posts, files, ids, indexed
    }

    init(users: [NexusUser], posts: [NexusPost], files: [NexusFileDetails] = [], ids: NexusBootstrapList, indexed: Bool) {
        self.users = users
        self.posts = posts
        self.files = files
        self.ids = ids
        self.indexed = indexed
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        users = try container.decode([NexusUser].self, forKey: .users)
        posts = try container.decode([NexusPost].self, forKey: .posts)
        files = try container.decodeIfPresent([NexusFileDetails].self, forKey: .files) ?? []
        ids = try container.decode(NexusBootstrapList.self, forKey: .ids)
        indexed = try container.decode(Bool.self, forKey: .indexed)
    }
}

// MARK: Request bodies

/// `v0/search/posts/by_content` hit.
struct NexusContentSearchHit: Codable, Equatable, Sendable {
    let postKey: String
    let score: Double?

    enum CodingKeys: String, CodingKey {
        case postKey = "post_key"
        case score
    }
}

/// `v0/search/users/by_tags` hit.
struct NexusUserTagSearchHit: Codable, Equatable, Sendable {
    let userID: String
    let score: Double?

    enum CodingKeys: String, CodingKey {
        case userID = "user_id"
        case score
    }
}

/// `v0/user/{id}/notifications` entry: `{timestamp, body: {type, …}}`. Body fields are optional so
/// types this version does not know still decode.
struct NexusNotification: Codable, Equatable, Sendable, Identifiable {
    struct Body: Codable, Equatable, Sendable {
        let type: String
        let followedBy: String?
        let unfollowedBy: String?
        let taggedBy: String?
        let untaggedBy: String?
        let tagLabel: String?
        let postURI: String?
        let postKind: String?
        let repliedBy: String?
        let replyURI: String?
        let parentPostURI: String?
        let repostedBy: String?
        let repostURI: String?
        let embedURI: String?
        let mentionedBy: String?
        let deletedBy: String?
        let deletedURI: String?
        let editedBy: String?
        let editedURI: String?
        let linkedURI: String?
        let deleteSource: String?
        let editSource: String?

        enum CodingKeys: String, CodingKey {
            case type
            case followedBy = "followed_by"
            case unfollowedBy = "unfollowed_by"
            case taggedBy = "tagged_by"
            case untaggedBy = "untagged_by"
            case tagLabel = "tag_label"
            case postURI = "post_uri"
            case postKind = "post_kind"
            case repliedBy = "replied_by"
            case replyURI = "reply_uri"
            case parentPostURI = "parent_post_uri"
            case repostedBy = "reposted_by"
            case repostURI = "repost_uri"
            case embedURI = "embed_uri"
            case mentionedBy = "mentioned_by"
            case deletedBy = "deleted_by"
            case deletedURI = "deleted_uri"
            case editedBy = "edited_by"
            case editedURI = "edited_uri"
            case linkedURI = "linked_uri"
            case deleteSource = "delete_source"
            case editSource = "edit_source"
        }
    }

    let timestamp: NexusTimestamp
    let body: Body

    /// Timestamp, type, actor and what it is about: one actor can tag two posts (or one post twice) in the
    /// same millisecond, and those must not collapse into one row.
    var id: String {
        let subject = [body.postURI, body.tagLabel, body.replyURI, body.repostURI, body.embedURI, body.deletedURI, body.editedURI].compactMap { $0 }
        return "\(timestamp):\(body.type):\(actor ?? ""):\(subject.joined(separator: "|"))"
    }

    /// Who did it (web `getActorPubky`).
    var actor: String? {
        body.followedBy ?? body.unfollowedBy ?? body.taggedBy ?? body.untaggedBy ?? body.repliedBy ?? body.repostedBy ?? body.mentionedBy ?? body.deletedBy ?? body.editedBy
    }
}

struct NexusPostsByIDsBody: Encodable, Sendable {
    let postIDs: [String]
    let viewerID: String?
    let includeAttachmentMetadata: Bool

    enum CodingKeys: String, CodingKey {
        case postIDs = "post_ids"
        case viewerID = "viewer_id"
        case includeAttachmentMetadata = "include_attachment_metadata"
    }
}

struct NexusUsersByIDsBody: Encodable, Sendable {
    let userIDs: [String]
    let viewerID: String?
    let depth: Int

    enum CodingKeys: String, CodingKey {
        case userIDs = "user_ids"
        case viewerID = "viewer_id"
        case depth
    }
}

struct NexusFilesByIDsBody: Encodable, Sendable {
    let uris: [String]
}
