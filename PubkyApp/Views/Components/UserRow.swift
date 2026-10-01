import SwiftUI

/// Figma "Pubky / User / Suggestion": 32pt avatar, bold name, uppercase short pubky, follow button.
/// `isFollowing` is Nexus's view; `FollowButton` layers the viewer's own writes on top.
struct UserRow: View {
    let user: NexusUserDetails
    let endpoints: NexusEndpoints
    var isFollowing = false
    var showsFollowButton = true
    let open: () -> Void

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        HStack(spacing: Spacing.s2) {
            Button(action: open) {
                HStack(spacing: Spacing.s2) {
                    AvatarView(url: user.image == nil ? nil : endpoints.avatarURL(pubky: user.id, indexedAt: user.indexedAt), name: user.name, size: 32, pubky: user.id)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(user.name.isEmpty ? "Unnamed" : user.name)
                            .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                            .foregroundStyle(Color.baseForeground)
                            // A name cut to "Fixt…" says nothing; at accessibility sizes it may take a second line.
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                        Text(user.id.shortPubky.uppercased())
                            .font(PubkyFont.label)
                            .tracking(1.2)
                            .foregroundStyle(Color.baseMutedForeground)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Open profile of \(user.name)")

            if showsFollowButton {
                FollowButton(target: user.id, nexusFollowing: isFollowing)
            }
        }
    }
}
