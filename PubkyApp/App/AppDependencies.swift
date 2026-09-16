import Foundation

/// Everything the root model needs, wired once at launch.
@MainActor
struct AppDependencies {
    let model: AppSessionModel

    static func live() -> AppDependencies {
        let clock = SystemDeadlineClock()
        let auth = PubkyAuthService(
            sdk: LivePubkySDKClient(),
            store: KeychainSessionStore(),
            clock: clock,
            policy: .production
        )
        let profile = ProfileService(configuration: .production, http: URLSessionHTTPClient())
        let model = AppSessionModel(
            auth: auth,
            profile: profile,
            urlOpener: UIApplicationURLOpener(),
            backgroundActivity: UIApplicationBackgroundActivity(),
            clock: clock
        )
        return AppDependencies(model: model)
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
