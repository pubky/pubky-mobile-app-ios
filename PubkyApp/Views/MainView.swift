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
    /// The viewer's Edit profile form (web `/settings/edit`), behind `FeatureFlags.profileEditing`.
    case editProfile
    /// Bottom-bar destinations that arrive with later milestones.
    case comingSoon(title: String)
}

/// Authenticated shell: a navigation stack rooted at the home timeline.
///
/// This view is an invalidation boundary for everything under it, so its `body` reads no state that changes
/// while the app is used: the stack's path lives in `Router`, and whatever moves often (the keyboard, the
/// unread badge, the banners, the delete and link flows) is read by a small view or modifier of its own.
struct MainView: View {
    let session: AppSessionModel
    let pubky: String
    let profile: ProfileState
    let nexus: NexusRepository

    @Environment(\.scenePhase) private var scenePhase
    @State private var router: Router
    @State private var home: HomeTimelineModel
    @State private var discovery: DiscoveryModel
    @State private var preferences: PreferencesModel
    /// What the moderation account flagged and the viewer has not chosen to see.
    @State private var moderation: ModerationModel
    @State private var hot: HotModel
    @State private var search: SearchModel
    @State private var notifications: NotificationsModel
    @State private var feeds: CustomFeedsModel
    @State private var collections: CollectionsModel
    @State private var follows: FollowModel
    @State private var tagWrites: TagModel
    /// The viewer's bookmarks, laid over what Nexus reports (`FeatureFlags.bookmarks`).
    @State private var bookmarks: BookmarkModel
    /// What the viewer published this session, shown until Nexus indexes it.
    @State private var localPosts: LocalPostsModel
    /// What the viewer deleted this session, hidden or shown as a tombstone until Nexus catches up.
    @State private var deletedPosts: DeletedPostsModel
    /// What the viewer edited this session, shown until Nexus indexes the edit.
    @State private var editedPosts: EditedPostsModel
    /// The viewer's collections and what they changed in them this session (`FeatureFlags.collectionWrites`).
    @State private var localCollections: LocalCollectionsModel
    /// The profile the viewer saved this session, shown everywhere at once.
    @State private var localProfile: LocalProfileModel
    /// The names mentions show, looked up as post text shows them.
    @State private var mentionNames: MentionNames
    /// The status the viewer set this session, shown until Nexus catches up.
    @State private var profileStatus: ProfileStatusModel
    /// Which composer is on screen; entry points reach it through `\.compose`.
    @State private var composer = ComposePresenter()
    /// Which support sheet is on screen (report a post, send feedback); entry points reach it through `\.support`.
    @State private var support = SupportPresenter()
    /// The confirmation of the last publish, on its way out after a few seconds.
    @State private var notices: PublishNoticeCenter
    @State private var keyboard = KeyboardState()
    /// Whether a side drawer is open, so the bottom bar can step out of VoiceOver's way.
    @State private var drawers = DrawerPresence()
    private let postWrites: PostWriteService
    /// Posts with photos: uploads, then the post.
    private let mediaWrites: MediaWriteService
    /// Edit profile: the `profile.json` PUT.
    private let writes: SocialWriteService
    private let backgroundActivity: any BackgroundActivity
    /// The composer's saved draft, reopened at launch; nil when `FeatureFlags.composerDrafts` is off.
    private let drafts: (any ComposerDraftStore)?
    /// The welcome after the onboarding (web `DialogWelcome`): shown once, over Home.
    @State private var showsWelcome: Bool

