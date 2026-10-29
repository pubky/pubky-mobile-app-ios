import SwiftUI

/// Landing / sign-in screen, from the "Home - 375px" frame of the Pubky SHADCN library.
/// Only the hero is implemented: logo, title, lead text and the primary action, which signs in
/// with Pubky Ring, and "New here?" (web `HeaderButtonSignIn`) when `join` is given. The web landing page's other
/// secondary actions and marketing sections are omitted.
struct SignInView: View {
    let notice: SignInNotice?
    var isStarting = false
    /// "New here?" opens Fair Access (`FeatureFlags.phoneSignup`); nil leaves it out.
    var join: (() -> Void)? = nil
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
                .disabled(isStarting)
                .accessibilityIdentifier(AccessibilityID.signInButton)
                .padding(.top, Spacing.s6)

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

                Spacer()
            }
            .padding(.horizontal, Spacing.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .clipped()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.signInScreen)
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

#Preview("Signed out") {
    SignInView(notice: nil) {}
}

#Preview("Ring unavailable") {
    SignInView(notice: .ringUnavailable) {}
}
