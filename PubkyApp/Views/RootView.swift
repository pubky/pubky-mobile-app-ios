import SwiftUI

struct RootView: View {
    @Bindable var model: AppSessionModel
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

    var body: some View {
        Group {
            switch model.state {
            case .launching, .restoring:
                RestoringView()
            case .signedOut(let notice):
                if let fairAccess {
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
                    SignInView(notice: notice, join: FeatureFlags.phoneSignup ? { openJoin() } : nil, signInWithBitkit: signInWithBitkit) {
                        Task { await model.signIn() }
                    }
                }
            case .starting:
                if let fairAccess, fairAccess.step == .install {
                    FairAccessScreen(model: fairAccess, isStarting: true, close: {}, startOver: {}) { _ in }
                } else {
                    // "New here?" and Bitkit's button stay, disabled, so the screen does not change shape while the signer is being prepared.
                    SignInView(notice: nil, isStarting: true, join: FeatureFlags.phoneSignup ? {} : nil, signInWithBitkit: signInWithBitkit) {}
                }
            case .waitingForRing(let attempt, let awaiting):
                WaitingForRingView(isFinishing: awaiting, signerName: attempt.signer.displayName) {
                    model.cancelSignIn()
                }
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
            case .migrating(let migration):
                SocialMigrationView(model: migration)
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
            if key == "signedOut" { carryOver = nil }
            if FairAccessModel.sessionStarted(stateKey: key) {
                // The code is spent: a session started, by this sign-up or any sign-in.
                fairAccess = nil
                pendingInvites.remove()
            }
        }
        .background(Color.baseBackground.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
    }

    /// The sign-in screen's Bitkit action, nil with `FeatureFlags.bitkitSignIn` off.
    private var signInWithBitkit: (() -> Void)? {
        guard FeatureFlags.bitkitSignIn else { return nil }
        return { Task { await model.signIn(with: .bitkit) } }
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
        case .signedOut, .starting: return "signedOut"
        case .waitingForRing: return "waiting"
        case .restoreFailed: return "restoreFailed"
        case .unsupportedSession: return "unsupportedSession"
        case .migrating: return "migrating"
        case .onboarding: return "onboarding"
        case .authenticated: return "authenticated"
        }
    }
}
