import Foundation
import Observation

/// Post detail: the post (seeded from the timeline card when available) plus its replies.
@MainActor
@Observable
final class PostDetailModel {
    let author: String
    let postID: String

    private(set) var post: TimelinePost?
    private(set) var postPhase: LoadPhase = .idle
    private(set) var replies: [TimelinePost] = []
    private(set) var repliesPhase: LoadPhase = .idle
    private(set) var isRefreshing = false

    private let repository: NexusRepository
    private let viewer: String?

    var compositeID: String { "\(author):\(postID)" }

    init(repository: NexusRepository, author: String, postID: String, viewer: String?, seed: TimelinePost? = nil) {
        self.repository = repository
        self.author = author
        self.postID = postID
        self.viewer = viewer
        if let seed, seed.id == "\(author):\(postID)" {
            post = seed
            postPhase = .loaded
        }
    }

    func onAppear() async {
        guard case .idle = repliesPhase else { return }
        async let postLoad: Void = loadPost(force: false)
        async let repliesLoad: Void = loadReplies(force: false)
        _ = await (postLoad, repliesLoad)
    }

    func refresh() async {
        isRefreshing = true
        defer { isRefreshing = false }
        async let postLoad: Void = loadPost(force: true)
        async let repliesLoad: Void = loadReplies(force: true)
        _ = await (postLoad, repliesLoad)
    }

    private func loadPost(force: Bool) async {
        if !force {
            switch await repository.cachedPost(compositeID) {
            case .fresh(let cached):
                post = cached
                postPhase = .loaded
                return
            case .stale(let cached):
                post = cached
                postPhase = .loaded
            case .miss:
                if post == nil { postPhase = .loading }
            }
        }
        do {
            post = try await repository.fetchPost(author: author, postID: postID, viewer: viewer)
            postPhase = .loaded
        } catch {
            if post == nil { postPhase = .failed(error) }
        }
    }

    private func loadReplies(force: Bool) async {
        if !force {
            switch await repository.cachedReplies(compositeID) {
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
            if replies.isEmpty { repliesPhase = .failed(error) }
        }
    }
}
