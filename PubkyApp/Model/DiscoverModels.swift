import Foundation
import Observation

// MARK: - Hot

/// Hot page (web `Hot` template): featured tags + tag cloud, active users, trending posts, all
/// scoped by one `HotFilter`.
@MainActor
@Observable
final class HotModel {
    enum Section: String, CaseIterable, Identifiable {
        case tags, users, posts
        var id: String { rawValue }
        var title: String {
            switch self {
            case .tags: return "Tags"
            case .users: return "Users"
            case .posts: return "Posts"
            }
        }
    }

    private(set) var filter: HotFilter = .default
    var section: Section = .tags
    private(set) var tags: [NexusHotTag] = []
    private(set) var tagsPhase: LoadPhase = .idle
    private(set) var users: [NexusUser] = []
    private(set) var usersPhase: LoadPhase = .idle
    private(set) var posts: HomeTimelineModel
    /// Details for the tagger avatars on the featured cards.
    private(set) var taggers: [String: NexusUserDetails] = [:]

    private let repository: NexusRepository
    private let viewer: String

    init(repository: NexusRepository, viewer: String) {
        self.repository = repository
        self.viewer = viewer
        self.posts = HomeTimelineModel(repository: repository, viewer: viewer, filter: HotFilter.default.postsFilter)
    }

    var featured: [NexusHotTag] { Array(tags.prefix(NexusPolicy.hotFeaturedTagsCount)) }
    var overview: [NexusHotTag] { Array(tags.dropFirst(NexusPolicy.hotFeaturedTagsCount)) }

    func onAppear() async {
        guard case .idle = tagsPhase else { return }
        await load(force: false)
    }

    func refresh() async { await load(force: true) }

    func apply(filter newFilter: HotFilter) async {
        guard newFilter != filter else { return }
        filter = newFilter
        tags = []
        users = []
        tagsPhase = .idle
        usersPhase = .idle
        await posts.apply(filter: newFilter.postsFilter)
        await load(force: false)
    }

    private func load(force: Bool) async {
        async let tagsLoad: Void = loadTags(force: force)
        async let usersLoad: Void = loadUsers(force: force)
        async let postsLoad: Void = force ? posts.refresh() : posts.onAppear()
        _ = await (tagsLoad, usersLoad, postsLoad)
    }

    /// `loadTags` and `loadUsers` answer for the filter they started with: the user may have picked another while
    /// a request was out ("All time" landing after "Today"), and its answer must not replace the newer one.
    private func loadTags(force: Bool) async {
        let filter = filter
        if !force {
            let cached = await repository.cachedHotTags(filter, viewer: viewer)
            guard filter == self.filter else { return }
            switch cached {
            case .fresh(let cached):
                tags = cached
                tagsPhase = .loaded
                await loadTaggers()
                return
            case .stale(let cached):
                tags = cached
                tagsPhase = .loaded
            case .miss:
                tagsPhase = .loading
            }
        }
        do {
            let fetched = try await repository.fetchHotTags(filter, viewer: viewer)
            guard filter == self.filter else { return }
            tags = fetched
            tagsPhase = .loaded
            await loadTaggers()
        } catch {
            guard filter == self.filter else { return }
            if tags.isEmpty { tagsPhase = .failed(error) }
        }
    }

    private func loadTaggers() async {
        let ids = featured.flatMap(\.taggersID).filter { taggers[$0] == nil }
        guard !ids.isEmpty, let found = try? await repository.fetchUserDetails(ids, viewer: viewer) else { return }
        taggers.merge(found) { _, new in new }
    }

    private func loadUsers(force: Bool) async {
        let filter = filter
        if !force {
            let cached = await repository.cachedHotUsers(filter, viewer: viewer)
            guard filter == self.filter else { return }
            switch cached {
            case .fresh(let cached):
                users = cached
                usersPhase = .loaded
                return
            case .stale(let cached):
                users = cached
                usersPhase = .loaded
            case .miss:
                usersPhase = .loading
            }
        }
        do {
            let fetched = try await repository.fetchHotUsers(filter, viewer: viewer)
            guard filter == self.filter else { return }
            users = fetched
            usersPhase = .loaded
        } catch {
            guard filter == self.filter else { return }
            if users.isEmpty { usersPhase = .failed(error) }
        }
    }
}