    init(
        session: AppSessionModel,
        pubky: String,
        profile: ProfileState,
        nexus: NexusRepository,
        preferencesStore: PreferencesStore,
        feeds: CustomFeedsRepository,
        writes: SocialWriteService,
        preferencesSync: PreferencesSyncService,
        backgroundActivity: any BackgroundActivity,
        blobTransport: any BlobTransport,
        drafts: any ComposerDraftStore,
        carryOver: SessionCarryOver? = nil
    ) {
        self.session = session
        self.pubky = pubky
        self.profile = profile
        self.nexus = nexus
        _router = State(initialValue: Router(viewer: pubky))
        _home = State(initialValue: HomeTimelineModel(repository: nexus, viewer: pubky, filter: carryOver?.homeFilter ?? .default))
        _discovery = State(initialValue: DiscoveryModel(repository: nexus, viewer: pubky))
        let preferences = PreferencesModel(store: preferencesStore, pubky: pubky, sync: preferencesSync)
        _preferences = State(initialValue: preferences)
        _moderation = State(initialValue: ModerationModel(preferences: preferences, rules: ModerationRules(configuration: nexus.endpoints.configuration), users: nexus.moderatedUsers))
        _hot = State(initialValue: HotModel(repository: nexus, viewer: pubky))
        _search = State(initialValue: SearchModel(repository: nexus, viewer: pubky))
        _notifications = State(initialValue: NotificationsModel(repository: nexus, pubky: pubky, sync: preferencesSync))
        _feeds = State(initialValue: CustomFeedsModel(repository: feeds, pubky: pubky, writes: FeedWriteService(service: writes)))
        let collections = CollectionsModel(repository: nexus, viewer: pubky)
        _collections = State(initialValue: collections)
        _follows = State(initialValue: carryOver?.follows ?? FollowModel(service: writes, repository: nexus))
        let tagWrites = TagModel(service: writes, repository: nexus)
        _tagWrites = State(initialValue: tagWrites)
        _bookmarks = State(initialValue: BookmarkModel(service: writes, repository: nexus))
        let localPosts = LocalPostsModel(viewer: pubky, repository: nexus)
        _localPosts = State(initialValue: localPosts)
        let deletedPosts = DeletedPostsModel(service: writes, repository: nexus, localPosts: localPosts, tags: tagWrites)
        _deletedPosts = State(initialValue: deletedPosts)
        _editedPosts = State(initialValue: EditedPostsModel(viewer: pubky, repository: nexus))
        let localProfile = carryOver?.localProfile ?? LocalProfileModel(viewer: pubky, repository: nexus)
        _localProfile = State(initialValue: localProfile)
        _mentionNames = State(initialValue: MentionNames(repository: nexus, viewer: pubky))
        _showsWelcome = State(initialValue: carryOver?.showsWelcome ?? false)
        let notices = PublishNoticeCenter()
        _notices = State(initialValue: notices)
        // A failed status save uses the profile-error banner; a success shows nothing, as on the web.
        _profileStatus = State(initialValue: ProfileStatusModel(viewer: pubky, writes: writes, localProfile: localProfile) { [notices] message in
            notices.profileSaved(.failed(message: message))
        })
        postWrites = PostWriteService(service: writes)
        let mediaWrites = MediaWriteService(writes: writes, transport: blobTransport, files: nexus.cache)
        self.mediaWrites = mediaWrites
        _localCollections = State(initialValue: LocalCollectionsModel(viewer: pubky, ownList: collections.mine, writes: CollectionWriteService(service: writes, media: mediaWrites), repository: nexus, localPosts: localPosts, deletedPosts: deletedPosts))
        self.writes = writes
        self.backgroundActivity = backgroundActivity
        self.drafts = FeatureFlags.composerDrafts ? drafts : nil
    }

