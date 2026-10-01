import SwiftUI

/// Follow / Following control backed by `FollowModel`. Two Figma shapes: the 32pt circle used on
/// user rows and cards (`Pubky / Button / Follow`), and the header pill. Hidden for the viewer's own
/// pubky; disabled while a write is in flight. Without a `FollowModel` in the environment (previews,
/// signed-out fixtures) it renders the Nexus state, disabled.
struct FollowButton: View {
    enum Shape { case circle, pill }

    let target: String
    /// `relationship.following` as Nexus last reported it.
    let nexusFollowing: Bool
    var shape: Shape = .circle

    @Environment(FollowModel.self) private var model: FollowModel?

    private var isFollowing: Bool { model?.isFollowing(target, nexus: nexusFollowing) ?? nexusFollowing }
    private var isPending: Bool { model?.isPending(target) ?? false }
    private var isEnabled: Bool { model != nil && model?.pubky != target && !isPending }

    var body: some View {
        if model?.pubky != target {
            Button {
                guard let model else { return }
                Task { await model.toggle(target, nexus: nexusFollowing) }
            } label: {
                switch shape {
                case .circle:
                    Image(isFollowing ? .iconCheck : .iconUserRoundPlus)
                        .resizable()
                        .frame(width: 20, height: 20)
                        .foregroundStyle(Color.baseSecondaryForeground)
                        .frame(width: 32, height: 32)
                        .background(Color.baseSecondary, in: Circle())
                case .pill:
                    HStack(spacing: Spacing.s2) {
                        Image(isFollowing ? .iconUserRoundCheck : .iconUserRoundPlus).resizable().frame(width: 16, height: 16)
                        Text(isFollowing ? "Following" : "Follow")
                            .font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                            .lineLimit(1)
                    }
                    .foregroundStyle(Color.baseSecondaryForeground)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 6)
                    .frame(maxWidth: .infinity)
                    .frame(minHeight: 32)
                    .background(Color.baseSecondary, in: Capsule())
                }
            }
            .buttonStyle(.plain)
            .disabled(!isEnabled)
            .opacity(isEnabled ? 1 : 0.5)
            .animation(.default, value: isFollowing)
            .accessibilityLabel(isFollowing ? "Following" : "Follow")
            .accessibilityHint(isFollowing ? "Double tap to unfollow" : "Double tap to follow")
            .accessibilityIdentifier(AccessibilityID.followButton(target))
            .accessibilityAddTraits(isFollowing ? [.isSelected] : [])
        }
    }
}

/// Transient notice for a failed write, shown at the top of the screen (web `toast`).
struct WriteErrorBanner: View {
    let message: String
    let dismiss: () -> Void

    /// `undone`: whether the optimistic change was rolled back (follows) or kept locally (settings).
    init(error: SocialWriteError, undone: Bool = true, dismiss: @escaping () -> Void) {
        self.init(message: Self.message(for: error, undone: undone), dismiss: dismiss)
    }

    /// A write that says what failed itself (an Edit profile save, `ComposeFailure.profileMessage`).
    init(message: String, dismiss: @escaping () -> Void) {
        self.message = message
        self.dismiss = dismiss
    }

    var body: some View {
        HStack(spacing: Spacing.s3) {
            Text(message)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            Button(action: dismiss) {
                Image(.iconX).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Dismiss")
        }
        .padding(Spacing.s4)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
        .padding(.horizontal, Spacing.s4)
        .accessibilityIdentifier(AccessibilityID.writeErrorBanner)
    }

    /// What the banner says (and what VoiceOver is told when it appears).
    static func message(for error: SocialWriteError, undone: Bool) -> String {
        switch error {
        case .notSignedIn: return "Your session expired. Sign in again to save changes."
        case .invalid: return "That tag isn't allowed: 1–20 characters, no spaces or slashes."
        case .homeserver: return undone ? "Couldn't reach your homeserver. Your change was undone." : "Couldn't reach your homeserver. Your change is saved on this device and will sync next time."
        }
    }
}