// MARK: - Search

/// Search screen (web `Search` template): a full-text query shows tag prefix matches, people and
/// posts; selected tags (chips in the search bar) show people tagged with them, matching
/// collections and the tagged post stream. Recent searches live on this device.
@MainActor
@Observable
final class SearchModel {
    struct Results: Equatable, Sendable {
        var query: String
        var tags: [String] = []
        var people: [NexusUserDetails] = []
        var posts: [TimelinePost] = []
    }

    var query = ""
    private(set) var results: Results?
    private(set) var isSearching = false
    private(set) var error: NexusError?
    private(set) var recent: [String]
    private(set) var hotTags: [NexusHotTag] = []

    /// Tag mode: the chips in the search bar.
    private(set) var selectedTags: [String] = []
    private(set) var tagPeople: [NexusUserDetails] = []
    private(set) var tagCollections: [TimelinePost] = []
    private(set) var tagPeoplePhase: LoadPhase = .idle
    /// Posts tagged with every selected tag, paged like any feed.
    private(set) var tagPosts: HomeTimelineModel?
    /// Prefix matches while typing in tag mode, offered as chips to add.
    private(set) var tagSuggestions: [String] = []

    /// How long typing pauses before a search starts.
    static let debounce: Duration = .milliseconds(300)

    private let repository: NexusRepository
    private let viewer: String
    private let defaults: UserDefaults?
    private let debounce: Duration
    private let sleep: DebounceSleep
    @ObservationIgnored private var searchTask: Task<Void, Never>?
    /// Bumped by every `search`, so only the newest one may publish its results and clear `isSearching`.
    @ObservationIgnored private var searchGeneration = 0
    /// The text a search was started for, until typing supersedes it. `queryChanged` ignores a change to exactly
    /// this text: it is the one `submit` or `recall` just searched for, not another keystroke.
    @ObservationIgnored private var searchedText: String?

    private var recentKey: String { AccountDefaults.recentSearchesKey(viewer) }

    init(repository: NexusRepository, viewer: String, defaults: UserDefaults? = .standard, debounce: Duration = SearchModel.debounce, sleep: @escaping DebounceSleep = systemSleep) {
        self.repository = repository
        self.viewer = viewer
        self.defaults = defaults
        self.debounce = debounce
        self.sleep = sleep
        self.recent = defaults?.stringArray(forKey: AccountDefaults.recentSearchesKey(viewer)) ?? []
    }

    var isTagMode: Bool { !selectedTags.isEmpty }

    func onAppear() async {
        guard hotTags.isEmpty else { return }
        if case .fresh(let page) = await repository.cachedDiscovery(viewer: viewer) {
            hotTags = page.hotTags
            return
        }
        hotTags = (try? await repository.fetchDiscovery(viewer: viewer).hotTags) ?? []
    }

    /// Debounced search as the user types; empty text clears the results. Setting `query` from code (`recall`)
    /// reaches here too, once the field reports the change: a search for exactly that text has already started
    /// then, and neither cancelling it nor scheduling the same one again helps.
    func queryChanged() {
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if !text.isEmpty, text == searchedText { return }
        searchTask?.cancel()
        searchedText = nil
        guard !text.isEmpty else { results = nil; tagSuggestions = []; isSearching = false; error = nil; return }
        searchTask = Task { [debounce, sleep] in
            try? await sleep(debounce)
            guard !Task.isCancelled else { return }
            if isTagMode { await suggestTags(text) } else { await search(text) }
        }
    }

    /// Returns once the search that typing scheduled has finished. For tests, which must not guess how long the
    /// debounce and the requests take.
    func awaitIdle() async {
        await searchTask?.value
    }

    /// Return: in tag mode a `#word` (or any word) becomes a chip; otherwise a full-text search.
    func submit() async {
        searchTask?.cancel()
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        if isTagMode || text.hasPrefix("#") {
            await addTag(text)
            return
        }
        remember(text)
        await search(text)
    }

