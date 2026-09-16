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

/// Home feed: local-first first page, pull-to-refresh, and cursor paging by `indexed_at`.
@MainActor
@Observable
final class HomeTimelineModel {
    private(set) var reach: HomeReach = .following
    private(set) var posts: [TimelinePost] = []
    private(set) var phase: LoadPhase = .idle
    /// A background refresh (stale cache or pull) is in flight while posts are already visible.
    private(set) var isRefreshing = false
    private(set) var isLoadingMore = false
    private(set) var reachedEnd = false
    /// Set when a refresh or page load fails while posts remain visible.
    private(set) var lastError: NexusError?

    private let repository: NexusRepository
    private let viewer: String
    private var loadTask: Task<Void, Never>?

    init(repository: NexusRepository, viewer: String) {
        self.repository = repository
        self.viewer = viewer
    }

    func onAppear() async {
        guard case .idle = phase else { return }
        await load(force: false)
    }

    func select(reach: HomeReach) async {
        guard reach != self.reach else { return }
        self.reach = reach
        posts = []
        reachedEnd = false
        lastError = nil
        phase = .idle
        await load(force: false)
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

    // MARK: Loading

    private func load(force: Bool) async {
        loadTask?.cancel()
        let reach = reach
        let task = Task { [weak self] in
            guard let self else { return }
            await self.performLoad(reach: reach, force: force)
        }
        loadTask = task
        await task.value
    }

    private func performLoad(reach: HomeReach, force: Bool) async {
        var showedCache = false
        if !force {
            switch await repository.cachedTimeline(reach: reach, viewer: viewer) {
            case .fresh(let page):
                apply(page, reach: reach)
                return
            case .stale(let page):
                apply(page, reach: reach)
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
            let page = try await repository.fetchTimeline(reach: reach, viewer: viewer, useBootstrap: !force)
            guard !Task.isCancelled, self.reach == reach else { return }
            apply(page, reach: reach)
            lastError = nil
        } catch {
            guard !Task.isCancelled, self.reach == reach else { return }
            if posts.isEmpty {
                phase = .failed(error)
            } else {
                lastError = error
            }
        }
    }

    private func apply(_ page: TimelinePage, reach: HomeReach) {
        guard self.reach == reach else { return }
        posts = page.posts
        reachedEnd = page.posts.count < NexusPolicy.postsPerPage
        phase = .loaded
    }

    private func loadMore() async {
        guard !isLoadingMore, !reachedEnd, case .loaded = phase, let oldest = posts.last?.details.indexedAt else { return }
        isLoadingMore = true
        defer { isLoadingMore = false }
        let reach = reach
        do {
            let older = try await repository.fetchOlderTimeline(reach: reach, viewer: viewer, before: oldest)
            guard self.reach == reach else { return }
            let known = Set(posts.map(\.id))
            let fresh = older.filter { !known.contains($0.id) }
            posts.append(contentsOf: fresh)
            if fresh.isEmpty || older.count < NexusPolicy.postsPerPage { reachedEnd = true }
            lastError = nil
        } catch {
            guard self.reach == reach else { return }
            lastError = error
        }
    }
}
