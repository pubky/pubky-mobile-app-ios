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
        switch await repository.cachedUser(pubky) {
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

    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        VStack(spacing: 0) {
            ProfileTabsBar(selected: $model.tab)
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
        switch model.tab {
        case .overview:
            ProfileOverviewView(model: model, endpoints: endpoints, signOut: signOut)
        case .posts:
            titled("Posts by \(displayName)", count: model.user.user?.counts.posts) {
                PostListView(model: model.feed(for: .posts), endpoints: endpoints, emptyTitle: "No posts yet", emptyDetail: model.isOwnProfile ? "Your posts will show up here." : "This account hasn't posted anything yet.")
                    .task { await model.feed(for: .posts).onAppear() }
            }
        case .replies:
            titled("Replies", count: model.user.user?.counts.replies) {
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
            titled("Tagged", count: model.user.user?.counts.tagged) {
                TaggedTabView(user: model.user.user, taggers: model.taggers, endpoints: endpoints)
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

/// Figma "Pro Blocks / Tab Nav Links": equal-width icon tabs, 20pt glyphs, hairline underline
/// (foreground when selected, border otherwise).
struct ProfileTabsBar: View {
    @Binding var selected: ProfileTab

    var body: some View {
        HStack(spacing: 0) {
            ForEach(ProfileTab.allCases) { tab in
                let isSelected = tab == selected
                Button {
                    selected = tab
                } label: {
                    VStack(spacing: 0) {
                        Image(tab.icon)
                            .resizable()
                            .frame(width: 20, height: 20)
                            .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
                            .padding(.vertical, 14)
                            .frame(maxWidth: .infinity)
                        Rectangle().fill(isSelected ? Color.baseForeground : Color.baseBorder).frame(height: 1)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(tab.title)
                .accessibilityIdentifier(AccessibilityID.profileTab(tab))
                .accessibilityAddTraits(isSelected ? [.isSelected] : [])
            }
        }
        .frame(height: 48)
        .background(Color.baseBackground)
    }
}

// MARK: - Overview

/// The Profile tab: header, "Tagged as", links and the latest posts, in one scroll.
private struct ProfileOverviewView: View {
    @Bindable var model: ProfileScreenModel
    let endpoints: NexusEndpoints
    var signOut: (() -> Void)?

    @Environment(\.postLinkHandler) private var linkHandler
    @Environment(\.openURL) private var openURL

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                switch (model.user.user, model.user.phase) {
                case (let user?, _):
                    ProfileHeaderView(user: user, isOwnProfile: model.isOwnProfile, endpoints: endpoints, signOut: signOut)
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
    }

    /// Figma "Pubky / Sidebar / Sections" (Tagged as): tags grouped by who applied them, each with
    /// a search button opening the tag feed, then "See all" switching to the Tagged tab.
    @ViewBuilder
    private func taggedAs(_ user: NexusUser) -> some View {
        if !user.tags.isEmpty {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                SectionTitle(text: "Tagged as")
                let network = user.tags.filter(\.relationship)
                let others = user.tags.filter { !$0.relationship }
                if !network.isEmpty { tagGroup(label: "BY MY NETWORK", tags: Array(network.prefix(3))) }
                if !others.isEmpty { tagGroup(label: network.isEmpty ? "BY OTHERS" : "BY OTHERS", tags: Array(others.prefix(3))) }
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

    private func tagGroup(label: String, tags: [NexusTag]) -> some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            Text(label)
                .font(PubkyFont.label)
                .tracking(1.2)
                .foregroundStyle(Color.baseMutedForeground)
            ForEach(tags, id: \.label) { tag in
                TagSearchRow(tag: tag) { linkHandler.open(.tag(label: tag.label)) }
            }
        }
        .padding(.vertical, Spacing.s1)
    }

    /// Figma "Pubky / Sidebar / Sections" (Links): link icon, title, chevron.
    @ViewBuilder
    private func links(_ user: NexusUser) -> some View {
        let links = (user.details.links ?? []).compactMap { link -> (title: String, url: URL)? in
            guard let url = URL(string: link.url), let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return nil }
            let title = link.title.isEmpty ? (url.host ?? link.url) : link.title
            return (title, url)
        }
        if !links.isEmpty {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                SectionTitle(text: "Links")
                ForEach(links, id: \.url) { link in
                    Button {
                        openURL(link.url)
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
            }
        }
    }

    /// "Posts by {name} (n)" with the first page of posts inline; paging continues in the Posts tab.
    private func latestPosts(_ user: NexusUser) -> some View {
        let feed = model.feed(for: .posts)
        let name = user.details.name.isEmpty ? "Unnamed" : user.details.name
        return VStack(alignment: .leading, spacing: Spacing.s3) {
            SectionTitle(text: "Posts by \(name) (\(user.counts.posts))")
            switch feed.phase {
            case .idle, .loading:
                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(height: 80)
            case .failed(let error):
                Text(PostListView.message(for: error))
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
            case .loaded:
                if feed.posts.isEmpty {
                    Text(model.isOwnProfile ? "Your posts will show up here." : "This account hasn't posted anything yet.")
                        .font(PubkyFont.body)
                        .foregroundStyle(Color.baseMutedForeground)
                } else {
                    LazyVStack(spacing: Spacing.s3) {
                        ForEach(feed.posts) { post in
                            PostCardView(post: post, endpoints: endpoints)
                                .contentShape(Rectangle())
                                .onTapGesture { linkHandler.open(.post(author: post.details.author, id: post.details.id)) }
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
/// Follow), then the status line.
struct ProfileHeaderView: View {
    let user: NexusUser
    let isOwnProfile: Bool
    let endpoints: NexusEndpoints
    var signOut: (() -> Void)?

    @State private var copiedPubky = false

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            HStack(spacing: Spacing.s4) {
                AvatarView(url: user.details.image == nil ? nil : endpoints.avatarURL(pubky: user.details.id, indexedAt: user.details.indexedAt), name: user.details.name, size: 64)
                    .accessibilityIdentifier(AccessibilityID.profileAvatar)
                VStack(alignment: .leading, spacing: Spacing.s1) {
                    Text(user.details.name.isEmpty ? "Unnamed" : user.details.name)
                        .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                        .foregroundStyle(Color.baseForeground)
                        .lineLimit(2)
                        .accessibilityIdentifier(AccessibilityID.profileName)
                    HStack(spacing: Spacing.s3) {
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
                    .lineLimit(1)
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

            HStack(spacing: Spacing.s2) {
                HeaderPill(icon: .iconKeyRound, title: copiedPubky ? "Copied" : user.details.id.shortPubky.uppercased()) {
                    UIPasteboard.general.string = user.details.id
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

            HStack(spacing: Spacing.s3) {
                if isOwnProfile {
                    HeaderPill(icon: .iconPencil, title: "Edit profile", action: nil)
                        .accessibilityLabel("Edit profile (coming soon)")
                    if let signOut {
                        HeaderPill(icon: .iconLogOut, title: "Sign out", action: signOut)
                            .accessibilityIdentifier(AccessibilityID.profileSignOutButton)
                    }
                } else {
                    HeaderPill(icon: user.relationship.following ? .iconUserRoundCheck : .iconUserRoundPlus, title: user.relationship.following ? "Following" : "Follow", action: nil)
                        .accessibilityLabel(user.relationship.following ? "Following (coming soon)" : "Follow (coming soon)")
                }
            }

            if let status = user.details.status, !status.isEmpty {
                Text(status)
                    .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    .lineLimit(1)
                    .frame(height: 32)
            }
        }
    }

    private var profileURL: URL {
        URL(string: "https://pubky.app/profile/\(user.details.id)") ?? endpoints.configuration.nexusURL
    }
}

/// Figma header "Button": 32pt secondary pill, 16pt icon, `text-xs/bold` label, stretching to share
/// the row. `action == nil` renders the pill disabled (writes that are not available yet).
private struct HeaderPill: View {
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

    static func label(icon: ImageResource, title: String) -> some View {
        HStack(spacing: Spacing.s2) {
            Image(icon).resizable().frame(width: 16, height: 16)
            Text(title)
                .font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                .lineLimit(1)
        }
        .foregroundStyle(Color.baseSecondaryForeground)
        .padding(.horizontal, 14)
        .frame(maxWidth: .infinity)
        .frame(height: 32)
        .background(Color.baseSecondary, in: Capsule())
        .shadow(color: Color.baseBackground.opacity(0.2), radius: 1, y: 1)
    }
}

/// Figma "Pubky / Search tag": the tag chip plus a 32pt secondary circle with a search glyph.
private struct TagSearchRow: View {
    let tag: NexusTag
    let open: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s2) {
            TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: tag.relationship, onTap: open)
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
                Image(user.relationship.following ? .iconCheck : .iconUserRoundPlus)
                    .resizable()
                    .frame(width: 20, height: 20)
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .frame(width: 32, height: 32)
                    .background(Color.baseSecondary, in: Circle())
                    .opacity(0.5)
                    .accessibilityLabel(user.relationship.following ? "Following (coming soon)" : "Follow (coming soon)")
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
    @Bindable var taggers: TaggersModel
    let endpoints: NexusEndpoints

    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        Group {
            if let user {
                if user.tags.isEmpty {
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
                        ForEach(user.tags, id: \.label) { tag in
                            HStack(alignment: .center, spacing: Spacing.s3) {
                                TagSearchRow(tag: tag) { linkHandler.open(.tag(label: tag.label)) }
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
                                                size: 28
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
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                            .listRowInsets(EdgeInsets(top: Spacing.s1, leading: Spacing.s4, bottom: Spacing.s1, trailing: Spacing.s4))
                        }
                    }
                    .listStyle(.plain)
                    .scrollContentBackground(.hidden)
                    .task(id: user.tags.flatMap(\.taggers)) {
                        await taggers.load(ids: user.tags.flatMap { $0.taggers.prefix(5) })
                    }
                }
            } else {
                VStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }.frame(maxWidth: .infinity)
            }
        }
        .accessibilityIdentifier(AccessibilityID.profileTaggedList)
    }

    private func name(for tagger: String) -> String {
        taggers.taggers[tagger].map { $0.name.isEmpty ? "Unnamed" : $0.name } ?? tagger.shortPubky
    }
}
