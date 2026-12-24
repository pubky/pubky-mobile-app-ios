import Foundation
import Observation

enum LoadPhase: Equatable, Sendable {
    case idle
    /// No cached data to show while the first request runs.
    case loading
    case loaded
    /// The first request failed and there is nothing cached to show.
    case failed(NexusError)
}

/// A post stream driven by a `FeedFilter`: local-first first page, pull-to-refresh, and paging
/// (by `indexed_at` cursor for recent, by offset for popularity). Used by the home feed and by
/// hashtag feeds.
@MainActor
@Observable
final class HomeTimelineModel {
    private(set) var filter: FeedFilter
    /// What the Filters drawer edits. `filter` is what the list shows: this, or a saved feed's filter after
    /// its tab is tapped. They are kept apart so that choosing a saved feed never rewrites the drawer's
    /// choice, and the drawer tab still returns to it (only the Home screen uses this).
    var drawerFilter: FeedFilter
    /// The saved feed whose tab is selected (web: the route `/feed/<id>`); nil is the drawer's tab. Kept apart from
    /// `filter` because two tabs can list the same one (layout and profile tags are not in a filter), and the web
    /// selects by id.
    private(set) var selectedFeedID: String?
    private(set) var posts: [TimelinePost] = []
    private(set) var phase: LoadPhase = .idle
    /// A background refresh (stale cache or pull) is in flight while posts are already visible.
    private(set) var isRefreshing = false
    private(set) var isLoadingMore = false
    private(set) var reachedEnd = false
    /// Set when a refresh fails while posts remain visible.
    private(set) var lastError: NexusError?
    /// Set when a page failed; the list stays pageable, and the next row that asks (or the retry row) tries again.
    private(set) var pagingError: NexusError?

    private let repository: NexusRepository
    private let viewer: String
    private var loadTask: Task<Void, Never>?
    /// Which list `posts` belongs to. It changes every time the list is replaced (a load lands, the filter
    /// changes), so a page requested against an earlier list can tell it has been overtaken: appended to the
    /// new list it would leave a gap (its cursor was the old tail) or repeat what is already there.
    private var generation = 0
    /// How many posts Nexus has returned for this list so far, repeats included: the `skip` of the next page of a
    /// popularity feed. Its ranking shifts between requests, so a page can repeat posts already shown; counting
    /// only the ones kept would ask for the overlap again.
    private var consumed = 0
    /// By time, what Nexus has above this is listed; nil until a page of repeats made it say so (`loadNextPage`).
    private var listedDownTo: NexusTimestamp?

    init(repository: NexusRepository, viewer: String, filter: FeedFilter = .default) {
        self.repository = repository
        self.viewer = viewer
        self.filter = filter
        self.drawerFilter = filter
    }

    func onAppear() async {
        guard case .idle = phase else { return }
        await load(force: false)
    }

    /// Shows `newFilter`. `feedID` names the saved feed it belongs to, nil for the drawer's own: it is set before the
    /// list is compared, so tapping a feed whose filter is already shown moves only the selection and reloads nothing.
    func apply(filter newFilter: FeedFilter, feedID: String? = nil) async {
        selectedFeedID = feedID
        guard newFilter != filter else { return }
        filter = newFilter
        replaceList(with: [])
        reachedEnd = false
        lastError = nil
        phase = .idle
        await load(force: false)
    }

    /// A saved feed was edited or deleted: when its tab is the selected one, the selection follows it, to the feed as
    /// written (under a new id when its config changed) or, for nil (deleted), to the drawer's tab.
    func followFeedEdit(oldID: String, to feed: CustomFeed?) async {
        guard selectedFeedID == oldID else { return }
        if let feed {
            await apply(filter: feed.filter, feedID: feed.id)
        } else {
            await apply(filter: drawerFilter)
        }
    }

    func refresh() async {
        await load(force: true)
    }

    func retry() async {
        await load(force: true)
    }

    func loadMoreIfNeeded(currentItem: TimelinePost) async {
        guard let last = posts.last, last.id == currentItem.id else { return }
        await loadMore()
    }

    /// Fetches the next page regardless of which row asked. Used when the caller hides some posts
    /// (muted authors) and the last *visible* row is not the last loaded one.
    ///
    /// The page is fetched by a task of the model's own. The caller is usually a row's `.task`, which SwiftUI
    /// cancels whenever it re-creates the row, and a `List` does that to a row on screen when its height changes
    /// (a link preview's cover or an image arriving). Tied to that task, the request would end as cancelled and,
    /// the row still being on screen, nothing would ask again: paging stalled until the row reappeared.
    func loadMore() async {
        await Task { await self.loadNextPage() }.value
    }

    // MARK: Loading

    private func load(force: Bool) async {
        loadTask?.cancel()
        let filter = filter
        let task = Task { [weak self] in
            guard let self else { return }
            await self.performLoad(filter: filter, force: force)
        }
        loadTask = task
        await task.value
    }

