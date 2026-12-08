import SwiftUI

/// Header state for a profile: `v0/user/{id}` with the viewer's relationship.
@MainActor
@Observable
final class UserProfileModel {
    let pubky: String
    private(set) var user: NexusUser?
    private(set) var phase: LoadPhase = .idle

    private let repository: NexusRepository
    private let viewer: String

    init(repository: NexusRepository, pubky: String, viewer: String) {
        self.repository = repository
        self.pubky = pubky
        self.viewer = viewer
    }

    func load() async {
        guard case .idle = phase else { return }
        switch await repository.cachedUser(pubky, viewer: viewer) {
        case .fresh(let cached):
            user = cached
            phase = .loaded
            return
        case .stale(let cached):
            user = cached
            phase = .loaded
        case .miss:
            phase = .loading
        }
        await fetch()
    }

    func retry() async {
        phase = .loading
        await fetch()
    }

    private func fetch() async {
        do {
            user = try await repository.fetchUser(pubky, viewer: viewer)
            phase = .loaded
        } catch {
            if user == nil { phase = .failed(error) }
        }
    }
}

/// Figma "Profile User - 375px" and its Followers / Following siblings: an icon tab bar under the
/// navigation bar, then the tab's content. The Profile tab is the overview (header, "Tagged as",
/// links, latest posts); the others are titled lists. One screen serves every pubky; the signed-in
/// user's own profile swaps Follow for Edit profile and Sign out.
struct UserProfileView: View {
    @Bindable var model: ProfileScreenModel
    let endpoints: NexusEndpoints
    var signOut: (() -> Void)?
    /// Opens Edit profile from the own profile; nil keeps its buttons disabled ("coming soon").
    var editProfile: (() -> Void)?

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?

