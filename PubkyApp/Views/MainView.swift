import SwiftUI

enum AppRoute: Hashable {
    case post(author: String, id: String)
    /// The signed-in user's own profile (Keychain-backed session screen).
    case profile
    /// Any user's public profile.
    case user(pubky: String)
    /// Posts tagged with a label.
    case tag(label: String)
    /// Bottom-bar destinations that arrive with later milestones.
    case comingSoon(title: String)
}

/// Authenticated shell: a navigation stack rooted at the home timeline.
struct MainView: View {
    @Bindable var session: AppSessionModel
    let pubky: String
    let profile: ProfileState
    let nexus: NexusRepository

    @State private var path: [AppRoute] = []
    @State private var home: HomeTimelineModel
    @State private var discovery: DiscoveryModel

    init(session: AppSessionModel, pubky: String, profile: ProfileState, nexus: NexusRepository) {
        self.session = session
        self.pubky = pubky
        self.profile = profile
        self.nexus = nexus
        _home = State(initialValue: HomeTimelineModel(repository: nexus, viewer: pubky))
        _discovery = State(initialValue: DiscoveryModel(repository: nexus, viewer: pubky))
    }

    var body: some View {
        NavigationStack(path: $path) {
            HomeTimelineView(model: home, discovery: discovery, endpoints: nexus.endpoints, profile: profile) { route in
                path.append(route)
            }
            .navigationDestination(for: AppRoute.self) { route in
                destination(for: route)
            }
        }
        .environment(\.postLinkHandler, PostLinkHandler { link in
            switch link {
            case .profile(let target):
                path.append(target == pubky ? .profile : .user(pubky: target))
            case .tag(let label):
                path.append(.tag(label: label))
            case .post(let author, let id):
                path.append(.post(author: author, id: id))
            case .external:
                break
            }
        })
    }

    @ViewBuilder
    private func destination(for route: AppRoute) -> some View {
        switch route {
        case .post(let author, let id):
            PostDetailScreen(nexus: nexus, author: author, postID: id, viewer: pubky, seed: home.posts.first { $0.id == "\(author):\(id)" })
        case .profile:
            ProfileView(
                pubky: pubky,
                profile: profile,
                retry: { session.retryProfile() },
                signOut: { Task { await session.signOut() } }
            )
        case .user(let target):
            UserProfileScreen(nexus: nexus, pubky: target, viewer: pubky)
        case .tag(let label):
            TagFeedScreen(nexus: nexus, label: label, viewer: pubky)
        case .comingSoon(let title):
            ComingSoonView(title: title)
        }
    }
}

/// Owns a `PostDetailModel` per pushed destination.
private struct PostDetailScreen: View {
    let nexus: NexusRepository
    @State private var model: PostDetailModel

    init(nexus: NexusRepository, author: String, postID: String, viewer: String, seed: TimelinePost?) {
        self.nexus = nexus
        _model = State(initialValue: PostDetailModel(repository: nexus, author: author, postID: postID, viewer: viewer, seed: seed))
    }

    var body: some View {
        PostDetailView(model: model, endpoints: nexus.endpoints)
    }
}

private struct UserProfileScreen: View {
    let nexus: NexusRepository
    let viewer: String
    @State private var model: UserProfileModel
    @State private var posts: HomeTimelineModel

    init(nexus: NexusRepository, pubky: String, viewer: String) {
        self.nexus = nexus
        self.viewer = viewer
        _model = State(initialValue: UserProfileModel(repository: nexus, pubky: pubky, viewer: viewer))
        var filter = FeedFilter.default
        filter.author = pubky
        _posts = State(initialValue: HomeTimelineModel(repository: nexus, viewer: viewer, filter: filter))
    }

    var body: some View {
        UserProfileView(model: model, posts: posts, endpoints: nexus.endpoints, viewer: viewer)
    }
}

private struct TagFeedScreen: View {
    let nexus: NexusRepository
    let label: String
    @State private var posts: HomeTimelineModel

    init(nexus: NexusRepository, label: String, viewer: String) {
        self.nexus = nexus
        self.label = label
        var filter = FeedFilter.default
        filter.reach = .all
        filter.tags = [label]
        _posts = State(initialValue: HomeTimelineModel(repository: nexus, viewer: viewer, filter: filter))
    }

    var body: some View {
        PostListView(model: posts, endpoints: nexus.endpoints, emptyTitle: "No posts yet", emptyDetail: "Nothing has been tagged #\(label) yet.")
            .background(Color.baseBackground)
            .navigationTitle("#\(label)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(Color.baseBackground, for: .navigationBar)
            .task { await posts.onAppear() }
            .accessibilityIdentifier(AccessibilityID.tagFeedScreen)
    }
}

struct ComingSoonView: View {
    let title: String

    var body: some View {
        VStack(spacing: Spacing.s3) {
            Text(title)
                .font(PubkyFont.heading)
                .foregroundStyle(Color.baseForeground)
            Text("Coming soon to the iOS app.")
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseMutedForeground)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color.baseBackground)
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
    }
}
