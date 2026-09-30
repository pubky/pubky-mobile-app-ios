import Foundation
import Observation

/// Post detail: the post (seeded from the timeline card when available) plus its replies, or for
/// a `kind: collection` post its member posts (web `/collections/[user]/[post]`).
@MainActor
@Observable
final class PostDetailModel {
    let author: String
    let postID: String

    private(set) var post: TimelinePost?
    private(set) var postPhase: LoadPhase = .idle
    private(set) var replies: [TimelinePost] = []
    private(set) var repliesPhase: LoadPhase = .idle
    private(set) var items: [TimelinePost] = []
    private(set) var itemsPhase: LoadPhase = .idle
    private(set) var isRefreshing = false

    private let repository: NexusRepository
    private let viewer: String?
    /// The post is a local copy of something the viewer just published, which Nexus may not know yet: its
    /// missing replies stream is "no replies yet", not an error. Cleared once Nexus returns the post.
    @ObservationIgnored private var postIsLocalOnly = false

    var compositeID: String { "\(author):\(postID)" }

    /// Parsed envelope when the post is a collection.
    var collection: CollectionContent? {
        guard let post, post.details.kind == "collection" else { return nil }
        return CollectionContent.parse(post.details.content)
    }

    /// `seedIsLocal`: the seed is the local copy of the viewer's own new post (see `LocalPostsModel`), so a
    /// fetch that fails because Nexus has not indexed it yet keeps the seed and shows no replies.
    init(repository: NexusRepository, author: String, postID: String, viewer: String?, seed: TimelinePost? = nil, seedIsLocal: Bool = false) {
        self.repository = repository
        self.author = author
        self.postID = postID
        self.viewer = viewer
        if let seed, seed.id == "\(author):\(postID)" {
            post = seed
            postPhase = .loaded
            postIsLocalOnly = seedIsLocal
        }
    }

    func onAppear() async {
        guard case .idle = repliesPhase, case .idle = itemsPhase else { return }
        await loadPost(force: false)
        if let collection {
            await loadItems(collection, force: false)
        } else {
            await loadReplies(force: false)
        }
    }

    func refresh() async {
        isRefreshing = true
        defer { isRefreshing = false }
        await loadPost(force: true)
        if let collection {
            await loadItems(collection, force: true)
        } else {
            await loadReplies(force: true)
        }
    }

    private func loadItems(_ collection: CollectionContent, force: Bool) async {
        if !force {
            switch await repository.cachedCollectionItems(compositeID, viewer: viewer) {
            case .fresh(let page):
                items = page.posts
                itemsPhase = .loaded
                return
            case .stale(let page):
                items = page.posts
                itemsPhase = .loaded
            case .miss:
                itemsPhase = .loading
            }
        }
        do {
            let page = try await repository.fetchCollectionItems(collection, compositeID: compositeID, viewer: viewer)
            items = page.posts
            itemsPhase = .loaded
        } catch {
            if items.isEmpty { itemsPhase = .failed(error) }
        }
    }

    private func loadPost(force: Bool) async {
        if !force {
            switch await repository.cachedPost(compositeID, viewer: viewer) {
            case .fresh(let cached):
                post = cached
                postPhase = .loaded
                postIsLocalOnly = false
                return
            case .stale(let cached):
                post = cached
                postPhase = .loaded
                postIsLocalOnly = false
            case .miss:
                if post == nil { postPhase = .loading }
            }
        }
        do {
            post = try await repository.fetchPost(author: author, postID: postID, viewer: viewer)
            postPhase = .loaded
            postIsLocalOnly = false
        } catch {
            if post == nil { postPhase = .failed(error) }
        }
    }

    private func loadReplies(force: Bool) async {
        if !force {
            switch await repository.cachedReplies(compositeID, viewer: viewer) {
            case .fresh(let page):
                replies = page.posts
                repliesPhase = .loaded
                return
            case .stale(let page):
                replies = page.posts
                repliesPhase = .loaded
            case .miss:
                repliesPhase = .loading
            }
        }
        do {
            let page = try await repository.fetchReplies(author: author, postID: postID, viewer: viewer)
            replies = page.posts
            repliesPhase = .loaded
        } catch {
            if replies.isEmpty { repliesPhase = postIsLocalOnly ? .loaded : .failed(error) }
        }
    }
}
