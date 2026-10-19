import SwiftUI

extension AccessibilityID {
    static let joinScreen = "screen.join"
    static let joinAppStore = "join.appStore"
    static let joinBack = "join.back"
    static let joinContinueWithRing = "join.continueWithRing"
    static let signInJoin = "signIn.join"
}

/// The web's Install screen (`/onboarding/install`) in its mobile layout, "Install Pubky Ring." with a card for the app and
/// the App Store, and "Continue with Pubky Ring". It is the last step of Fair Access (`FairAccessScreen`): Continue asks Ring
/// to create and sign up the pubky with the invite code the phone step handed out, so nothing has to happen in Ring first.
struct JoinView: View {
    /// The sign-up attempt's notice (Ring missing, an error), as the web's Scan page keeps its toast; nil shows none.
    var notice: SignInNotice? = nil
    /// The link is being prepared: Continue says "Preparing…" (`SignInView`'s copy) and both buttons wait.
    var isStarting = false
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
                if let notice {
                    SignInView.NoticeView(notice: notice)
                }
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
    /// Store badge.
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
            .disabled(isStarting)
            .accessibilityIdentifier(AccessibilityID.joinBack)
    }

    private var continueButton: some View {
        Button(action: continueWithRing) {
            if isStarting {
                HStack(spacing: Spacing.s2) {
                    ProgressView().tint(Color.basePrimaryForeground)
                    Text("Preparing…")
                }
            } else {
                Text("Continue with Pubky Ring")
            }
        }
        .buttonStyle(.pubky(.action, size: .large))
        .disabled(isStarting)
        .accessibilityIdentifier(AccessibilityID.joinContinueWithRing)
    }
}

#Preview("Join") {
    JoinView(back: {}, continueWithRing: {})
        .preferredColorScheme(.dark)
}
