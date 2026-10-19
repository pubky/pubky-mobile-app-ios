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

    /// The join screen ("New here?") is showing instead of the sign-in screen.
    @State private var joining = false
    /// What the onboarding hands to the shell it ends in. Kept here, over the change of state, and dropped on sign-out.
    @State private var carryOver: SessionCarryOver?

    var body: some View {
        Group {
            switch model.state {
            case .launching, .restoring:
                RestoringView()
            case .signedOut(let notice):
                if joining {
                    // "Continue with Pubky Ring" is the ordinary sign-in: a Ring that is missing gives the same notice.
                    JoinView(back: { joining = false }, continueWithRing: {
                        joining = false
                        Task { await model.signIn() }
                    })
                } else {
                    SignInView(notice: notice, join: FeatureFlags.onboarding ? { joining = true } : nil) {
                        Task { await model.signIn() }
                    }
                }
            case .starting:
                // "New here?" stays, disabled, so the screen does not change shape while Ring is being prepared.
                SignInView(notice: nil, isStarting: true, join: FeatureFlags.onboarding ? {} : nil) {}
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
                joining = false
                carryOver = nil
            }
        }
        .background(Color.baseBackground.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
    }

    /// Coarse key so screen switches animate without re-animating every detail change.
    private var stateKey: String {
        switch model.state {
        case .launching, .restoring: return "restoring"
        case .signedOut, .starting: return "signedOut"
        case .waitingForRing: return "waiting"
        case .finishingPrevious: return "finishingPrevious"
        case .restoreFailed: return "restoreFailed"
        case .unsupportedSession: return "unsupportedSession"
        case .onboarding: return "onboarding"
        case .authenticated: return "authenticated"
        }
    }
}
