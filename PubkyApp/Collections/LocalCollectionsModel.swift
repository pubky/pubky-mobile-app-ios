import Foundation
import Observation

/// How one collection write ended, with the web's copy for the entry point that made it. The model never presents
/// anything: the caller shows the message.
enum CollectionWriteOutcome: Equatable, Sendable {
    case added(String)
    case removed(String)
    case created(String)
    case failed(String)
    /// The same write was already running.
    case ignored
}

/// The viewer's collections, layered over what Nexus reports (web `LocalPostService`, `usePostSaveTargets`,
/// `recentCollectionCounts`). One per signed-in session, in the environment like `FollowModel`.
///
/// A write changes a collection's envelope on the homeserver. Nexus indexes it seconds to minutes late, so the model
/// keeps what the viewer wrote for the session, as `FollowModel` and `TagModel` keep their overrides: no list clears
/// it, so cards, `ownCollections` and a collection's page agree however stale their snapshots are. A change made on
/// another client meanwhile shows after the next launch; writes read the homeserver fresh, so nothing is lost.
///
/// All collection writes of a session run one at a time (`withWriteLock`), so two quick toggles on one collection read
/// each other's result.
@MainActor
@Observable
final class LocalCollectionsModel {
    /// Web `COLLECTIONS_COUNT_PROTECTION_MS`: how long a post's collections count shows the viewer's change.
    static let countLifetime: TimeInterval = 5 * 60

    /// A post's `counts.collections` after the viewer's last write, and when.
    struct CountChange: Equatable, Sendable {
        let value: Int
        let recordedAt: Date
    }

    private static let createKey = "create"

    let viewer: String
    /// The collection id (`author:id`) → the envelope content last written (the homeserver's), for the session.
    private(set) var edits: [String: String] = [:]
    /// `"\(collectionID)|\(itemURI)"` for a membership write waiting or running, and `"create"` for a new collection.
    private(set) var pending: Set<String> = []
    /// Item id → its count after the last write.
    private(set) var countChanges: [String: CountChange] = [:]
    /// The posts the viewer added to a collection this session, for the collection's page, whose list Nexus may not
    /// have caught up with.
    private(set) var addedItems: [String: TimelinePost] = [:]
    /// Per collection id, the ids of the posts the viewer added to it this session, the last added first: where its page
    /// showed them (an add puts a post first), so one a Save post sheet is open on keeps its place after a removal.
    private(set) var addedOrder: [String: [String]] = [:]
    /// The collections the viewer created this session, newest first, kept for the session: `localPosts.reconcile`
    /// drops its copy as soon as any list (Home, say) returns the post, while `ownList` may not have reloaded.
    private(set) var created: [TimelinePost] = []
    /// Posts a Save post sheet is open on, by how many sheets: a collection's page keeps their card until it closes.
    private(set) var retained: [String: Int] = [:]
    /// The collections the viewer deleted this session (recorded when the DELETE succeeds), left out of `ownCollections`
    /// for the rest of it: `DeletedPostsModel.reconcile` drops its entry as soon as another list (Home, say) returns the
    /// tombstone, while `ownList` may still hold the live copy.
    private(set) var deletedCollections: Set<String> = []
    /// `CollectionsModel.mine` itself (the viewer's own `kind: collection` posts), so My Collections and Save post page
    /// and refresh one list (web: the picker and New Collection both read `useAuthoredCollections`). It is loaded at
    /// session start (`MainView`), not only when one of them opens; `onAppear` is a no-op once loaded.
    let ownList: HomeTimelineModel

    @ObservationIgnored private let writes: CollectionWriteService
    @ObservationIgnored private let repository: NexusRepository
    @ObservationIgnored private let localPosts: LocalPostsModel
    @ObservationIgnored private let deletedPosts: DeletedPostsModel
    @ObservationIgnored private let now: @Sendable () -> Date
    /// A write holds the lock.
    @ObservationIgnored private var isWriting = false
    /// Writes waiting for the lock, oldest first.
    @ObservationIgnored private var writeWaiters: [CheckedContinuation<Void, Never>] = []

