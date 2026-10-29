import SwiftUI

struct RootView: View {
    @Bindable var model: AppSessionModel
    let ringKeys: RingKeysModel
    /// The deep-link "Sign in with Pubky Ring" button (`FeatureFlags.ringDeepLinkSignIn`).
    let showsRingDeepLinkSignIn: Bool
    let nexus: NexusRepository
    let preferences: PreferencesStore
    let feeds: CustomFeedsRepository
    let writes: (String) -> SocialWriteService
    let preferencesSync: (String) -> PreferencesSyncService
    let backgroundActivity: any BackgroundActivity
    let blobTransport: any BlobTransport
    let drafts: any ComposerDraftStore
    let homegate: HomegateService
    let pendingInvites: any PendingInviteStore

    /// "New here?" (`FeatureFlags.phoneSignup`): Fair Access's phone step, then Install. Kept over a sign-up attempt that ends
    /// without a session (Ring missing, an error, a cancel, the deadline), so Install shows again with the same invite code.
    /// Dropped by Back from its first step and as soon as a session starts (the code is spent).
    @State private var fairAccess: FairAccessModel?
    /// What the onboarding hands to the shell it ends in. Kept here, over the change of state, and dropped on sign-out.
    @State private var carryOver: SessionCarryOver?
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Group {
            switch model.state {
            case .launching, .restoring:
                RestoringView()
            // One case for both, so the sign-in screen (and where its list is scrolled to) stays while a pubky signs in.
            case .signedOut, .signingInWithRing:
                if let fairAccess, case .signedOut(let notice) = model.state {
                    // A cancel says nothing, as on the web's Scan page; the session model's copy ("No changes were made") would be
                    // wrong once Ring has made the pubky.
                    FairAccessScreen(
                        model: fairAccess,
                        notice: notice == .cancelled ? nil : notice,
                        close: { self.fairAccess = nil; model.dismissNotice() },
                        startOver: { fairAccess.startOver(); model.dismissNotice() }
                    ) { invite in
                        Task { await model.signUp(with: invite) }
                    }
                } else {
                    signInScreen
                }
            case .starting:
                if let fairAccess, fairAccess.step == .install {
                    FairAccessScreen(model: fairAccess, isStarting: true, close: {}, startOver: {}) { _ in }
                } else {
                    // "New here?" stays, disabled, so the screen does not change shape while Ring is being prepared.
                    SignInView(
                        notice: nil,
                        ringKeys: ringKeys.listing,
                        isStarting: true,
                        join: FeatureFlags.phoneSignup ? {} : nil,
                        deepLinkSignIn: showsRingDeepLinkSignIn ? {} : nil,
                        signIn: { _ in },
                        cancelSignIn: {},
                        getOrOpenRing: {}
                    )
                }
            case .waitingForRing(_, let awaiting):
                WaitingForRingView(isFinishing: awaiting) {
                    model.cancelSignIn()
                }
            case .finishingPrevious:
                FinishingPreviousView()
            case .restoreFailed(let message):
                RestoreFailedView(
                    message: message,
                    retry: { Task { await model.retryRestore() } },
                    signOut: { Task { await model.signOut() } }
                )
            case .unsupportedSession:
                UnsupportedSessionView {
                    Task { await model.signOut() }
                }
            case .onboarding(let pubky):
                OnboardingScreen(pubky: pubky, nexus: nexus, writes: writes(pubky), backgroundActivity: backgroundActivity, blobTransport: blobTransport) { carry in
                    carryOver = carry
                    model.finishOnboarding(pubky: pubky)
                }
                .id(pubky)
            case .authenticated(let pubky, let profile):
                MainView(session: model, pubky: pubky, profile: profile, nexus: nexus, preferencesStore: preferences, feeds: feeds, writes: writes(pubky), preferencesSync: preferencesSync(pubky), backgroundActivity: backgroundActivity, blobTransport: blobTransport, drafts: drafts, carryOver: carryOver?.pubky == pubky ? carryOver : nil)
                    .id(pubky)
            }
        }
        .animation(.default, value: stateKey)
        .onChange(of: stateKey) { _, key in
            if key == "signedOut" {
                carryOver = nil
                refreshRingKeys()
            }
            if FairAccessModel.sessionStarted(stateKey: key) {
                // The code is spent: a session started, by this sign-up or any sign-in.
                fairAccess = nil
                pendingInvites.remove()
            }
        }
        .onChange(of: scenePhase) { _, phase in
            // Ring may have shared or removed a pubky meanwhile.
            if phase == .active { refreshRingKeys() }
        }
        .background(Color.baseBackground.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
    }

    private var signInScreen: some View {
        let notice: SignInNotice? = if case .signedOut(let notice) = model.state { notice } else { nil }
        let signingIn: String? = if case .signingInWithRing(let pubky) = model.state { pubky } else { nil }
        return SignInView(
            notice: notice,
            ringKeys: ringKeys.listing,
            signingIn: signingIn,
            join: FeatureFlags.phoneSignup ? { openJoin() } : nil,
            deepLinkSignIn: showsRingDeepLinkSignIn ? { Task { await model.signIn() } } : nil,
            signIn: { pubky in Task { await model.signIn(ringPubky: pubky) } },
            cancelSignIn: { model.cancelRingSignIn() },
            getOrOpenRing: { Task { await ringKeys.getOrOpenRing() } }
        )
    }

    /// Lists Ring's pubkys again; the model does nothing unless the session is signed out.
    private func refreshRingKeys() {
        Task { await ringKeys.refresh(in: model.state) }
    }

    private func openJoin() {
        model.dismissNotice()
        // Opens on Install when a code from an earlier run is still saved.
        fairAccess = FairAccessModel(homegate: homegate, clock: SystemDeadlineClock(), invites: pendingInvites)
    }

    /// Coarse key so screen switches animate without re-animating every detail change.
    private var stateKey: String {
        switch model.state {
        case .launching, .restoring: return "restoring"
        case .signedOut, .starting, .signingInWithRing: return "signedOut"
        case .waitingForRing: return "waiting"
        case .finishingPrevious: return "finishingPrevious"
        case .restoreFailed: return "restoreFailed"
        case .unsupportedSession: return "unsupportedSession"
        case .onboarding: return "onboarding"
        case .authenticated: return "authenticated"
        }
    }
}