    var body: some View {
        VStack(spacing: 0) {
            IconTabsBar(tabs: ProfileTab.tabs(isOwnProfile: model.isOwnProfile), selected: $model.tab, icon: \.icon, title: \.title) { AccessibilityID.profileTab($0) }
            content
                .id(model.tab)
        }
        .background(Color.baseBackground)
        .navigationTitle(model.isOwnProfile ? "You" : (model.user.user?.details.name ?? "Profile"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        .task { await model.user.load() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(model.isOwnProfile ? AccessibilityID.profileScreen : AccessibilityID.userProfileScreen)
    }

    private var displayName: String {
        let name = model.user.user?.details.name ?? ""
        return name.isEmpty ? "Unnamed" : name
    }

    // MARK: Tab content

    @ViewBuilder
    private var content: some View {
        // The viewer's own counts include what they just published and leave out what they just deleted.
        let counts = model.user.user.map { model.displayedCounts($0.counts, localPosts: localPosts, deletedPosts: deletedPosts) }
        switch model.tab {
        case .notifications:
            if let notifications = model.notifications {
                NotificationsView(model: notifications, endpoints: endpoints)
            } else {
                ProfileOverviewView(model: model, endpoints: endpoints, signOut: signOut, editProfile: editProfile)
            }
        case .overview:
            ProfileOverviewView(model: model, endpoints: endpoints, signOut: signOut, editProfile: editProfile)
        case .posts:
            titled("Posts by \(displayName)", count: counts?.posts) {
                PostListView(model: model.feed(for: .posts), endpoints: endpoints, emptyTitle: "No posts yet", emptyDetail: model.isOwnProfile ? "Your posts will show up here." : "This account hasn't posted anything yet.")
                    .task { await model.feed(for: .posts).onAppear() }
            }
        case .replies:
            titled("Replies", count: counts?.replies) {
                PostListView(model: model.feed(for: .replies), endpoints: endpoints, emptyTitle: "No replies yet", emptyDetail: model.isOwnProfile ? "Your replies will show up here." : "This account hasn't replied to anything yet.")
                    .task { await model.feed(for: .replies).onAppear() }
            }
        case .collections:
            titled("Collections", count: model.user.user?.counts.collections) {
                PostListView(model: model.feed(for: .collections), endpoints: endpoints, emptyTitle: "No collections yet", emptyDetail: model.isOwnProfile ? "Your collections will show up here." : "This account hasn't published any collections yet.")
                    .task { await model.feed(for: .collections).onAppear() }
            }
        case .followers:
            titled("Followers", count: model.user.user?.counts.followers) {
                UserListView(model: model.list(for: .followers, tab: .followers), endpoints: endpoints, emptyTitle: "No followers yet", emptyDetail: model.isOwnProfile ? "People who follow you will show up here." : "Nobody follows this account yet.")
            }
        case .following:
            titled("Following", count: model.user.user?.counts.following) {
                UserListView(model: model.list(for: .following, tab: .following), endpoints: endpoints, emptyTitle: "Not following anyone", emptyDetail: model.isOwnProfile ? "People you follow will show up here." : "This account doesn't follow anyone yet.")
            }
        case .friends:
            titled("Friends", count: model.user.user?.counts.friends) {
                UserListView(model: model.list(for: .friends, tab: .friends), endpoints: endpoints, emptyTitle: "No friends yet", emptyDetail: "Friends are people who follow each other.")
            }
        case .tagged:
            titled("Tagged", count: model.user.user?.counts.uniqueTags) {
                TaggedTabView(user: model.user.user, tags: model.tags, taggers: model.taggers, endpoints: endpoints)
            }
        }
    }

    /// Figma "Typography / H5" list title, e.g. "Followers (115)".
    private func titled(_ title: String, count: Int?, @ViewBuilder content: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            SectionTitle(text: count.map { "\(title) (\($0))" } ?? title)
                .padding(.horizontal, Spacing.s4)
                .padding(.top, Spacing.s6)
            content()
        }
    }
}

/// One row of a profile's Links section (web `ProfilePageLinks`): its title and what it opens.
struct ProfileLinkRow: Equatable, Sendable {
    /// What the section says when no row is left (web copy).
    static let emptyMessage = "No links added yet."

    let title: String
    let url: URL

    /// A row for each link the web would open (`ProfileFormRules.isAllowedLinkURL`: http(s) with a host, `mailto:`,
    /// `tel:`; the URL trimmed), in their order, duplicates kept. A link without a title is titled by its host, else
    /// its URL, so the row is never blank (the web shows the empty title).
    static func rows(_ links: [NexusUserDetails.Link]?) -> [ProfileLinkRow] {
        (links ?? []).compactMap { link -> ProfileLinkRow? in
            let value = ProfileFormRules.trimmed(link.url)
            guard ProfileFormRules.isAllowedLinkURL(value), let url = URL(string: value) else { return nil }
            return ProfileLinkRow(title: link.title.isEmpty ? (url.host ?? value) : link.title, url: url)
        }
    }
}

/// `text-2xl/light` muted section heading.
struct SectionTitle: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.custom(PubkyFont.Family.light, size: 24, relativeTo: .title2))
            .foregroundStyle(Color.baseMutedForeground)
            .lineLimit(1)
            .accessibilityAddTraits(.isHeader)
    }
}

// MARK: - Overview

/// The Profile tab: header, "Tagged as", links and the latest posts, in one scroll.
private struct ProfileOverviewView: View {
    @Bindable var model: ProfileScreenModel
    let endpoints: NexusEndpoints
    var signOut: (() -> Void)?
    var editProfile: (() -> Void)?

