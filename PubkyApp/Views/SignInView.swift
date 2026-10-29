import SwiftUI

/// Landing / sign-in screen, from the "Home - 375px" frame of the Pubky SHADCN library: logo, title and lead text, then
/// the pubkys Pubky Ring shares through the keychain as cards, the sign-in itself (a tap signs in without leaving the
/// app), and "New here?" (web `HeaderButtonSignIn`) when `join` is given. With no pubky to show, a card offers to get or
/// open Pubky Ring instead. The web landing page's other secondary actions and marketing sections are omitted.
///
/// The view does no IO: `RingKeysModel` lists the pubkys, `AppSessionModel` signs in.
struct SignInView: View {
    let notice: SignInNotice?
    /// `RingKeysModel.listing`.
    let ringKeys: RingKeysModel.Listing
    /// The pubky signing in: its card shows progress and Cancel, the others wait.
    var signingIn: String? = nil
    /// The deep-link sign-in is being prepared: every action waits.
    var isStarting = false
    /// "New here?" opens Fair Access (`FeatureFlags.phoneSignup`); nil leaves it out.
    var join: (() -> Void)? = nil
    /// The "Sign in with Pubky Ring" button that hands Ring a link (`FeatureFlags.ringDeepLinkSignIn`); nil leaves it out.
    var deepLinkSignIn: (() -> Void)? = nil
    let signIn: (String) -> Void
    let cancelSignIn: () -> Void
    let getOrOpenRing: () -> Void

    private static let ringStoreURL = URL(string: "https://pubkyring.app/")!

    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            Color.baseBackground
                .ignoresSafeArea()

            Image(.swirl)
                .resizable()
                .scaledToFit()
                .frame(width: 300)
                .rotationEffect(.degrees(7))
                .scaleEffect(x: 1, y: -1)
                .offset(x: 130, y: 60)
                .allowsHitTesting(false)
                .accessibilityHidden(true)

            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    Image(.pubkyLogo)
                        .resizable()
                        .scaledToFit()
                        .frame(width: 109, height: 36)
                        .accessibilityLabel("Pubky")
                        .padding(.top, Spacing.s6)

                    // Figma: container padding-top 96 + section padding-top 32, header overlaid at 24.
                    Text("\(Text("Unlock ").foregroundStyle(Color.baseBrand))\(Text("the web.").foregroundStyle(Color.baseForeground))")
                        .font(PubkyFont.title)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityAddTraits(.isHeader)
                        .padding(.top, Spacing.s24 + Spacing.s8 - Spacing.s6 - 36)

                    Text("Your keys, your content, your rules.")
                        .font(PubkyFont.lead)
                        .foregroundStyle(Color.baseMutedForeground)
                        .padding(.top, Spacing.s6)

                    if let notice {
                        NoticeView(notice: notice)
                            .padding(.top, Spacing.s6)
                    }

                    ringSection
                        .padding(.top, Spacing.s8)

                    if let deepLinkSignIn {
                        deepLinkButton(deepLinkSignIn)
                            .padding(.top, Spacing.s3)
                    }

