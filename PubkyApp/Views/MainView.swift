import SwiftUI

enum AppRoute: Hashable {
    case post(author: String, id: String)
    /// The signed-in user's own profile (Keychain-backed session screen).
    case profile
    /// Any user's public profile.
    case user(pubky: String)
    /// Posts tagged with a label.
    case tag(label: String)
    /// Settings root or one of its sections.
    case settings(SettingsSection?)
    case hot
    case search
    case collections
    case bookmarks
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
    @State private var preferences: PreferencesModel
    @State private var hot: HotModel
    @State private var search: SearchModel
    @State private var notifications: NotificationsModel
    @State private var feeds: CustomFeedsModel
    @State private var collections: CollectionsModel
    @State private var follows: FollowModel
    @State private var tagWrites: TagModel
    /// What the viewer published this session, shown until Nexus indexes it.
    @State private var localPosts: LocalPostsModel
    /// What the viewer deleted this session, hidden or shown as a tombstone until Nexus catches up.
    @State private var deletedPosts: DeletedPostsModel
    /// Which composer is on screen; entry points reach it through `\.compose`.
    @State private var composer = ComposePresenter()
    /// The confirmation of the last publish, on its way out after a few seconds.
    @State private var publishNotice: PublishNotice?
    private let postWrites: PostWriteService
    /// External URL awaiting the "Show confirmation before redirecting" prompt.
    @State private var pendingExternalURL: URL?
    @State private var keyboardVisible = false

    init(session: AppSessionModel, pubky: String, profile: ProfileState, nexus: NexusRepository, preferencesStore: PreferencesStore, feeds: CustomFeedsRepository, writes: SocialWriteService, preferencesSync: PreferencesSyncService) {
        self.session = session
        self.pubky = pubky
        self.profile = profile
        self.nexus = nexus
        _home = State(initialValue: HomeTimelineModel(repository: nexus, viewer: pubky))
        _discovery = State(initialValue: DiscoveryModel(repository: nexus, viewer: pubky))
        _preferences = State(initialValue: PreferencesModel(store: preferencesStore, pubky: pubky, sync: preferencesSync))
        _hot = State(initialValue: HotModel(repository: nexus, viewer: pubky))
        _search = State(initialValue: SearchModel(repository: nexus, viewer: pubky))
        _notifications = State(initialValue: NotificationsModel(repository: nexus, pubky: pubky))
        _feeds = State(initialValue: CustomFeedsModel(repository: feeds, pubky: pubky))
        _collections = State(initialValue: CollectionsModel(repository: nexus, viewer: pubky))
        _follows = State(initialValue: FollowModel(service: writes, repository: nexus))
        _tagWrites = State(initialValue: TagModel(service: writes, repository: nexus))
        let localPosts = LocalPostsModel(viewer: pubky, repository: nexus)
        _localPosts = State(initialValue: localPosts)
        _deletedPosts = State(initialValue: DeletedPostsModel(service: writes, repository: nexus, localPosts: localPosts))
        postWrites = PostWriteService(service: writes)
    }