    @Environment(\.openURL) private var openURL
    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(LocalPostsModel.self) private var localPosts: LocalPostsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                switch (model.user.user, model.user.phase) {
                case (let nexusUser?, _):
                    let user = shown(nexusUser)
                    ProfileHeaderView(user: user, isOwnProfile: model.isOwnProfile, endpoints: endpoints, signOut: signOut, editProfile: editProfile)
                    taggedAs(user)
                    links(user)
                    latestPosts(user)
                case (nil, .failed(let error)):
                    VStack(spacing: Spacing.s3) {
                        Text(PostListView.message(for: error))
                            .font(PubkyFont.caption)
                            .foregroundStyle(Color.baseMutedForeground)
                            .multilineTextAlignment(.center)
                        Button("Retry") { Task { await model.user.retry() } }
                            .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
                            .accessibilityIdentifier(AccessibilityID.profileRetryButton)
                        if model.isOwnProfile, let signOut {
                            Button("Sign out", action: signOut)
                                .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
                                .accessibilityIdentifier(AccessibilityID.profileSignOutButton)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, Spacing.s8)
                default:
                    HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                        .frame(height: 120)
                }
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.top, Spacing.s6)
            .padding(.bottom, Spacing.s8)
        }
        .refreshable { await model.user.retry(); await model.feed(for: .posts).refresh() }
        .task { await model.feed(for: .posts).onAppear() }
        // Forget the local copies Nexus now returns (here, not in `body`: it changes observable state).
        .onChange(of: model.feed(for: .posts).posts, initial: true) { _, posts in
            localPosts?.reconcile(with: posts)
            deletedPosts?.reconcile(with: posts)
        }
    }

    /// Figma "Pubky / Sidebar / Sections" (Tagged as): the profile's tags, tappable to add or remove
    /// the viewer's own, a "+" to add a new one, then "See all" switching to the Tagged tab.
    @ViewBuilder
    private func taggedAs(_ user: NexusUser) -> some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            SectionTitle(text: "Tagged as")
            TagsEditor(uri: SocialWriteService.profileURI(user.details.id), nexusTags: user.tags, limit: 6)
            if !user.tags.isEmpty {
                Button {
                    model.tab = .tagged
                } label: {
                    Label { Text("See all") } icon: { Image(.iconTag).resizable() }
                }
                .buttonStyle(.pubky(.outline, size: .small))
                .accessibilityIdentifier(AccessibilityID.profileSeeAllTags)
            }
        }
    }

    /// `user` with the profile the viewer saved this session laid over their details (name, bio, links, image): what
    /// Nexus will show once it catches up.
    private func shown(_ user: NexusUser) -> NexusUser {
        guard let localProfile else { return user }
        let details = localProfile.details(user.details)
        guard details != user.details else { return user }
        return NexusUser(details: details, counts: user.counts, tags: user.tags, relationship: user.relationship, socialGraphStatus: user.socialGraphStatus)
    }

    /// Figma "Pubky / Sidebar / Sections" (Links), web `ProfilePageLinks`: link icon, title, chevron for each of
    /// `ProfileLinkRow.rows`, `ProfileLinkRow.emptyMessage` when there are none, and on the viewer's own profile
    /// "Add Link", which opens Edit profile.
    @ViewBuilder
    private func links(_ user: NexusUser) -> some View {
        let links = ProfileLinkRow.rows(user.details.links)
        VStack(alignment: .leading, spacing: Spacing.s2) {
            SectionTitle(text: "Links")
            // By position, as the web: two links may share a URL.
            ForEach(Array(links.enumerated()), id: \.offset) { _, link in
                Button {
                    open(link.url)
                } label: {
                    HStack(spacing: Spacing.s4) {
                        HStack(spacing: 10) {
                            Image(.iconLink).resizable().frame(width: 16, height: 16)
                                .foregroundStyle(Color.baseMutedForeground)
                            Text(link.title)
                                .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                                .foregroundStyle(Color.baseSecondaryForeground)
                                .lineLimit(1)
                            Spacer(minLength: 0)
                        }
                        Image(.iconChevronRight).resizable().frame(width: 16, height: 16)
                            .foregroundStyle(Color.baseMutedForeground)
                    }
                    .frame(minHeight: 24)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Open \(link.title)")
            }
            if links.isEmpty {
                Text(ProfileLinkRow.emptyMessage)
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseMutedForeground)
            }
            if model.isOwnProfile, let editProfile {
                Button(action: editProfile) {
                    Label { Text("Add Link") } icon: { Image(.iconLink).resizable() }
                }
                .buttonStyle(.pubky(.outline, size: .small))
                .padding(.top, Spacing.s2)
                .accessibilityIdentifier(AccessibilityID.profileAddLink)
            }
        }
    }

    /// A pubky.app link to a profile or a post opens that screen in the app (`ExternalLinkPolicy.appScreen`); any other
    /// pubky.app link, and `mailto:` and `tel:`, open straight away, as on the web (`bypassesConfirmation`). Every other
    /// link goes through the app's `openURL` (the "Leave Pubky?" prompt when it is on), which lets nothing else through.
    private func open(_ url: URL) {
        if let screen = ExternalLinkPolicy.appScreen(for: url) {
            linkHandler.open(screen)
        } else if ExternalLinkPolicy.bypassesConfirmation(url) {
            UIApplication.shared.open(url)
        } else {
            openURL(url)
        }
    }

    /// "Posts by {name} (n)" with the first page of posts inline; paging continues in the Posts tab.
    private func latestPosts(_ user: NexusUser) -> some View {
        let feed = model.feed(for: .posts)
        let name = user.details.name.isEmpty ? "Unnamed" : user.details.name
        return VStack(alignment: .leading, spacing: Spacing.s3) {
            SectionTitle(text: "Posts by \(name) (\(model.displayedCounts(user.counts, localPosts: localPosts, deletedPosts: deletedPosts).posts))")
            switch feed.phase {
            case .idle, .loading:
                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 80)
            case .failed(let error):
                Text(PostListView.message(for: error))
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
            case .loaded:
                // The viewer's own profile also shows what they published that Nexus has not returned yet.
                let listed = (model.isOwnProfile ? localPosts?.ownRootPosts(excluding: feed.posts) ?? [] : []) + feed.posts
                let posts = deletedPosts?.visible(listed) ?? listed
                if posts.isEmpty {
                    Text(model.isOwnProfile ? "Your posts will show up here." : "This account hasn't posted anything yet.")
                        .font(PubkyFont.body)
                        .foregroundStyle(Color.baseMutedForeground)
                } else {
                    LazyVStack(spacing: Spacing.s3) {
                        ForEach(posts) { post in
                            PostCardView(post: post, endpoints: endpoints)
                        }
                    }
                    if !feed.reachedEnd {
                        Button("See all posts") { model.tab = .posts }
                            .buttonStyle(.pubky(.outline, size: .small))
                    }
                }
            }
        }
    }
}

