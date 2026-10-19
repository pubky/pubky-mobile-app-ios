import Foundation
import Observation

/// The viewer's own posts deleted this session, layered over what Nexus reports: deleting is optimistic, so
/// the post is gone (or a tombstone) at once, rolled back with a notice if the homeserver refuses, and stays
/// that way until Nexus catches up with the homeserver (seconds to minutes). One per signed-in session, in the
/// environment like `TagModel` and `LocalPostsModel`.
///
/// Like the web's `PostApplication.commitDelete`, the homeserver `DELETE` is always sent and Nexus decides
/// the final state: the post disappears, or it stays with the content `[DELETED]` when replies, reposts or
/// tags point at it (web `isPostLinked`). Until Nexus has done so the model predicts the same from the counts
/// the viewer's cards show (their own replies, reposts and tags Nexus has not indexed yet included).
/// Once the homeserver accepted the delete of a post predicted `removed`, its files go too, best effort
/// (`FileDeletionService`, behind `FeatureFlags.deletePostFiles`); the web deletes them only when nothing points at
/// the post. Tags on the post stay. A tag the viewer just removed, or a repost of theirs Nexus had counted and they
/// deleted, still counts until Nexus catches up, so that post stays a tombstone with its files (the web takes it off
/// its counts at once).
///
/// Views ask, never write: `visible(_:)` filters a list, `isDeleted(_:)` says whether a card shows the
/// placeholder, `replyCount(_:ofPost:)` adjusts a parent's count, and models call `reconcile(with:)` when their
/// list changes (never from `body`, this is observable state). An entry stops applying when a loaded list
/// returns the post as a tombstone or `lifetime` after it was recorded (checked when read).
@MainActor
@Observable
final class DeletedPostsModel {
    enum Outcome: Equatable, Sendable {
        /// Nothing points at the post: Nexus drops it, and lists stop showing it.
        case removed
        /// Replies, reposts or tags point at it: Nexus keeps it with `[DELETED]` content, and cards show the
        /// placeholder.
        case tombstone
    }

    struct Entry: Equatable, Sendable {
        let author: String
        let postID: String
        let outcome: Outcome
        /// `author:id` of the post replied to; nil for a root post.
        let parentCompositeID: String?
        let recordedAt: Date

        var compositeID: String { "\(author):\(postID)" }
    }

    /// Longer than any realistic Nexus lag; after this Nexus's own answer is what the lists show.
    static let lifetime: TimeInterval = 15 * 60

    private(set) var entries: [String: Entry] = [:]
    private(set) var pending: Set<String> = []
    /// Last failure, for a transient notice; cleared on the next attempt.
    private(set) var lastError: SocialWriteError?
    /// Deletes the homeserver has accepted: the trigger for the success haptic and the VoiceOver announcement.
    private(set) var confirmedCount = 0
    /// The `kind` of the post the last of those deleted, so the announcement can say "collection".
    private(set) var lastConfirmedKind: String?

    let pubky: String
    @ObservationIgnored private let service: SocialWriteService
    @ObservationIgnored private let repository: NexusRepository
    @ObservationIgnored private let localPosts: LocalPostsModel?
    @ObservationIgnored private let tags: TagModel?
    @ObservationIgnored private let now: @Sendable () -> Date
    @ObservationIgnored private let deletesFiles: Bool
    @ObservationIgnored private let sleep: DebounceSleep

    init(
        service: SocialWriteService,
        repository: NexusRepository,
        localPosts: LocalPostsModel? = nil,
        tags: TagModel? = nil,
        now: @escaping @Sendable () -> Date = Date.init,
        deletesFiles: Bool = FeatureFlags.deletePostFiles,
        sleep: @escaping DebounceSleep = systemSleep
    ) {
        self.service = service
        self.repository = repository
        self.localPosts = localPosts
        self.tags = tags
        self.now = now
        self.deletesFiles = deletesFiles
        self.sleep = sleep
        self.pubky = service.pubky
    }

    // MARK: Reading

