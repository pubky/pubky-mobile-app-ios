import SwiftUI

/// A pubky Pubky Ring shares, as a card on the sign-in screen: 40pt avatar, bold name (the short pubky when it has
/// none), the uppercase short pubky, and a log-in icon. A tap signs in with it; while it does, the card shows progress
/// and Cancel.
struct RingKeyRow: View {
    enum Phase: Equatable {
        case ready
        /// This pubky is signing in.
        case signingIn
        /// Another pubky is signing in, or a sign-in is being prepared: the card waits, disabled.
        case waiting
    }

    let key: RingKey
    var phase: Phase = .ready
    let signIn: () -> Void
    let cancel: () -> Void

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        if phase == .signingIn {
            HStack(spacing: Spacing.s3) {
                identity
                Button("Cancel", action: cancel)
                    .buttonStyle(.plain)
                    .font(PubkyFont.buttonLabel)
                    .foregroundStyle(Color.baseForeground)
                    .padding(.horizontal, Spacing.s2)
                    // The avatar's height, so the card does not grow when it shows Cancel.
                    .frame(minHeight: 40)
                    .contentShape(Rectangle())
                    .accessibilityIdentifier(AccessibilityID.signInRingCancel)
            }
            .modifier(RingKeyCard(isActive: true))
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(AccessibilityID.signInRingKey(key.pubky))
        } else {
            Button(action: signIn) {
                HStack(spacing: Spacing.s3) {
                    identity
                    Image(.iconLogIn)
                        .resizable()
                        .frame(width: 20, height: 20)
                        .foregroundStyle(Color.baseBrand)
                        .accessibilityHidden(true)
                }
            }
            .buttonStyle(RingKeyCardButtonStyle())
            .disabled(phase == .waiting)
            .accessibilityLabel("Sign in as \(displayName)")
            .accessibilityIdentifier(AccessibilityID.signInRingKey(key.pubky))
        }
    }

    private var displayName: String { key.name ?? key.pubky.shortPubky }

    private var identity: some View {
        HStack(spacing: Spacing.s3) {
            AvatarView(url: key.avatarURL, name: key.name, size: 40)
            VStack(alignment: .leading, spacing: 2) {
                Text(displayName)
                    .font(.custom(PubkyFont.Family.bold, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    // A name cut to "Sato…" says nothing; at accessibility sizes it may take a second line.
                    .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                if phase == .signingIn {
                    HStack(spacing: Spacing.s2) {
                        ProgressView()
                            .controlSize(.mini)
                            .tint(Color.baseBrand)
                        Text("Signing in…")
                            .font(PubkyFont.caption)
                            .foregroundStyle(Color.baseBrand)
                    }
                    .accessibilityElement(children: .combine)
                } else if key.name != nil {
                    // An unnamed pubky's name line is the short pubky already.
                    Text(key.pubky.shortPubky.uppercased())
                        .font(PubkyFont.label)
                        .tracking(1.2)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(1)
                }
            }
            Spacer(minLength: 0)
        }
    }

    /// The card a pubky's row takes while the listing loads: the avatar and two lines as quiet shapes.
    struct Skeleton: View {
        var body: some View {
            HStack(spacing: Spacing.s3) {
                Circle()
                    .fill(Color.baseForeground.opacity(0.08))
                    .frame(width: 40, height: 40)
                VStack(alignment: .leading, spacing: Spacing.s2) {
                    Capsule().fill(Color.baseForeground.opacity(0.08)).frame(width: 128, height: 12)
                    Capsule().fill(Color.baseForeground.opacity(0.05)).frame(width: 84, height: 8)
                }
                Spacer(minLength: 0)
            }
            .modifier(RingKeyCard(isActive: false))
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Looking for your pubkys")
        }
    }
}

/// The card: 16pt corners, `baseForeground` at 5% over the background (opaque, so the swirl stays behind it), a
/// `baseBorder` stroke, brand while active.
private struct RingKeyCard: ViewModifier {
    var isActive: Bool
    var isPressed = false

    func body(content: Content) -> some View {
        content
            .padding(.leading, Spacing.s3)
            .padding(.trailing, Spacing.s4)
            .padding(.vertical, Spacing.s3)
            .frame(maxWidth: .infinity, alignment: .leading)
            .ringKeyCardBackground(isActive: isActive, isPressed: isPressed)
            .contentShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
    }
}

extension View {
    /// The sign-in screen's card look, shared by the Ring key rows and the card shown when there is none.
    func ringKeyCardBackground(isActive: Bool = false, isPressed: Bool = false) -> some View {
        let shape = RoundedRectangle(cornerRadius: 16, style: .continuous)
        return background {
            shape.fill(Color.baseBackground)
            shape.fill(Color.baseForeground.opacity(isPressed ? 0.1 : 0.05))
        }
        .overlay(shape.strokeBorder(isActive ? Color.baseBrand.opacity(0.6) : Color.baseBorder, lineWidth: 1))
    }
}

/// The card as a button: lighter while pressed, its content at half opacity while disabled, as `PubkyButtonStyle` (the
/// card itself stays opaque).
private struct RingKeyCardButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(isEnabled ? 1 : 0.5)
            .modifier(RingKeyCard(isActive: configuration.isPressed, isPressed: configuration.isPressed))
            .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
    }
}
