import SwiftUI

/// Figma "Explore - 375px": signed-in navbar, feeds tab bar and post list, with the filter drawer
/// (left) and discovery drawer (right). The floating bottom bar is hosted by `MainView` so it stays
/// on every screen.
struct HomeTimelineView: View {
    @Bindable var model: HomeTimelineModel
    let discovery: DiscoveryModel
    @Bindable var feeds: CustomFeedsModel
    let endpoints: NexusEndpoints
    /// The floating "+" is hidden while the keyboard is up (`MainView` knows).
    var showsComposeButton = true
    let navigate: (AppRoute) -> Void

    @State private var showsFilters = false
    @State private var showsDiscovery = false

    var body: some View {
        VStack(spacing: 0) {
            navbar
                .padding(.horizontal, Spacing.s4)
                .padding(.top, Spacing.s6)
                .padding(.bottom, Spacing.s6)

            FeedTabsBar(drawerFilter: model.drawerFilter, feeds: feeds.feeds, selectedFeedID: model.selectedFeedID) { feed in
                Task {
                    if let feed {
                        await model.apply(filter: feed.filter, feedID: feed.id)
                    } else {
                        await model.apply(filter: model.drawerFilter)
                    }
                }
            }
            .padding(.horizontal, Spacing.s4)

            PostListView(model: model, endpoints: endpoints)
        }
        .background(Color.baseBackground)
        .toolbar(.hidden, for: .navigationBar)
        // Below the drawers, so an open drawer covers it, and above the floating bar `MainView` overlays.
        .overlay(alignment: .bottomTrailing) {
            if showsComposeButton {
                ComposeButton()
                    .padding(.trailing, Spacing.s4)
                    .padding(.bottom, BottomBar.height + Spacing.s2)
                    .transition(.scale.combined(with: .opacity))
            }
        }
        .animation(.easeOut(duration: 0.2), value: showsComposeButton)
        .overlay {
            SideDrawer(isPresented: $showsFilters, edge: .leading, width: 224) {
                FilterDrawerView(filter: $model.drawerFilter)
            }
        }
        .overlay {
            SideDrawer(isPresented: $showsDiscovery, edge: .trailing, width: 228) {
                DiscoveryDrawerView(
                    model: discovery,
                    endpoints: endpoints,
                    openUser: { showsDiscovery = false; navigate(.user(pubky: $0)) },
                    openTag: { showsDiscovery = false; navigate(.tag(label: $0)) }
                )
            }
        }
        .task { await model.onAppear() }
        .task { await feeds.onAppear() }
        // Only an edit in the drawer changes it: appearing again (after a pushed screen, a bottom-bar tab) or
        // choosing a saved feed must not.
        .onChange(of: model.drawerFilter) { _, newValue in
            Task { await model.apply(filter: newValue) }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.homeScreen)
    }

    /// Figma "Pubky / Navbar / Signed in": filters (ghost icon), centered logo, feed tips (ghost icon).
    private var navbar: some View {
        HStack {
            GhostIconButton(icon: .iconSlidersHorizontal, label: "Filters") { showsFilters = true }
                .accessibilityIdentifier(AccessibilityID.homeFiltersButton)
            Spacer()
            Image(.pubkyLogo)
                .resizable()
                .scaledToFit()
                .frame(width: 109, height: 36)
                .accessibilityLabel("Pubky")
            Spacer()
            GhostIconButton(icon: .iconLightbulb, label: "Discover") { showsDiscovery = true }
                .accessibilityIdentifier(AccessibilityID.homeDiscoveryButton)
        }
        .frame(height: 48)
    }
}

/// Figma "Variant=Ghost, Size=icon": 48pt hit area, 20pt icon.
struct GhostIconButton: View {
    let icon: ImageResource
    let label: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(icon)
                .resizable()
                .frame(width: 20, height: 20)
                .foregroundStyle(Color.baseForeground)
                .frame(width: 48, height: 48)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }
}

