import SwiftUI

/// Landing / sign-in screen, from the "Home - 375px" frame of the Pubky SHADCN library.
/// Only the hero is implemented: logo, title, lead text and the primary actions, which sign in with Pubky Ring and,
/// when `signInWithBitkit` is given, Bitkit, and "New here?" (web `HeaderButtonSignIn`) when `join` is given. The web
/// landing page's other secondary actions and marketing sections are omitted.
struct SignInView: View {
    let notice: SignInNotice?
    var isStarting = false
    /// "New here?" opens Fair Access (`FeatureFlags.phoneSignup`); nil leaves it out.
    var join: (() -> Void)? = nil
    /// "Sign in with Bitkit" (`FeatureFlags.bitkitSignIn`); nil leaves it out.
    var signInWithBitkit: (() -> Void)? = nil
    let signIn: () -> Void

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

            // Scrolls only where it does not fit, such as an iPhone SE with a notice showing.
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

                    Button(action: signIn) {
                        signerLabel("Sign in with Pubky Ring", icon: .iconLogIn)
                    }
                    .buttonStyle(.pubky(.action, size: .large))
                    .disabled(isStarting)
                    .accessibilityIdentifier(AccessibilityID.signInButton)
                    .padding(.top, Spacing.s6)

                    if let signInWithBitkit {
                        Button(action: signInWithBitkit) {
                            signerLabel("Sign in with Bitkit", icon: .iconBitkit)
                        }
                        .buttonStyle(.pubky(.action, size: .large))
                        .disabled(isStarting)
                        .accessibilityIdentifier(AccessibilityID.signInBitkitButton)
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
                        .disabled(isStarting)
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

    /// What a signer's button shows: its title and icon, or "Preparing…" on both while a flow starts (the web's shared "Generating...").
    @ViewBuilder
    private func signerLabel(_ title: String, icon: ImageResource) -> some View {
        if isStarting {
            HStack(spacing: Spacing.s2) {
                ProgressView().tint(Color.basePrimaryForeground)
                Text("Preparing…")
            }
        } else {
            Label {
                Text(title)
            } icon: {
                Image(icon).resizable()
            }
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
            case .bitkitUnavailable: return "Bitkit isn't available"
            case .sdkFailed: return "Sign-in failed"
            case .persistenceFailed: return "Couldn't save your session"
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
            case .bitkitUnavailable:
                return "Bitkit needs to be installed on this iPhone to sign in with it. Install it, then try again."
            case .sdkFailed:
                return "The sign-in couldn't be completed. Check your connection and try again."
            case .persistenceFailed:
                return "Your approval was received but the session couldn't be stored securely, so it was revoked. Try again."
            }
        }
    }
}

#Preview("Signed out") {
    SignInView(notice: nil) {}
}

#Preview("Ring unavailable") {
    SignInView(notice: .ringUnavailable) {}
}
