import Foundation
import Observation
import SwiftUI

/// Profile sections, in the web's `PROFILE_ROUTES` order. Notifications only exists on the
/// signed-in user's own profile.
enum ProfileTab: String, CaseIterable, Identifiable, Sendable {
    case notifications
    /// Header, "Tagged as", links and the latest posts (web `/profile`).
    case overview
    case posts
    case replies
    case followers
    case following
    case friends
    case tagged
    case collections

    var id: String { rawValue }

    var title: String {
        switch self {
        case .notifications: return "Notifications"
        case .overview: return "Profile"
        case .posts: return "Posts"
        case .replies: return "Replies"
        case .followers: return "Followers"
        case .following: return "Following"
        case .friends: return "Friends"
        case .tagged: return "Tagged"
        case .collections: return "Collections"
        }
    }

    /// Figma "Pro Blocks / Tab Nav Link" glyphs.
    var icon: ImageResource {
        switch self {
        case .notifications: return .iconBell
        case .overview: return .iconCircleUserRound
        case .posts: return .iconStickyNote
        case .replies: return .iconMessageCircle
        case .followers: return .iconUsersRound
        case .following: return .iconUserRoundCheck
        case .friends: return .iconHeartHandshake
        case .tagged: return .iconTag
        case .collections: return .iconLibrary
        }
    }

    func count(in counts: NexusUserCounts) -> Int? {
        switch self {
        case .notifications, .overview: return nil
        case .posts: return counts.posts
        case .replies: return counts.replies
        case .followers: return counts.followers
        case .following: return counts.following
        case .friends: return counts.friends
        case .tagged: return counts.uniqueTags
        case .collections: return counts.collections
        }
    }

    /// The user-stream source behind the list tabs; `nil` for the other tabs.
    var userSource: UserStreamSource? {
        switch self {
        case .followers: return .followers
        case .following: return .following
        case .friends: return .friends
        case .notifications, .overview, .posts, .replies, .tagged, .collections: return nil
        }
    }

    /// Tabs shown for a profile: the bell only on your own.
    static func tabs(isOwnProfile: Bool) -> [ProfileTab] {
        isOwnProfile ? allCases : allCases.filter { $0 != .notifications }
    }
}

/// A paged list of users from `v0/stream/users` (followers, following, friends).
@MainActor
@Observable
final class UserListModel {
    private(set) var users: [NexusUser] = []
    private(set) var phase: LoadPhase = .idle
    private(set) var isLoadingMore = false
    private(set) var reachedEnd = false
    /// Set when a page failed; the list stays pageable, and the next row that asks (or the retry row) tries again.
    private(set) var pagingError: NexusError?
    /// How many users Nexus has returned so far, repeats included: the `skip` of the next page.
    private var consumed = 0

    private let repository: NexusRepository
    private let source: UserStreamSource
    private let pubky: String
    private let viewer: String

    init(repository: NexusRepository, source: UserStreamSource, pubky: String, viewer: String) {
        self.repository = repository
        self.source = source
        self.pubky = pubky
        self.viewer = viewer
    }

    func onAppear() async {
        guard case .idle = phase else { return }
        await load(force: false)
    }

    func refresh() async { await load(force: true) }

    private func load(force: Bool) async {
        if !force {
            switch await repository.cachedUsers(source, of: pubky, viewer: viewer) {
            case .fresh(let cached):
                users = cached
                consumed = cached.count
                pagingError = nil
                phase = .loaded
                reachedEnd = cached.count < NexusPolicy.usersPerPage
                return
            case .stale(let cached):
                users = cached
                consumed = cached.count
                phase = .loaded
            case .miss:
                phase = .loading
            }
        }
        do {
            let page = try await repository.fetchUsers(source, of: pubky, viewer: viewer)
            users = page
            consumed = page.count
            pagingError = nil
            reachedEnd = page.count < NexusPolicy.usersPerPage
            phase = .loaded
        } catch {
            if users.isEmpty { phase = .failed(error) } else { phase = .loaded }
        }
    }

