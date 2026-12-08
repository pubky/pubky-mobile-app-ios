import Foundation
import Observation

/// How one bookmark toggle ended, with the web's copy for the entry point that made it. The model never presents
/// anything: the caller shows the message.
enum BookmarkOutcome: Equatable, Sendable {
    case added(String)
    case removed(String)
    case failed(String)
    /// A toggle for this post was already running.
    case ignored
}

/// The toasts of one entry point (web `useBookmark` and its `toastMessages`). A failure always reads "Could not add
/// bookmark" / "Could not remove bookmark".
struct BookmarkCopy: Equatable, Sendable {
    let added: String
    let removed: String

    static let post = BookmarkCopy(added: "Post saved to bookmarks", removed: "Post removed from bookmarks")
    /// A collection's page: bookmarking a collection is following it (web `CollectionHero`).
    static let collection = BookmarkCopy(added: "You are now following this collection.", removed: "You've unfollowed this collection")
}

/// The viewer's bookmarks, layered over what Nexus reports (web `useBookmark` and `LocalBookmarkService`). One per
/// signed-in session, in the environment like `FollowModel`.
///
/// A toggle changes the viewer's choice for the post before the request starts and undoes it if the homeserver
/// refuses. The choice holds for the session, as `FollowModel.overrides` does: no list clears it, so a stale card
/// (Home's snapshot with no `bookmark`) and a fresh one (Bookmarks') agree. The web keeps a local row and, when the
/// sync fails, a bookmark "on this device"; iOS has no persisted rows, so a refused write is rolled back (the web's
/// no-local-write copy).
@MainActor
@Observable
final class BookmarkModel {
    /// The viewer's choice for one post.
    struct Entry: Equatable, Sendable {
        /// The post as last toggled: listed on top of Bookmarks while Nexus lacks it.
        let post: TimelinePost
        /// The viewer's state after the last toggle.
        let bookmarked: Bool
        /// The last toggle that bookmarked it (an unbookmark keeps it, so a row on top keeps its place); nil when this
        /// session never bookmarked it.
        let savedAt: Date?
    }

    /// The Bookmarks card count while the viewer's toggles are recent (web: a local ±1 over the last known count,
    /// posts only). One hold for all toggles: `base` is the cached viewer's `counts.bookmarks` when the hold started
    /// (nil: none was cached, so nothing is shown from it), `delta` the non-collection toggles since, `recordedAt` the
    /// last one.
    struct CountHold: Equatable, Sendable {
        var base: Int?
        var delta: Int
        var recordedAt: Date
    }

    /// How long a post stays listed on top of Bookmarks until Nexus lists it, and how long a count hold lasts after its
    /// last toggle.
    static let lifetime: TimeInterval = 15 * 60

    /// By composite id, for the session.
    private(set) var entries: [String: Entry] = [:]
    /// Composite post IDs loaded from `/priv/social/v1/bookmarks/` (nil until synced).
    private(set) var syncedIDs: Set<String>?
    private(set) var countHold: CountHold?
    private(set) var pending: Set<String> = []
    /// Posts a Save post sheet is open on, by how many sheets: their card does not move until the sheet closes (web
    /// `PostSavePicker`, the `shouldRemoveFromBookmarksFeed` effect).
    private(set) var retained: [String: Int] = [:]

    let pubky: String
    @ObservationIgnored private let service: SocialWriteService
    @ObservationIgnored private let repository: NexusRepository
    @ObservationIgnored private let now: @Sendable () -> Date
    /// Names the current hold, so a read of its base or a rollback that finishes after a newer hold began changes
    /// nothing.
    @ObservationIgnored private var holdGeneration = 0

    init(service: SocialWriteService, repository: NexusRepository, now: @escaping @Sendable () -> Date = Date.init) {
        self.service = service
        self.repository = repository
        self.now = now
        self.pubky = service.pubky
    }

    /// The Bookmarks list (`kind == .all`) or the Followed Collections list (`.collections`): what
    /// `BookmarksScreen` and `CollectionsView` load.
    nonisolated static func bookmarksFilter(kind: FeedKind) -> FeedFilter {
        FeedFilter(reach: .all, kind: kind, bookmarks: true)
    }

    // MARK: Reading

    /// Loads the viewer's private bookmarks from `/priv/social/v1/bookmarks/` so bookmark icons and counts stay
    /// accurate on Nexus `/v1` (which no longer indexes bookmarks).
    func syncFromHomeserver() async {
        guard let uris = try? await service.fetchBookmarkedURIs() else { return }
        syncedIDs = Set(NexusRepository.compositeIDs(fromPostURIs: uris))
    }

    /// Whether the viewer bookmarked `post`, preferring their own toggle, then the homeserver list, then legacy snapshot.
    func isBookmarked(_ post: TimelinePost) -> Bool {
        if let local = entries[post.id] { return local.bookmarked }
        if let syncedIDs { return syncedIDs.contains(post.id) }
        return post.post.bookmark != nil
    }

    func isPending(_ post: TimelinePost) -> Bool { pending.contains(post.id) }

    /// Whether a bookmarks list drops `post`: one the viewer unbookmarked that no sheet holds, and, in the list of
    /// everything (`kind == .all`), a collection (those are Followed Collections, web `BOOKMARK_STREAMS`). A loaded row the
    /// viewer never toggled stays whatever its snapshot says: the list is Nexus's answer to what they bookmarked.
    func hides(_ post: TimelinePost, in filter: FeedFilter) -> Bool {
        guard filter.bookmarks else { return false }
        if filter.kind == .all && post.details.kind == "collection" { return true }
        return entries[post.id]?.bookmarked == false && retained[post.id] == nil
    }