    func search(_ text: String) async {
        searchGeneration += 1
        let generation = searchGeneration
        searchedText = text
        isSearching = true
        error = nil
        // A search that was replaced must not clear the flag of the one that replaced it.
        defer { if generation == searchGeneration { isSearching = false } }
        let prefix = text.hasPrefix("#") ? String(text.dropFirst()) : text
        async let tags = repository.searchTags(prefix: ComposeRules.canonicalLabel(prefix))
        async let people = repository.searchUsers(prefix: prefix, viewer: viewer)
        async let posts = repository.searchPosts(query: text, viewer: viewer)
        var next = Results(query: text)
        var failures = 0
        // A lookup cancelled because this search was replaced is not a failure: the replacement answers.
        do { next.tags = try await tags } catch { failures += Self.isCancellation(error) ? 0 : 1 }
        do { next.people = try await people } catch { failures += Self.isCancellation(error) ? 0 : 1 }
        do { next.posts = try await posts } catch { failures += Self.isCancellation(error) ? 0 : 1 }
        guard generation == searchGeneration, !Task.isCancelled, query.trimmingCharacters(in: .whitespacesAndNewlines) == text else { return }
        results = next
        if failures == 3 { self.error = .network }
    }

    private static func isCancellation(_ error: any Error) -> Bool {
        error is CancellationError || (error as? NexusError) == .cancelled
    }

    // MARK: Tag mode

    private func suggestTags(_ text: String) async {
        let prefix = ComposeRules.canonicalLabel(text.hasPrefix("#") ? String(text.dropFirst()) : text)
        let found = (try? await repository.searchTags(prefix: prefix)) ?? []
        guard !Task.isCancelled, query.trimmingCharacters(in: .whitespacesAndNewlines) == text else { return }
        tagSuggestions = found.filter { !selectedTags.contains($0) }
    }

    /// Adds a chip (normalised with v1 label fold, no `#`), clears the field and reloads.
    func addTag(_ raw: String) async {
        let label = ComposeRules.canonicalLabel(raw.replacingOccurrences(of: "#", with: ""))
        guard !label.isEmpty else { return }
        query = ""
        results = nil
        searchedText = nil
        tagSuggestions = []
        guard !selectedTags.contains(label) else { return }
        selectedTags.append(label)
        remember("#" + label)
        await loadTagResults()
    }

    func removeTag(_ label: String) async {
        selectedTags.removeAll { $0 == label }
        if selectedTags.isEmpty { clearTags() } else { await loadTagResults() }
    }

    func clearTags() {
        selectedTags = []
        tagPeople = []
        tagCollections = []
        tagPeoplePhase = .idle
        tagPosts = nil
        tagSuggestions = []
    }

    private func loadTagResults() async {
        let tags = selectedTags
        var postsFilter = FeedFilter(reach: .all)
        postsFilter.tags = tags
        let posts = HomeTimelineModel(repository: repository, viewer: viewer, filter: postsFilter)
        tagPosts = posts
        tagPeoplePhase = .loading
        var collectionsFilter = postsFilter
        collectionsFilter.kind = .collections
        async let peopleLoad = repository.searchUsers(byTags: tags, viewer: viewer)
        async let collectionsLoad = repository.fetchTimeline(collectionsFilter, viewer: viewer, useBootstrap: false)
        async let postsLoad: Void = posts.onAppear()
        let people = try? await peopleLoad
        let collections = try? await collectionsLoad
        _ = await postsLoad
        guard selectedTags == tags else { return }
        tagPeople = people ?? []
        tagCollections = collections?.posts ?? []
        tagPeoplePhase = .loaded
    }

    // MARK: Recent

    func remember(_ text: String) {
        var next = recent.filter { $0.caseInsensitiveCompare(text) != .orderedSame }
        next.insert(text, at: 0)
        recent = Array(next.prefix(NexusPolicy.recentSearchesCount))
        defaults?.set(recent, forKey: recentKey)
    }

    /// A recent entry: `#tag` becomes a chip, anything else a full-text search.
    func recall(_ term: String) async {
        if term.hasPrefix("#") {
            await addTag(term)
        } else {
            query = term
            await submit()
        }
    }

