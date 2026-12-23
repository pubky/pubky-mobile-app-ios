import Foundation
@preconcurrency import PubkyAppSpecsKit

/// Everything the root views need, wired once at launch.
@MainActor
struct AppDependencies {
    let model: AppSessionModel
    let nexus: NexusRepository
    /// Link preview metadata through the web app's proxy.
    let linkPreviews: LinkPreviewService
    let preferences: PreferencesStore
    let feeds: CustomFeedsRepository
    /// Homeserver writes for the signed-in pubky, through the held session.
    let writes: (String) -> SocialWriteService
    let preferencesSync: (String) -> PreferencesSyncService
    /// Extra time when the app leaves the foreground: the Ring handoff, and a publish under way.
    let backgroundActivity: any BackgroundActivity
    /// Reports and feedback, posted to the web app's support routes.
    let support: SupportService
    /// Homegate's SMS verification (the phone step behind "New here?").
    let homegate: HomegateService
    /// Avatars, media and link-preview images: decoded images in memory over a sized `URLCache`.
    var imageLoader: ImageLoader = .shared
    /// Keeps the read cache's memory layer emptying on a memory warning for as long as the app lives.
    var memoryWarnings: NotificationObservers?
    /// The composer's draft, one per account (behind `FeatureFlags.composerDrafts`).
    var drafts: any ComposerDraftStore = UserDefaultsComposerDraftStore()
    /// The invite code waiting for Ring.
    var pendingInvites: any PendingInviteStore = UserDefaultsPendingInviteStore()
    /// The crate's setter for its discovery policy, in fixture runs too. Tests pass their own.
    var setNetworkPolicy: @MainActor (NetworkPolicy) async throws -> Void = { try await PubkyAppSpecsKit.setNetworkPolicy(policy: $0) }
    #if DEBUG
    /// The Debug network diagnostics screen (Settings ▸ Help). Kept for the process's life, and its probes with it.
    var networkDiagnostics: NetworkDiagnosticsContext?
    #endif

    /// The app's one way to start: the discovery policy, then the session. Nothing can build the crate's client before the
    /// policy is stored, because until `model.start()` the session model is `.launching`: it keeps a callback URL for
    /// later, ignores a scene activation, and the screens that sign in, read or write are not shown.
    func start() async {
        await DiscoveryPolicy.apply(with: setNetworkPolicy)
        await model.start()
    }

    static func live() -> AppDependencies {
        let clock = SystemDeadlineClock()
        let sdk = LivePubkySDKClient()
        let holder = SessionHolder()
        let auth = PubkyAuthService(
            sdk: sdk,
            client: LiveGrantAuthClient(),
            store: KeychainSessionStore(),
            pendingFlows: KeychainPendingFlowStore(),
            holder: holder,
            clock: clock,
            policy: .production,
            currentInviteCode: { UserDefaultsPendingInviteStore().read()?.code }
        )
        let http = URLSessionHTTPClient()
        let profile = ProfileService(configuration: .production, http: http)
        let cache = NexusCache()
        let backgroundActivity = UIApplicationBackgroundActivity()
        let model = AppSessionModel(
            auth: auth,
            profile: profile,
            urlOpener: UIApplicationURLOpener(),
            backgroundActivity: backgroundActivity,
            clock: clock,
            accountData: cache,
            mediaScratch: .app
        )
        let nexus = NexusRepository(
            client: NexusClient(http: http),
            endpoints: NexusEndpoints(configuration: .production),
            cache: cache,
            // Without the feature there is nothing to blur, so nothing about flagged users is kept.
            moderatedUsers: FeatureFlags.moderationBlur ? ModeratedUsers(defaults: .standard) : nil,
            bookmarkURIs: { pubky in
                try await SocialWriteService(sdk: sdk, holder: holder, pubky: pubky).fetchBookmarkedURIs()
            }
        )
        let dependencies = AppDependencies(
            model: model,
            nexus: nexus,
            linkPreviews: LinkPreviewService(http: http, webURL: AppConfiguration.production.webURL),
            preferences: UserDefaultsPreferencesStore(),
            feeds: CustomFeedsRepository(sdk: sdk, holder: holder, cache: cache),
            writes: { pubky in SocialWriteService(sdk: sdk, holder: holder, pubky: pubky) },
            preferencesSync: { pubky in PreferencesSyncService(sdk: sdk, holder: holder, pubky: pubky) },
            backgroundActivity: backgroundActivity,
            support: SupportService(http: http, webURL: AppConfiguration.production.webURL),
            homegate: HomegateService(http: http, baseURL: AppConfiguration.production.homegateURL),
            imageLoader: .shared,
            memoryWarnings: cache.observeMemoryWarnings()
        )
        #if DEBUG
        return dependencies.with(networkDiagnostics: .live(holder: holder))
        #else
        return dependencies
        #endif
    }

    #if DEBUG
    func with(networkDiagnostics: NetworkDiagnosticsContext) -> AppDependencies {
        var copy = self
        copy.networkDiagnostics = networkDiagnostics
        return copy
    }
    #endif

    /// Production builds always use the live wiring. Debug builds honour `-uiFixture <name>`. Photos left from the last
    /// run (a draft, local copies of a post) are deleted first.
    static func forCurrentProcess() -> AppDependencies {
        MediaScratch.app.purge()
        #if DEBUG
        if let fixture = DebugFixture.fromLaunchArguments(ProcessInfo.processInfo.arguments) {
            return fixture.makeDependencies()
        }
        #endif
        return live()
    }
}
