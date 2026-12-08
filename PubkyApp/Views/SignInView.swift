import SwiftUI
import UIKit

/// Landing / sign-in screen, from the "Home - 375px" frame of the Pubky SHADCN library.
/// The hero (logo, title, lead text and the primary actions, which sign in with Pubky Ring and, when
/// `signInWithBitkit` is given, Bitkit, and "New here?" (web `HeaderButtonSignIn`) when `join` is given) and the web's
/// `HomeFooter` (legal copy, Synonym and Tether, social links). The web landing page's other secondary actions and
/// marketing sections are omitted.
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
        ZStack {
            Color.baseBackground
                .ignoresSafeArea()

            swirl

            // Scrolls only where it does not fit, such as an iPhone SE with a notice showing. Where it fits, the
            // footer sits at the bottom of the screen (web `HomeFooter`'s `flex-1 justify-end`).
            GeometryReader { viewport in
                ScrollView {
                    VStack(alignment: .leading, spacing: 0) {
                        Image(.pubkyLogo)
                            .resizable()
                            .scaledToFit()
                            .frame(width: 109, height: 36)
                            .accessibilityLabel("Pubky")
                            .padding(.top, Spacing.s6)

                        // Figma: container padding-top 96 + section padding-top 32, header overlaid at 24.
                        title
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

                        Spacer(minLength: Spacing.s8)

                        SignInFooter()
                    }
                    .padding(.horizontal, Spacing.s4)
                    .padding(.bottom, Spacing.s6)
                    .frame(maxWidth: .infinity, minHeight: viewport.size.height, alignment: .leading)
                }
                .scrollBounceBehavior(.basedOnSize)
            }
        }
        .clipped()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.signInScreen)
    }

    /// Figma `Typography / Title`: `text-7xl` bold at a 72pt line height, the font size (the font's own is about 87pt).
    /// SwiftUI has no line height before iOS 26, so each line is its own `Text` with the extra height trimmed.
    private var title: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text("Unlock").foregroundStyle(Color.baseBrand)
                .padding(.vertical, -titleLineTrim)
            Text("the web.").foregroundStyle(Color.baseForeground)
                .padding(.vertical, -titleLineTrim)
        }
        .font(PubkyFont.title)
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Unlock the web.")
        .accessibilityAddTraits(.isHeader)
    }

    /// Half of what the title font's line height adds over its size, at the current Dynamic Type size.
    @ScaledMetric(relativeTo: .largeTitle) private var titleSize: CGFloat = 72

    private var titleLineTrim: CGFloat {
        guard let font = UIFont(name: PubkyFont.Family.bold, size: titleSize) else { return 0 }
        return max(0, (font.lineHeight - font.pointSize) / 2)
    }

    /// Figma `Mobile landingpage background`'s first swirl: 299.5 × 304.5, flipped and turned 7°, its centre on the
    /// screen's trailing edge and 12pt below its bottom, so it stays at the bottom of the screen, cut by both edges,
    /// behind whatever scrolls over it.
    private var swirl: some View {
        GeometryReader { screen in
            Image(.swirl)
                .resizable()
                .frame(width: 299.5, height: 304.5)
                // Flipped first, then turned, as the CSS `scale` and `rotate` properties apply.
                .scaleEffect(x: 1, y: -1)
                .rotationEffect(.degrees(7))
                .position(x: screen.size.width, y: screen.size.height + 12)
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
        .accessibilityHidden(true)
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
                    .accessibilityIdentifier(AccessibilityID.signInNoticeTitle)
                Text(detail)
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier(AccessibilityID.signInNoticeDetail)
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
            case .migratedOnWeb: return "Your account needs an update"
            case .permissionsUpgradeRequired: return "Update your permissions"
            case .insufficientPermissions: return "Permissions not granted"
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
            case .migratedOnWeb:
                return SignInNotice.migratedOnWebMessage
            case .permissionsUpgradeRequired:
                return SignInNotice.permissionsUpgradeMessage
            case .insufficientPermissions:
                return SignInNotice.insufficientPermissionsMessage
            }
        }
    }
}

/// Web `HomeFooter` ("Pubky / Onboarding / Footer" in Figma): the legal copy, whose Terms of Service and Privacy Policy
/// open pubky.app's pages in the in-app browser and whose "over 18 years old." explains itself like the web's
/// `DialogAge`; Synonym and Tether; and the web's `HeaderSocialLinks`, GitHub, X and Telegram, which open outside the app.
private struct SignInFooter: View {
    @State private var showsAgeMinimum = false

    /// The copy's "over 18 years old." link (written out in the copy: Markdown in a `Text` takes no interpolated URL).
    /// No URL type claims the scheme, so it never leaves the app.
    private static let ageLink = URL(string: "pubky-age://minimum")!
    private static let synonymURL = URL(string: "https://synonym.to")!
    private static let tetherURL = URL(string: "https://tether.io/")!
    private static let githubURL = URL(string: "https://github.com/pubky")!
    private static let xURL = URL(string: "https://x.com/getpubky")!
    private static let telegramURL = URL(string: "https://t.me/pubkychat")!

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text("By joining, continuing, or creating a Pubky account, you agree to the [Terms of Service](pubky-legal://terms), [Privacy Policy](pubky-legal://privacy), and confirm you are [over 18 years old.](pubky-age://minimum) Pubky is powered by [Pubky Core](https://pubky.org) and was built by Synonym Software, S.A. de C.V. ©2026. All rights reserved.")
                .font(PubkyFont.caption)
                .lineSpacing(3)
                .foregroundStyle(Color.baseMutedForeground)
                .tint(Color.baseBrand)
                .opacity(0.8)
                .fixedSize(horizontal: false, vertical: true)
                .legalLinks()
                .environment(\.openURL, OpenURLAction { url in
                    guard url == Self.ageLink else { return .systemAction }
                    showsAgeMinimum = true
                    return .handled
                })
                .alert("Age minimum: 18", isPresented: $showsAgeMinimum) {
                    Button("OK", role: .cancel) {}
                } message: {
                    Text("You can only use Pubky if you are over 18 years old.")
                }

            HStack(spacing: 10) {
                Link(destination: Self.synonymURL) {
                    Image(.synonymLogo)
                        .resizable()
                        .frame(width: 95.04, height: 24)
                        .foregroundStyle(Color.baseMutedForeground)
                }
                .accessibilityLabel("Synonym")
                Link(destination: Self.tetherURL) {
                    Image(.tetherCompany)
                        .resizable()
                        .frame(width: 109, height: 16)
                        .foregroundStyle(Color.baseMutedForeground)
                }
                .accessibilityLabel("a Tether company")
            }

            HStack(spacing: Spacing.s4) {
                socialLink(.iconGithub, label: "GitHub", url: Self.githubURL)
                // The X logo is 20pt square inside the icon's 24pt frame (Figma inset 8.33%).
                socialLink(.iconXLogo, label: "X", url: Self.xURL, inset: 2)
                socialLink(.iconTelegram, label: "Telegram", url: Self.telegramURL)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.signInFooter)
    }

    private func socialLink(_ image: ImageResource, label: String, url: URL, inset: CGFloat = 0) -> some View {
        Link(destination: url) {
            Image(image)
                .resizable()
                .padding(inset)
                .frame(width: 24, height: 24)
                .foregroundStyle(Color.baseMutedForeground)
                .contentShape(Rectangle())
        }
        .accessibilityLabel(label)
    }
}

#Preview("Signed out") {
    SignInView(notice: nil) {}
}

#Preview("Ring unavailable") {
    SignInView(notice: .ringUnavailable) {}
}