    var body: some View {
        NavigationStack(path: $router.path) {
            HomeRoot(home: home, discovery: discovery, feeds: feeds, endpoints: nexus.endpoints, keyboard: keyboard, router: router)
                .navigationDestination(for: AppRoute.self) { route in
                    destination(for: route)
                }
        }
        // Content scrolls under the floating bar. This inset does not reach the screens in the stack: their scrolling
        // ends at the device's safe area, so a screen whose end must clear the bar reserves the room itself
        // (`clearsBottomBar`, the reply bar's `bottomInset`).
        .safeAreaInset(edge: .bottom, spacing: 0) {
            BottomBarInset(keyboard: keyboard)
        }
        .overlay(alignment: .bottom) {
            BottomBarHost(profile: profile, endpoints: nexus.endpoints, router: router, notifications: notifications, keyboard: keyboard, drawers: drawers)
        }
        .task { await notifications.onAppear() }
        // Notifications read on the web or another device stop counting as new when the app comes back. An account that
        // moved to the social v1 layout on pubky.app while the app was away is signed out (`signOutMigrated`).
        .onChange(of: scenePhase) { _, phase in
            guard phase == .active else { return }
            Task { await notifications.syncLastRead() }
            Task { [session, pubky] in
                if await session.isMigrated(pubky: pubky) == true { await session.signOutMigrated(pubky: pubky) }
            }
        }
        // The viewer's collections load now, not when Save post or Collections opens: a card of a post that is already
        // in one of them shows the pill as saved at once (web `usePostSaveTargets` loads them with the picker closed).
        .task { if FeatureFlags.collectionWrites { await localCollections.ownList.onAppear() } }
        // Every way in (restore, sign-in, the onboarding's Finish) passes here, and the check dies with the screen. A
        // migrated account is signed out before the launch's settings PUT and mute replacement can run for it.
        .task {
            if await session.isMigrated(pubky: pubky) == true {
                await session.signOutMigrated(pubky: pubky)
                return
            }
            guard !Task.isCancelled else { return }
            await preferences.syncFromHomeserver()
        }
        .modifier(ComposerPresentation(composer: composer, nexus: nexus, writes: postWrites, mediaWrites: mediaWrites, backgroundActivity: backgroundActivity, localPosts: localPosts, localProfile: localProfile, tagWrites: tagWrites, editedPosts: editedPosts, drafts: drafts, viewer: pubky, profile: profile, router: router, notices: notices))
        .modifier(SupportPresentation(presenter: support, viewer: pubky, profile: profile, localProfile: localProfile, nexus: nexus))
        .environment(preferences)
        .environment(moderation)
        .environment(follows)
        .environment(tagWrites)
        .environment(bookmarks)
        .environment(notices)
        .environment(localPosts)
        .environment(deletedPosts)
        .environment(editedPosts)
        .environment(localCollections)
        .environment(localProfile)
        .environment(profileStatus)
        .environment(drawers)
        .environment(keyboard)
        .environment(\.compose, ComposeAction(presenter: composer))
        .environment(\.support, SupportAction(presenter: support))
        .sheet(isPresented: $showsWelcome) {
            WelcomeView(pubky: pubky) { showsWelcome = false }
                .environment(localProfile)
        }
        .overlay(alignment: .top) {
            WriteBanners(follows: follows, tagWrites: tagWrites, deletedPosts: deletedPosts, preferences: preferences, notices: notices, router: router)
        }
        .modifier(DeletedPostEffects(deletedPosts: deletedPosts, router: router))
        // Privacy setting "Show confirmation before redirecting": web links ask first. Nothing but web
        // links and the app's own routes goes any further, whatever put it in front of `openURL`.
        .modifier(ExternalLinkGate(preferences: preferences, router: router))
        .environment(\.postLinkHandler, PostLinkHandler(router: router))
        .environment(\.mentionNames, mentionNames)
    }

    @ViewBuilder
    private func destination(for route: AppRoute) -> some View {
        switch route {
        case .post(let author, let id):
            PostDetailScreen(nexus: nexus, author: author, postID: id, viewer: pubky, profile: profile, home: home, localPosts: localPosts)
        case .profile:
            UserProfileScreen(nexus: nexus, pubky: pubky, viewer: pubky, notifications: notifications, signOut: { Task { await session.signOut() } }, editProfile: editProfile)
        case .user(let target):
            UserProfileScreen(nexus: nexus, pubky: target, viewer: pubky)
        case .tag(let label):
            TagFeedScreen(nexus: nexus, label: label, viewer: pubky)
        case .hot:
            HotView(model: hot, endpoints: nexus.endpoints)
        case .collections:
            CollectionsView(model: collections, endpoints: nexus.endpoints, profile: profile) { router.push(.bookmarks) }
        case .bookmarks:
            BookmarksScreen(nexus: nexus, viewer: pubky)
        case .search:
            SearchView(model: search, endpoints: nexus.endpoints)
        case .settings(let section):
            SettingsScreen(initial: section ?? .account, preferences: preferences, nexus: nexus, signOut: { Task { await session.signOut() } }, editProfile: editProfile, deleteAccount: deleteAccount)
        case .editProfile:
            if FeatureFlags.profileEditing {
                EditProfileScreen(viewer: pubky, nexus: nexus, writes: writes, media: mediaWrites, backgroundActivity: backgroundActivity, localProfile: localProfile) { [notices, router] outcome in
                    // The web's toast, then `/profile`; the save reports here after the screen is gone too.
                    notices.profileSaved(outcome)
                    if outcome == .saved { router.select(.profile) }
                }
            } else {
                ComingSoonView(title: "Edit profile")
            }
        case .comingSoon(let title):
            ComingSoonView(title: title)
        }
    }