/// Figma "Pubky / Profile / Header": 64pt avatar, `text-2xl/bold` name, short pubky and follower
/// count, bio, then 32pt secondary pills (copy pubky, profile link, and Edit profile / Sign out or
/// Follow), then the status line; on the own profile, the status picker's button.
struct ProfileHeaderView: View {
    let user: NexusUser
    let isOwnProfile: Bool
    let endpoints: NexusEndpoints
    var signOut: (() -> Void)?
    /// Nil: the disabled "Edit profile (coming soon)" pill.
    var editProfile: (() -> Void)?

    @State private var copiedPubky = false
    @State private var choosingStatus = false
    @State private var zoomingAvatar = false
    @Environment(PreferencesModel.self) private var preferences: PreferencesModel?
    @Environment(ProfileStatusModel.self) private var statusModel: ProfileStatusModel?
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    #if DEBUG
    /// The UI tests' hook on the avatar, which makes it a VoiceOver element. Release keeps the picture hidden: the
    /// button around it is the element, with its own label.
    private static let avatarAccessibilityID: String? = AccessibilityID.profileAvatar
    #else
    private static let avatarAccessibilityID: String? = nil
    #endif

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            AdaptiveStack(spacing: Spacing.s4) {
                // Web `ProfilePageHeader`: on any profile, with a picture or not, a tap enlarges the avatar.
                Button {
                    zoomingAvatar = true
                } label: {
                    AvatarView(
                        url: avatarURL,
                        name: user.details.name,
                        size: 64,
                        pubky: user.details.id,
                        accessibilityID: Self.avatarAccessibilityID,
                        // The web's `alt`: the person's name.
                        accessibilityName: displayName
                    )
                }
                .buttonStyle(.plain)
                .accessibilityLabel(displayName)
                .accessibilityHint("Opens the picture")
                .fullScreenCover(isPresented: $zoomingAvatar) {
                    AvatarZoomView(url: avatarURL, name: user.details.name, pubky: user.details.id, accessibilityName: displayName)
                }
                VStack(alignment: .leading, spacing: Spacing.s1) {
                    Text(displayName)
                        .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                        .foregroundStyle(Color.baseForeground)
                        .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 2)
                        .accessibilityIdentifier(AccessibilityID.profileName)
                    AdaptiveStack(spacing: Spacing.s3) {
                        Text(user.details.id.shortPubky.uppercased())
                            .accessibilityIdentifier(AccessibilityID.profilePubky)
                            .accessibilityLabel("Pubky \(user.details.id)")
                        HStack(spacing: Spacing.s1) {
                            Image(.iconUsersRound).resizable().frame(width: 16, height: 16)
                            Text("\(user.counts.followers) FOLLOWERS")
                        }
                    }
                    .font(PubkyFont.label)
                    .tracking(1.2)
                    .foregroundStyle(Color.baseMutedForeground)
                    if !isOwnProfile, user.relationship.followedBy {
                        Text("FOLLOWS YOU")
                            .font(PubkyFont.label)
                            .tracking(1.2)
                            .foregroundStyle(Color.baseMutedForeground)
                    }
                }
            }

            if !user.details.bio.isEmpty {
                PostTextView(content: user.details.bio, lineLimit: 8)
            }

            AdaptiveStack(spacing: Spacing.s2) {
                HeaderPill(icon: .iconKeyRound, title: copiedPubky ? "Copied" : user.details.id.shortPubky.uppercased()) {
                    UIPasteboard.general.string = user.details.id.prefixedPubky
                    copiedPubky = true
                    Task { try? await Task.sleep(for: .seconds(1.5)); copiedPubky = false }
                }
                .accessibilityLabel("Copy pubky")
                ShareLink(item: profileURL) {
                    HeaderPill.label(icon: .iconLink, title: "Profile link")
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Share profile link")
            }

            AdaptiveStack(spacing: Spacing.s3) {
                if isOwnProfile {
                    if let editProfile {
                        HeaderPill(icon: .iconPencil, title: "Edit profile", action: editProfile)
                            .accessibilityIdentifier(AccessibilityID.profileEditProfile)
                    } else {
                        HeaderPill(icon: .iconPencil, title: "Edit profile", action: nil)
                            .accessibilityLabel("Edit profile (coming soon)")
                    }
                    if let signOut {
                        HeaderPill(icon: .iconLogOut, title: "Sign out", action: signOut)
                            .accessibilityIdentifier(AccessibilityID.profileSignOutButton)
                    }
                } else {
                    FollowButton(target: user.details.id, nexusFollowing: user.relationship.following, shape: .pill)
                    if let preferences {
                        let muted = preferences.isMuted(user.details.id)
                        HeaderPill(icon: .iconMegaphoneOff, title: muted ? "Unmute" : "Mute") {
                            preferences.setMuted(user.details.id, !muted)
                        }
                        .accessibilityIdentifier(AccessibilityID.profileMuteButton)
                    }
                }
            }

            if isOwnProfile, FeatureFlags.profileStatus, let statusModel {
                let shown = statusModel.shown(user.details)
                StatusPickerButton(status: shown, isOpen: choosingStatus) { choosingStatus = true }
                    .sheet(isPresented: $choosingStatus) {
                        StatusPickerSheet(current: shown) { choice in
                            choosingStatus = false
                            statusModel.set(choice, over: user.details.indexedAt)
                        }
                    }
            } else if let line = ProfileStatus.line(user.details.status) {
                Text(line)
                    .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(minHeight: 32)
            }
        }
    }

    private var profileURL: URL {
        URL(string: "https://pubky.app/profile/\(user.details.id)") ?? endpoints.configuration.nexusURL
    }

    private var avatarURL: URL? {
        user.details.image == nil ? nil : endpoints.avatarURL(pubky: user.details.id, indexedAt: user.details.indexedAt)
    }

    private var displayName: String {
        user.details.name.isEmpty ? "Unnamed" : user.details.name
    }
}

