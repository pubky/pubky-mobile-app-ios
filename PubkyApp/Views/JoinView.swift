import SwiftUI

extension AccessibilityID {
    static let joinScreen = "screen.join"
    static let joinAppStore = "join.appStore"
    /// The line that sends someone without an invite code to the web's sign-up.
    static let joinGetInvite = "join.getInvite"
    static let joinBack = "join.back"
    static let joinContinueWithRing = "join.continueWithRing"
    static let signInJoin = "signIn.join"
}

/// The join screen, behind the sign-in screen's "New here?": the web's Install screen (`/onboarding/install`) in its mobile
/// layout, "Install Pubky Ring." with a card for the app and the App Store, and "Continue with Pubky Ring", which starts
/// the ordinary sign-in. The web's page after it has Ring make the key and sign it up; iOS cannot ask for that (its
/// sign-in link is sign-in only), so the card also says what has to happen in Ring first.
struct JoinView: View {
    let back: () -> Void
    let continueWithRing: () -> Void

    private static let appStoreURL = URL(string: "https://apps.apple.com/app/pubky-ring/id6739356756")!

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                Image(.pubkyLogo)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 109, height: 36)
                    .accessibilityLabel("Pubky")
                header
                card
                footer
                navigation
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .background(Color.baseBackground.ignoresSafeArea())
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.joinScreen)
    }

    /// Web `InstallHeader`: "Install" over "Pubky Ring." (brand), and what Ring is.
    private var header: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text("\(Text("Install\n").foregroundStyle(Color.baseForeground))\(Text("Pubky Ring.").foregroundStyle(Color.baseBrand))")
                .font(.custom(PubkyFont.Family.bold, size: 48, relativeTo: .largeTitle))
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Text("Pubky Ring is a keychain for your identity keys in the Pubky ecosystem.")
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    /// Web `InstallCard` (without the keyring picture, which its mobile layout hides): the Ring logo, the line, the App
    /// Store badge. Then what iOS needs and the web does not: the pubky is made in Ring first, which asks for an invite
    /// code, and without a code the web's sign-up is the way to one.
    private var card: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            VStack(alignment: .leading, spacing: Spacing.s3) {
                Image(.pubkyRingLogo)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 137)
                    .accessibilityLabel("Pubky Ring")
                Text("Download and install the mobile app. Then continue to the next step.")
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseSecondaryForeground.opacity(0.8))
                    .fixedSize(horizontal: false, vertical: true)
            }
            Link(destination: Self.appStoreURL) {
                Image(.appStoreBadge)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 120, height: 40)
            }
            .accessibilityLabel("App Store")
            .accessibilityIdentifier(AccessibilityID.joinAppStore)
            VStack(alignment: .leading, spacing: Spacing.s3) {
                Text("Create your pubky in Pubky Ring first. Ring asks for an invite code.")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
                Text("No invite code? [Sign up on pubky.app](https://pubky.app/onboarding/human) with Pubky Ring, then come back.")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier(AccessibilityID.joinGetInvite)
            }
        }
        .padding(Spacing.s6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
    }

    /// Web `FooterLinks` of the Scan page: Ring and Pubky Core are links.
    private var footer: some View {
        Text("Use [Pubky Ring](https://pubkyring.app/) or any other [Pubky Core](https://pubky.org)–powered keychain.")
            .font(PubkyFont.caption)
            .foregroundStyle(Color.baseMutedForeground)
            .fixedSize(horizontal: false, vertical: true)
    }

    /// Back and Continue with Pubky Ring side by side, one above the other when they do not fit (large type).
    private var navigation: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: Spacing.s4) {
                backButton(fullWidth: false)
                continueButton
            }
            VStack(spacing: Spacing.s3) {
                continueButton
                backButton(fullWidth: true)
            }
        }
    }

    private func backButton(fullWidth: Bool) -> some View {
        Button("Back", action: back)
            .buttonStyle(.pubky(.outline, size: .large, fullWidth: fullWidth))
            .accessibilityIdentifier(AccessibilityID.joinBack)
    }

    private var continueButton: some View {
        Button("Continue with Pubky Ring", action: continueWithRing)
            .buttonStyle(.pubky(.action, size: .large))
            .accessibilityIdentifier(AccessibilityID.joinContinueWithRing)
    }
}

#Preview("Join") {
    JoinView(back: {}, continueWithRing: {})
        .preferredColorScheme(.dark)
}