    /// What the Edit profile entry points do (the own profile's header and Links section, Settings ▸ Account). Nil, when
    /// `FeatureFlags.profileEditing` is switched off, keeps them as the disabled "coming soon" buttons.
    private var editProfile: (() -> Void)? {
        guard FeatureFlags.profileEditing else { return nil }
        return { [router] in router.push(.editProfile) }
    }

    /// Settings ▸ Account's Delete Account. Nil, while `FeatureFlags.accountDeletion` is off, keeps it disabled ("coming soon").
    private var deleteAccount: DeleteAccountFactory? {
        guard FeatureFlags.accountDeletion else { return nil }
        return DeleteAccountFactory(
            viewer: pubky,
            writes: writes,
            transport: mediaWrites.transport,
            localProfile: localProfile,
            localData: nexus.cache,
            backgroundActivity: backgroundActivity,
            onDeleted: { [session] in await session.signOut() },
            onMigrated: { [session, pubky] in await session.signOutMigrated(pubky: pubky) }
        )
    }
}

// MARK: - Pieces of the shell, each reading only what changes for it

/// Home under the stack. It reads the keyboard for the floating "+", so a keyboard coming and going re-evaluates
/// this and the home screen, not the whole shell.
private struct HomeRoot: View {
    let home: HomeTimelineModel
    let discovery: DiscoveryModel
    let feeds: CustomFeedsModel
    let endpoints: NexusEndpoints
    let keyboard: KeyboardState
    let router: Router

    var body: some View {
        HomeTimelineView(model: home, discovery: discovery, feeds: feeds, endpoints: endpoints, showsComposeButton: !keyboard.isVisible) { route in
            router.push(route)
        }
    }
}

/// The floating bottom bar. Hidden while the keyboard is up: it would otherwise ride on top of the keyboard and
/// cover whatever field is being edited. Hidden too while a side drawer is open: the bar is drawn over the stack, so
/// it would sit on top of the drawer's panel and backdrop, where a tap meant to close the drawer would change screens.
/// The active tab, the unread badge, the keyboard and the open drawers are read here and nowhere above.
private struct BottomBarHost: View {
    let profile: ProfileState
    let endpoints: NexusEndpoints
    let router: Router
    let notifications: NotificationsModel
    let keyboard: KeyboardState
    let drawers: DrawerPresence