    var body: some View {
        NavigationStack(path: $path) {
            HomeTimelineView(model: home, discovery: discovery, feeds: feeds, endpoints: nexus.endpoints, showsComposeButton: !keyboardVisible) { route in
                push(route)
            }
            .navigationDestination(for: AppRoute.self) { route in
                destination(for: route)
            }
        }
        // Content scrolls under the floating bar, with room reserved so the last item clears it.
        .safeAreaInset(edge: .bottom, spacing: 0) {
            Color.clear.frame(height: BottomBar.height)
        }
        .overlay(alignment: .bottom) {
            // Hidden while the keyboard is up: it would otherwise ride on top of the keyboard and
            // cover whatever field is being edited.
            if !keyboardVisible {
                BottomBar(profile: profile, endpoints: nexus.endpoints, active: activeTab, badge: notifications.unreadCount, select: select)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(.easeOut(duration: 0.2), value: keyboardVisible)
        // The keyboard shows up as a bottom safe-area inset far taller than the home indicator.
        .background {
            GeometryReader { proxy in
                Color.clear
                    .onChange(of: proxy.safeAreaInsets.bottom, initial: true) { _, inset in keyboardVisible = inset > 100 }
            }
        }
        .task { await notifications.onAppear() }
        .task { await preferences.syncFromHomeserver() }
        .sheet(item: $composer.context) { context in
            ComposerScreen(context: context, nexus: nexus, writes: postWrites, localPosts: localPosts, viewer: pubky, profile: profile) { published in
                didPublish(published, from: context)
            }
        }
        .environment(preferences)
        .environment(follows)
        .environment(tagWrites)
        .environment(localPosts)
        .environment(deletedPosts)
        .environment(\.compose, ComposeAction(presenter: composer))
        .overlay(alignment: .top) {
            if let error = follows.lastError {
                WriteErrorBanner(error: error, undone: true) { follows.dismissError() }
                    .padding(.top, Spacing.s2)
                    .transition(.move(edge: .top).combined(with: .opacity))
                    .task { try? await Task.sleep(for: .seconds(5)); follows.dismissError() }
            } else if let error = tagWrites.lastError {
                WriteErrorBanner(error: error, undone: true) { tagWrites.dismissError() }
                    .padding(.top, Spacing.s2)
                    .transition(.move(edge: .top).combined(with: .opacity))
                    .task { try? await Task.sleep(for: .seconds(5)); tagWrites.dismissError() }
            } else if let error = deletedPosts.lastError {
                WriteErrorBanner(error: error, undone: true) { deletedPosts.dismissError() }
                    .padding(.top, Spacing.s2)
                    .transition(.move(edge: .top).combined(with: .opacity))
                    .task { try? await Task.sleep(for: .seconds(5)); deletedPosts.dismissError() }
            } else if let error = preferences.lastError {
                WriteErrorBanner(error: error, undone: false) { preferences.dismissError() }
                    .padding(.top, Spacing.s2)
                    .transition(.move(edge: .top).combined(with: .opacity))
                    .task { try? await Task.sleep(for: .seconds(5)); preferences.dismissError() }
            } else if let notice = publishNotice {
                // Last in the chain: a write error is more important and takes the spot; the notice waits.
                PublishNoticeBanner(notice: notice, view: { viewPublished(notice) }, dismiss: { publishNotice = nil })
                    .padding(.top, Spacing.s2)
                    .transition(.move(edge: .top).combined(with: .opacity))
                    .task(id: notice.id) {
                        try? await Task.sleep(for: .seconds(4))
                        if publishNotice?.id == notice.id { publishNotice = nil }
                    }
            }
        }
        .animation(.default, value: follows.lastError)
        .animation(.default, value: tagWrites.lastError)
        .animation(.default, value: deletedPosts.lastError)
        .animation(.default, value: preferences.lastError)
        .animation(.default, value: publishNotice)
        // A delete the homeserver accepted: felt and, for VoiceOver, said (the card is gone from under the finger).
        .sensoryFeedback(.success, trigger: deletedPosts.confirmedCount)
        .onChange(of: deletedPosts.confirmedCount) { _, _ in
            AccessibilityNotification.Announcement("Post deleted").post()
        }
        // The detail of a post the viewer just deleted has nothing left to show: back to where they came from.
        .onChange(of: deletedPosts.entries) { old, new in
            for (id, entry) in new where old[id] == nil && path.last == .post(author: entry.author, id: entry.postID) {
                path.removeLast()
            }
        }
        // Privacy setting "Show confirmation before redirecting": web links ask first. Nothing but web
        // links and the app's own routes goes any further, whatever put it in front of `openURL`.
        .environment(\.openURL, OpenURLAction { url in
            switch ExternalLinkPolicy.decision(for: url, showConfirm: preferences.preferences.privacy.showConfirm) {
            case .confirm(let destination):
                pendingExternalURL = destination
                return .handled
            case .openInBrowser:
                return .systemAction
            case .route(let link):
                route(link)
                return .handled
            case .discard:
                return .discarded
            }
        })
        .confirmationDialog("Leave Pubky?", isPresented: Binding(get: { pendingExternalURL != nil }, set: { if !$0 { pendingExternalURL = nil } }), titleVisibility: .visible, presenting: pendingExternalURL) { url in
            Button("Open \(url.host ?? url.absoluteString)") {
                UIApplication.shared.open(url)
                pendingExternalURL = nil
            }
            Button("Cancel", role: .cancel) { pendingExternalURL = nil }
        } message: { url in
            Text(url.absoluteString)
        }
        .environment(\.postLinkHandler, PostLinkHandler { link in route(link) })
    }

    /// Where a tapped in-app link goes; external links are the `openURL` action's business.
    private func route(_ link: PostLink) {
        switch link {
        case .profile(let target):
            push(target == pubky ? .profile : .user(pubky: target))
        case .tag(let label):
            push(.tag(label: label))
        case .post(let author, let id):
            push(.post(author: author, id: id))
        case .external:
            break
        }
    }

    /// After a publish: remember it for the banner, unless the reply is already in front of the reader (its
    /// thread is on top of the stack) and nothing else needs saying.
    private func didPublish(_ published: ComposerModel.Published, from context: ComposeContext) {
        let notice = PublishNotice(published: published, context: context)
        publishNotice = notice.isVisible(onTopOf: path.last) && !notice.someTagsFailed ? nil : notice
    }

    private func viewPublished(_ notice: PublishNotice) {
        publishNotice = nil
        push(notice.target)
    }

    /// Pushes unless the same screen is already on top, so tapping the tag of the tag feed you are
    /// on (or the author on their own profile) does not stack duplicates.
    private func push(_ route: AppRoute) {
        guard path.last != route else { return }
        path.append(route)
    }

    /// Which bottom-bar button reflects the screen on top of the stack.
    private var activeTab: BottomBar.Tab? {
        switch path.last {
        case nil: return .home
        case .profile: return .profile
        case .settings: return .settings
        case .hot: return .hot
        case .search: return .search
        case .collections, .bookmarks: return .collections
        case .comingSoon: return nil
        case .post, .user, .tag: return nil
        }
    }

    /// Bottom bar taps replace the stack with the destination; Home pops to the root.
    private func select(_ tab: BottomBar.Tab) {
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

    @ViewBuilder
    private func destination(for route: AppRoute) -> some View {
        switch route {
        case .post(let author, let id):
            let compositeID = "\(author):\(id)"
            let loaded = home.posts.first { $0.id == compositeID }
            PostDetailScreen(nexus: nexus, author: author, postID: id, viewer: pubky, profile: profile, seed: loaded ?? localPosts.post(compositeID), seedIsLocal: loaded == nil && localPosts.post(compositeID) != nil)
        case .profile:
            UserProfileScreen(nexus: nexus, pubky: pubky, viewer: pubky, notifications: notifications) { Task { await session.signOut() } }
        case .user(let target):
            UserProfileScreen(nexus: nexus, pubky: target, viewer: pubky)
        case .tag(let label):
            TagFeedScreen(nexus: nexus, label: label, viewer: pubky)
        case .hot:
            HotView(model: hot, endpoints: nexus.endpoints)
        case .collections:
            CollectionsView(model: collections, endpoints: nexus.endpoints) { push(.bookmarks) }
        case .bookmarks:
            BookmarksScreen(nexus: nexus, viewer: pubky)
        case .search:
            SearchView(model: search, endpoints: nexus.endpoints)
        case .settings(let section):
            SettingsScreen(initial: section ?? .account, preferences: preferences, nexus: nexus) { Task { await session.signOut() } }
        case .comingSoon(let title):
            ComingSoonView(title: title)
        }
    }
}

/// Owns a `PostDetailModel` per pushed destination.
private struct PostDetailScreen: View {
    let nexus: NexusRepository
    let viewer: UserProfile?
    @State private var model: PostDetailModel

    init(nexus: NexusRepository, author: String, postID: String, viewer: String, profile: ProfileState, seed: TimelinePost?, seedIsLocal: Bool) {
        self.nexus = nexus
        if case .loaded(let userProfile) = profile { self.viewer = userProfile } else { self.viewer = nil }
        _model = State(initialValue: PostDetailModel(repository: nexus, author: author, postID: postID, viewer: viewer, seed: seed, seedIsLocal: seedIsLocal))
    }

    var body: some View {
        PostDetailView(model: model, endpoints: nexus.endpoints, viewer: viewer, bottomInset: BottomBar.height)
    }
}

/// Owns the selected settings tab per pushed settings screen.
private struct SettingsScreen: View {
    @Bindable var preferences: PreferencesModel
    let nexus: NexusRepository
    let signOut: () -> Void
    @State private var section: SettingsSection

    init(initial: SettingsSection, preferences: PreferencesModel, nexus: NexusRepository, signOut: @escaping () -> Void) {
        self.preferences = preferences
        self.nexus = nexus
        self.signOut = signOut
        _section = State(initialValue: initial)
    }

    var body: some View {
        SettingsView(section: $section, preferences: preferences, repository: nexus, signOut: signOut)
    }
}

/// Owns a `ProfileScreenModel` per pushed profile; the viewer's own pubky gets the sign-out action.
private struct UserProfileScreen: View {
    let nexus: NexusRepository
    var signOut: (() -> Void)?
    @State private var model: ProfileScreenModel

    init(nexus: NexusRepository, pubky: String, viewer: String, notifications: NotificationsModel? = nil, signOut: (() -> Void)? = nil) {
        self.nexus = nexus
        self.signOut = signOut
        _model = State(initialValue: ProfileScreenModel(repository: nexus, pubky: pubky, viewer: viewer, notifications: notifications))
    }

    var body: some View {
        UserProfileView(model: model, endpoints: nexus.endpoints, signOut: signOut)
    }
}

/// Web `/collections/bookmarks`: everything the viewer saved, newest first.
private struct BookmarksScreen: View {
    let nexus: NexusRepository
    @State private var posts: HomeTimelineModel

    init(nexus: NexusRepository, viewer: String) {
        self.nexus = nexus
        var filter = FeedFilter(reach: .all)
        filter.bookmarks = true
        _posts = State(initialValue: HomeTimelineModel(repository: nexus, viewer: viewer, filter: filter))
    }

    var body: some View {
        PostListView(model: posts, endpoints: nexus.endpoints, emptyTitle: "No bookmarks yet", emptyDetail: "Posts you save will show up here.")
            .background(Color.baseBackground)
            .navigationTitle("Bookmarks")
            .navigationBarTitleDisplayMode(.inline)
            .toolbarBackground(Color.baseBackground, for: .navigationBar)
            .task { await posts.onAppear() }
            .accessibilityIdentifier(AccessibilityID.bookmarksScreen)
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