/// Figma "Pubky / Navbar / Feeds": the drawer-driven feed first, then the user's saved feeds
/// (read from their homeserver, read-only), then "Create Feed" which is a homeserver write and
/// stays disabled. Scrolls horizontally when the feeds overflow.
struct FeedTabsBar: View {
    let drawerFilter: FeedFilter
    let feeds: [CustomFeed]
    /// The saved feed whose tab is selected; nil is the drawer's.
    let selectedFeedID: String?
    /// A tab was tapped: the saved feed's, or nil for the drawer's own.
    let select: (CustomFeed?) -> Void

    /// The tab glyph, in step with its label's text size.
    @ScaledMetric(relativeTo: .subheadline) private var iconSide: CGFloat = 20

    private var selectedTab: FeedTabSelection { FeedTabSelection(feeds: feeds, selectedFeedID: selectedFeedID) }

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 0) {
                    tab(id: "default", title: drawerFilter.tags.first.map { "#\($0)" } ?? drawerFilter.reach.title, image: Image(icon(for: drawerFilter.reach)), isSelected: selectedTab == .drawer) {
                        select(nil)
                    }
                    ForEach(feeds) { feed in
                        tab(id: feed.id, title: feed.name, image: feedIcon(feed), isSelected: selectedTab == .feed(id: feed.id)) {
                            select(feed)
                        }
                    }
                    HStack(spacing: Spacing.s2) {
                        Image(.iconCirclePlus).resizable().frame(width: iconSide, height: iconSide)
                        if feeds.isEmpty {
                            Text("Create Feed").font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                        }
                    }
                    .foregroundStyle(Color.baseMutedForeground.opacity(0.5))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 14)
                    // Takes what the tabs leave, so the hairline runs the full width (and "Create Feed" all of it).
                    .frame(minWidth: 48, maxWidth: .infinity)
                    .overlay(alignment: .bottom) { Rectangle().fill(Color.baseBorder).frame(height: 1) }
                    .accessibilityLabel("Create Feed (coming soon)")
                }
                .atLeastScrollViewWidth()
            }
            .onChange(of: selectedFeedID) { _, newValue in
                if let newValue, feeds.contains(where: { $0.id == newValue }) { withAnimation { proxy.scrollTo(newValue, anchor: .center) } }
            }
        }
        // No fixed height: a tab (icon, label, 14pt of padding above and below, the underline drawn over its
        // bottom edge) is 48pt at the default text size and grows with its label, instead of clipping it.
    }

    private func tab(id: String, title: String, image: Image, isSelected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: Spacing.s2) {
                image.resizable().frame(width: iconSide, height: iconSide)
                Text(title)
                    .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                    .lineLimit(1)
                    // The bar scrolls sideways when the tabs are wider than the screen; a title is never
                    // squeezed into "My net…" to avoid that.
                    .fixedSize(horizontal: true, vertical: false)
            }
            .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
            .padding(.horizontal, 10)
            .padding(.vertical, 14)
            .frame(maxWidth: feeds.isEmpty ? .infinity : nil)
            .overlay(alignment: .bottom) { Rectangle().fill(isSelected ? Color.baseForeground : Color.baseBorder).frame(height: 1) }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .frame(maxWidth: feeds.isEmpty ? .infinity : nil)
        .id(id)
        .accessibilityIdentifier(AccessibilityID.feedTab(id))
        .accessibilityAddTraits(isSelected ? [.isSelected] : [])
    }

    /// The feed's Lucide icon when it is in the asset catalogue, otherwise a tag.
    private func feedIcon(_ feed: CustomFeed) -> Image {
        if let name = feed.assetName, UIImage(named: name) != nil { return Image(name) }
        return Image(.iconTag)
    }

    private func icon(for reach: FeedReach) -> ImageResource {
        switch reach {
        case .network: return .iconWaypoints
        case .following: return .iconUsersRound
        case .friends: return .iconHeartHandshake
        case .me: return .iconUserRound
        case .all: return .iconRadio
        }
    }
}

