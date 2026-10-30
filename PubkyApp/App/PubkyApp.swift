import SwiftUI

@main
struct PubkyApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @State private var dependencies: AppDependencies
    @State private var pulseConsent: PulseConsentModel

    init() {
        // First, so a crash while the dependencies are built is reported.
        CrashReporting.start()
        let pulseConsent = PulseConsentModel.live()
        pulseConsent.start()
        _pulseConsent = State(initialValue: pulseConsent)
        _dependencies = State(initialValue: AppDependencies.forCurrentProcess())
    }

    var body: some Scene {
        WindowGroup {
            RootView(model: dependencies.model, ringKeys: dependencies.ringKeys, showsRingDeepLinkSignIn: dependencies.showsRingDeepLinkSignIn, nexus: dependencies.nexus, preferences: dependencies.preferences, feeds: dependencies.feeds, writes: dependencies.writes, preferencesSync: dependencies.preferencesSync, backgroundActivity: dependencies.backgroundActivity, blobTransport: dependencies.blobTransport, drafts: dependencies.drafts, homegate: dependencies.homegate, pendingInvites: dependencies.pendingInvites)
                .environment(\.linkPreviews, dependencies.linkPreviews)
                .environment(\.supportService, dependencies.support)
                .environment(\.imageLoader, dependencies.imageLoader)
                .environment(pulseConsent)
                .overlay(alignment: .bottom) { PulseConsentPrompt(consent: pulseConsent) }
                .task { await dependencies.model.start() }
                .onOpenURL { url in
                    Task { await dependencies.model.handle(url: url) }
                }
                .onChange(of: scenePhase) { _, phase in
                    guard phase == .active else { return }
                    Task { await dependencies.model.sceneDidBecomeActive() }
                }
        }
    }
}