    var body: some View {
        Group {
            if !keyboard.isVisible && !drawers.isAnyOpen {
                BottomBar(profile: profile, endpoints: endpoints, active: router.activeTab, badge: notifications.unreadCount, select: router.select)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(.easeOut(duration: 0.2), value: keyboard.isVisible)
        .animation(.easeInOut(duration: 0.25), value: drawers.isAnyOpen)
    }
}

/// The room the shell reserves above the floating bar, which does not reach the screens in its stack (see
/// `MainView.body`). With the keyboard up the bar is gone and the keyboard is the bottom edge, so nothing is reserved.
private struct BottomBarInset: View {
    let keyboard: KeyboardState

    var body: some View {
        Color.clear.frame(height: keyboard.isVisible ? 0 : BottomBar.height)
    }
}

/// The sheet with the composer. Reads which one is on screen, so opening and closing it does not re-evaluate the shell.
private struct ComposerPresentation: ViewModifier {
    @Bindable var composer: ComposePresenter
    let nexus: NexusRepository
    let writes: PostWriteService
    let mediaWrites: MediaWriteService
    let backgroundActivity: any BackgroundActivity
    let localPosts: LocalPostsModel
    let localProfile: LocalProfileModel
    let tagWrites: TagModel
    let editedPosts: EditedPostsModel
    let drafts: (any ComposerDraftStore)?
    let viewer: String
    let profile: ProfileState
    let router: Router
    let notices: PublishNoticeCenter

    /// The draft this launch reopened, until its composer is closed: it seeds that composer and no other.
    @State private var restoredDraft: ComposerDraft?

    func body(content: Content) -> some View {
        content
            .sheet(item: $composer.context) { context in
                ComposerScreen(context: context, nexus: nexus, writes: writes, mediaWrites: mediaWrites, backgroundActivity: backgroundActivity, localPosts: localPosts, localProfile: localProfile, tagWrites: tagWrites, editedPosts: editedPosts, drafts: drafts, draft: restoredDraft?.context == context ? restoredDraft : nil, viewer: viewer, profile: profile) { published in
                    notices.published(published, from: context, over: router.path.last)
                }
            }
            // The composer that was open when the app was last left reopens with what was typed.
            .task { restoreDraft() }
            .onChange(of: composer.context) { _, context in
                if context == nil { restoredDraft = nil }
            }
    }

    private func restoreDraft() {
        guard composer.context == nil, let draft = drafts?.read(pubky: viewer), draft.hasContent else { return }
        restoredDraft = draft
        composer.context = draft.context
    }
}

/// What a confirmed delete sets off: a haptic, the VoiceOver announcement (the card is gone from under the
/// finger), and leaving the detail of a post the viewer just deleted. Its dependencies are read here, so a
/// delete does not re-evaluate the shell.
private struct DeletedPostEffects: ViewModifier {
    let deletedPosts: DeletedPostsModel
    let router: Router

    func body(content: Content) -> some View {
        content
            .sensoryFeedback(.success, trigger: deletedPosts.confirmedCount)
            .onChange(of: deletedPosts.confirmedCount) { _, _ in
                AccessibilityNotification.Announcement(deletedPosts.lastConfirmedKind == "collection" ? "Your collection has been deleted" : "Post deleted").post()
            }
            // The detail of a post the viewer just deleted has nothing left to show: back to where they came from.
            .onChange(of: deletedPosts.entries) { old, new in
                for (id, entry) in new where old[id] == nil {
                    router.postWasDeleted(author: entry.author, id: entry.postID)
                }
            }
    }
}

/// The app-wide `openURL` action and the "Leave Pubky?" prompt behind it. The pending URL is state of this
/// modifier, so asking does not re-evaluate the shell.
private struct ExternalLinkGate: ViewModifier {
    let preferences: PreferencesModel
    let router: Router
    /// External URL awaiting the "Show confirmation before redirecting" prompt.
    @State private var pendingExternalURL: URL?

    func body(content: Content) -> some View {
        content
            .environment(\.openURL, OpenURLAction { url in
                switch ExternalLinkPolicy.decision(for: url, showConfirm: preferences.preferences.privacy.showConfirm) {
                case .confirm(let destination):
                    pendingExternalURL = destination
                    return .handled
                case .openInBrowser:
                    return .systemAction
                case .route(let link):
                    router.open(link)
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
    }
}

/// A failure message to show in the top banner (web: the save's error toast): a failed Edit profile save, or what a
/// screen reports through `PublishNoticeCenter.fail(_:)`. Its own each time, so the same message twice restarts the
/// dismiss timer.
struct ProfileSaveError: Identifiable, Equatable {
    let id = UUID()
    let message: String
}

/// The confirmation of the last publish, profile save or other write, on its way out after a few seconds, and the last
/// failure message (a profile save, or `fail(_:)`).
@MainActor
@Observable
final class PublishNoticeCenter {
    private(set) var notice: PublishNotice?
    /// The message-only error slot `WriteBanners` renders; named for the profile save that first used it.
    private(set) var profileError: ProfileSaveError?

    /// After a publish: remember it for the banner, as `PublishNotice.shown(onTopOf:)` decides.
    func published(_ published: ComposerModel.Published, from context: ComposeContext, over route: AppRoute?) {
        notice = PublishNotice(published: published, context: context).shown(onTopOf: route)
    }

    /// A plain confirmation from a pushed screen (the web's success toast), with nothing to view.
    func confirm(_ message: String) {
        notice = .text(message)
    }

    /// A plain failure message in the error banner (the web's error toast).
    func fail(_ message: String) {
        profileError = ProfileSaveError(message: message)
    }

    func dismiss() { notice = nil }

    /// Dismisses `notice` only if it is still the one showing: a newer one has its own timer.
    func dismiss(_ notice: PublishNotice) {
        if self.notice?.id == notice.id { self.notice = nil }
    }

    /// After an Edit profile save (web `handleSubmit`'s toasts): "Profile updated", or the failure's message. A save
    /// that worked takes down the error of the attempt before it, which no longer holds.
    func profileSaved(_ outcome: ProfileSaveOutcome) {
        switch outcome {
        case .saved:
            profileError = nil
            notice = .profileUpdated()
        case .failed(let message):
            profileError = ProfileSaveError(message: message)
        }
    }

    /// Dismisses `error` only if it is still the one showing.
    func dismiss(_ error: ProfileSaveError) {
        if profileError?.id == error.id { profileError = nil }
    }
}

/// The transient notices at the top of the screen: the first write error of the five sources, else the publish
/// confirmation (a write error is more important and takes the spot; the notice waits).
private struct WriteBanners: View {
    let follows: FollowModel
    let tagWrites: TagModel
    let deletedPosts: DeletedPostsModel
    let preferences: PreferencesModel
    let notices: PublishNoticeCenter
    let router: Router

    var body: some View {
        banner
            .animation(.default, value: follows.lastError)
            .animation(.default, value: tagWrites.lastError)
            .animation(.default, value: deletedPosts.lastError)
            .animation(.default, value: preferences.lastError)
            .animation(.default, value: notices.profileError)
            .animation(.default, value: notices.notice)
    }

    @ViewBuilder
    private var banner: some View {
        if let error = follows.lastError {
            errorBanner(error, undone: true) { follows.dismissError() }
        } else if let error = tagWrites.lastError {
            errorBanner(error, undone: true) { tagWrites.dismissError() }
        } else if let error = deletedPosts.lastError {
            errorBanner(error, undone: true) { deletedPosts.dismissError() }
        } else if let error = preferences.lastError {
            errorBanner(error, undone: false) { preferences.dismissError() }
        } else if let error = notices.profileError {
            // Typed as the banner's `dismiss`: an untyped closure is non-Sendable, and passing it as a `@MainActor`
            // (so `@Sendable`) one is a Swift 6 warning.
            let dismiss: @MainActor () -> Void = { notices.dismiss(error) }
            errorBanner(WriteErrorBanner(message: error.message, dismiss: dismiss), id: error.id, announcing: error.message, dismiss: dismiss)
        } else if let notice = notices.notice {
            PublishNoticeBanner(notice: notice, view: { viewPublished(notice) }, dismiss: { notices.dismiss() })
                .padding(.top, Spacing.s2)
                .transition(.move(edge: .top).combined(with: .opacity))
                // Per notice: a second publish while this one shows is announced and gets its own four seconds.
                .task(id: notice.id) {
                    await BannerLifecycle.run(announcing: notice.message, lifetime: .seconds(4)) { notices.dismiss(notice) }
                }
        }
    }

    private func errorBanner(_ error: SocialWriteError, undone: Bool, dismiss: @escaping @MainActor () -> Void) -> some View {
        errorBanner(WriteErrorBanner(error: error, undone: undone, dismiss: dismiss), id: error, announcing: WriteErrorBanner.message(for: error, undone: undone), dismiss: dismiss)
    }

    /// Per error: a second error that replaces this one while it shows (two follows failing) is announced and gets
    /// its own five seconds, instead of being dismissed early by the first one's timer.
    private func errorBanner(_ banner: WriteErrorBanner, id: some Equatable, announcing message: String, dismiss: @escaping @MainActor () -> Void) -> some View {
        banner
            .padding(.top, Spacing.s2)
            .transition(.move(edge: .top).combined(with: .opacity))
            .task(id: id) {
                await BannerLifecycle.run(announcing: message, lifetime: .seconds(5), dismiss: dismiss)
            }
    }

    private func viewPublished(_ notice: PublishNotice) {
        notices.dismiss()
        if let target = notice.target { router.push(target) }
    }
}

// MARK: - Pushed screens

/// Owns a `PostDetailModel` per pushed destination, made when the screen first draws (not in `init`, which the
/// stack runs again whenever it rebuilds the destination).
private struct PostDetailScreen: View {
    let nexus: NexusRepository
    let author: String
    let postID: String
    let viewer: String
    let profile: ProfileState
    let home: HomeTimelineModel
    let localPosts: LocalPostsModel
    @State private var lazyModel = LazyModel<PostDetailModel>()

    var body: some View {
        PostDetailView(model: lazyModel { makeModel() }, endpoints: nexus.endpoints, viewer: viewerProfile, bottomInset: BottomBar.height)
    }

    private var viewerProfile: UserProfile? {
        if case .loaded(let userProfile) = profile { return userProfile }
        return nil
    }

    /// Seeded with the post as the feed (or the viewer's own just-published copy) already has it.
    private func makeModel() -> PostDetailModel {
        let compositeID = "\(author):\(postID)"
        let loaded = home.posts.first { $0.id == compositeID }
        let local = localPosts.post(compositeID)
        return PostDetailModel(repository: nexus, author: author, postID: postID, viewer: viewer, seed: loaded ?? local, seedIsLocal: loaded == nil && local != nil)
    }
}

/// Owns the selected settings tab per pushed settings screen.
private struct SettingsScreen: View {
    @Bindable var preferences: PreferencesModel
    let nexus: NexusRepository
    let signOut: () -> Void
    let editProfile: (() -> Void)?
    let deleteAccount: DeleteAccountFactory?
    @State private var section: SettingsSection

    init(initial: SettingsSection, preferences: PreferencesModel, nexus: NexusRepository, signOut: @escaping () -> Void, editProfile: (() -> Void)?, deleteAccount: DeleteAccountFactory?) {
        self.preferences = preferences
        self.nexus = nexus
        self.signOut = signOut
        self.editProfile = editProfile
        self.deleteAccount = deleteAccount
        _section = State(initialValue: initial)
    }

    var body: some View {
        SettingsView(section: $section, preferences: preferences, repository: nexus, signOut: signOut, editProfile: editProfile, deleteAccount: deleteAccount)
    }
}

/// Owns a `ProfileScreenModel` per pushed profile; the viewer's own pubky gets the sign-out and Edit profile actions.
private struct UserProfileScreen: View {
    let nexus: NexusRepository
    let pubky: String
    let viewer: String
    let notifications: NotificationsModel?
    var signOut: (() -> Void)?
    var editProfile: (() -> Void)?
    @State private var lazyModel = LazyModel<ProfileScreenModel>()

    init(nexus: NexusRepository, pubky: String, viewer: String, notifications: NotificationsModel? = nil, signOut: (() -> Void)? = nil, editProfile: (() -> Void)? = nil) {
        self.nexus = nexus
        self.pubky = pubky
        self.viewer = viewer
        self.notifications = notifications
        self.signOut = signOut
        self.editProfile = editProfile
    }

    var body: some View {
        UserProfileView(model: lazyModel { ProfileScreenModel(repository: nexus, pubky: pubky, viewer: viewer, notifications: notifications) }, endpoints: nexus.endpoints, signOut: signOut, editProfile: editProfile)
    }
}

/// Owns an `EditProfileModel` per pushed form, made when the screen first draws (the `PostDetailScreen` pattern).
/// `onFinish` is `MainView`'s, so a save that ends after the screen is gone still reports.
private struct EditProfileScreen: View {
    let viewer: String
    let nexus: NexusRepository
    let writes: SocialWriteService
    let media: MediaWriteService
    let backgroundActivity: any BackgroundActivity
    let localProfile: LocalProfileModel
    let onFinish: @MainActor (ProfileSaveOutcome) -> Void
    @State private var lazyModel = LazyModel<EditProfileModel>()

    var body: some View {
        EditProfileView(model: lazyModel {
            EditProfileModel(viewer: viewer, nexus: nexus, writes: writes, media: media, backgroundActivity: backgroundActivity, localProfile: localProfile, onFinish: onFinish)
        })
    }
}

/// Web `/collections/bookmarks`: everything the viewer saved, newest first.
private struct BookmarksScreen: View {
    let nexus: NexusRepository
    let viewer: String
    @State private var lazyModel = LazyModel<HomeTimelineModel>()

    var body: some View {
        let posts = lazyModel {
            var filter = FeedFilter(reach: .all)
            filter.bookmarks = true
            return HomeTimelineModel(repository: nexus, viewer: viewer, filter: filter)
        }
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
    let viewer: String
    @State private var lazyModel = LazyModel<HomeTimelineModel>()

    var body: some View {
        let posts = lazyModel {
            var filter = FeedFilter.default
            filter.reach = .all
            filter.tags = [label]
            return HomeTimelineModel(repository: nexus, viewer: viewer, filter: filter)
        }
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