    func clearRecent() {
        recent = []
        defaults?.removeObject(forKey: recentKey)
    }
}

// MARK: - Notifications

/// The signed-in user's notifications (`v0/user/{id}/notifications`), with a locally stored
/// "last seen" mark for the unread badge.
@MainActor
@Observable
final class NotificationsModel {
    private(set) var items: [NexusNotification] = []
    private(set) var phase: LoadPhase = .idle
    private(set) var isLoadingMore = false
    private(set) var reachedEnd = false
    /// Set when a page failed; paging stays possible, and the next row that asks (or the retry row) tries again.
    private(set) var pagingError: NexusError?
    private(set) var actors: [String: NexusUserDetails] = [:]
    private(set) var lastSeen: NexusTimestamp
    /// The "last seen" mark when the list was opened this session, so rows that were new when the
    /// user arrived keep their dot while they read (the badge clears immediately).
    private(set) var highlightSince: NexusTimestamp?
    /// `nil` shows every type (web "Show All").
    var typeFilter: String?

    private let repository: NexusRepository
    let pubky: String
    private let defaults: UserDefaults?
    /// The homeserver's `last_read`, the read mark the web shares across devices; `nil` keeps it on this device.
    private let sync: PreferencesSyncService?
    private var seenKey: String { AccountDefaults.notificationsLastSeenKey(pubky) }
    /// The write `markSeen` started, for tests to wait on.
    @ObservationIgnored private(set) var lastReadWrite: Task<Void, Never>?
    /// Actors already asked for, so a page that repeats one (or an actor Nexus does not know) costs no request.
    @ObservationIgnored private var requestedActors: Set<String> = []

    init(repository: NexusRepository, pubky: String, defaults: UserDefaults? = .standard, sync: PreferencesSyncService? = nil) {
        self.repository = repository
        self.pubky = pubky
        self.defaults = defaults
        self.sync = sync
        self.lastSeen = NexusTimestamp(defaults?.object(forKey: AccountDefaults.notificationsLastSeenKey(pubky)) as? Int64 ?? 0)
    }

    var visible: [NexusNotification] {
        guard let typeFilter else { return items }
        return items.filter { $0.body.type == typeFilter }
    }

    var unreadCount: Int { items.filter { $0.timestamp > lastSeen }.count }

    func onAppear() async {
        guard case .idle = phase else { return }
        async let read: Void = syncLastRead()
        await load(force: false)
        await read
    }

    func refresh() async {
        async let read: Void = syncLastRead()
        await load(force: true)
        await read
    }

    /// Adopts the homeserver's `last_read` when it is later than ours, so what was read on the web or another device
    /// stops counting as new here (the web reads it when it starts).
    func syncLastRead() async {
        guard let sync, let remote = try? await sync.fetchLastRead(), remote > lastSeen else { return }
        setLastSeen(remote)
    }

    /// Marks everything loaded as seen (called when the list is shown), here and on the homeserver.
    func markSeen() {
        if highlightSince == nil { highlightSince = lastSeen }
        guard let newest = items.map(\.timestamp).max(), newest > lastSeen else { return }
        setLastSeen(newest)
        guard let sync else { return }
        let previous = lastReadWrite
        lastReadWrite = Task {
            // After the mark before it: reads run concurrently, and an older PUT landing last would stay on the homeserver.
            await previous?.value
            // Never moves the shared mark back: another device may have read further. When it cannot be read, or the
            // write fails, this device keeps its mark and the next one carries it (web `markAllAsRead` logs and goes on).
            let remote: NexusTimestamp?
            do { remote = try await sync.fetchLastRead() } catch { return }
            if let remote, remote >= newest { return }
            try? await sync.pushLastRead(newest)
        }
    }

    private func setLastSeen(_ timestamp: NexusTimestamp) {
        lastSeen = timestamp
        defaults?.set(Int64(timestamp), forKey: seenKey)
    }