/// The scrolling post list with loading / empty / error states, shared by home, tag and profile feeds.
struct PostListView: View {
    @Bindable var model: HomeTimelineModel
    let endpoints: NexusEndpoints
    var bottomInset: CGFloat = 0
    var emptyTitle = "Nothing here yet"
    var emptyDetail: String?

    @Environment(PreferencesModel.self) private var preferences: PreferencesModel?
    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?

    /// The viewer's bookmark choices, for a list of their bookmarks only (`FeatureFlags.bookmarks`).
    private var bookmarkOverlay: BookmarkModel? {
        FeatureFlags.bookmarks && model.filter.bookmarks ? bookmarks : nil
    }

    /// Posts by muted authors are hidden on this device (web `muted`), and so are the viewer's own posts they
    /// just deleted that Nexus may still return, and in a bookmarks list the ones they just unbookmarked.
    private var visiblePosts: [TimelinePost] {
        var posts = model.posts
        if let muted = preferences?.mutedSet, !muted.isEmpty { posts = posts.filter { !muted.contains($0.details.author) } }
        if let bookmarkOverlay { posts = bookmarkOverlay.visible(posts, in: model.filter) }
        return deletedPosts?.visible(posts) ?? posts
    }

    /// What the viewer published this session that this list would show but Nexus has not returned yet, or, in a
    /// bookmarks list, what they just bookmarked.
    private var localPostsOnTop: [TimelinePost] {
        if let bookmarkOverlay { return bookmarkOverlay.addedOnTop(for: model.filter, excluding: model.posts) }
        return localPosts?.rootPosts(for: model.filter, excluding: model.posts) ?? []
    }

    var body: some View {
        content
            // Forget the local copies Nexus now returns (here, not in `body`: it changes observable state).
            .onChange(of: model.posts, initial: true) { _, posts in
                localPosts?.reconcile(with: posts)
                deletedPosts?.reconcile(with: posts)
            }
            // When the newest page ends on a hidden (muted) post, the row-driven trigger never fires:
            // keep fetching until a visible post lands at the tail or the stream ends. Keyed on the tail's
            // hidden state too: signing in, the mutes arrive from the homeserver after the first page, and a
            // page that just became all-muted must page on (web `TimelineFeedContent` re-filters on mute changes).
            .task(id: FillTrigger(count: model.posts.count, tailHidden: model.posts.last.map(isHidden) ?? false)) {
                guard case .loaded = model.phase, let last = model.posts.last, !model.reachedEnd else { return }
                if isHidden(last) { await model.loadMore() }
            }
    }

    /// What re-runs the fill-past-hidden-posts task: a new page, or the tail becoming hidden (mutes arriving).
    private struct FillTrigger: Equatable {
        let count: Int
        let tailHidden: Bool
    }

    private func isMuted(_ post: TimelinePost) -> Bool {
        preferences?.mutedSet.contains(post.details.author) ?? false
    }

    private func isHidden(_ post: TimelinePost) -> Bool {
        isMuted(post) || deletedPosts?.hides(post) == true || bookmarkOverlay?.hides(post, in: model.filter) == true
    }