    func loadMoreIfNeeded(currentItem: NexusUser) async {
        guard currentItem.details.id == users.last?.details.id else { return }
        await loadMore()
    }

    /// The next page. A task of the model's own, so the row's `.task` being cancelled cannot take the page with it
    /// (see `HomeTimelineModel.loadMore`).
    func loadMore() async {
        await Task { await self.loadNextPage() }.value
    }

    private func loadNextPage() async {
        guard !isLoadingMore, !reachedEnd, case .loaded = phase else { return }
        isLoadingMore = true
        pagingError = nil
        defer { isLoadingMore = false }
        do {
            let more = try await repository.fetchMoreUsers(source, of: pubky, viewer: viewer, skip: consumed)
            let known = Set(users.map(\.details.id))
            users.append(contentsOf: more.filter { !known.contains($0.details.id) })
            consumed += more.count
            // Only a short page is the end: a full one that repeats what is listed is not.
            if more.count < NexusPolicy.usersPerPage { reachedEnd = true }
        } catch {
            // Neither a dropped request nor a cancelled one is the end of the list: the next row that asks, or the
            // retry row, tries again. A cancelled one is not worth showing.
            if error != .cancelled { pagingError = error }
        }
    }
}

/// Tagger details for the Tagged tab: its tags carry the tagger ids.
@MainActor
@Observable
final class TaggersModel {
    private(set) var taggers: [String: NexusUserDetails] = [:]

    private let repository: NexusRepository
    private let viewer: String
    private var requested: Set<String> = []

    init(repository: NexusRepository, viewer: String) {
        self.repository = repository
        self.viewer = viewer
    }

    func load(ids: [String]) async {
        let pending = ids.filter { !requested.contains($0) }
        guard !pending.isEmpty else { return }
        requested.formUnion(pending)
        guard let found = try? await repository.fetchUserDetails(pending, viewer: viewer) else { return }
        taggers.merge(found) { _, new in new }
    }
}

/// The Tagged tab's tags, a page at a time like the web's (`useTagged`, `USER_TAGS_PER_PAGE`), or a post's in its card's
/// expanded tags (`usePostTags`). The user and post views only carry the first five; the list shows those until the
/// first page arrives.
@MainActor
@Observable
final class ProfileTagsModel {
    /// Whose tags these are: `v0/user/{id}/tags` or `v0/post/{author}/{id}/tags`.
    private enum Source {
        case user(String)
        case post(author: String, id: String)
    }

    private(set) var tags: [NexusTag] = []
    /// Whether the first page has arrived.
    private(set) var hasLoaded = false
    private(set) var isLoadingMore = false
    private(set) var reachedEnd = false
    /// Set when a page failed; the next row that asks, or the retry row, tries again.
    private(set) var pagingError: NexusError?

    private let repository: NexusRepository
    private let source: Source
    private let viewer: String
    /// Tags Nexus has returned, the next page's offset (a page may repeat a label that moved up).
    private var consumed = 0

    init(repository: NexusRepository, pubky: String, viewer: String) {
        self.repository = repository
        self.source = .user(pubky)
        self.viewer = viewer
    }

    init(repository: NexusRepository, postAuthor: String, postID: String, viewer: String) {
        self.repository = repository
        self.source = .post(author: postAuthor, id: postID)
        self.viewer = viewer
    }

    /// The first page, once.
    func onAppear() async {
        guard !hasLoaded else { return }
        await loadMore()
    }

    func loadMoreIfNeeded(currentLabel: String) async {
        guard currentLabel == tags.last?.label else { return }
        await loadMore()
    }

    /// The next page (the first while none has arrived). A task of the model's own, so the row's `.task` being
    /// cancelled cannot take the page with it (see `HomeTimelineModel.loadMore`).
    func loadMore() async {
        await Task { await self.loadNextPage() }.value
    }

