#if DEBUG
import Foundation

/// UI-test journeys selected with the `-uiFixture <name>` launch argument. Debug builds only;
/// release builds contain no fixture path.
enum DebugFixture: String, CaseIterable {
    static let launchArgument = "-uiFixture"
    /// `-uiFailPostWrites <n>`: the first n post or reply writes to the fake homeserver fail (a 503), then
    /// writes succeed, so a journey can fail a publish and retry it.
    static let failPostWritesArgument = "-uiFailPostWrites"
    /// Adds the deleting journeys' posts to the fake Nexus feed: two of the viewer's own, a tombstone and a repost of it (see
    /// `NexusFixtures.deletionPosts`).
    static let deletionFixturesArgument = "-uiDeletionFixtures"

    /// `-uiReplyParent <image|link>`: a post with only that kind of media is the first card of the feed, for
    /// journeys that reply to it (`NexusFixtures.replyParent(named:)`).
    static let replyParentArgument = "-uiReplyParent"

    /// `-uiLiveViewer <pubky>` with `restored`: reads the real Nexus and link-preview proxy as that account, for
    /// reproducing feed issues with real data in the simulator (Ring cannot sign in there). Writes still go to the
    /// fake homeserver, so nothing is ever published. Not for UI tests: they must stay offline.
    static let liveViewerArgument = "-uiLiveViewer"

    /// `-uiLiveMutes <pubky,…> <seconds>` with `-uiLiveViewer`: the viewer's homeserver lists those accounts as
    /// muted, and every homeserver read waits that many seconds first, the way mutes can arrive after the first
    /// page when signing in on a slow network.
    static let liveMutesArgument = "-uiLiveMutes"

    /// Empty Keychain: lands on the sign-in screen.
    case signedOut
    /// Sign-in opens a fake Ring that never answers: waiting screen.
    case waiting
    /// Blocked-worker cap already reached: tapping sign-in shows the lockout screen.
    case finishingPrevious
    /// Ring cannot be opened: sign-in notice with the App Store link.
    case error
    /// A stored session whose revalidation never completes: restoring screen.
    case restoring
    /// Fake Ring approves immediately: full sign-in through to the profile.
    case authenticated
    /// A stored session that revalidates: profile without any approval.
    case restored

    static func fromLaunchArguments(_ arguments: [String]) -> DebugFixture? {
        guard let index = arguments.firstIndex(of: launchArgument), arguments.indices.contains(index + 1) else {
            return nil
        }
        return DebugFixture(rawValue: arguments[index + 1])
    }

    @MainActor
    func makeDependencies() -> AppDependencies {
        let clock = SystemDeadlineClock()
        let sdk: FakePubkySDKClient
        let store: InMemorySessionStore
        var policy = AuthPolicy.production
        let opener = FakeURLOpener()
        let arguments = ProcessInfo.processInfo.arguments
        let replyParent = arguments.firstIndex(of: Self.replyParentArgument).flatMap { arguments.indices.contains($0 + 1) ? arguments[$0 + 1] : nil }
        let liveViewer = arguments.firstIndex(of: Self.liveViewerArgument).flatMap { arguments.indices.contains($0 + 1) ? arguments[$0 + 1] : nil }
        let http: any HTTPClient = liveViewer == nil
            ? FakeHTTPClient(NexusFixtures.responder(replyParent: replyParent, deletionFixtures: arguments.contains(Self.deletionFixturesArgument)))
            : URLSessionHTTPClient()

        switch self {
        case .signedOut:
            sdk = FakePubkySDKClient(awaitBehavior: .hang)
            store = InMemorySessionStore()
        case .waiting:
            sdk = FakePubkySDKClient(awaitBehavior: .hang)
            store = InMemorySessionStore()
        case .finishingPrevious:
            sdk = FakePubkySDKClient(awaitBehavior: .hang)
            store = InMemorySessionStore()
            policy.maxBlockedAwaits = 0
        case .error:
            sdk = FakePubkySDKClient(awaitBehavior: .hang)
            store = InMemorySessionStore()
            opener.result = false
        case .restoring:
            sdk = FakePubkySDKClient(revalidateBehavior: .hang)
            store = InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret))
        case .authenticated:
            sdk = FakePubkySDKClient(awaitBehavior: .immediate(SDKFixtures.sessionResponse(sessionSecret: SDKFixtures.wellFormedSessionSecret)))
            store = InMemorySessionStore()
        case .restored:
            let viewer = liveViewer ?? SDKFixtures.pubky
            let secret = SDKFixtures.wellFormedSecret(for: viewer)
            sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.sessionResponse(pubky: viewer, sessionSecret: secret)))
            store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: secret))
        }
        // Photo posts resolve the viewer's homeserver (homeserver.pubky.app's records); the blobs go to a
        // `FakeBlobTransport`.
        for viewer in Set([SDKFixtures.pubky, liveViewer ?? SDKFixtures.pubky]) {
            sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: viewer)
        }
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)

        let auth = PubkyAuthService(sdk: sdk, store: store, clock: clock, policy: policy)
        let profile = ProfileService(configuration: .production, http: http)
        let model = AppSessionModel(
            auth: auth,
            profile: profile,
            urlOpener: opener,
            backgroundActivity: NoopBackgroundActivity(),
            clock: clock,
            mediaScratch: .app
        )

        if case .authenticated = self {
            // Simulate Ring: approve, then open the x-success callback back into the app.
            opener.onOpen = { url in
                guard let callback = FakeURLOpener.callbackURL(in: url, key: "x-success") else { return }
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(300))
                    await model.handle(url: callback)
                }
            }
        }

        let cache = NexusCache.inMemoryOnly()
        let nexus = NexusRepository(
            client: NexusClient(http: http),
            endpoints: NexusEndpoints(configuration: .production),
            cache: cache
        )
        sdk.seedPublic(directory: CustomFeedsRepository.directory(for: SDKFixtures.pubky), files: NexusFixtures.customFeedFiles)
        if let viewer = liveViewer, let index = arguments.firstIndex(of: Self.liveMutesArgument), arguments.indices.contains(index + 2), let delay = Double(arguments[index + 2]) {
            let directory = "pubky://\(viewer)/pub/pubky.app/mutes/"
            let files = arguments[index + 1].split(separator: ",").map { ("\(directory)\($0)", "{\"created_at\":0}") }
            sdk.seedPublic(directory: directory, files: Dictionary(uniqueKeysWithValues: files))
            sdk.holdReads()
            Task {
                try? await Task.sleep(for: .seconds(delay))
                sdk.releaseReads()
            }
        }
        if let index = arguments.firstIndex(of: Self.failPostWritesArgument), arguments.indices.contains(index + 1), let count = Int(arguments[index + 1]) {
            sdk.failNextWrites(count, forURLsContaining: "/pub/pubky.app/posts/")
        }
        return AppDependencies(
            model: model,
            nexus: nexus,
            linkPreviews: LinkPreviewService(http: http, webURL: AppConfiguration.production.webURL),
            preferences: InMemoryPreferencesStore(),
            feeds: CustomFeedsRepository(sdk: sdk, cache: cache),
            writes: { pubky in SocialWriteService(sdk: sdk, store: store, pubky: pubky) },
            preferencesSync: { pubky in PreferencesSyncService(sdk: sdk, store: store, pubky: pubky) },
            backgroundActivity: NoopBackgroundActivity(),
            blobTransport: FakeBlobTransport()
        )
    }
}
#endif
