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

    var body: some View {
        Group {
            switch model.state {
            case .launching, .restoring:
                RestoringView()
            case .signedOut(let notice):
                SignInView(notice: notice) {
                    Task { await model.signIn() }
                }
            case .starting:
                SignInView(notice: nil, isStarting: true) {}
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
            case .authenticated(let pubky, let profile):
                MainView(session: model, pubky: pubky, profile: profile, nexus: nexus, preferencesStore: preferences, feeds: feeds, writes: writes(pubky), preferencesSync: preferencesSync(pubky), backgroundActivity: backgroundActivity, blobTransport: blobTransport)
                    .id(pubky)
            }
        }
        .animation(.default, value: stateKey)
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
        case .authenticated: return "authenticated"
        }
    }
}