    func visible(_ posts: [TimelinePost], in filter: FeedFilter) -> [TimelinePost] {
        guard filter.bookmarks else { return posts }
        return posts.filter { !hides($0, in: filter) }
    }

    /// Posts the viewer bookmarked this session that `loaded` lacks, for a bookmarks list, newest first: those still
    /// bookmarked within `lifetime` of the toggle, and any a sheet holds, whatever its state or age (the card leaves
    /// only when the sheet closes). Only entries of the list's kind (the rule `hides` applies to a loaded one).
    func addedOnTop(for filter: FeedFilter, excluding loaded: [TimelinePost]) -> [TimelinePost] {
        guard filter.bookmarks, !entries.isEmpty else { return [] }
        let loadedIDs = Set(loaded.map(\.id))
        let current = now()
        let listed = entries.compactMap { id, entry -> (savedAt: Date, post: TimelinePost)? in
            guard let savedAt = entry.savedAt, !loadedIDs.contains(id), Self.listsKind(of: entry.post, in: filter) else { return nil }
            guard retained[id] != nil || (entry.bookmarked && current.timeIntervalSince(savedAt) < Self.lifetime) else { return nil }
            return (savedAt, entry.post)
        }
        return listed.sorted { $0.savedAt > $1.savedAt }.map(\.post)
    }

    /// The Bookmarks card's count: `base + delta` while the hold is younger than `lifetime` and has a base, else
    /// `reported`. Only time ends a hold (web `recentCollectionCounts`: the local value wins for a window after the
    /// last write), so a toggle after Nexus already counted the earlier ones adds to the same hold, and one after the
    /// hold ended starts a new one from the cached count of then.
    func displayedBookmarkCount(reported: Int) -> Int {
        guard let hold = countHold, let base = hold.base, now().timeIntervalSince(hold.recordedAt) < Self.lifetime else { return reported }
        return max(0, base + hold.delta)
    }

    // MARK: Holding

    /// Keeps a post a sheet is open on in its list.
    func retain(_ compositeID: String) {
        retained[compositeID, default: 0] += 1
    }

    func release(_ compositeID: String) {
        guard let count = retained[compositeID] else { return }
        retained[compositeID] = count > 1 ? count - 1 : nil
    }

    // MARK: Toggling

    /// Flips the viewer's bookmark of `post`. The new state, and for a post (not a collection) the count's ±1, are in
    /// place before the first suspension, so views update at once; a refused write puts the previous state back.
    /// Another toggle of the same post while one runs is `.ignored`.
    func toggle(_ post: TimelinePost, copy: BookmarkCopy = .post) async -> BookmarkOutcome {
        let id = post.id
        guard !pending.contains(id) else { return .ignored }
        let previous = entries[id]
        let adding = !isBookmarked(post)
        let current = now()
        entries[id] = Entry(post: post, bookmarked: adding, savedAt: adding ? current : previous?.savedAt)
        pending.insert(id)
        defer { pending.remove(id) }

        let change = adding ? 1 : -1
        let countsInBookmarks = post.details.kind != "collection"
        var startedHold = false
        if countsInBookmarks {
            if var hold = countHold, current.timeIntervalSince(hold.recordedAt) < Self.lifetime {
                hold.delta += change
                hold.recordedAt = current
                countHold = hold
            } else {
                holdGeneration += 1
                countHold = CountHold(base: nil, delta: change, recordedAt: current)
                startedHold = true
            }
        }
        let generation = holdGeneration
        if startedHold { await readHoldBase(generation) }

        let uri = SocialWriteService.postURI(author: post.details.author, id: post.details.id)
        do {
            if adding {
                try await service.bookmark(uri: uri)
            } else {
                try await service.unbookmark(uri: uri)
            }
        } catch {
            entries[id] = previous
            if countsInBookmarks, generation == holdGeneration, var hold = countHold {
                hold.delta -= change
                countHold = hold
            }
            return .failed(adding ? "Could not add bookmark" : "Could not remove bookmark")
        }
        if var ids = syncedIDs {
            if adding { ids.insert(id) } else { ids.remove(id) }
            syncedIDs = ids
        }
        await invalidateCaches(for: post)
        return adding ? .added(copy.added) : .removed(copy.removed)
    }

    // MARK: Internals

    /// Sets the base of the hold just started to the viewer's cached `counts.bookmarks`, read before any write of
    /// this hold can drop it. Toggles that run meanwhile only add to `delta`.
    private func readHoldBase(_ generation: Int) async {
        let base: Int?
        switch await repository.cachedUser(pubky, viewer: pubky) {
        case .fresh(let user), .stale(let user): base = user.counts.bookmarks
        case .miss: base = nil
        }
        guard generation == holdGeneration, var hold = countHold, hold.base == nil else { return }
        hold.base = base
        countHold = hold
    }

    /// The post (its bookmark), the viewer's profile (its count) and both bookmark lists.
    private func invalidateCaches(for post: TimelinePost) async {
        typealias Key = NexusRepository.Key
        let keys = [
            Key.post(post.id, viewer: pubky),
            Key.userView(pubky, viewer: pubky),
            Key.timeline(Self.bookmarksFilter(kind: .all), viewer: pubky),
            Key.timeline(Self.bookmarksFilter(kind: .collections), viewer: pubky),
        ]
        for key in keys { await repository.cache.remove(key: key) }
    }

    /// Whether a bookmarks list of `filter`'s kind lists `post`: everything but collections for `.all`, else matching
    /// either v1 or legacy 0.x kind spellings.
    private static func listsKind(of post: TimelinePost, in filter: FeedFilter) -> Bool {
        if filter.kind == .all { return post.details.kind != "collection" }
        guard let expected = filter.kind.kind else { return true }
        return PostKind(wireValue: expected) == PostKind(wireValue: post.details.kind)
    }
}
