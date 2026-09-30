import Foundation
import Observation

/// What the viewer published this session, as synthesized `TimelinePost`s, so a new post or reply shows up
/// at once in the home feed, on the own profile and in the thread it belongs to while Nexus catches up
/// with the homeserver (seconds to minutes). One per signed-in session, in the environment like `TagModel`.
///
/// The model only answers "what should be merged into this list": views put `rootPosts` on top of a
/// feed and append `replies` after the loaded ones, and models call `reconcile` when their list changes
/// (never from `body`, this is observable state). An entry stops being injected when a loaded list
/// contains its composite id, or `lifetime` after it was recorded (checked when read, so an old entry
/// disappears on the next render, and dropped for good on the next `record`/`reconcile`).
@MainActor
@Observable
final class LocalPostsModel {
    /// A recorded post and when.
    struct Entry: Equatable, Sendable {
        let post: TimelinePost
        /// `author:id` of the post replied to; nil for a root post.
        let parentCompositeID: String?
        /// The parent's `counts.replies` when this reply was recorded: what Nexus had counted before it, so
        /// the displayed count is that plus the local replies instead of `counts.replies` plus them, which
        /// double counts a reply Nexus already indexed.
        let parentReplyCount: Int?
        let recordedAt: Date
        /// The viewer deleted this post (see `markDeleted`).
        var isDeleted = false

        var compositeID: String { post.id }
    }

    /// Longer than any realistic Nexus lag; after this the post is on Nexus and the overlay would only
    /// hide stale counts.
    static let lifetime: TimeInterval = 15 * 60

    private(set) var entries: [Entry] = []

    @ObservationIgnored private let viewer: String
    @ObservationIgnored private let repository: NexusRepository
    @ObservationIgnored private let now: @Sendable () -> Date

    init(viewer: String, repository: NexusRepository, now: @escaping @Sendable () -> Date = Date.init) {
        self.viewer = viewer
        self.repository = repository
        self.now = now
    }

    // MARK: Recording

    /// Synthesizes the post, stores it (replacing an earlier record of the same id, so a retry is not shown
    /// twice) and drops the cache entries that would hide it after a relaunch. The entry is in place before
    /// the first suspension, so views update at once. `author` is the viewer's details (cached user, else
    /// built from the session profile); nil renders as an unknown author. For a reply, `parentReplyCount` is
    /// the parent's `counts.replies` as the composer showed it (see `displayedReplyCount`).
    @discardableResult
    func record(_ post: PreparedPost, writtenTags: [String], author: NexusUserDetails?, parentReplyCount: Int? = nil) async -> TimelinePost {
        let recordedAt = now()
        let timelinePost = Self.synthesize(post, writtenTags: writtenTags, author: author, indexedAt: recordedAt)
        entries.removeAll { $0.compositeID == timelinePost.id || isExpired($0, at: recordedAt) }
        entries.append(Entry(post: timelinePost, parentCompositeID: post.parentCompositeID, parentReplyCount: parentReplyCount, recordedAt: recordedAt))
        await invalidateCaches(for: post)
        return timelinePost
    }

    /// Forgets the posts Nexus now returns (and the expired ones). Call when a model's loaded list changes.
    func reconcile(with loaded: [TimelinePost]) {
        let ids = Set(loaded.map(\.id))
        let current = now()
        let kept = entries.filter { !ids.contains($0.compositeID) && !isExpired($0, at: current) }
        if kept.count != entries.count { entries = kept }
    }

    // MARK: Reading

    /// The viewer deleted this post: it is no longer listed, merged into a feed or returned by `post(_:)`. The
    /// entry stays, though, as `displayedReplyCount`'s baseline: dropping it would take the reply out of the
    /// count while Nexus may not have indexed it yet, and `DeletedPostsModel` then takes it out again.
    func markDeleted(_ compositeID: String) {
        setDeleted(true, for: compositeID)
    }