/// Figma header "Button": 32pt secondary pill, 16pt icon, `text-xs/bold` label, stretching to share
/// the row. `action == nil` renders the pill disabled (writes that are not available yet). Edit profile's header
/// reuses it for the pubky.
struct HeaderPill: View {
    let icon: ImageResource
    let title: String
    let action: (() -> Void)?

    var body: some View {
        Button {
            action?()
        } label: {
            Self.label(icon: icon, title: title)
        }
        .buttonStyle(.plain)
        .disabled(action == nil)
        .opacity(action == nil ? 0.5 : 1)
    }

    /// 32pt at the default size; the label wraps and the pill grows with it at larger ones.
    static func label(icon: ImageResource, title: String) -> some View {
        HStack(spacing: Spacing.s2) {
            Image(icon).resizable().frame(width: 16, height: 16)
            Text(title)
                .font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                .multilineTextAlignment(.leading)
        }
        .foregroundStyle(Color.baseSecondaryForeground)
        .padding(.horizontal, 14)
        .padding(.vertical, Spacing.s2)
        .frame(maxWidth: .infinity)
        .frame(minHeight: 32)
        .background(Color.baseSecondary, in: Capsule())
        .shadow(color: Color.baseBackground.opacity(0.2), radius: 1, y: 1)
    }
}

