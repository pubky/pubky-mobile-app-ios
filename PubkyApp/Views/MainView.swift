import SwiftUI

enum AppRoute: Hashable {
    case post(author: String, id: String)
    case profile
}

/// Authenticated shell: a navigation stack rooted at the home timeline.
struct MainView: View {
    @Bindable var session: AppSessionModel
    let pubky: String
    let profile: ProfileState
    let nexus: NexusRepository

    @State private var path: [AppRoute] = []
    @State private var home: HomeTimelineModel

    init(session: AppSessionModel, pubky: String, profile: ProfileState, nexus: NexusRepository) {
        self.session = session
        self.pubky = pubky
        self.profile = profile
        self.nexus = nexus
        _home = State(initialValue: HomeTimelineModel(repository: nexus, viewer: pubky))
    }

    var body: some View {
        NavigationStack(path: $path) {
            HomeTimelineView(model: home, endpoints: nexus.endpoints, profile: profile) {
                path.append(.profile)
            }
            .navigationDestination(for: AppRoute.self) { route in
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
                }
            }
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