    /// Takes `markDeleted` back when the homeserver refused the delete.
    func unmarkDeleted(_ compositeID: String) {
        setDeleted(false, for: compositeID)
    }

    private func setDeleted(_ deleted: Bool, for compositeID: String) {
        guard let index = entries.lastIndex(where: { $0.compositeID == compositeID }), entries[index].isDeleted != deleted else { return }
        entries[index].isDeleted = deleted
    }

    /// The local copy, for seeding a post detail opened before Nexus knows it.
    func post(_ compositeID: String) -> TimelinePost? {
        let current = now()
        return entries.last { $0.compositeID == compositeID && !$0.isDeleted && !isExpired($0, at: current) }?.post
    }

    /// Root posts to put above `loaded` in a feed, newest first. A feed admits them only when it is a
    /// recent-first timeline of everything the viewer might be shown: `sort == .recent`, no tag scope, not
    /// bookmarks, and a content filter that is `all` or the post's kind (`posts` is Nexus `short`, so a
    /// link post is not shown under it, as Nexus will not return it there either). Any reach admits them,
    /// including Following and Friends: the viewer expects to see what they just wrote. A profile feed
    /// (`author` set) admits them only for the viewer's own root posts, not their replies tab.
    func rootPosts(for filter: FeedFilter, excluding loaded: [TimelinePost]) -> [TimelinePost] {
        guard admits(filter) else { return [] }
        let loadedIDs = Set(loaded.map(\.id))
        let current = now()
        return entries.reversed().compactMap { entry in
            guard entry.parentCompositeID == nil, !entry.isDeleted, !isExpired(entry, at: current), !loadedIDs.contains(entry.compositeID), Self.matches(filter.kind, entry.post) else { return nil }
            return entry.post
        }
    }

    /// The viewer's root posts for the Posts tab of their own profile, newest first.
    func ownRootPosts(excluding loaded: [TimelinePost]) -> [TimelinePost] {
        rootPosts(for: FeedFilter(author: viewer), excluding: loaded)
    }

    /// Local replies to a post that `loaded` does not contain, oldest first (replies load ascending, so
    /// these go after them).
    func replies(to parentCompositeID: String, excluding loaded: [TimelinePost]) -> [TimelinePost] {
        let loadedIDs = Set(loaded.map(\.id))
        let current = now()
        return entries.compactMap { entry in
            guard entry.parentCompositeID == parentCompositeID, !entry.isDeleted, !isExpired(entry, at: current), !loadedIDs.contains(entry.compositeID) else { return nil }
            return entry.post
        }
    }

    /// How many local replies a loaded replies list lacks. With no list loaded (`nil`) every unexpired local
    /// reply counts. To show a reply count use `displayedReplyCount`: this one cannot tell whether the
    /// parent's `counts.replies` already includes them.
    func pendingReplyCount(for parentCompositeID: String, loadedReplies: [TimelinePost]?) -> Int {
        replies(to: parentCompositeID, excluding: loadedReplies ?? []).count
    }

    /// The reply count to show for `post`: never below what Nexus reports, and never below what it counted
    /// before the viewer's replies plus those replies. Adding the local replies to `counts.replies` would
    /// count one twice once Nexus indexed it but no list had returned it yet, so the baseline is the parent's
    /// count when the earliest unexpired local reply was recorded, and the larger of the two wins. Once every
    /// local reply is reconciled or expired this is `counts.replies` again. Replies the viewer deleted still
    /// count here (see `markDeleted`); `DeletedPostsModel.replyCount(_:ofPost:)` takes them off.
    func displayedReplyCount(for post: TimelinePost) -> Int {
        let reported = post.post.counts.replies
        let current = now()
        let local = entries.filter { $0.parentCompositeID == post.id && !isExpired($0, at: current) }
        guard let earliest = local.first else { return reported }
        return max(reported, (earliest.parentReplyCount ?? reported) + local.count)
    }

    // MARK: Internals

    private func isExpired(_ entry: Entry, at date: Date) -> Bool {
        date.timeIntervalSince(entry.recordedAt) >= Self.lifetime
    }