/// A row that shares its width between its children at the default text size and stacks them at the accessibility
/// sizes, where half the width cannot hold a label.
private struct AdaptiveStack<Content: View>: View {
    let spacing: CGFloat
    @ViewBuilder var content: Content

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: spacing))
            : AnyLayout(HStackLayout(spacing: spacing))
        layout { content }
    }
}

/// Figma "Pubky / Search tag": the tag chip (toggles the viewer's tag when `toggle` is given,
/// otherwise opens the feed) plus a 32pt secondary circle with a search glyph opening the feed.
private struct TagSearchRow: View {
    let tag: NexusTag
    var toggle: (() -> Void)? = nil
    let open: () -> Void

    @Environment(TagModel.self) private var tagModel: TagModel?

    var body: some View {
        let highlighted = tagModel.map { tag.isTagged(by: $0.pubky) } ?? tag.relationship
        HStack(spacing: Spacing.s2) {
            TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: highlighted, onTap: toggle ?? open)
                .accessibilityIdentifier(AccessibilityID.tagChip(tag.label))
            Button(action: open) {
                Image(.iconSearch)
                    .resizable()
                    .frame(width: 16, height: 16)
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .frame(width: 32, height: 32)
                    .background(Color.baseSecondary, in: Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Search #\(tag.label)")
        }
    }
}

/// One tag and who applied it (web `TaggedItem`): the chip and its search button, then up to five taggers' avatars and
/// "+N". Tapping a tagger opens their profile.
struct TaggedTagRow: View {
    let tag: NexusTag
    /// Toggles the viewer's tag; nil makes the chip open the tag feed.
    let toggle: (() -> Void)?
    let taggers: TaggersModel
    let endpoints: NexusEndpoints

    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        HStack(alignment: .center, spacing: Spacing.s3) {
            TagSearchRow(tag: tag, toggle: toggle) { linkHandler.open(.tag(label: tag.label)) }
            Spacer(minLength: 0)
            HStack(spacing: -8) {
                ForEach(tag.taggers.prefix(5), id: \.self) { tagger in
                    Button {
                        linkHandler.open(.profile(pubky: tagger))
                    } label: {
                        let details = taggers.taggers[tagger]
                        AvatarView(
                            url: details?.image == nil ? nil : endpoints.avatarURL(pubky: tagger, indexedAt: details?.indexedAt ?? 0),
                            name: details?.name ?? tagger,
                            size: 28,
                            pubky: tagger
                        )
                        .overlay(Circle().strokeBorder(Color.baseBackground, lineWidth: 2))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Open profile of \(name(for: tagger))")
                }
                if tag.taggersCount > 5 {
                    Text("+\(tag.taggersCount - 5)")
                        .font(PubkyFont.label)
                        .foregroundStyle(Color.baseMutedForeground)
                        .padding(.leading, Spacing.s3)
                }
            }
        }
    }