    init(viewer: String, ownList: HomeTimelineModel, writes: CollectionWriteService, repository: NexusRepository, localPosts: LocalPostsModel, deletedPosts: DeletedPostsModel, now: @escaping @Sendable () -> Date = Date.init) {
        self.viewer = viewer
        self.ownList = ownList
        self.writes = writes
        self.repository = repository
        self.localPosts = localPosts
        self.deletedPosts = deletedPosts
        self.now = now
    }

    // MARK: Reading

    /// The envelope content to show for `post`: what the viewer last wrote, else the snapshot's.
    func content(of post: TimelinePost) -> String {
        edits[post.id] ?? post.details.content
    }

    /// Whether `collection` holds `item`, by the content shown for it, compared by composite id (the envelope may hold
    /// it in either layout's spelling, or as a v1 `{uri, note}` object).
    func contains(_ item: TimelinePost, in collection: TimelinePost) -> Bool {
        guard let envelope = CollectionContent.parse(content(of: collection)) else { return false }
        return envelope.memberIDs.contains(item.id)
    }

    func isPending(_ item: TimelinePost, in collection: TimelinePost) -> Bool {
        pending.contains(Self.pendingKey(item, in: collection))
    }

    var isCreating: Bool { pending.contains(Self.createKey) }

    /// The viewer's collections, the one source for My Collections, Save post, `isInOwnCollection` and New Collection's
    /// intro: the ones created this session that `ownList` lacks, then `ownList`'s. Only the viewer's own (Nexus returns
    /// only those; the fake ignores `author_id`), through `deletedPosts.visible`, and not the ones they deleted.
    var ownCollections: [TimelinePost] {
        let listed = Set(ownList.posts.map(\.id))
        let all = created.filter { !listed.contains($0.id) } + ownList.posts
        return deletedPosts.visible(all.filter { $0.details.author == viewer && !deletedCollections.contains($0.id) })
    }

    /// Whether one of the viewer's collections holds `item` (deleted ones left out): the Save post pill's "saved" state.
    func isInOwnCollection(_ item: TimelinePost) -> Bool {
        ownCollections.contains { !deletedPosts.isDeleted($0) && contains(item, in: $0) }
    }

    /// The collections count to show for `item`: the viewer's change while it is younger than `countLifetime` (counted
    /// from their last write on that post), else Nexus's.
    func displayedCollectionsCount(for item: TimelinePost) -> Int {
        if let change = countChanges[item.id], now().timeIntervalSince(change.recordedAt) < Self.countLifetime { return change.value }
        return item.post.counts.collections ?? 0
    }

    /// A collection's posts for its page, in the order of the envelope shown for it, from `loaded` and the posts the
    /// viewer added this session. A post a Save post sheet is open on stays where it was, also after the sheet removed it
    /// from this collection, until the sheet closes.
    func items(of collection: TimelinePost, loaded: [TimelinePost]) -> [TimelinePost] {
        guard let envelope = CollectionContent.parse(content(of: collection)) else { return loaded }
        let wanted = envelope.memberIDs
        var known: [String: TimelinePost] = [:]
        for post in loaded where known[post.id] == nil { known[post.id] = post }
        for (id, post) in addedItems where known[id] == nil { known[id] = post }
        var shown = wanted.compactMap { known[$0] }
        let wantedSet = Set(wanted)
        // The order the page showed: the posts added to it this session that `loaded` lacks, first, then `loaded`.
        let loadedIDs = Set(loaded.map(\.id))
        let previous = (addedOrder[collection.id] ?? []).compactMap { loadedIDs.contains($0) ? nil : addedItems[$0] } + loaded
        for (index, post) in previous.enumerated() where retained[post.id] != nil && !wantedSet.contains(post.id) {
            let before = previous[..<index].last { earlier in shown.contains { $0.id == earlier.id } }
            let position = before.flatMap { anchor in shown.firstIndex { $0.id == anchor.id } }.map { $0 + 1 } ?? 0
            shown.insert(post, at: min(position, shown.count))
        }
        return shown
    }