    /// Whether the viewer may delete `post`: their own and not one that is already deleted. A collection only with
    /// `FeatureFlags.collectionWrites` (`collectionWrites`, a parameter so a test can read the flag off), and then its
    /// cover file stays on the homeserver, where the web deletes it too.
    func canDelete(_ post: TimelinePost, collectionWrites: Bool = FeatureFlags.collectionWrites) -> Bool {
        post.details.author == pubky && (post.details.kind != "collection" || collectionWrites) && !isDeleted(post)
    }

    /// The post is deleted, as Nexus reports it or as the viewer just did: its card shows the placeholder.
    func isDeleted(_ post: TimelinePost) -> Bool {
        post.isTombstone || entry(post.id) != nil
    }

    func isPending(_ compositeID: String) -> Bool { pending.contains(compositeID) }

    /// Lists drop a deleted post that Nexus is expected to stop returning; a tombstone stays.
    func hides(_ post: TimelinePost) -> Bool {
        entry(post.id)?.outcome == .removed
    }

    func visible(_ posts: [TimelinePost]) -> [TimelinePost] {
        entries.isEmpty ? posts : posts.filter { !hides($0) }
    }

    /// `shown` (the parent's reply count as `LocalPostsModel.displayedReplyCount` gives it) less the replies the
    /// viewer deleted for good and Nexus may still count. A reply kept as a tombstone stays in the thread and
    /// in the count. Once Nexus has processed the delete its count already excludes the reply until this entry
    /// expires, so the number can read one low for a while; that beats showing a reply that is gone.
    func replyCount(_ shown: Int, ofPost compositeID: String) -> Int {
        let current = now()
        let removed = entries.values.filter { $0.parentCompositeID == compositeID && $0.outcome == .removed && !isExpired($0, at: current) }.count
        return max(0, shown - removed)
    }

    /// `shown` (the viewer's `counts.posts` as `LocalPostsModel.displayedOwnPostCount` gives it) less the root posts
    /// they deleted for good and Nexus may still count. A post kept as a tombstone stays in the count. Like
    /// `replyCount`, it can read one low between Nexus processing the delete and the entry expiring.
    func ownPostCount(_ shown: Int) -> Int {
        max(0, shown - removedCount(replies: false))
    }

    /// `ownPostCount` for the viewer's reply count (`LocalPostsModel.displayedOwnReplyCount`).
    func ownReplyCount(_ shown: Int) -> Int {
        max(0, shown - removedCount(replies: true))
    }

    private func removedCount(replies: Bool) -> Int {
        let current = now()
        return entries.values.filter { ($0.parentCompositeID != nil) == replies && $0.outcome == .removed && !isExpired($0, at: current) }.count
    }

    /// What Nexus will do with the post, judged like the web's `isPostLinked` by the counts the viewer saw.
    static func predictedOutcome(for counts: NexusPostCounts) -> Outcome {
        counts.replies > 0 || counts.reposts > 0 || counts.tags > 0 ? .tombstone : .removed
    }

    /// The counts as the viewer's cards show them: Nexus's, plus the viewer's own replies, reposts and tags it has not
    /// indexed yet (web: the local writes bump the counts `isPostLinked` reads), less the replies they deleted for good.
    private func shownCounts(of post: TimelinePost) -> NexusPostCounts {
        let counts = post.post.counts
        // Floored at Nexus's count and at the viewer's live local replies: `replyCount` may read one low once
        // Nexus has processed a reply delete (see its doc), and a low count must never let the files go while a
        // reply remains.
        let liveLocal = localPosts?.pendingReplyCount(for: post.id, loadedReplies: nil) ?? 0
        let replies = max(counts.replies, liveLocal, replyCount(localPosts?.displayedReplyCount(for: post) ?? counts.replies, ofPost: post.id))
        let reposts = localPosts?.displayedRepostCount(for: post) ?? counts.reposts
        let uri = SocialWriteService.postURI(author: post.details.author, id: post.details.id)
        let viewerTags = tags?.tags(for: uri, nexus: post.post.tags).filter(\.relationship).count ?? 0
        return NexusPostCounts(tags: max(counts.tags, viewerTags), uniqueTags: counts.uniqueTags, replies: replies, reposts: reposts)
    }