    private func performLoad(filter: FeedFilter, force: Bool) async {
        var showedCache = false
        if !force {
            switch await repository.cachedTimeline(filter, viewer: viewer) {
            case .fresh(let page):
                apply(page, filter: filter)
                return
            case .stale(let page):
                apply(page, filter: filter)
                showedCache = true
            case .miss:
                break
            }
        }

        if posts.isEmpty && !showedCache {
            phase = .loading
        } else {
            isRefreshing = true
        }
        defer { isRefreshing = false }

        do {
            let page = try await repository.fetchTimeline(filter, viewer: viewer, useBootstrap: !force)
            guard !Task.isCancelled, self.filter == filter else { return }
            apply(page, filter: filter)
            lastError = nil
        } catch {
            guard !Task.isCancelled, self.filter == filter else { return }
            if posts.isEmpty {
                phase = .failed(error)
            } else {
                lastError = error
            }
        }
    }

    private func apply(_ page: TimelinePage, filter: FeedFilter) {
        guard self.filter == filter else { return }
        replaceList(with: page.posts)
        reachedEnd = page.posts.count < NexusPolicy.postsPerPage
        phase = .loaded
    }

    /// Every replacement of `posts` starts a new generation. A page load still in flight belongs to the old
    /// one: it is dropped when it lands, and no longer holds up paging of the new list.
    private func replaceList(with newPosts: [TimelinePost]) {
        posts = newPosts
        consumed = newPosts.count
        listedDownTo = nil
        generation += 1
        isLoadingMore = false
        pagingError = nil
    }

    private func loadNextPage() async {
        guard !isLoadingMore, !reachedEnd, case .loaded = phase, !posts.isEmpty else { return }
        isLoadingMore = true
        pagingError = nil
        let requested = generation
        // Only the load that still owns the flag may clear it: after a refresh replaced the list, a newer
        // page load may be running and must not be marked finished by the stale one.
        defer { if requested == generation { isLoadingMore = false } }
        let filter = filter
        // The smallest time listed, not the last post's: an edit raises the time a post reports and leaves it in its
        // place. The smallest can be too high as well, never too low: posts repeat, none is skipped.
        var before = (posts.map(\.details.indexedAt) + [listedDownTo].compactMap { $0 }).min()
        do {
            while true {
                let older = try await repository.fetchMoreTimeline(filter, viewer: viewer, before: before, skip: consumed)
                // The cursor came from the list as it was when the page was asked for; if a refresh or a filter
                // change has replaced it since, this page does not continue the list on screen.
                guard requested == generation, self.filter == filter else { return }
                let known = Set(posts.map(\.id))
                let fresh = older.filter { !known.contains($0.id) }
                // A full page of repeats, as where every post of it was edited: on from where Nexus says it ends.
                if fresh.isEmpty, older.count >= NexusPolicy.postsPerPage, !filter.pagesByOffset, !filter.bookmarks, let asked = before {
                    let place = try await repository.lastPlaceInTimeline(filter, viewer: viewer, before: asked)
                    guard requested == generation, self.filter == filter else { return }
                    // From that place on, itself included, so that a post a deletion has just moved up to it is not
                    // skipped. When that is no lower (a page of posts in one millisecond), the page stands as it is.
                    if let place, place + 1 < asked {
                        listedDownTo = place + 1
                        before = place + 1
                        continue
                    }
                }
                posts.append(contentsOf: fresh)
                consumed += older.count
                // Only a short page from Nexus is the end. A full page that repeats what is shown (its ranking shifted)
                // is not, and a failed request is not: the next row that asks tries again.
                if older.count < NexusPolicy.postsPerPage { reachedEnd = true }
                lastError = nil
                pagingError = nil
                return
            }
        } catch {
            // A row scrolling away cancels its task and the request with it: nothing failed, and the row
            // asks again when it returns. Nor is a failure of a page nobody is waiting for worth showing.
            guard requested == generation, self.filter == filter, error != .cancelled, !Task.isCancelled else { return }
            pagingError = error
        }
    }
}

/// Backing model for the discovery (right) drawer.
@MainActor
@Observable
final class DiscoveryModel {
    private(set) var page: DiscoveryPage?
    private(set) var phase: LoadPhase = .idle

    private let repository: NexusRepository
    private let viewer: String

    init(repository: NexusRepository, viewer: String) {
        self.repository = repository
        self.viewer = viewer
    }

    func load() async {
        if case .loading = phase { return }
        switch await repository.cachedDiscovery(viewer: viewer) {
        case .fresh(let cached):
            page = cached
            phase = .loaded
            return
        case .stale(let cached):
            page = cached
            phase = .loaded
        case .miss:
            phase = .loading
        }
        do {
            page = try await repository.fetchDiscovery(viewer: viewer)
            phase = .loaded
        } catch {
            if page == nil { phase = .failed(error) }
        }
    }
}
