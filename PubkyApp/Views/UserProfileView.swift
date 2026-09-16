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

/// One profile for everyone, like the web's `/profile/[pubky]`: header, tabs with counts, and the
/// tab's content. The signed-in user's own profile swaps Follow for Edit profile and Sign out.
struct UserProfileView: View {
    @Bindable var model: ProfileScreenModel
    let endpoints: NexusEndpoints
    var signOut: (() -> Void)?

    @Environment(\.postLinkHandler) private var linkHandler

    var body: some View {
        VStack(spacing: 0) {
            header
                .padding(.horizontal, Spacing.s4)
                .padding(.vertical, Spacing.s4)
            ProfileTabsBar(selected: $model.tab, counts: model.user.user?.counts)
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

    // MARK: Header

    @ViewBuilder
    private var header: some View {
        if let user = model.user.user {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                HStack(spacing: Spacing.s3) {
                    AvatarView(url: user.details.image == nil ? nil : endpoints.avatarURL(pubky: user.details.id, indexedAt: user.details.indexedAt), name: user.details.name, size: 64)
                        .accessibilityIdentifier(AccessibilityID.profileAvatar)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(user.details.name.isEmpty ? "Unnamed" : user.details.name)
                            .font(PubkyFont.heading)
                            .foregroundStyle(Color.baseForeground)
                            .lineLimit(2)
                            .accessibilityIdentifier(AccessibilityID.profileName)
                        Text(user.details.id)
                            .font(PubkyFont.label)
                            .foregroundStyle(Color.baseMutedForeground)
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .textSelection(.enabled)
                            .accessibilityIdentifier(AccessibilityID.profilePubky)
                        if !model.isOwnProfile, user.relationship.followedBy {
                            Text("Follows you")
                                .font(PubkyFont.label)
                                .tracking(1.2)
                                .foregroundStyle(Color.baseMutedForeground)
                                .padding(.horizontal, Spacing.s2)
                                .padding(.vertical, 2)
                                .background(Color.baseSecondary, in: Capsule())
                                .padding(.top, 2)
                        }
                    }
                }
                if !user.details.bio.isEmpty {
                    PostTextView(content: user.details.bio, lineLimit: 6)
                }
                if let status = user.details.status, !status.isEmpty {
                    Text(status)
                        .font(PubkyFont.caption)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(2)
                }
                actions(for: user)
            }
        } else {
            switch model.user.phase {
            case .failed(let error):
                VStack(spacing: Spacing.s2) {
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
            default:
                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                    .frame(height: 64)
            }
        }
    }

    /// Edit profile and Follow are homeserver writes; they ship once the specs/FFI write path lands.
    @ViewBuilder
    private func actions(for user: NexusUser) -> some View {
        HStack(spacing: Spacing.s2) {
            if model.isOwnProfile {
                Button {
                } label: {
                    Label { Text("Edit profile") } icon: { Image(.iconUserRound).resizable() }
                }
                .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
                .disabled(true)
                .accessibilityLabel("Edit profile (coming soon)")
                if let signOut {
                    Button("Sign out", action: signOut)
                        .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
                        .accessibilityIdentifier(AccessibilityID.profileSignOutButton)
                }
            } else {
                Button {
                } label: {
                    Label {
                        Text(user.relationship.following ? "Following" : "Follow")
                    } icon: {
                        Image(user.relationship.following ? .iconUserRound : .iconUserRoundPlus).resizable()
                    }
                }
                .buttonStyle(.pubky(.outline, size: .small, fullWidth: false))
                .disabled(true)
                .accessibilityLabel(user.relationship.following ? "Following (coming soon)" : "Follow (coming soon)")
            }
            Spacer(minLength: 0)
        }
    }

    // MARK: Tabs

    @ViewBuilder
    private var content: some View {
        switch model.tab {
        case .posts:
            PostListView(model: model.feed(for: .posts), endpoints: endpoints, emptyTitle: "No posts yet", emptyDetail: model.isOwnProfile ? "Your posts will show up here." : "This account hasn't posted anything yet.")
                .task { await model.feed(for: .posts).onAppear() }
        case .replies:
            PostListView(model: model.feed(for: .replies), endpoints: endpoints, emptyTitle: "No replies yet", emptyDetail: model.isOwnProfile ? "Your replies will show up here." : "This account hasn't replied to anything yet.")
                .task { await model.feed(for: .replies).onAppear() }
        case .collections:
            PostListView(model: model.feed(for: .collections), endpoints: endpoints, emptyTitle: "No collections yet", emptyDetail: model.isOwnProfile ? "Your collections will show up here." : "This account hasn't published any collections yet.")
                .task { await model.feed(for: .collections).onAppear() }
        case .followers:
            UserListView(model: model.list(for: .followers, tab: .followers), endpoints: endpoints, emptyTitle: "No followers yet", emptyDetail: model.isOwnProfile ? "People who follow you will show up here." : "Nobody follows this account yet.")
        case .following:
            UserListView(model: model.list(for: .following, tab: .following), endpoints: endpoints, emptyTitle: "Not following anyone", emptyDetail: model.isOwnProfile ? "People you follow will show up here." : "This account doesn't follow anyone yet.")
        case .friends:
            UserListView(model: model.list(for: .friends, tab: .friends), endpoints: endpoints, emptyTitle: "No friends yet", emptyDetail: "Friends are people who follow each other.")
        case .tagged:
            TaggedTabView(user: model.user.user, taggers: model.taggers, endpoints: endpoints)
        }
    }
}

/// Horizontally scrolling tabs with counts, in the style of the home `FeedTabsBar`.
struct ProfileTabsBar: View {
    @Binding var selected: ProfileTab
    let counts: NexusUserCounts?

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 0) {
                    ForEach(ProfileTab.allCases) { tab in
                        let isSelected = tab == selected
                        Button {
                            selected = tab
                            withAnimation { proxy.scrollTo(tab, anchor: .center) }
                        } label: {
                            VStack(spacing: 0) {
                                HStack(spacing: Spacing.s1) {
                                    Text(tab.title)
                                    if let counts {
                                        Text("\(tab.count(in: counts))")
                                            .foregroundStyle(isSelected ? Color.baseSecondaryForeground : Color.baseMutedForeground.opacity(0.7))
                                    }
                                }
                                .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                                .foregroundStyle(isSelected ? Color.baseForeground : Color.baseMutedForeground)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 14)
                                Rectangle().fill(isSelected ? Color.baseForeground : Color.baseBorder).frame(height: 1)
                            }
                        }
                        .buttonStyle(.plain)
                        .id(tab)
                        .accessibilityIdentifier(AccessibilityID.profileTab(tab))
                        .accessibilityAddTraits(isSelected ? [.isSelected] : [])
                    }
                }
            }
        }
        .frame(height: 48)
        .background(Color.baseBackground)
    }
}