    /// Forgets the entries Nexus has caught up with: a loaded list that returns the post as a tombstone (and the
    /// expired ones). Call when a model's loaded list changes. A post Nexus dropped cannot be seen in a list,
    /// so `removed` entries only expire.
    func reconcile(with loaded: [TimelinePost]) {
        guard !entries.isEmpty else { return }
        let current = now()
        let reflected = Set(loaded.filter(\.isTombstone).map(\.id))
        let kept = entries.filter { id, entry in !isExpired(entry, at: current) && !reflected.contains(id) }
        if kept.count != entries.count { entries = kept }
    }

    // MARK: Deleting

    /// Hides the post (or turns it into a tombstone) at once, sends the `DELETE` and rolls back with the
    /// error if the homeserver refuses. The overlay is in place before the first suspension, so views update
    /// at once. True when the homeserver accepted the delete; false when it was refused, or when there was nothing to do.
    @discardableResult
    func delete(_ post: TimelinePost) async -> Bool {
        let id = post.id
        guard canDelete(post), !pending.contains(id) else { return false }
        lastError = nil

        let recordedAt = now()
        let outcome = Self.predictedOutcome(for: shownCounts(of: post))
        let parent = post.post.relationships.replied.flatMap { NexusRepository.compositeIDs(fromPostURIs: [$0]).first }
        entries = entries.filter { !isExpired($0.value, at: recordedAt) }
        entries[id] = Entry(author: post.details.author, postID: post.details.id, outcome: outcome, parentCompositeID: parent, recordedAt: recordedAt)
        pending.insert(id)
        if outcome == .removed { localPosts?.markDeleted(id) }
        defer { pending.remove(id) }
        // Read before the post DELETE: a sign-out while it is in flight empties the file table, while the session can
        // still be read until the sign-out clears the Keychain.
        let generation: Int?
        if deletesFiles {
            generation = await repository.cache.fileTableGeneration
        } else {
            generation = nil
        }

        do {
            try await service.deletePost(id: post.details.id)
            lastConfirmedKind = post.details.kind
            confirmedCount += 1
            await invalidateCaches(for: post, parent: parent)
            if outcome == .removed, let generation { await deleteFiles(of: post, generation: generation) }
            return true
        } catch {
            entries[id] = nil
            localPosts?.unmarkDeleted(id)
            lastError = error
            return false
        }
    }

    func dismissError() { lastError = nil }

    // MARK: Internals

    /// Web `PostApplication.commitDelete`: once the homeserver accepted the DELETE of a post nothing pointed at, its
    /// attachments go too, best effort (`FileDeletionService`). A failure is never shown and never undoes the delete.
    /// The session is read once, now, for the whole cleanup (the Keychain item locks with the phone).
    private func deleteFiles(of post: TimelinePost, generation: Int) async {
        guard let uris = post.details.attachments, !uris.isEmpty, let pinned = await Self.pin(service) else { return }
        await FileDeletionService(writes: pinned, files: repository.cache, sleep: sleep).deleteFiles(uris, known: post.attachments, generation: generation)
    }

    /// The one session read of the cleanup, off the main actor (a Keychain read), as `EditProfileModel.pin`.
    private nonisolated static func pin(_ service: SocialWriteService) async -> SocialWriteService? {
        try? service.pinned()
    }

    private func entry(_ compositeID: String) -> Entry? {
        guard let entry = entries[compositeID], !isExpired(entry, at: now()) else { return nil }
        return entry
    }

    private func isExpired(_ entry: Entry, at date: Date) -> Bool {
        date.timeIntervalSince(entry.recordedAt) >= Self.lifetime
    }

    /// The post itself and its replies, the parent's post and replies for a reply, and every timeline that could
    /// list it (`LocalPostsModel.listingKeys`, popularity feeds included).
    private func invalidateCaches(for post: TimelinePost, parent: String?) async {
        typealias Key = NexusRepository.Key
        var keys = LocalPostsModel.listingKeys(viewer: pubky, kind: post.details.kind, parentCompositeID: parent, tagLabels: post.post.tags.map(\.label), sorts: FeedSort.allCases)
        keys.append(Key.post(post.id, viewer: pubky))
        keys.append(Key.replies(post.id, viewer: pubky))
        for key in keys { await repository.cache.remove(key: key) }
    }
}