    private func name(for tagger: String) -> String {
        taggers.taggers[tagger].map { $0.name.isEmpty ? "Unnamed" : $0.name } ?? tagger.shortPubky
    }
}

// MARK: - Lists

/// Followers / following / friends: paged Figma "Pubky / Users / Details" cards.
struct UserListView: View {
    @Bindable var model: UserListModel
    let endpoints: NexusEndpoints
    let emptyTitle: String
    let emptyDetail: String

    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        Group {
            switch model.phase {
            case .idle, .loading:
                VStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(maxWidth: .infinity)
            case .failed(let error):
                FeedErrorView(message: PostListView.message(for: error)) { Task { await model.refresh() } }
            case .loaded:
                if model.users.isEmpty {
                    VStack(spacing: Spacing.s3) {
                        Spacer()
                        Text(emptyTitle).font(PubkyFont.heading).foregroundStyle(Color.baseForeground)
                        Text(emptyDetail)
                            .font(PubkyFont.body)
                            .foregroundStyle(Color.baseMutedForeground)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, Spacing.s8)
                        Spacer()
                    }
                    .frame(maxWidth: .infinity)
                } else {
                    List {
                        ForEach(model.users, id: \.details.id) { user in
                            UserCardView(user: user, endpoints: endpoints) {
                                linkHandler.open(.profile(pubky: user.details.id))
                            } openTag: { label in
                                linkHandler.open(.tag(label: label))
                            }
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                            .listRowInsets(EdgeInsets(top: 6, leading: Spacing.s4, bottom: 6, trailing: Spacing.s4))
                            .task { await model.loadMoreIfNeeded(currentItem: user) }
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
                    }
                    .listStyle(.plain)
                    .scrollContentBackground(.hidden)
                    .refreshable { await model.refresh() }
                }
            }
        }
        .task { await model.onAppear() }
        .accessibilityIdentifier(AccessibilityID.profileUserList)
    }
}

/// The row at the end of a list whose next page failed to load. The list is not over: tapping asks again (so does
/// the last row coming back on screen).
struct PagingRetryRow: View {
    let retry: () -> Void

    var body: some View {
        VStack(spacing: Spacing.s2) {
            Text("Couldn't load more.")
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
            Button("Try again", action: retry)
                .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
        }
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        .padding(.vertical, Spacing.s3)
    }
}

/// Figma "Pubky / Users / Details": card with the user row, TAGS / POSTS stats, their top tags and
/// a follow button (check when the viewer already follows them).
struct UserCardView: View {
    let user: NexusUser
    let endpoints: NexusEndpoints
    let open: () -> Void
    let openTag: (String) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            HStack(alignment: .top, spacing: Spacing.s2) {
                UserRow(user: user.details, endpoints: endpoints, showsFollowButton: false, open: open)
                HStack(spacing: Spacing.s3) {
                    stat("TAGS", user.counts.tagged)
                    stat("POSTS", user.counts.posts)
                }
            }
            HStack(alignment: .center, spacing: Spacing.s3) {
                FlowLayout(spacing: Spacing.s2) {
                    ForEach(user.tags.prefix(2), id: \.label) { tag in
                        TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: tag.relationship) { openTag(tag.label) }
                    }
                }
                Spacer(minLength: 0)
                FollowButton(target: user.details.id, nexusFollowing: user.relationship.following)
            }
        }
        .padding(Spacing.s6)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
    }

    private func stat(_ label: String, _ value: Int) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(label)
                .font(PubkyFont.label)
                .tracking(1.2)
                .foregroundStyle(Color.baseMutedForeground)
            Text("\(value)")
                .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                .foregroundStyle(Color.baseForeground)
        }
    }
}