    private func admits(_ filter: FeedFilter) -> Bool {
        guard filter.sort == .recent, filter.tags.isEmpty, !filter.bookmarks else { return false }
        if let author = filter.author { return author == viewer && !filter.authorReplies }
        return true
    }

    /// `FeedKind.kind` is what Nexus filters on: nil for all, else the exact `kind` string.
    private static func matches(_ kind: FeedKind, _ post: TimelinePost) -> Bool {
        kind.kind == nil || kind.kind == post.details.kind
    }

    /// What Nexus will report once it indexes the post: details as specs stored them, no engagement, the
    /// viewer's own tags (each `relationship: true`, tagger the viewer), and the parent link of a reply.
    static func synthesize(_ post: PreparedPost, writtenTags: [String], author: NexusUserDetails?, indexedAt: Date) -> TimelinePost {
        let details = NexusPostDetails(
            id: post.id,
            content: post.content,
            indexedAt: NexusTimestamp(indexedAt.timeIntervalSince1970 * 1000),
            author: post.authorPubky,
            kind: post.kind.rawValue,
            uri: post.url,
            attachments: nil
        )
        let tags = writtenTags.map { NexusTag(label: $0, taggers: [post.authorPubky], taggersCount: 1, relationship: true) }
        let nexus = NexusPost(
            details: details,
            counts: NexusPostCounts(tags: tags.count, uniqueTags: tags.count, replies: 0, reposts: 0),
            tags: tags,
            relationships: NexusPostRelationships(replied: post.parentURI, reposted: nil, mentioned: []),
            bookmark: nil
        )
        return TimelinePost(post: nexus, author: author, attachments: [])
    }

    /// The cached views that would not show the post: the parent's post (reply count) and replies, and the
    /// timelines that could contain it (`listingKeys`).
    private func invalidateCaches(for post: PreparedPost) async {
        let cache = repository.cache
        let keys = Self.listingKeys(viewer: viewer, kind: post.kind.rawValue, parentCompositeID: post.parentCompositeID, tagLabels: post.tagLabels, sorts: [.recent])
        for key in keys { await cache.remove(key: key) }
    }

    /// Cache keys of every view that lists a post of `kind` with these tags, or counts it. Cache files are keyed
    /// by hash, so the keys are enumerated instead of matched by prefix: every reach and content filter that
    /// admits the post, plain and scoped to one of its tags, plus the viewer's own posts (or replies) feed and
    /// their profile header (post count); for a reply, its parent's post (reply count) and replies too. A new
    /// post only belongs in recent-first feeds (`sorts: [.recent]`); one that is being deleted may sit in a
    /// popularity feed as well. `viewer` is the author: only the viewer writes posts here.
    static func listingKeys(viewer: String, kind: String, parentCompositeID: String?, tagLabels: [String], sorts: [FeedSort]) -> [String] {
        typealias Key = NexusRepository.Key
        var keys = [Key.userView(viewer, viewer: viewer)]

        let kinds = FeedKind.allCases.filter { $0.kind == nil || $0.kind == kind }
        if let parent = parentCompositeID {
            keys.append(Key.post(parent, viewer: viewer))
            keys.append(Key.replies(parent, viewer: viewer))
            keys += kinds.map { Key.timeline(FeedFilter(kind: $0, author: viewer, authorReplies: true), viewer: viewer) }
        } else {
            let tagScopes: [[String]] = [[]] + tagLabels.map { [$0] }
            for reach in FeedReach.allCases {
                for sort in sorts {
                    for feedKind in kinds {
                        for tags in tagScopes {
                            keys.append(Key.timeline(FeedFilter(reach: reach, sort: sort, kind: feedKind, tags: tags), viewer: viewer))
                        }
                    }
                }
            }
            keys += kinds.map { Key.timeline(FeedFilter(kind: $0, author: viewer), viewer: viewer) }
        }
        return keys
    }
}
