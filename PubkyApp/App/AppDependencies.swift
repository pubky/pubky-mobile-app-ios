import Foundation

/// Everything the root views need, wired once at launch.
@MainActor
struct AppDependencies {
    let model: AppSessionModel
    /// The pubkys Pubky Ring shares, for the sign-in screen.
    let ringKeys: RingKeysModel
    let nexus: NexusRepository
    /// Link preview metadata through the web app's proxy.
    let linkPreviews: LinkPreviewService
    let preferences: PreferencesStore
    let feeds: CustomFeedsRepository
    /// Homeserver writes for the signed-in pubky (session read from the store at write time).
    let writes: (String) -> SocialWriteService
    let preferencesSync: (String) -> PreferencesSyncService
    /// Extra time when the app leaves the foreground: the Ring handoff, and a publish under way.
    let backgroundActivity: any BackgroundActivity
    /// Blob uploads to the signed-in user's homeserver, over the app's one upload session.
    let blobTransport: any BlobTransport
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
    #if DEBUG
    /// Whether the sign-in screen shows the deep-link button. A fixture seam: Release builds always use the flag.
    var showsRingDeepLinkSignIn = FeatureFlags.ringDeepLinkSignIn
    #else
    var showsRingDeepLinkSignIn: Bool { FeatureFlags.ringDeepLinkSignIn }
    #endif

    /// - Parameter configuration: the Nexus and CDN of the profile lookups (the session's and the Ring rows') and of the
    ///   Nexus repository. Everything else (the web app, Homegate, the sign-up homeserver) is always production.
    static func live(configuration: AppConfiguration = .production) -> AppDependencies {
        let clock = SystemDeadlineClock()
        let sdk = LivePubkySDKClient()
        let store = KeychainSessionStore()
        let sharedKeys = SharedPubkyKeychain()
        let auth = PubkyAuthService(sdk: sdk, store: store, sharedKeys: sharedKeys, clock: clock, policy: .production)
        let http = URLSessionHTTPClient()
        let profile = ProfileService(configuration: configuration, http: http)
        let cache = NexusCache()
        let backgroundActivity = UIApplicationBackgroundActivity()
        let urlOpener = UIApplicationURLOpener()
        let model = AppSessionModel(
            auth: auth,
            profile: profile,
            urlOpener: urlOpener,
            backgroundActivity: backgroundActivity,
            clock: clock,
            accountData: cache,
            mediaScratch: .app
        )
        let nexus = NexusRepository(
            client: NexusClient(http: http),
            endpoints: NexusEndpoints(configuration: configuration),
            cache: cache,
            // Without the feature there is nothing to blur, so nothing about flagged users is kept.
            moderatedUsers: FeatureFlags.moderationBlur ? ModeratedUsers(defaults: .standard) : nil
        )
        return AppDependencies(
            model: model,
            ringKeys: RingKeysModel(sharedKeys: sharedKeys, profiles: profile, urlOpener: urlOpener, sdk: sdk),
            nexus: nexus,
            linkPreviews: LinkPreviewService(http: http, webURL: AppConfiguration.production.webURL),
            preferences: UserDefaultsPreferencesStore(),
            feeds: CustomFeedsRepository(sdk: sdk, cache: cache),
            writes: { pubky in SocialWriteService(sdk: sdk, store: store, pubky: pubky) },
            preferencesSync: { pubky in PreferencesSyncService(sdk: sdk, store: store, pubky: pubky) },
            backgroundActivity: backgroundActivity,
            blobTransport: URLSessionBlobTransport(session: .homeserverUploads(policy: .production), builder: StorageRequestBuilder(policy: .production)),
            support: SupportService(http: http, webURL: AppConfiguration.production.webURL),
            homegate: HomegateService(http: http, baseURL: AppConfiguration.production.homegateURL),
            imageLoader: .shared,
            memoryWarnings: cache.observeMemoryWarnings()
        )
    }

    /// Production builds always use the live wiring. Debug builds honour `-uiFixture <name>`, and `-stagingNexus` (see
    /// `AppConfiguration.stagingNexus`). Photos left from the last run (a draft, local copies of a post) are deleted first.
    static func forCurrentProcess() -> AppDependencies {
        MediaScratch.app.purge()
        #if DEBUG
        let arguments = ProcessInfo.processInfo.arguments
        if let fixture = DebugFixture.fromLaunchArguments(arguments) {
            return fixture.makeDependencies()
        }
        if AppConfiguration.usesStagingNexus(launchArguments: arguments) {
            return live(configuration: .stagingNexus)
        }
        #endif
        return live()
    }
}
