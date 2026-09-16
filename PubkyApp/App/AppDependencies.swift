import Foundation

/// Everything the root views need, wired once at launch.
@MainActor
struct AppDependencies {
    let model: AppSessionModel
    let nexus: NexusRepository
    let preferences: PreferencesStore

    static func live() -> AppDependencies {
        let clock = SystemDeadlineClock()
        let sdk = LivePubkySDKClient()
        let store = KeychainSessionStore()
        let auth = PubkyAuthService(sdk: sdk, store: store, clock: clock, policy: .production)
        let http = URLSessionHTTPClient()
        let profile = ProfileService(configuration: .production, http: http)
        let model = AppSessionModel(
            auth: auth,
            profile: profile,
            urlOpener: UIApplicationURLOpener(),
            backgroundActivity: UIApplicationBackgroundActivity(),
            clock: clock
        )
        let nexus = NexusRepository(
            client: NexusClient(http: http),
            endpoints: NexusEndpoints(configuration: .production),
            cache: NexusCache()
        )
        return AppDependencies(model: model, nexus: nexus, preferences: UserDefaultsPreferencesStore())
    }

    /// Production builds always use the live wiring. Debug builds honour `-uiFixture <name>`.
    static func forCurrentProcess() -> AppDependencies {
        #if DEBUG
        if let fixture = DebugFixture.fromLaunchArguments(ProcessInfo.processInfo.arguments) {
            return fixture.makeDependencies()
        }
        #endif
        return live()
    }
}