/// Followers / following / friends: paged `UserRow`s.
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
                            UserRow(user: user.details, endpoints: endpoints, isFollowing: user.relationship.following) {
                                linkHandler.open(.profile(pubky: user.details.id))
                            }
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                            .listRowInsets(EdgeInsets(top: Spacing.s2, leading: Spacing.s4, bottom: Spacing.s2, trailing: Spacing.s4))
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

/// Tags applied to this profile with who applied them (web `ProfileTagged`). Tapping a tag opens
/// its feed; tapping a tagger opens their profile. Adding tags is a write, not available yet.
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
                        Text("Tagged (\(user.counts.tagged))")
                            .font(PubkyFont.heading)
                            .foregroundStyle(Color.baseMutedForeground)
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                        ForEach(user.tags, id: \.label) { tag in
                            HStack(alignment: .center, spacing: Spacing.s3) {
                                TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: tag.relationship) {
                                    linkHandler.open(.tag(label: tag.label))
                                }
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
                                        .accessibilityLabel("Open profile of \(details(for: tagger))")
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
                            .listRowInsets(EdgeInsets(top: Spacing.s2, leading: Spacing.s4, bottom: Spacing.s2, trailing: Spacing.s4))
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

    private func details(for tagger: String) -> String {
        taggers.taggers[tagger].map { $0.name.isEmpty ? "Unnamed" : $0.name } ?? tagger.shortPubky
    }
}
