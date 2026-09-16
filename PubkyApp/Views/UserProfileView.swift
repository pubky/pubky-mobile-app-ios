import SwiftUI

/// Another user's public profile: header from `v0/user/{id}` plus their posts.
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
        do {
            user = try await repository.fetchUser(pubky, viewer: viewer)
            phase = .loaded
        } catch {
            if user == nil { phase = .failed(error) }
        }
    }
}

struct UserProfileView: View {
    @Bindable var model: UserProfileModel
    @Bindable var posts: HomeTimelineModel
    let endpoints: NexusEndpoints
    let viewer: String

    var body: some View {
        VStack(spacing: 0) {
            header
                .padding(.horizontal, Spacing.s4)
                .padding(.vertical, Spacing.s4)
            PostListView(model: posts, endpoints: endpoints, emptyTitle: "No posts yet", emptyDetail: "This account hasn't posted anything yet.")
        }
        .background(Color.baseBackground)
        .navigationTitle(model.user?.details.name ?? "Profile")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarBackground(Color.baseBackground, for: .navigationBar)
        .task { await model.load() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.userProfileScreen)
    }

    @ViewBuilder
    private var header: some View {
        if let user = model.user {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                HStack(spacing: Spacing.s3) {
                    AvatarView(url: user.details.image == nil ? nil : endpoints.avatarURL(pubky: user.details.id, indexedAt: user.details.indexedAt), name: user.details.name, size: 64)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(user.details.name.isEmpty ? "Unnamed" : user.details.name)
                            .font(PubkyFont.heading)
                            .foregroundStyle(Color.baseForeground)
                            .lineLimit(2)
                        Text(user.details.id)
                            .font(PubkyFont.label)
                            .foregroundStyle(Color.baseMutedForeground)
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .textSelection(.enabled)
                    }
                }
                if !user.details.bio.isEmpty {
                    PostTextView(content: user.details.bio, lineLimit: 6)
                }
                HStack(spacing: Spacing.s4) {
                    stat(user.counts.posts, "Posts")
                    stat(user.counts.followers, "Followers")
                    stat(user.counts.following, "Following")
                    stat(user.counts.tags, "Tags")
                }
                if !user.tags.isEmpty {
                    FlowLayout(spacing: Spacing.s2) {
                        ForEach(user.tags.prefix(6), id: \.label) { tag in
                            TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: tag.relationship)
                        }
                    }
                }
            }
        } else {
            switch model.phase {
            case .failed(let error):
                Text(PostListView.message(for: error))
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
            default:
                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                    .frame(height: 64)
            }
        }
    }

    private func stat(_ value: Int, _ label: String) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Text("\(value)")
                .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                .foregroundStyle(Color.baseForeground)
            Text(label.uppercased())
                .font(PubkyFont.label)
                .tracking(1.2)
                .foregroundStyle(Color.baseMutedForeground)
        }
    }
}