    private func load(force: Bool) async {
        if !force {
            switch await repository.cachedNotifications(pubky) {
            case .fresh(let cached):
                items = cached
                phase = .loaded
                reachedEnd = cached.count < NexusPolicy.notificationsPerPage
                await loadActors()
                return
            case .stale(let cached):
                items = cached
                phase = .loaded
            case .miss:
                phase = .loading
            }
        }
        do {
            items = try await repository.fetchNotifications(pubky)
            pagingError = nil
            reachedEnd = items.count < NexusPolicy.notificationsPerPage
            phase = .loaded
            await loadActors()
        } catch {
            if items.isEmpty { phase = .failed(error) } else { phase = .loaded }
        }
    }

    /// The last row the type filter shows. Paging is asked for from it: `items.last` may be hidden.
    private var lastVisible: NexusNotification? {
        guard let typeFilter else { return items.last }
        return items.last { $0.body.type == typeFilter }
    }

    /// Called by every row as it appears (rows are lazy, so only on-screen ones): only the last visible
    /// row fetches the next page.
    func loadMoreIfNeeded(currentItem: NexusNotification) async {
        guard currentItem.id == lastVisible?.id else { return }
        await loadMore()
    }

    /// Run when a page lands or the filter changes: loads the actors of the rows the filter shows, and when
    /// it shows none of what is loaded yet there is no row to ask for the next page, so pages on by itself
    /// (what `PostListView` does when every loaded post is muted).
    func fillVisibleRows() async {
        await loadActors()
        guard typeFilter != nil, visible.isEmpty, !items.isEmpty else { return }
        await loadMore()
    }

    /// The next page, whichever row asked. Under a type filter a page can add nothing that is shown, and
    /// then no row on screen would ask again, so it keeps going until a row the filter shows lands, the
    /// stream ends or the caller is cancelled (its row scrolled away). It also stops when a page fails or brings
    /// nothing it does not have (the cursor would not move, so asking again would get the same page). Pages are
    /// fetched by a task of the model's own: a lazy row's task is cancelled when the row leaves the screen, and
    /// that must neither drop the page nor be mistaken for the end.
    func loadMore() async {
        let shown = visible.count
        repeat {
            guard !isLoadingMore, !reachedEnd, case .loaded = phase, let oldest = items.last?.timestamp else { return }
            isLoadingMore = true
            pagingError = nil
            let grew = await Task { await self.fetchPage(from: oldest) }.value
            guard grew else { return }
        } while typeFilter != nil && visible.count == shown && !reachedEnd && !Task.isCancelled
    }

    /// Whether the list grew. Asks from the oldest one's own time: others of that millisecond may not have fitted on the
    /// page before. What is listed already comes again and is dropped.
    private func fetchPage(from oldest: NexusTimestamp) async -> Bool {
        defer { isLoadingMore = false }
        do {
            let more = try await repository.fetchNotifications(pubky, start: oldest)
            let known = Set(items.map(\.id))
            let fresh = more.filter { !known.contains($0.id) }
            items.append(contentsOf: fresh)
            // Only a short page is the end: a full one that repeats what is listed is not (it just adds nothing).
            if more.count < NexusPolicy.notificationsPerPage { reachedEnd = true }
            await loadActors()
            return !fresh.isEmpty
        } catch {
            // A dropped request is not the end of the stream, and a cancelled one is not worth showing.
            if error != .cancelled { pagingError = error }
            return false
        }
    }

    /// Actors of the rows shown that were not asked for yet: one request per page at most, none while a
    /// filter hides the rows a page brought.
    private func loadActors() async {
        let ids = Array(Set(visible.compactMap(\.actor).filter { !requestedActors.contains($0) }))
        guard !ids.isEmpty else { return }
        requestedActors.formUnion(ids)
        guard let found = try? await repository.fetchUserDetails(ids, viewer: pubky) else {
            requestedActors.subtract(ids)
            return
        }
        actors.merge(found) { _, new in new }
    }
}

// MARK: - Custom feeds

/// The signed-in user's saved feeds for the home tabs, and the writes that change them (create, edit, delete).
@MainActor
@Observable
final class CustomFeedsModel {
    private(set) var feeds: [CustomFeed] = []
    private(set) var phase: LoadPhase = .idle