    @ViewBuilder
    private var content: some View {
        switch model.phase {
        case .idle, .loading:
            VStack(spacing: Spacing.s3) {
                Spacer()
                ProgressView().tint(Color.baseBrand)
                Text("Loading posts…")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                Spacer()
            }
            .frame(maxWidth: .infinity)

        case .failed(let error):
            FeedErrorView(message: Self.message(for: error)) {
                Task { await model.retry() }
            }

        case .loaded:
            let displayed = localPostsOnTop + visiblePosts
            if displayed.isEmpty {
                VStack(spacing: Spacing.s3) {
                    Spacer()
                    if model.posts.isEmpty || model.reachedEnd {
                        Text(emptyTitle)
                            .font(PubkyFont.heading)
                            .foregroundStyle(Color.baseForeground)
                        // Nothing muted in what loaded: the viewer deleted what there was.
                        Text(model.posts.contains(where: isMuted) ? "Every post loaded here is from someone you muted." : (emptyDetail ?? defaultEmptyDetail))
                            .font(PubkyFont.body)
                            .foregroundStyle(Color.baseMutedForeground)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, Spacing.s8)
                    } else if let error = model.pagingError {
                        // Paging past muted posts failed: say so and offer a retry rather than spinning.
                        FeedErrorView(message: Self.message(for: error)) {
                            Task { await model.loadMore() }
                        }
                    } else {
                        // Still paging past muted posts: the ordinary loading state, like the web.
                        ProgressView().tint(Color.baseBrand)
                        Text("Loading posts…")
                            .font(PubkyFont.caption)
                            .foregroundStyle(Color.baseMutedForeground)
                    }
                    Spacer()
                }
                .frame(maxWidth: .infinity)
            } else {
                List {
                    if let error = model.lastError {
                        Text(Self.message(for: error))
                            .font(PubkyFont.caption)
                            .foregroundStyle(Color.baseMutedForeground)
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    }
                    ForEach(displayed) { post in
                        PostCardView(post: post, endpoints: endpoints)
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                            .listRowInsets(EdgeInsets(top: 6, leading: Spacing.s4, bottom: 6, trailing: Spacing.s4))
                            // Page from the last *visible* row: the last loaded one may be hidden (muted).
                            .task { if post.id == visiblePosts.last?.id { await model.loadMore() } }
                    }
                    if model.isLoadingMore {
                        HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    } else if model.pagingError != nil {
                        PagingRetryRow { Task { await model.loadMore() } }
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    }
                    Color.clear.frame(height: bottomInset)
                        .listRowBackground(Color.clear)
                        .listRowSeparator(.hidden)
                }
                .listStyle(.plain)
                .scrollContentBackground(.hidden)
                .refreshable { await model.refresh() }
                .accessibilityIdentifier(AccessibilityID.homeList)
            }
        }
    }

    private var defaultEmptyDetail: String {
        switch model.filter.reach {
        case .network: return "Posts from your network will show up here."
        case .following: return "Posts from people you follow will show up here."
        case .friends: return "Posts from people who follow you back will show up here."
        case .me: return "Your posts will show up here."
        case .all: return "No posts match these filters yet."
        }
    }

    static func message(for error: NexusError) -> String {
        switch error {
        case .network: return "Couldn't reach Pubky. Check your connection and try again."
        case .notFound: return "This content isn't available."
        case .badStatus, .decoding, .encoding, .cancelled: return "Something went wrong loading this. Try again."
        }
    }
}

struct FeedErrorView: View {
    let message: String
    let retry: () -> Void

    var body: some View {
        VStack(spacing: Spacing.s4) {
            Spacer()
            Image(systemName: "wifi.exclamationmark")
                .font(.system(size: 36))
                .foregroundStyle(Color.baseMutedForeground)
            Text(message)
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseMutedForeground)
                .multilineTextAlignment(.center)
                .padding(.horizontal, Spacing.s8)
            Button("Retry", action: retry)
                .buttonStyle(.pubky(.secondary, fullWidth: false))
                .accessibilityIdentifier(AccessibilityID.homeRetryButton)
            Spacer()
        }
        .frame(maxWidth: .infinity)
    }
}

/// Figma "Pubky / Bottombar": round 48pt buttons over a bottom gradient; the active tab uses the
/// secondary fill, the others the outline style; the avatar opens the profile. Compose is the floating
/// "+" of the Home screen (`ComposeButton`), above this bar. Shown on every screen by `MainView`.
struct BottomBar: View {
    enum Tab: Equatable { case home, search, hot, collections, settings, profile }

    let profile: ProfileState
    let endpoints: NexusEndpoints
    let active: Tab?

    /// The profile the viewer saved this session: the avatar and its initial follow it.
    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?
    /// Unread notifications, shown as the brand badge on the avatar (Figma "Bottombar" with count).
    var badge = 0
    let select: (Tab) -> Void