    // MARK: Loading

    /// Loads `ownList` for a Save post sheet that opens (the web's picker loads the viewer's collections each time it
    /// opens): nothing to do once it is loaded, and a retry when the session's load failed or is still running, so the
    /// sheet waits on a load of its own (`retry()` cancels the running one, which then leaves the phase alone). False
    /// when it failed, for the sheet's "Failed to load collections.".
    func loadOwnList() async -> Bool {
        switch ownList.phase {
        case .failed, .loading: await ownList.retry()
        case .idle: await ownList.onAppear()
        case .loaded: break
        }
        if case .failed = ownList.phase { return false }
        return true
    }

    // MARK: Holding

    func retain(_ id: String) {
        retained[id, default: 0] += 1
    }

    func release(_ id: String) {
        guard let count = retained[id] else { return }
        retained[id] = count > 1 ? count - 1 : nil
    }

    // MARK: Writing

    /// Runs `write` once no other collection write of this session is running, then lets the next one in. Not reentrant:
    /// `write` must not take the lock again.
    func withWriteLock<T>(_ write: @MainActor () async -> T) async -> T {
        while isWriting {
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                writeWaiters.append(continuation)
            }
        }
        isWriting = true
        defer {
            isWriting = false
            if !writeWaiters.isEmpty { writeWaiters.removeFirst().resume() }
        }
        return await write()
    }

    /// Adds `item` to `collection`, or removes it when it is there. The row shows as running at once; the write reads the
    /// collection fresh from the homeserver (`CollectionWriteService.setMembership`) and, once accepted, every card, list
    /// and page shows its envelope (`edits`), the item's count moves by one (when this write changed it) and the caches
    /// that would show the old state are dropped. The same toggle while one runs is `.ignored`.
    func toggle(_ item: TimelinePost, in collection: TimelinePost) async -> CollectionWriteOutcome {
        let key = Self.pendingKey(item, in: collection)
        guard !pending.contains(key) else { return .ignored }
        let add = !contains(item, in: collection)
        pending.insert(key)
        defer { pending.remove(key) }
        let itemURI = Self.uri(of: item)
        return await withWriteLock { () async -> CollectionWriteOutcome in
            do throws(CollectionWriteError) {
                let write = try await writes.setMembership(of: itemURI, inCollection: collection.details.id, add: add)
                edits[collection.id] = write.content
                if add {
                    addedItems[item.id] = item
                    addedOrder[collection.id] = [item.id] + (addedOrder[collection.id] ?? []).filter { $0 != item.id }
                }
                if write.changed { changeCount(of: item, by: add ? 1 : -1) }
                await dropCaches(item: item, collection: collection)
                return add ? .added("Post added to collection.") : .removed("Post removed from collection.")
            } catch {
                return .failed(error.membershipMessage)
            }
        }
    }

    /// Creates a collection holding `items`, with an optional cover image (a file in the scratch directory, which this
    /// model does not delete). Once the homeserver has it, the collection is recorded locally (the viewer's timeline, the
    /// page it opens on, `ownCollections`, a cover from the uploaded file) and each member's count goes up by one. The
    /// outcome is "Collection created" for the form; the Save post sheet shows its own copy for a create with one post.
    func create(name: String, description: String, layout: CollectionRules.Layout, cover: URL?, with items: [TimelinePost]) async -> (outcome: CollectionWriteOutcome, post: TimelinePost?) {
        guard !pending.contains(Self.createKey) else { return (.ignored, nil) }
        pending.insert(Self.createKey)
        defer { pending.remove(Self.createKey) }
        let itemURIs = items.map(Self.uri(of:))
        return await withWriteLock { () async -> (outcome: CollectionWriteOutcome, post: TimelinePost?) in
            do throws(CollectionWriteError) {
                let result = try await writes.create(name: name, description: description, layout: layout, cover: cover, items: itemURIs)
                // The cached profile is what the author row shows, and recording drops it: read it first.
                let author = await viewerDetails()
                let local = await localPosts.record(result.post, writtenTags: [], author: author)
                if let uploaded = result.cover { localPosts.keepLocalFile(uploaded) }
                created.removeAll { $0.id == local.id }
                created.insert(local, at: 0)
                addedOrder[local.id] = items.map(\.id)
                for item in items {
                    addedItems[item.id] = item
                    changeCount(of: item, by: 1)
                }
                for item in items { await repository.cache.remove(key: NexusRepository.Key.post(item.id, viewer: viewer)) }
                return (.created("Collection created"), local)
            } catch {
                return (.failed(error.createMessage), nil)
            }
        }
    }

    /// Deletes one of the viewer's collections (web `useDeletePost`, `commitDelete`) under the write lock, so it waits for a
    /// membership write in flight (a late PUT would bring the collection back). `items` are the page's snapshots of its
    /// members. The delete itself is `DeletedPostsModel`'s, optimistic and rolled back with its banner when refused; once
    /// the homeserver accepted it the collection is left out of `ownCollections` for the session, its cached page and
    /// its edit are dropped, and each member the page has a snapshot of loses a collection (the rest are Nexus's to
    /// count). A refusal changes nothing here. The cover file stays on the homeserver, where the web deletes it.
    func delete(_ collection: TimelinePost, items: [TimelinePost]) async {
        await withWriteLock { () async in
            // The envelope as it stands after the writes that ran before this one.
            let shown = CollectionContent.parse(content(of: collection))
            guard await deletedPosts.delete(collection) else { return }
            edits[collection.id] = nil
            created.removeAll { $0.id == collection.id }
            deletedCollections.insert(collection.id)
            let members = Set(shown?.memberIDs ?? [])
            for item in items where members.contains(item.id) { changeCount(of: item, by: -1) }
            await repository.cache.remove(key: NexusRepository.Key.collectionItems(collection.id, viewer: viewer))
            for item in items where members.contains(item.id) { await repository.cache.remove(key: NexusRepository.Key.post(item.id, viewer: viewer)) }
        }
    }

    // MARK: Internals

    /// Holds `item`'s count at its displayed count ± 1 (never below 0) from now: web `updateCuratedPostCounts` and
    /// `recentCollectionCounts`. The held value wins for `countLifetime` after the item's last write, then Nexus's count
    /// shows; there is no baseline and no "Nexus moved" rule, so a later write counts whether Nexus already caught up
    /// with the earlier one or its hold ended.
    private func changeCount(of item: TimelinePost, by delta: Int) {
        countChanges[item.id] = CountChange(value: max(0, displayedCollectionsCount(for: item) + delta), recordedAt: now())
    }

    /// The posts and lists that would show the old membership: both posts, the collection's page, the viewer's
    /// collections and their posts.
    private func dropCaches(item: TimelinePost, collection: TimelinePost) async {
        typealias Key = NexusRepository.Key
        let keys = [
            Key.post(item.id, viewer: viewer),
            Key.post(collection.id, viewer: viewer),
            Key.collectionItems(collection.id, viewer: viewer),
            Key.timeline(FeedFilter(kind: .collections, author: viewer), viewer: viewer),
            Key.timeline(FeedFilter(author: viewer), viewer: viewer),
        ]
        for key in keys { await repository.cache.remove(key: key) }
    }

    private func viewerDetails() async -> NexusUserDetails? {
        switch await repository.cachedUser(viewer, viewer: viewer) {
        case .fresh(let user), .stale(let user): return user.details
        case .miss: return nil
        }
    }

    private static func uri(of post: TimelinePost) -> String {
        SocialWriteService.postURI(author: post.details.author, id: post.details.id)
    }

    private static func pendingKey(_ item: TimelinePost, in collection: TimelinePost) -> String {
        "\(collection.id)|\(uri(of: item))"
    }
}