    private let repository: CustomFeedsRepository
    private let pubky: String
    private let writes: FeedWriteService?
    /// Counts the writes that changed `feeds`. A listing that began before the latest one may predate it, so `fetch`
    /// drops its result instead of undoing the write.
    @ObservationIgnored private var writeGeneration = 0

    init(repository: CustomFeedsRepository, pubky: String, writes: FeedWriteService? = nil) {
        self.repository = repository
        self.pubky = pubky
        self.writes = writes
    }

    func onAppear() async {
        guard case .idle = phase else { return }
        switch await repository.cached(pubky) {
        case .fresh(let cached):
            feeds = cached
            phase = .loaded
            return
        case .stale(let cached):
            feeds = cached
            phase = .loaded
        case .miss:
            phase = .loading
        }
        await fetch()
    }

    func refresh() async { await fetch() }

    // MARK: Writing

    /// Writes a new feed and, once the homeserver has it, adds its tab. Not optimistic: the form that asks is modal
    /// and shows progress, as the web's dialog covers the tab strip until it closes. A refused write changes nothing.
    func create(_ draft: CustomFeedDraft) async -> Result<CustomFeed, FeedWriteError> {
        guard let writes else { return .failure(.write(.notSignedIn)) }
        do throws(FeedWriteError) {
            let feed = try await writes.create(draft)
            await record(feed, replacing: nil)
            return .success(feed)
        } catch {
            return .failure(error)
        }
    }

    /// Writes `feed` again as `draft`. The tab keeps its place when the file does (a new name or icon); a changed
    /// config is a new file, so the old tab goes and the new one is added.
    func update(_ feed: CustomFeed, to draft: CustomFeedDraft) async -> Result<CustomFeed, FeedWriteError> {
        guard let writes else { return .failure(.write(.notSignedIn)) }
        do throws(FeedWriteError) {
            let updated = try await writes.update(feed, to: draft)
            await record(updated, replacing: feed.id)
            return .success(updated)
        } catch {
            return .failure(error)
        }
    }

    /// Deletes the feed's file and, once the homeserver has done it, its tab.
    func delete(_ feed: CustomFeed) async -> Result<Void, FeedWriteError> {
        guard let writes else { return .failure(.write(.notSignedIn)) }
        do throws(FeedWriteError) {
            try await writes.delete(feed)
            feeds.removeAll { $0.id == feed.id }
            writeGeneration += 1
            await repository.cache.write(feeds, key: CustomFeedsRepository.Key.feeds(pubky))
            return .success(())
        } catch {
            return .failure(error)
        }
    }

    /// Upserts by the written id (web `LocalFeedService.createOrUpdate`, "a plain upsert"): the same config created twice
    /// is one file, and an edit can land on another feed's id. An edit that moved the file first drops the tab of the old
    /// one. The row is the feed as written. The list goes to the cache too, as the web keeps its feeds table.
    private func record(_ feed: CustomFeed, replacing oldID: String?) async {
        if let oldID, oldID != feed.id { feeds.removeAll { $0.id == oldID } }
        if let index = feeds.firstIndex(where: { $0.id == feed.id }) {
            feeds[index] = feed
        } else {
            feeds.append(feed)
        }
        writeGeneration += 1
        await repository.cache.write(feeds, key: CustomFeedsRepository.Key.feeds(pubky))
    }

    // MARK: Reading

    private func fetch() async {
        let generation = writeGeneration
        do {
            let listed = try await repository.fetch(pubky)
            guard generation == writeGeneration else {
                // A write landed while the listing ran, and the listing may predate it: keep the list as the write left
                // it. The repository cached that listing, the 404 of a missing directory included, so the list goes back.
                phase = .loaded
                await repository.cache.write(feeds, key: CustomFeedsRepository.Key.feeds(pubky))
                return
            }
            feeds = listed
            phase = .loaded
        } catch {
            // The home screen's task is cancelled whenever it leaves the screen, and on sign-out. That is not a
            // failed load: go back to idle so the next appearance starts again (with what the cache has).
            if Task.isCancelled {
                phase = .idle
                return
            }
            if feeds.isEmpty { phase = .failed(.network) } else { phase = .loaded }
        }
    }
}