    /// Space the bar occupies above the safe area, for content insets.
    static let height: CGFloat = 48 + Spacing.s3 * 2

    var body: some View {
        HStack(spacing: Spacing.s3) {
            RoundBarButton(icon: .iconHouse, label: "Home", isActive: active == .home) { select(.home) }
            RoundBarButton(icon: .iconSearch, label: "Search", isActive: active == .search) { select(.search) }
            RoundBarButton(icon: .iconFlame, label: "Hot", isActive: active == .hot) { select(.hot) }
            RoundBarButton(icon: .iconLibrary, label: "Collections", isActive: active == .collections) { select(.collections) }
            RoundBarButton(icon: .iconSettings, label: "Settings", isActive: active == .settings) { select(.settings) }
            Button { select(.profile) } label: {
                AvatarView(url: avatarURL, name: name, size: 48, pubky: localProfile?.viewer)
                    .overlay {
                        if active == .profile { Circle().strokeBorder(Color.baseForeground, lineWidth: 2) }
                    }
                    .overlay(alignment: .bottomTrailing) {
                        if badge > 0 {
                            Text(badge > 99 ? "99+" : "\(badge)")
                                .font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                                .foregroundStyle(Color.baseBackground)
                                .padding(.horizontal, 6)
                                .frame(minWidth: 20, minHeight: 20)
                                .background(Color.baseBrand, in: Capsule())
                                .offset(x: 4, y: 2)
                                .accessibilityIdentifier(AccessibilityID.notificationsBadge)
                        }
                    }
            }
            .buttonStyle(.plain)
            .accessibilityLabel(badge > 0 ? "Your profile, \(badge) new notifications" : "Your profile")
            .accessibilityAddTraits(active == .profile ? .isSelected : [])
            .accessibilityIdentifier(AccessibilityID.homeProfileButton)
        }
        .padding(.horizontal, Spacing.s6)
        .padding(.vertical, Spacing.s3)
        .frame(maxWidth: .infinity)
        .background(
            LinearGradient(colors: [Color.baseBackground.opacity(0), Color.baseBackground], startPoint: .top, endPoint: .bottom)
                .padding(.top, -Spacing.s8)
                .ignoresSafeArea(edges: .bottom)
        )
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.bottomBar)
    }

    private var name: String? {
        guard case .loaded(let userProfile) = profile else { return nil }
        guard let localProfile, userProfile.pubky == localProfile.viewer else { return userProfile.name }
        let details = NexusUserDetails(profile: userProfile)
        let shown = localProfile.details(details)
        return shown == details ? userProfile.name : shown.name
    }

    private var avatarURL: URL? {
        if case .loaded(let userProfile) = profile { return userProfile.avatarURL }
        return nil
    }
}

/// Room at the end of a form's scrolling content (Edit profile, Settings) so its last buttons clear the floating bottom
/// bar once scrolled to the end: the shell's inset does not reach the screens in its stack. None while the keyboard is
/// up: the bar is hidden then, and the keyboard is the bottom edge.
struct BottomBarClearance: ViewModifier {
    /// The shell's, which also hides the bar.
    @Environment(KeyboardState.self) private var keyboard: KeyboardState?

    func body(content: Content) -> some View {
        content.padding(.bottom, keyboard?.isVisible == true ? 0 : BottomBar.height)
    }
}

extension View {
    /// `BottomBarClearance`.
    func clearsBottomBar() -> some View {
        modifier(BottomBarClearance())
    }
}

private struct RoundBarButton: View {
    let icon: ImageResource
    let label: String
    var isActive = false
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(icon)
                .resizable()
                .frame(width: 24, height: 24)
                .foregroundStyle(Color.baseForeground)
                .frame(width: 48, height: 48)
                .background(isActive ? Color.baseSecondary : Color.baseForeground.opacity(0.05), in: Circle())
                .overlay {
                    if !isActive { Circle().strokeBorder(Color.baseBorder, lineWidth: 1) }
                }
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
        .accessibilityAddTraits(isActive ? .isSelected : [])
    }
}
