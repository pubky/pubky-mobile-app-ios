import Foundation
import Observation

/// What the viewer published this session, as synthesized `TimelinePost`s, so a new post, reply or repost shows up
/// at once in the home feed, on the own profile and in the thread it belongs to while Nexus catches up
/// with the homeserver (seconds to minutes). One per signed-in session, in the environment like `TagModel`.
///
/// The model only answers "what should be merged into this list": views put `rootPosts` on top of a
/// feed and append `replies` after the loaded ones, and models call `reconcile` when their list changes
/// (never from `body`, this is observable state). An entry stops being injected when a loaded list
/// contains its composite id, or `lifetime` after it was recorded (checked when read, so an old entry
/// disappears on the next render, and dropped for good on the next `record`/`reconcile`).
///
/// The photos of a post are shown from the sanitized files that were uploaded (web `usePost.tsx`, local display
/// after publish) for the same `lifetime`, also once Nexus lists the post: its CDN copies can lag behind it. The
/// files are deleted when that time is up (on the next `record`/`reconcile`; the scratch directory is emptied at
/// launch and on sign-out).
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
        /// The viewer's own `counts.posts` and `counts.replies` as Nexus had them when this was recorded (the
        /// cached profile, when there was one): what their profile counts before this post, so the count shown is
        /// that plus the local posts instead of Nexus's plus them, which double counts one Nexus already indexed.
        var viewerCounts: ProfileCounts?
        /// The viewer deleted this post (see `markDeleted`).
        var isDeleted = false
        /// `author:id` of the post this one reposts; nil when it is not a repost.
        var repostedCompositeID: String? = nil
        /// The original's `counts.reposts` when this repost was recorded: the baseline of `displayedRepostCount`, as
        /// `parentReplyCount` is of `displayedReplyCount`.
        var originalRepostCount: Int? = nil

        var compositeID: String { post.id }
    }

    /// The two counts of a profile that a published post changes.
    struct ProfileCounts: Equatable, Sendable {
        let posts: Int
        let replies: Int
    }

    /// Longer than any realistic Nexus lag; after this the post is on Nexus and the overlay would only
    /// hide stale counts.
    static let lifetime: TimeInterval = 15 * 60

    private(set) var entries: [Entry] = []
    /// The uploaded file each published `pubky://…/files/{id}` came from, and when it was recorded.
    private(set) var localFiles: [String: LocalFile] = [:]

    struct LocalFile: Equatable, Sendable {
        let url: URL
        let recordedAt: Date
        /// The file as the post's local copy describes it (`synthesize`), for `shownAttachments(for:)`.
        var details: NexusFileDetails? = nil
    }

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
    /// the parent's `counts.replies` as the composer showed it (see `displayedReplyCount`). `attachments` are the
    /// files the post points at, in its order: from now on this model owns their local files. For a repost, `original`
    /// is the reposted post, shown nested in it, whose repost count goes up by one (see `displayedRepostCount`).
    @discardableResult
    func record(_ post: PreparedPost, writtenTags: [String], author: NexusUserDetails?, parentReplyCount: Int? = nil, attachments: [UploadedAttachment] = [], original: EmbeddedPost? = nil) async -> TimelinePost {
        let recordedAt = now()
        let timelinePost = Self.synthesize(post, writtenTags: writtenTags, author: author, indexedAt: recordedAt, attachments: attachments, original: original)
        entries.removeAll { $0.compositeID == timelinePost.id || isExpired($0, at: recordedAt) }
        entries.append(Entry(
            post: timelinePost,
            parentCompositeID: post.parentCompositeID,
            parentReplyCount: parentReplyCount,
            recordedAt: recordedAt,
            repostedCompositeID: Self.repostedCompositeID(of: post),
            originalRepostCount: original?.post.counts.reposts
        ))
        dropExpiredFiles(at: recordedAt)
        for (attachment, details) in zip(attachments, timelinePost.attachments) {
            localFiles[attachment.fileURI] = LocalFile(url: attachment.image.fileURL, recordedAt: recordedAt, details: details)
        }
        // The cached profile is what the viewer's counts were, and `invalidateCaches` drops it: read it first.
        if let counts = await cachedProfileCounts(), let index = entries.lastIndex(where: { $0.compositeID == timelinePost.id }) {
            entries[index].viewerCounts = counts
        }
        await invalidateCaches(for: post)
        return timelinePost
    }

    /// Keeps the file the viewer uploaded outside a post (a new collection's cover) for `lifetime`, as the photos of a post:
    /// cards draw it instead of the CDN's copy, which can lag behind. The file is deleted when that time is up.
    func keepLocalFile(_ attachment: UploadedAttachment) {
        let recordedAt = now()
        dropExpiredFiles(at: recordedAt)
        localFiles[attachment.fileURI] = LocalFile(url: attachment.image.fileURL, recordedAt: recordedAt)
    }

    /// Forgets the posts Nexus now returns (and the expired ones). Call when a model's loaded list changes.
    func reconcile(with loaded: [TimelinePost]) {
        let ids = Set(loaded.map(\.id))
        let current = now()
        let kept = entries.filter { !ids.contains($0.compositeID) && !isExpired($0, at: current) }
        if kept.count != entries.count { entries = kept }
        dropExpiredFiles(at: current)
    }

    // MARK: Reading

    /// The local copy of an uploaded file the viewer published, while it is kept: views show it instead of the CDN's.
    func localFileURL(for fileURI: String) -> URL? {
        guard let file = localFiles[fileURI], !isExpired(file.recordedAt, at: now()) else { return nil }
        return file.url
    }

    /// The files a card shows for `post`: for a post the viewer published, the files its local copy described while
    /// they are kept, whatever Nexus has indexed of them (web `PostAttachments`: a post's local attachments win), so a
    /// post Nexus lists before all its file records shows every picture instead of some, or "N attachments"; else
    /// Nexus's. Empty for a post with neither.
    func shownAttachments(for post: TimelinePost) -> [NexusFileDetails] {
        let current = now()
        let local = (post.details.attachments ?? []).compactMap { uri -> NexusFileDetails? in
            guard let file = localFiles[uri], !isExpired(file.recordedAt, at: current) else { return nil }
            return file.details
        }
        return local.isEmpty ? post.attachments : local
    }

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

    /// What to put above `loaded` in a list, newest first: the viewer's local root posts for a recent-first timeline
    /// of everything they might be shown, or their local replies for the Replies tab of their own profile.
    ///
    /// A feed admits root posts only when `sort == .recent`, there is no tag scope, it is not bookmarks, and its
    /// content filter is `all` or the post's kind (`posts` is Nexus `short`, so a link post is not shown under it,
    /// as Nexus will not return it there either). Any reach admits them, including Following and Friends: the viewer
    /// expects to see what they just wrote. A profile feed (`author` set) admits them only for the viewer's own
    /// posts, and their replies only on the Replies tab (`authorReplies`), never anywhere else.
    func postsOnTop(for filter: FeedFilter, excluding loaded: [TimelinePost]) -> [TimelinePost] {
        guard let scope = scope(of: filter) else { return [] }
        let loadedIDs = Set(loaded.map(\.id))
        let current = now()
        return entries.reversed().compactMap { entry in
            guard (entry.parentCompositeID != nil) == (scope == .ownReplies), !entry.isDeleted, !isExpired(entry, at: current), !loadedIDs.contains(entry.compositeID), Self.matches(filter.kind, entry.post) else { return nil }
            return entry.post
        }
    }

    /// `postsOnTop`, under the name `PostListView` calls: root posts, and the viewer's replies on their Replies tab.
    func rootPosts(for filter: FeedFilter, excluding loaded: [TimelinePost]) -> [TimelinePost] {
        postsOnTop(for: filter, excluding: loaded)
    }

    /// The viewer's root posts for the Posts tab of their own profile, newest first.
    func ownRootPosts(excluding loaded: [TimelinePost]) -> [TimelinePost] {
        postsOnTop(for: FeedFilter(author: viewer), excluding: loaded)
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

    /// The repost count to show for `post` (web `LocalPostService.create` adds one to the original's `reposts`): never
    /// below what Nexus reports, and never below what it counted before the viewer's reposts of it plus those reposts,
    /// as `displayedReplyCount` does for replies. A repost the viewer deleted is not added here, but nothing takes it
    /// off what Nexus reports: once Nexus has counted it, the original keeps that count until Nexus catches up with the
    /// delete (the web's `LocalPostService.delete` takes one off at once when nothing points at the repost).
    func displayedRepostCount(for post: TimelinePost) -> Int {
        let reported = post.post.counts.reposts
        let current = now()
        let local = entries.filter { $0.repostedCompositeID == post.id && !$0.isDeleted && !isExpired($0, at: current) }
        guard let earliest = local.first else { return reported }
        return max(reported, (earliest.originalRepostCount ?? reported) + local.count)
    }

    /// The viewer's post count for their own profile: never below what Nexus reports, and never below what it
    /// counted before their earliest unexpired local post plus those posts (the same reasoning as
    /// `displayedReplyCount`: adding them to Nexus's count would count one twice once Nexus indexed it but no list
    /// had returned it yet). Posts the viewer deleted still count here; `DeletedPostsModel.ownPostCount` takes them off.
    func displayedOwnPostCount(reported: Int) -> Int {
        displayedOwnCount(reported: reported, replies: false)
    }

    /// `displayedOwnPostCount` for the viewer's reply count.
    func displayedOwnReplyCount(reported: Int) -> Int {
        displayedOwnCount(reported: reported, replies: true)
    }

    private func displayedOwnCount(reported: Int, replies: Bool) -> Int {
        let current = now()
        let local = entries.filter { ($0.parentCompositeID != nil) == replies && !isExpired($0, at: current) }
        guard let earliest = local.first else { return reported }
        let before = replies ? earliest.viewerCounts?.replies : earliest.viewerCounts?.posts
        return max(reported, (before ?? reported) + local.count)
    }

    // MARK: Internals

    private func isExpired(_ entry: Entry, at date: Date) -> Bool {
        isExpired(entry.recordedAt, at: date)
    }

    private func isExpired(_ recordedAt: Date, at date: Date) -> Bool {
        date.timeIntervalSince(recordedAt) >= Self.lifetime
    }

    /// Forgets the local files whose time is up and deletes them.
    private func dropExpiredFiles(at date: Date) {
        let expired = localFiles.filter { isExpired($0.value.recordedAt, at: date) }
        guard !expired.isEmpty else { return }
        for (uri, file) in expired {
            localFiles[uri] = nil
            try? FileManager.default.removeItem(at: file.url)
        }
    }

    private enum Scope { case rootPosts, ownReplies }

    /// What `filter` lists that a local post could belong in, or nil when nothing local does.
    private func scope(of filter: FeedFilter) -> Scope? {
        guard filter.sort == .recent, filter.tags.isEmpty, !filter.bookmarks else { return nil }
        guard let author = filter.author else { return filter.authorReplies ? nil : .rootPosts }
        guard author == viewer else { return nil }
        return filter.authorReplies ? .ownReplies : .rootPosts
    }

    /// The viewer's counts from their cached profile, when it is cached.
    private func cachedProfileCounts() async -> ProfileCounts? {
        switch await repository.cachedUser(viewer, viewer: viewer) {
        case .fresh(let user), .stale(let user): return ProfileCounts(posts: user.counts.posts, replies: user.counts.replies)
        case .miss: return nil
        }
    }

    /// `FeedKind.kind` is what Nexus filters on: nil for all, else matching either v1 or legacy 0.x kind spellings.
    private static func matches(_ kind: FeedKind, _ post: TimelinePost) -> Bool {
        guard let expected = kind.kind else { return true }
        return PostKind(wireValue: expected) == PostKind(wireValue: post.details.kind)
    }

    /// What Nexus will report once it indexes the post: details as specs stored them, no engagement, the
    /// viewer's own tags (tagger the viewer), the parent link of a reply, and its v1 media files
    /// (CDN paths `{owner}/{hash}.{ext}/main|feed|small`; views show the local file meanwhile).
    static func synthesize(_ post: PreparedPost, writtenTags: [String], author: NexusUserDetails?, indexedAt: Date, attachments: [UploadedAttachment] = [], original: EmbeddedPost? = nil) -> TimelinePost {
        let milliseconds = NexusTimestamp(indexedAt.timeIntervalSince1970 * 1000)
        let details = NexusPostDetails(
            id: post.id,
            content: post.content,
            indexedAt: milliseconds,
            author: post.authorPubky,
            kind: post.kind.rawValue,
            uri: post.url,
            attachments: post.attachments.isEmpty ? nil : post.attachments
        )
        let files = attachments.map { attachment -> NexusFileDetails in
            if let v1 = NexusFileDetails.v1Media(uri: attachment.fileURI) {
                return NexusFileDetails(
                    id: v1.id,
                    name: attachment.image.fileName,
                    src: attachment.fileURI,
                    contentType: attachment.image.contentType,
                    size: Int64(attachment.image.byteCount),
                    createdAt: milliseconds * 1000,
                    indexedAt: milliseconds,
                    ownerID: post.authorPubky,
                    uri: attachment.fileURI,
                    urls: v1.urls
                )
            }
            let id = attachment.fileURI.split(separator: "/").last.map(String.init) ?? ""
            let path = "\(post.authorPubky)/\(id)"
            let isImage = attachment.image.contentType.hasPrefix("image/")
            return NexusFileDetails(
                id: id,
                name: attachment.image.fileName,
                src: attachment.blobURI,
                contentType: attachment.image.contentType,
                size: Int64(attachment.image.byteCount),
                createdAt: milliseconds * 1000,
                indexedAt: milliseconds,
                ownerID: post.authorPubky,
                uri: attachment.fileURI,
                urls: NexusFileURLs(main: "\(path)/main", feed: isImage ? "\(path)/feed" : nil, small: isImage ? "\(path)/small" : nil)
            )
        }
        // A plain repost's tags went on the reposted post, not on the repost.
        let tags = post.isPlainRepost ? [] : writtenTags.map { NexusTag(label: $0, taggers: [post.authorPubky], taggersCount: 1, relationship: true) }
        let nexus = NexusPost(
            details: details,
            counts: NexusPostCounts(tags: tags.count, uniqueTags: tags.count, replies: 0, reposts: 0),
            tags: tags,
            relationships: NexusPostRelationships(replied: post.parentURI, reposted: post.repostedURI, mentioned: []),
            bookmark: nil
        )
        return TimelinePost(post: nexus, author: author, attachments: files, original: original)
    }

    /// The cached views that would not show the post: the parent's post (reply count) and replies, the timelines that
    /// could contain it (`listingKeys`), and a repost's original (its repost count and, for a plain repost, its tags;
    /// the web touches the original's TTL).
    private func invalidateCaches(for post: PreparedPost) async {
        let cache = repository.cache
        var keys = Self.listingKeys(viewer: viewer, kind: post.kind.rawValue, parentCompositeID: post.parentCompositeID, tagLabels: post.tagLabels, sorts: [.recent])
        if let original = Self.repostedCompositeID(of: post) { keys.append(NexusRepository.Key.post(original, viewer: viewer)) }
        for key in keys { await cache.remove(key: key) }
    }

    private static func repostedCompositeID(of post: PreparedPost) -> String? {
        post.repostedURI.flatMap { NexusRepository.compositeIDs(fromPostURIs: [$0]).first }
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

        let targetKind = PostKind(wireValue: kind)
        let kinds = FeedKind.allCases.filter {
            guard let filterKind = $0.kind else { return true }
            if filterKind == kind { return true }
            return targetKind != nil && PostKind(wireValue: filterKind) == targetKind
        }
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