/// Tags applied to this profile with who applied them (web `ProfileTagged`). Tapping a tag or its
/// search button opens the tag feed; tapping a tagger opens their profile. Adding tags is a write.
struct TaggedTabView: View {
    let user: NexusUser?
    /// The profile's tags a page at a time; the user view carries only the first five.
    let tags: ProfileTagsModel
    @Bindable var taggers: TaggersModel
    let endpoints: NexusEndpoints

    @Environment(TagModel.self) private var tagModel: TagModel?

    /// Nexus's tags: the user view's five until the first page arrives.
    private func nexusTags(_ user: NexusUser) -> [NexusTag] {
        tags.hasLoaded ? tags.tags : user.tags
    }

    private func mergedTags(_ user: NexusUser) -> [NexusTag] {
        tagModel?.tags(for: SocialWriteService.profileURI(user.details.id), nexus: nexusTags(user)) ?? nexusTags(user)
    }

    var body: some View {
        Group {
            if let user {
                if nexusTags(user).isEmpty {
                    VStack(spacing: Spacing.s3) {
                        Spacer()
                        Text("No tags yet").font(PubkyFont.heading).foregroundStyle(Color.baseForeground)
                        Text("Tags people add to this profile will show up here.")
                            .font(PubkyFont.body)
                            .foregroundStyle(Color.baseMutedForeground)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, Spacing.s8)
                        Spacer()
                    }
                    .frame(maxWidth: .infinity)
                } else {
                    List {
                        ForEach(mergedTags(user), id: \.label) { tag in
                            TaggedTagRow(
                                tag: tag,
                                toggle: tagModel == nil ? nil : {
                                    let viewerRel = tagModel.flatMap { tm in
                                        nexusTags(user).first { $0.label == tag.label }?.isTagged(by: tm.pubky)
                                    } ?? false
                                    Task { await tagModel?.toggle(uri: SocialWriteService.profileURI(user.details.id), label: tag.label, nexusRelationship: viewerRel) }
                                },
                                taggers: taggers,
                                endpoints: endpoints
                            )
                                .listRowBackground(Color.clear)
                                .listRowSeparator(.hidden)
                                .listRowInsets(EdgeInsets(top: Spacing.s1, leading: Spacing.s4, bottom: Spacing.s1, trailing: Spacing.s4))
                                .task { await tags.loadMoreIfNeeded(currentLabel: tag.label) }
                        }
                        if tags.isLoadingMore && tags.hasLoaded {
                            HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                                .listRowBackground(Color.clear)
                                .listRowSeparator(.hidden)
                        } else if tags.pagingError != nil {
                            PagingRetryRow { Task { await tags.loadMore() } }
                                .listRowBackground(Color.clear)
                                .listRowSeparator(.hidden)
                        }
                    }
                    .listStyle(.plain)
                    .scrollContentBackground(.hidden)
                    .task(id: nexusTags(user).flatMap(\.taggers)) {
                        await taggers.load(ids: nexusTags(user).flatMap { $0.taggers.prefix(5) })
                    }
                }
            } else {
                VStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(maxWidth: .infinity)
            }
        }
        .task(id: user?.details.id) {
            if user != nil { await tags.onAppear() }
        }
        .accessibilityIdentifier(AccessibilityID.profileTaggedList)
    }
}
