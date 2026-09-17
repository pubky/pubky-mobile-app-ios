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

    private func loadTags(force: Bool) async {
        if !force {
            switch await repository.cachedHotTags(filter, viewer: viewer) {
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
            tags = try await repository.fetchHotTags(filter, viewer: viewer)
            tagsPhase = .loaded
            await loadTaggers()
        } catch {
            if tags.isEmpty { tagsPhase = .failed(error) }
        }
    }

    private func loadTaggers() async {
        let ids = featured.flatMap(\.taggersID).filter { taggers[$0] == nil }
        guard !ids.isEmpty, let found = try? await repository.fetchUserDetails(ids, viewer: viewer) else { return }
        taggers.merge(found) { _, new in new }
    }

    private func loadUsers(force: Bool) async {
        if !force {
            switch await repository.cachedHotUsers(filter, viewer: viewer) {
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
            users = try await repository.fetchHotUsers(filter, viewer: viewer)
            usersPhase = .loaded
        } catch {
            if users.isEmpty { usersPhase = .failed(error) }
        }
    }
}

// MARK: - Search

/// Search screen: recent searches (this device), hot tags as suggestions, and results grouped as
/// tags, people and posts once there is a query.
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

    private let repository: NexusRepository
    private let viewer: String
    private let defaults: UserDefaults?
    private var searchTask: Task<Void, Never>?

    private var recentKey: String { "recentSearches.\(viewer)" }

    init(repository: NexusRepository, viewer: String, defaults: UserDefaults? = .standard) {
        self.repository = repository
        self.viewer = viewer
        self.defaults = defaults
        self.recent = defaults?.stringArray(forKey: "recentSearches.\(viewer)") ?? []
    }

    func onAppear() async {
        guard hotTags.isEmpty else { return }
        if case .fresh(let page) = await repository.cachedDiscovery(viewer: viewer) {
            hotTags = page.hotTags
            return
        }
        hotTags = (try? await repository.fetchDiscovery(viewer: viewer).hotTags) ?? []
    }

    /// Debounced search as the user types; empty text clears the results.
    func queryChanged() {
        searchTask?.cancel()
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { results = nil; isSearching = false; error = nil; return }
        searchTask = Task {
            try? await Task.sleep(for: .milliseconds(300))
            guard !Task.isCancelled else { return }
            await search(text)
        }
    }

    func submit() async {
        searchTask?.cancel()
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        remember(text)
        await search(text)
    }

    func search(_ text: String) async {
        isSearching = true
        error = nil
        defer { isSearching = false }
        let prefix = text.hasPrefix("#") ? String(text.dropFirst()) : text
        async let tags = repository.searchTags(prefix: prefix.lowercased())
        async let people = repository.searchUsers(prefix: prefix, viewer: viewer)
        async let posts = repository.searchPosts(query: text, viewer: viewer)
        var next = Results(query: text)
        var failures = 0
        do { next.tags = try await tags } catch { failures += 1 }
        do { next.people = try await people } catch { failures += 1 }
        do { next.posts = try await posts } catch { failures += 1 }
        guard query.trimmingCharacters(in: .whitespacesAndNewlines) == text else { return }
        results = next
        if failures == 3 { self.error = .network }
    }

    func remember(_ text: String) {
        var next = recent.filter { $0.caseInsensitiveCompare(text) != .orderedSame }
        next.insert(text, at: 0)
        recent = Array(next.prefix(NexusPolicy.recentSearchesCount))
        defaults?.set(recent, forKey: recentKey)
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
    private var seenKey: String { "notifications.lastSeen.\(pubky)" }

    init(repository: NexusRepository, pubky: String, defaults: UserDefaults? = .standard) {
        self.repository = repository
        self.pubky = pubky
        self.defaults = defaults
        self.lastSeen = NexusTimestamp(defaults?.object(forKey: "notifications.lastSeen.\(pubky)") as? Int64 ?? 0)
    }

    var visible: [NexusNotification] {
        guard let typeFilter else { return items }
        return items.filter { $0.body.type == typeFilter }
    }

    var unreadCount: Int { items.filter { $0.timestamp > lastSeen }.count }

    func onAppear() async {
        guard case .idle = phase else { return }
        await load(force: false)
    }

    func refresh() async { await load(force: true) }

    /// Marks everything loaded as seen (called when the list is shown).
    func markSeen() {
        if highlightSince == nil { highlightSince = lastSeen }
        guard let newest = items.map(\.timestamp).max(), newest > lastSeen else { return }
        lastSeen = newest
        defaults?.set(Int64(newest), forKey: seenKey)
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
            reachedEnd = items.count < NexusPolicy.notificationsPerPage
            phase = .loaded
            await loadActors()
        } catch {
            if items.isEmpty { phase = .failed(error) } else { phase = .loaded }
        }
    }

    func loadMoreIfNeeded(currentItem: NexusNotification) async {
        guard !isLoadingMore, !reachedEnd, case .loaded = phase, currentItem.id == items.last?.id, let oldest = items.last?.timestamp else { return }
        isLoadingMore = true
        defer { isLoadingMore = false }
        do {
            let more = try await repository.fetchNotifications(pubky, before: oldest)
            let known = Set(items.map(\.id))
            items.append(contentsOf: more.filter { !known.contains($0.id) })
            if more.count < NexusPolicy.notificationsPerPage { reachedEnd = true }
            await loadActors()
        } catch {
            reachedEnd = true
        }
    }

    private func loadActors() async {
        let ids = items.compactMap(\.actor).filter { actors[$0] == nil }
        guard !ids.isEmpty, let found = try? await repository.fetchUserDetails(ids, viewer: pubky) else { return }
        actors.merge(found) { _, new in new }
    }
}

// MARK: - Custom feeds

/// The signed-in user's saved feeds for the home tabs.
@MainActor
@Observable
final class CustomFeedsModel {
    private(set) var feeds: [CustomFeed] = []
    private(set) var phase: LoadPhase = .idle

    private let repository: CustomFeedsRepository
    private let pubky: String

    init(repository: CustomFeedsRepository, pubky: String) {
        self.repository = repository
        self.pubky = pubky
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

    private func fetch() async {
        do {
            feeds = try await repository.fetch(pubky)
            phase = .loaded
        } catch {
            if feeds.isEmpty { phase = .failed(.network) } else { phase = .loaded }
        }
    }
}