    private func loadNextPage() async {
        guard !isLoadingMore, !reachedEnd else { return }
        isLoadingMore = true
        pagingError = nil
        defer { isLoadingMore = false }
        do {
            let page: [NexusTag]
            let perPage: Int
            switch source {
            case .user(let pubky):
                page = try await repository.fetchUserTags(pubky, viewer: viewer, skip: consumed)
                perPage = NexusPolicy.userTagsPerPage
            case .post(let author, let id):
                page = try await repository.fetchPostTags(author: author, id: id, viewer: viewer, skip: consumed)
                perPage = NexusPolicy.postTagsPerPage
            }
            if hasLoaded {
                let known = Set(tags.map(\.label))
                tags.append(contentsOf: page.filter { !known.contains($0.label) })
            } else {
                tags = page
                hasLoaded = true
            }
            consumed += page.count
            if page.count < perPage { reachedEnd = true }
        } catch {
            if error != .cancelled { pagingError = error }
        }
    }
}

/// What a post card's expanded tags read (web `PostTagsPanel`). Made on the first expansion and kept by the card, so
/// collapsing and expanding again does not load the first page again.
struct PostTagsPanelModel {
    let tags: ProfileTagsModel
    let taggers: TaggersModel
    let endpoints: NexusEndpoints
}

/// One user's profile screen: the header plus lazily created models per tab.
@MainActor
@Observable
final class ProfileScreenModel {
    let pubky: String
    let isOwnProfile: Bool
    let user: UserProfileModel
    let taggers: TaggersModel
    let tags: ProfileTagsModel
    /// Only on the signed-in user's own profile.
    let notifications: NotificationsModel?
    var tab: ProfileTab = .overview

    private let repository: NexusRepository
    private let viewer: String
    /// Filled in by `feed(for:)` and `list(for:tab:)`, which views call from `body`. Not observed: a write to an
    /// observed property during a body evaluation invalidates every view that read it, itself included.
    @ObservationIgnored private var feeds: [ProfileTab: HomeTimelineModel] = [:]
    @ObservationIgnored private var lists: [ProfileTab: UserListModel] = [:]

    init(repository: NexusRepository, pubky: String, viewer: String, notifications: NotificationsModel? = nil) {
        self.repository = repository
        self.pubky = pubky
        self.viewer = viewer
        self.isOwnProfile = pubky == viewer
        self.user = UserProfileModel(repository: repository, pubky: pubky, viewer: viewer)
        self.taggers = TaggersModel(repository: repository, viewer: viewer)
        self.tags = ProfileTagsModel(repository: repository, pubky: pubky, viewer: viewer)
        self.notifications = notifications
    }

    func feed(for tab: ProfileTab) -> HomeTimelineModel {
        if let existing = feeds[tab] { return existing }
        var filter = FeedFilter.default
        filter.author = pubky
        switch tab {
        case .replies: filter.authorReplies = true
        case .collections: filter.kind = .collections
        case .notifications, .overview, .posts, .followers, .following, .friends, .tagged: break
        }
        let model = HomeTimelineModel(repository: repository, viewer: viewer, filter: filter)
        feeds[tab] = model
        return model
    }

    func list(for source: UserStreamSource, tab: ProfileTab) -> UserListModel {
        if let existing = lists[tab] { return existing }
        let model = UserListModel(repository: repository, source: source, pubky: pubky, viewer: viewer)
        lists[tab] = model
        return model
    }
}

extension ProfileScreenModel {
    /// The post and reply counts the profile shows. On the viewer's own profile they are Nexus's counts with what
    /// the viewer published this session added (`LocalPostsModel`) and what they just deleted taken off
    /// (`DeletedPostsModel`), so the numbers agree with the lists under them; anybody else's are Nexus's as they are.
    func displayedCounts(_ counts: NexusUserCounts, localPosts: LocalPostsModel?, deletedPosts: DeletedPostsModel?) -> (posts: Int, replies: Int) {
        guard isOwnProfile else { return (counts.posts, counts.replies) }
        var posts = localPosts?.displayedOwnPostCount(reported: counts.posts) ?? counts.posts
        var replies = localPosts?.displayedOwnReplyCount(reported: counts.replies) ?? counts.replies
        if let deletedPosts {
            posts = deletedPosts.ownPostCount(posts)
            replies = deletedPosts.ownReplyCount(replies)
        }
        return (posts, replies)
    }
}
