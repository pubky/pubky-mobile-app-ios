import Foundation
import Observation

/// The viewer's own posts edited this session, layered over what Nexus reports: once the homeserver accepted an edit its
/// text shows at once on every card, until Nexus has indexed it (seconds to minutes). One per signed-in session, in the
/// environment like `LocalPostsModel` and `DeletedPostsModel`.
///
/// The overlay is pure: views ask `shown(_:)` for a post and nothing in it writes, so a stale copy that arrives from a cache
/// or a request in flight cannot undo an edit while its entry lives. An entry stops applying when Nexus answers with a
/// copy indexed after the edit, or `lifetime` after it was recorded (checked when read). Unlike the web, which writes its
/// local row before the PUT and rolls it back, an edit is recorded after the homeserver accepted it, as iOS's posts are.
@MainActor
@Observable
final class EditedPostsModel {
    struct Entry: Equatable, Sendable {
        let compositeID: String
        let content: String
        /// When the homeserver accepted the edit. Nexus bumps `indexed_at` on an edit: a copy indexed after this moment is
        /// Nexus's answer (this edit, or a later one from another client) and wins; a copy indexed before it is the post as
        /// it was (the copy the composer opened on, a fresh post's first indexing, the previous edit) and shows `content`.
        let recordedAt: Date
    }

    /// Longer than any realistic Nexus lag; after this Nexus's own answer is what the cards show.
    static let lifetime: TimeInterval = 15 * 60

    private(set) var entries: [String: Entry] = [:]

    @ObservationIgnored private let viewer: String
    @ObservationIgnored private let repository: NexusRepository
    @ObservationIgnored private let now: @Sendable () -> Date

    init(viewer: String, repository: NexusRepository, now: @escaping @Sendable () -> Date = Date.init) {
        self.viewer = viewer
        self.repository = repository
        self.now = now
    }

    // MARK: Recording

    /// The homeserver accepted `post`, the edit of `original`: its content shows over `original` everywhere from now on
    /// (the entry, replacing an earlier edit of the same post, is in place before the first suspension), and the cached
    /// copies that hold the old one are dropped: the post itself and every listing that could hold it, as
    /// `DeletedPostsModel` does. Returns `original` as it is shown now.
    @discardableResult
    func record(_ post: PreparedPost, editing original: TimelinePost) async -> TimelinePost {
        let recordedAt = now()
        entries = entries.filter { !isExpired($0.value, at: recordedAt) }
        entries[post.compositeID] = Entry(compositeID: post.compositeID, content: post.content, recordedAt: recordedAt)
        let shownNow = shown(original)
        await invalidateCaches(for: post, editing: original)
        return shownNow
    }

    // MARK: Reading

    /// `post` with its edited content while an entry applies, and its embedded original the same way; `post` itself
    /// otherwise. An entry applies to a copy indexed at or before the edit (see `Entry.recordedAt`), younger than
    /// `lifetime`, and not a tombstone: a deletion is read from the content alone, so swapping `[DELETED]` for the edit
    /// would show a deleted post live, with Edit post in its menu, whose PUT would bring it back. The web's merge never
    /// lets a live copy replace a tombstone either. Never writes: it is called from `body`.
    func shown(_ post: TimelinePost) -> TimelinePost {
        guard !entries.isEmpty else { return post }
        let content = editedContent(of: post.details)
        let embedded = post.original.flatMap { original in editedContent(of: original.post.details).map { original.replacingContent($0) } }
        guard content != nil || embedded != nil else { return post }
        return TimelinePost(
            post: content.map { post.post.replacingContent($0) } ?? post.post,
            author: post.author,
            attachments: post.attachments,
            original: embedded ?? post.original
        )
    }

    // MARK: Internals

    /// What an entry says the post's content is, or nil when none applies to this copy.
    private func editedContent(of details: NexusPostDetails) -> String? {
        guard !details.isTombstone, let entry = entries[details.compositeID], !isExpired(entry, at: now()) else { return nil }
        let editedAt = NexusTimestamp(entry.recordedAt.timeIntervalSince1970 * 1000)
        return details.indexedAt <= editedAt ? entry.content : nil
    }

    private func isExpired(_ entry: Entry, at date: Date) -> Bool {
        date.timeIntervalSince(entry.recordedAt) >= Self.lifetime
    }

    /// The post's own cached copy and every timeline that could list it (`LocalPostsModel.listingKeys`, popularity feeds
    /// included, as an edit can happen on any post), so the next read asks Nexus.
    private func invalidateCaches(for post: PreparedPost, editing original: TimelinePost) async {
        typealias Key = NexusRepository.Key
        var keys = LocalPostsModel.listingKeys(viewer: viewer, kind: post.kind.rawValue, parentCompositeID: post.parentCompositeID, tagLabels: original.post.tags.map(\.label), sorts: FeedSort.allCases)
        keys.append(Key.post(post.compositeID, viewer: viewer))
        for key in keys { await repository.cache.remove(key: key) }
    }
}

extension NexusPost {
    /// The post with another `content`; everything else, the lock link and the tombstone flag included, is kept.
    func replacingContent(_ content: String) -> NexusPost {
        NexusPost(
            details: NexusPostDetails(id: details.id, content: content, indexedAt: details.indexedAt, author: details.author, kind: details.kind, uri: details.uri, attachments: details.attachments, lock: details.lock, deleted: details.deleted),
            counts: counts,
            tags: tags,
            relationships: relationships,
            bookmark: bookmark
        )
    }
}

extension TimelinePost {
    func replacingContent(_ content: String) -> TimelinePost {
        TimelinePost(post: post.replacingContent(content), author: author, attachments: attachments, original: original)
    }
}

extension EmbeddedPost {
    func replacingContent(_ content: String) -> EmbeddedPost {
        EmbeddedPost(post: post.replacingContent(content), author: author, attachments: attachments)
    }
}
