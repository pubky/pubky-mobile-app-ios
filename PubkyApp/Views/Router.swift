import Observation

/// Where the navigation stack is, and how the app moves it. One instance for the signed-in shell: the stack,
/// the bottom bar, post links and the delete and publish flows all go through it, so none of them needs a
/// closure over `MainView` (a closure in the environment cannot be compared, and a new one invalidated every
/// card each time `MainView` re-evaluated).
@MainActor
@Observable
final class Router {
    var path: [AppRoute] = []
    /// The signed-in user: a link to their own pubky opens the profile screen, not a public profile.
    let viewer: String

    init(viewer: String) {
        self.viewer = viewer
    }

    /// Pushes unless the same screen is already on top, so tapping the tag of the tag feed you are
    /// on (or the author on their own profile) does not stack duplicates.
    func push(_ route: AppRoute) {
        guard path.last != route else { return }
        path.append(route)
    }

    /// Where a tapped in-app link goes; external links are the `openURL` action's business.
    func open(_ link: PostLink) {
        switch link {
        case .profile(let target):
            push(target == viewer ? .profile : .user(pubky: target))
        case .tag(let label):
            push(.tag(label: label))
        case .post(let author, let id):
            push(.post(author: author, id: id))
        case .external:
            break
        }
    }

    /// Which bottom-bar button reflects the screen on top of the stack.
    var activeTab: BottomBar.Tab? {
        switch path.last {
        case nil: return .home
        case .profile: return .profile
        case .settings, .editProfile: return .settings
        case .hot: return .hot
        case .search: return .search
        case .collections, .bookmarks: return .collections
        case .comingSoon: return nil
        case .post, .user, .tag: return nil
        }
    }

    /// Bottom bar taps replace the stack with the destination; Home pops to the root.
    func select(_ tab: BottomBar.Tab) {
        guard tab != activeTab else { return }
        switch tab {
        case .home: path = []
        case .profile: path = [.profile]
        case .search: path = [.search]
        case .hot: path = [.hot]
        case .collections: path = [.collections]
        case .settings: path = [.settings(nil)]
        }
    }

    /// The detail of a post that was just deleted has nothing left to show: back to where the reader came from.
    func postWasDeleted(author: String, id: String) {
        if path.last == .post(author: author, id: id) { path.removeLast() }
    }
}

/// Builds a screen's model the first time its `body` asks, then keeps it. A pushed screen's `init` runs each
/// time the stack's destination closure does, and `State(initialValue:)` evaluates eagerly, so a model made in
/// `init` was made, and thrown away, on every pass after the first.
@MainActor
final class LazyModel<Model: AnyObject> {
    private var model: Model?

    var isBuilt: Bool { model != nil }

    func callAsFunction(_ make: () -> Model) -> Model {
        if let model { return model }
        let made = make()
        model = made
        return made
    }
}
