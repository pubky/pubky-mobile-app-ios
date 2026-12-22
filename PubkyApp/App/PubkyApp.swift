import SwiftUI

@main
struct PubkyApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @State private var dependencies: AppDependencies

    init() {
        // First, so a crash while the dependencies are built is reported.
        CrashReporting.start()
        _dependencies = State(initialValue: AppDependencies.forCurrentProcess())
    }

    var body: some Scene {
        WindowGroup {
            RootView(model: dependencies.model, nexus: dependencies.nexus, preferences: dependencies.preferences, feeds: dependencies.feeds, writes: dependencies.writes, preferencesSync: dependencies.preferencesSync, backgroundActivity: dependencies.backgroundActivity, drafts: dependencies.drafts, homegate: dependencies.homegate, pendingInvites: dependencies.pendingInvites)
                .environment(\.linkPreviews, dependencies.linkPreviews)
                .environment(\.supportService, dependencies.support)
                .environment(\.imageLoader, dependencies.imageLoader)
                #if DEBUG
                .environment(\.networkDiagnostics, dependencies.networkDiagnostics)
                #endif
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