                    if let join {
                        Button(action: join) {
                            Label {
                                Text("New here?")
                            } icon: {
                                Image(.iconUserRoundPlus).resizable()
                            }
                        }
                        .buttonStyle(.pubky(.secondary, size: .large))
                        .disabled(isBusy)
                        .accessibilityIdentifier(AccessibilityID.signInJoin)
                        .padding(.top, Spacing.s3)
                    }
                }
                .padding(.horizontal, Spacing.s4)
                .padding(.bottom, Spacing.s6)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
        .clipped()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.signInScreen)
    }

    /// A sign-in under way, either kind: nothing else starts meanwhile.
    private var isBusy: Bool { isStarting || signingIn != nil }

    @ViewBuilder
    private var ringSection: some View {
        switch ringKeys {
        case .loading:
            VStack(alignment: .leading, spacing: Spacing.s3) {
                ringCaption
                RingKeyRow.Skeleton()
            }
        case .keys(let keys):
            VStack(alignment: .leading, spacing: Spacing.s3) {
                ringCaption
                VStack(spacing: Spacing.s2) {
                    ForEach(keys) { key in
                        RingKeyRow(key: key, phase: phase(of: key)) {
                            signIn(key.pubky)
                        } cancel: {
                            cancelSignIn()
                        }
                    }
                }
                .animation(.easeOut(duration: 0.2), value: signingIn)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier(AccessibilityID.signInRingList)
            }
        case .empty(let ringInstalled), .unavailable(let ringInstalled):
            RingEmptyCard(ringInstalled: ringInstalled, isDisabled: isBusy, action: getOrOpenRing)
        }
    }

    private var ringCaption: some View {
        Text("Your pubkys in Pubky Ring")
            .textCase(.uppercase)
            .font(PubkyFont.label)
            .tracking(1.2)
            .foregroundStyle(Color.baseMutedForeground)
            .accessibilityAddTraits(.isHeader)
    }

    private func phase(of key: RingKey) -> RingKeyRow.Phase {
        if signingIn == key.pubky { return .signingIn }
        return isBusy ? .waiting : .ready
    }

    private func deepLinkButton(_ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            if isStarting {
                HStack(spacing: Spacing.s2) {
                    ProgressView().tint(Color.basePrimaryForeground)
                    Text("Preparing…")
                }
            } else {
                Label {
                    Text("Sign in with Pubky Ring")
                } icon: {
                    Image(.iconLogIn).resizable()
                }
            }
        }
        .buttonStyle(.pubky(.action, size: .large))
        .disabled(isBusy)
        .accessibilityIdentifier(AccessibilityID.signInButton)
    }

    /// No pubky to list: Ring is missing, shares none yet, or its keychain cannot be read. Either way the way on is Ring.
    private struct RingEmptyCard: View {
        let ringInstalled: Bool
        let isDisabled: Bool
        let action: () -> Void

        var body: some View {
            VStack(alignment: .leading, spacing: Spacing.s5) {
                Image(.pubkyRingLogo)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 137)
                    .accessibilityLabel("Pubky Ring")
                VStack(alignment: .leading, spacing: Spacing.s2) {
                    Text(ringInstalled ? "No pubkys found" : "Sign in with Pubky Ring")
                        .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
                        .foregroundStyle(Color.baseForeground)
                        .accessibilityAddTraits(.isHeader)
                    Text(ringInstalled
                        ? "Open Pubky Ring so it can share your pubkys with this app. If nothing shows, update Pubky Ring."
                        : "Pubky Ring keeps your keys. Install it, create or import a pubky, then come back.")
                        .font(PubkyFont.body)
                        .foregroundStyle(Color.baseMutedForeground)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Button(action: action) {
                    Label {
                        Text(ringInstalled ? "Open Pubky Ring" : "Get Pubky Ring")
                    } icon: {
                        Image(ringInstalled ? .iconExternalLink : .iconDownload).resizable()
                    }
                }
                .buttonStyle(.pubky(.action, size: .large))
                .disabled(isDisabled)
                .accessibilityIdentifier(AccessibilityID.signInRingOpen)
            }
            .padding(Spacing.s6)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background {
                let shape = RoundedRectangle(cornerRadius: 16, style: .continuous)
                shape.fill(Color.baseBackground)
                shape.fill(Color.baseForeground.opacity(0.05))
                shape.strokeBorder(Color.baseBorder, lineWidth: 1)
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(AccessibilityID.signInRingEmpty)
        }
    }

    struct NoticeView: View {
        let notice: SignInNotice

        var body: some View {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                Text(title)
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseForeground)
                Text(detail)
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
                if case .ringUnavailable = notice {
                    Link("Get Pubky Ring", destination: SignInView.ringStoreURL)
                        .font(PubkyFont.caption)
                        .foregroundStyle(Color.baseBrand)
                        .accessibilityIdentifier(AccessibilityID.ringStoreLink)
                }
            }
            .padding(Spacing.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.baseForeground.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier(AccessibilityID.signInNotice)
        }

        private var title: String {
            switch notice {
            case .cancelled: return "Sign-in cancelled"
            case .expired, .staleCallback: return "Sign-in expired"
            case .ringDeclined: return "Pubky Ring couldn't complete the sign-in"
            case .ringUnavailable: return "Pubky Ring isn't available"
            case .sdkFailed: return "Sign-in failed"
            case .persistenceFailed: return "Couldn't save your session"
            case .ringKeyUnreadable: return "Couldn't use that pubky"
            case .ringKeyNotSignedUp: return "This pubky isn't set up yet"
            }
        }

        private var detail: String {
            switch notice {
            case .cancelled:
                return "No changes were made. You can try again whenever you're ready."
            case .expired, .staleCallback:
                return "That sign-in request is no longer valid. Start a new one to continue."
            case .ringDeclined(.authFailed):
                return "Ring reported that the authorization failed. Try again from the start."
            case .ringDeclined(.authError), .ringDeclined(.unknown):
                return "Ring ran into an error while authorizing. Try again from the start."
            case .ringUnavailable:
                return "Pubky Ring needs to be installed on this iPhone to sign in. Install it, then try again."
            case .sdkFailed:
                return "The sign-in couldn't be completed. Check your connection and try again."
            case .persistenceFailed:
                return "Your approval was received but the session couldn't be stored securely, so it was revoked. Try again."
            case .ringKeyUnreadable:
                return "Pubky Ring's copy of this key couldn't be read. Open Pubky Ring, then try again."
            case .ringKeyNotSignedUp:
                return "It has no homeserver yet. Finish setting it up in Pubky Ring."
            }
        }
    }
}

#if DEBUG
@MainActor
private enum SignInPreview {
    static let keys = [
        RingKey(pubky: SDKFixtures.pubky, name: "Satoshi"),
        RingKey(pubky: NexusFixtures.author, name: "Hal Finney"),
        RingKey(pubky: "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"),
    ]

    static func screen(_ ringKeys: RingKeysModel.Listing, notice: SignInNotice? = nil, signingIn: String? = nil) -> some View {
        SignInView(notice: notice, ringKeys: ringKeys, signingIn: signingIn, join: {}, signIn: { _ in }, cancelSignIn: {}, getOrOpenRing: {})
            .preferredColorScheme(.dark)
    }
}

#Preview("Pubkys") {
    SignInPreview.screen(.keys(SignInPreview.keys))
}

#Preview("Loading") {
    SignInPreview.screen(.loading)
}

#Preview("Signing in") {
    SignInPreview.screen(.keys(SignInPreview.keys), signingIn: SDKFixtures.pubky)
}

#Preview("Ring not installed") {
    SignInPreview.screen(.empty(ringInstalled: false))
}

#Preview("Ring installed, no pubkys") {
    SignInPreview.screen(.empty(ringInstalled: true))
}

#Preview("Notice") {
    SignInPreview.screen(.keys(SignInPreview.keys), notice: .ringKeyUnreadable)
}
#endif
