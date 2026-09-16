import SwiftUI

/// Figma "Pubky / User / Suggestion": 32pt avatar, bold name, uppercase short pubky, follow button.
/// Following is a homeserver write, out of scope until the specs/FFI work lands, so the button is
/// shown disabled; `isFollowing` picks the muted "following" glyph for people the viewer follows.
struct UserRow: View {
    let user: NexusUserDetails
    let endpoints: NexusEndpoints
    var isFollowing = false
    var showsFollowButton = true
    let open: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s2) {
            Button(action: open) {
                HStack(spacing: Spacing.s2) {
                    AvatarView(url: user.image == nil ? nil : endpoints.avatarURL(pubky: user.id, indexedAt: user.indexedAt), name: user.name, size: 32)
                    VStack(alignment: .leading, spacing: 0) {
                        Text(user.name.isEmpty ? "Unnamed" : user.name)
                            .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                            .foregroundStyle(Color.baseForeground)
                            .lineLimit(1)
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
                Image(isFollowing ? .iconUserRound : .iconUserRoundPlus)
                    .resizable()
                    .frame(width: 20, height: 20)
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .frame(width: 32, height: 32)
                    .background(Color.baseSecondary, in: Circle())
                    .opacity(0.5)
                    .accessibilityLabel(isFollowing ? "Following (coming soon)" : "Follow (coming soon)")
            }
        }
    }
}
