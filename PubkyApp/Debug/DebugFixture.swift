#if DEBUG
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// UI-test journeys selected with the `-uiFixture <name>` launch argument. Debug builds only;
/// release builds contain no fixture path.
enum DebugFixture: String, CaseIterable {
    static let launchArgument = "-uiFixture"
    /// `-uiFailPostWrites <n>`: the first n post, reply or repost writes to the fake homeserver fail (a 503), then
    /// writes succeed, so a journey can fail a publish and retry it.
    static let failPostWritesArgument = "-uiFailPostWrites"
    /// `-uiFailProfileWrites <n>`: the same for the first n `profile.json` writes (an Edit profile save, a status, or the
    /// last DELETE of an account deletion). The fake homeserver fails one kind of write at a time: not together with
    /// `-uiFailPostWrites`.
    static let failProfileWritesArgument = "-uiFailProfileWrites"
    /// `-uiFailSupportRequests <n>`: the first n reports or feedback the fake web app receives are refused (a 500 with
    /// the route's message), then they are accepted.
    static let failSupportRequestsArgument = "-uiFailSupportRequests"
    /// `-uiFailWritesTo <fragment> <n>`: the first n writes to URLs containing the fragment (`/bookmarks/`, `/feeds/`) fail
    /// (a 503), then writes succeed, so a journey can refuse a bookmark or a saved feed and try again. One at a time
    /// with `-uiFailPostWrites`, which sets the same transient failure for posts.
    static let failWritesToArgument = "-uiFailWritesTo"
    /// `-uiSmsInfo <geoblocked|unavailable>`: the fake Homegate's availability answer (default: available).
    static let smsInfoArgument = "-uiSmsInfo"
    /// `-uiFailSmsSend <blocked|rateLimited>`: the fake Homegate refuses every send_code that way.
    static let failSmsSendArgument = "-uiFailSmsSend"
    /// `-uiKeepInvite` with a fixture: the saved invite code survives this launch, so a journey can kill the app and see
    /// Install come back. Without it every launch begins with none.
    static let keepInviteArgument = "-uiKeepInvite"
    /// The saved invite code of the fixtures lives in a suite of its own, apart from the app's real defaults.
    static let inviteSuiteName = "app.pubky.mobile.uiFixtureInvite"
    /// `-uiRingWithoutPubky` with `authenticated`: the fake Ring holds no pubky, so it approves only a sign-up link and drops
    /// any other with no callback, as Ring drops a sign-in link then ("No Pubkys exist").
    static let ringWithoutPubkyArgument = "-uiRingWithoutPubky"

    /// Adds the deleting journeys' posts to the fake Nexus feed: two of the viewer's own, a tombstone and a repost of it (see
    /// `NexusFixtures.deletionPosts`).
    static let deletionFixturesArgument = "-uiDeletionFixtures"
    /// Adds the editing journeys' posts to the fake Nexus feed: two of the viewer's own, a short post and an article, on
    /// top (see `NexusFixtures.editPosts`).
    static let editFixturesArgument = "-uiEditFixtures"

    /// `-uiKeepDrafts` with a fixture: the composer's saved draft survives this launch, so a journey can kill the app and
    /// start it again to see the draft come back. Without it every launch begins with no draft (an earlier run's would
    /// reopen a composer over the next journey).
    static let keepDraftsArgument = "-uiKeepDrafts"
    /// The drafts of the fixtures live in a suite of their own, apart from the app's real defaults.
    static let draftsSuiteName = "app.pubky.mobile.uiFixtureDrafts"

    /// Adds the viewer's own collection "Reading list" (holding the feed's first post) to the fake Nexus feeds, and its post
    /// to the fake homeserver, for the collection journeys (see `NexusFixtures.collectionPosts`).
    static let collectionFixturesArgument = "-uiCollectionFixtures"

    /// `-uiV1Fixtures` with `restored`: a migrated user's posts as Nexus serves them since 2026-12-01 are on top of the
    /// fake feed, every reference in the social v1 spelling: a picture and a video (`files/{hash}.{ext}`, no file
    /// metadata), a repost of the picture post, a reply to it, a collection with a v1 envelope and a `deleted: true` post
    /// (see `NexusFixtures.v1Posts`).
    static let v1FixturesArgument = "-uiV1Fixtures"

    /// `-uiLegacyGrant` with `restored`: the stored session restores with only `/pub/pubky.app/:rw` (a pre-social-v1
    /// grant), so launch clears it and shows `.permissionsUpgradeRequired`; signing in again then approves the full
    /// social v1 capabilities through to Home.
    static let legacyGrantArgument = "-uiLegacyGrant"

    /// `-uiTrimmedGrant` with `authenticated`: fake Ring approves with only `/pub/pubky.app/:rw` (missing the social v1
    /// scopes), so the app refuses adoption, revokes it, and lands on `.insufficientPermissions`.
    static let trimmedGrantArgument = "-uiTrimmedGrant"

    /// `-uiMigrationGate` with `restored` or `authenticated`: enables the blocking social v1 migration gate with an
    /// unmigrated account (confirm → progress → summary → Home), isolated to its own ephemeral defaults suite.
    static let migrationGateArgument = "-uiMigrationGate"

    /// `-uiMigrationFail <incomplete|quota|unsupported>` with `-uiMigrationGate`: first run stops on that blocked
    /// screen; tapping Retry then completes the migration cleanly.
    static let migrationFailArgument = "-uiMigrationFail"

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

    /// `-uiLiveNetworkDiagnostics` with a fixture: Settings ▸ Help ▸ Network diagnostics makes the crate's real calls
    /// (read-only, on the public network) and asks about the default homeserver, as when signed out: the fixture's session
    /// is a fake with no homeserver of its own. For recording simulator runs in docs/networking.md (Settings needs a
    /// signed-in user, which Ring cannot give the simulator). Not for UI tests: they must stay offline.
    static let liveNetworkDiagnosticsArgument = "-uiLiveNetworkDiagnostics"

    /// `-uiAttachSampleImage` with a fixture: every composer opens with one photo attached, a JPEG drawn at runtime
    /// (UI tests cannot drive the system photo picker).
    static let sampleImageArgument = "-uiAttachSampleImage"

    /// `-uiNewAccount` with `authenticated` or `restored`: the viewer has no `profile.json` and Nexus does not know them, as
    /// for a pubky Ring just signed up, so signing in starts the onboarding. Without it the fixture viewer has one.
    static let newAccountArgument = "-uiNewAccount"

    /// `-uiArticleSampleCover` with a fixture: Add image on an article's Header section takes `sampleImage()` instead of
    /// opening the photo picker (UI tests cannot drive it).
    static let articleSampleCoverArgument = "-uiArticleSampleCover"

    /// `-uiAvatarSampleImage` with a fixture: choosing an avatar in Edit profile skips the photo picker and the crop
    /// screen and takes `sampleImage()`, cropped to its centred square (UI tests can drive neither the system picker
    /// nor TOCrop's icon buttons).
    static let avatarSampleImageArgument = "-uiAvatarSampleImage"

    /// Empty Keychain: lands on the sign-in screen.
    case signedOut
    /// Sign-in opens a fake Ring that never answers: waiting screen.
    case waiting
    /// Ring cannot be opened: sign-in notice with the App Store link.
    case error
    /// A stored session whose restore never completes: restoring screen.
    case restoring
    /// Fake Ring approves immediately: full sign-in through to the profile.
    case authenticated
    /// A stored session that restores: profile without any approval.
    case restored

    /// Whether this run attaches `sampleImage()` to every new composer.
    static var attachesSampleImage: Bool {
        let arguments = ProcessInfo.processInfo.arguments
        return fromLaunchArguments(arguments) != nil && arguments.contains(sampleImageArgument)
    }

    /// Whether this run picks `sampleImage()` for an article's cover.
    static var addsArticleSampleCover: Bool {
        let arguments = ProcessInfo.processInfo.arguments
        return fromLaunchArguments(arguments) != nil && arguments.contains(articleSampleCoverArgument)
    }

    /// Whether this run picks `sampleImage()` for the avatar in Edit profile.
    static var picksSampleAvatar: Bool {
        let arguments = ProcessInfo.processInfo.arguments
        return fromLaunchArguments(arguments) != nil && arguments.contains(avatarSampleImageArgument)
    }

    /// `-uiAvatarSampleImage`'s pick: what a person picking a photo and tapping Done on the crop does, through the same
    /// model calls (the downsample, then `cropFinished(rect:)` with the centred square).
    @MainActor
    static func pickSampleAvatar(_ model: EditProfileModel) async {
        await model.pickAvatar { sampleImage() }
        guard let source = model.pendingCrop else { return }
        let width = CGFloat(source.image.width), height = CGFloat(source.image.height)
        let side = min(width, height)
        await model.cropFinished(rect: CGRect(x: (width - side) / 2, y: (height - side) / 2, width: side, height: side))
    }

    /// A 320×240 JPEG of coloured squares in the scratch directory, where `PickedImageFile` leaves a pick; nil when
    /// it cannot be drawn or written.
    static func sampleImage() -> URL? {
        let width = 320, height = 240, square = 40
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: space, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
        else { return nil }
        for x in stride(from: 0, to: width, by: square) {
            for y in stride(from: 0, to: height, by: square) {
                let shade = CGFloat((x / square + y / square) % 4) / 4
                context.setFillColor(red: 0.2 + shade * 0.6, green: 0.5, blue: 1 - shade * 0.6, alpha: 1)
                context.fill(CGRect(x: x, y: y, width: square, height: square))
            }
        }
        let data = NSMutableData()
        guard let image = context.makeImage(),
              let destination = CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil)
        else { return nil }
        CGImageDestinationAddImage(destination, image, nil)
        guard CGImageDestinationFinalize(destination), let url = try? MediaScratch.app.newFileURL(pathExtension: "jpeg") else { return nil }
        do {
            try (data as Data).write(to: url)
            return url
        } catch {
            return nil
        }
    }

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
        let opener = FakeURLOpener()
        let arguments = ProcessInfo.processInfo.arguments
        let replyParent = arguments.firstIndex(of: Self.replyParentArgument).flatMap { arguments.indices.contains($0 + 1) ? arguments[$0 + 1] : nil }
        let liveViewer = arguments.firstIndex(of: Self.liveViewerArgument).flatMap { arguments.indices.contains($0 + 1) ? arguments[$0 + 1] : nil }
        let newAccount = arguments.contains(Self.newAccountArgument)
        let moderation = arguments.contains(ModerationFixtures.argument)
        let nexusResponder = NexusFixtures.responder(replyParent: replyParent, deletionFixtures: arguments.contains(Self.deletionFixturesArgument), editFixtures: arguments.contains(Self.editFixturesArgument), collectionFixtures: arguments.contains(Self.collectionFixturesArgument), newAccount: newAccount, v1Fixtures: arguments.contains(Self.v1FixturesArgument))
        let http: any HTTPClient = liveViewer == nil
            ? FakeHTTPClient(moderation ? ModerationFixtures.responder(wrapping: nexusResponder, includingCollection: arguments.contains(ModerationFixtures.collectionArgument)) : nexusResponder)
            : URLSessionHTTPClient()

        switch self {
        case .signedOut:
            sdk = FakePubkySDKClient(awaitBehavior: .hang)
            store = InMemorySessionStore()
        case .waiting:
            sdk = FakePubkySDKClient(awaitBehavior: .hang)
            store = InMemorySessionStore()
        case .error:
            sdk = FakePubkySDKClient(awaitBehavior: .hang)
            store = InMemorySessionStore()
            opener.result = false
        case .restoring:
            sdk = FakePubkySDKClient(revalidateBehavior: .hang)
            store = InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret))
        case .authenticated:
            sdk = FakePubkySDKClient()
            store = InMemorySessionStore()
        case .restored:
            let viewer = liveViewer ?? SDKFixtures.pubky
            let secret = SDKFixtures.wellFormedSecret(for: viewer)
            let caps = arguments.contains(Self.legacyGrantArgument) ? [AuthPolicy.appCapabilities] : SDKFixtures.defaultCapabilities
            sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.sessionResponse(pubky: viewer, sessionSecret: secret, capabilities: caps)))
            store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: secret))
        }
        let migrationGate = arguments.contains(Self.migrationGateArgument)
        let migrationFail = arguments.firstIndex(of: Self.migrationFailArgument).flatMap { arguments.indices.contains($0 + 1) ? arguments[$0 + 1] : nil }
        let migrationDefaults: UserDefaults?
        if migrationGate {
            let suite = "app.pubky.mobile.uiFixtureMigration"
            let defaults = UserDefaults(suiteName: suite)
            defaults?.removePersistentDomain(forName: suite)
            migrationDefaults = defaults
            var runs: [Result<SocialMigrationReport, SessionCallError>] = []
            if let migrationFail {
                switch migrationFail {
                case "quota":
                    runs.append(.success(SocialMigrationReport(
                        status: "paused", transformRev: SocialMigrationConstants.transformRev, done: 1, total: 3,
                        skippedCount: 0, droppedProfileImage: 0, droppedProfileLinks: 0,
                        errorCode: "QUOTA", errorMessage: "Out of space", needBytes: 2_500_000, legacyDataFound: false
                    )))
                case "unsupported":
                    runs.append(.success(SocialMigrationReport(
                        status: "aborted", transformRev: SocialMigrationConstants.transformRev, done: 0, total: 3,
                        skippedCount: 0, droppedProfileImage: 0, droppedProfileLinks: 0,
                        errorCode: "PRIV_UNSUPPORTED", errorMessage: "Unsupported", needBytes: nil, legacyDataFound: false
                    )))
                default:
                    runs.append(.success(SocialMigrationReport(
                        status: "incomplete", transformRev: SocialMigrationConstants.transformRev, done: 1, total: 3,
                        skippedCount: 0, droppedProfileImage: 0, droppedProfileLinks: 0,
                        errorCode: "IO_ERROR", errorMessage: "Unreachable", needBytes: nil, legacyDataFound: false
                    )))
                }
            }
            runs.append(.success(.done(done: 3, total: 3, skippedCount: 1, droppedProfileImage: 0, droppedProfileLinks: 1)))
            sdk.configureMigration(
                flag: .success(nil),
                hasLegacyData: .success(true),
                runs: runs,
                progressSteps: [
                    SocialMigrationProgress(phase: "listing", pass: nil, done: 0, total: 3),
                    SocialMigrationProgress(phase: "migrating", pass: "posts", done: 2, total: 3),
                    SocialMigrationProgress(phase: "flag", pass: nil, done: 3, total: 3),
                ],
                stepDelay: .milliseconds(150)
            )
        } else {
            migrationDefaults = nil
        }

        let holder = SessionHolder()
        let auth = PubkyAuthService(sdk: sdk, client: sdk, store: store, pendingFlows: InMemoryPendingFlowStore(), holder: holder, clock: clock, policy: .production)
        let profile = ProfileService(configuration: .production, http: http)
        let model = AppSessionModel(
            auth: auth,
            profile: profile,
            urlOpener: opener,
            backgroundActivity: NoopBackgroundActivity(),
            clock: clock,
            mediaScratch: .app,
            runsMigrationGate: migrationGate,
            migrationRecords: migrationGate ? SocialMigrationRecordStore(defaults: migrationDefaults) : nil,
            migrationRetryDelays: migrationGate ? [] : SocialMigrationConstants.autoRetryDelays
        )

        if self == .authenticated || (self == .restored && arguments.contains(Self.legacyGrantArgument)) {
            // Simulate Ring: open the x-success callback back into the app, then the approval arrives on the relay. Real Bitkit
            // never calls back, so a `bitkit://` link only gets the approval.
            let withoutPubky = arguments.contains(Self.ringWithoutPubkyArgument)
            let approvedCaps = arguments.contains(Self.trimmedGrantArgument) ? [AuthPolicy.appCapabilities] : SDKFixtures.defaultCapabilities
            opener.onOpen = { url in
                if withoutPubky, !url.absoluteString.hasPrefix("pubkyauth://signup_grant") { return }
                guard let callback = FakeURLOpener.callbackURL(in: url, key: "x-success") else { return }
                let callsBack = url.scheme != "bitkit"
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(300))
                    if callsBack { await model.handle(url: callback) }
                    sdk.resolveNextAwait(with: SDKFixtures.sessionResponse(sessionSecret: SDKFixtures.wellFormedSessionSecret, capabilities: approvedCaps))
                }
            }
        }

        // Photo posts' media files go through the fake session (`putFile`, a HEAD before it). The account's files, for
        // the authenticated `session.listAll` of an account deletion.
        let accountViewer = liveViewer ?? SDKFixtures.pubky
        for url in SDKFixtures.accountListing(for: accountViewer) {
            sdk.setPublicFile("{}", at: url)
        }

        let cache = NexusCache.inMemoryOnly()
        let nexus = NexusRepository(
            client: NexusClient(http: http),
            endpoints: NexusEndpoints(configuration: .production),
            cache: cache,
            // Memory only: a UI run leaves no saved set behind.
            moderatedUsers: ModeratedUsers(),
            bookmarkURIs: { pubky in
                try await SocialWriteService(sdk: sdk, holder: holder, pubky: pubky).fetchBookmarkedURIs()
            }
        )
        sdk.seedPublic(directory: CustomFeedsRepository.directory(for: SDKFixtures.pubky), files: NexusFixtures.customFeedFiles)
        // Seed the viewer's two default private bookmarks under `/priv/social/v1/bookmarks/` so Bookmarks & Followed Collections load.
        for (url, json) in NexusFixtures.bookmarkFiles(for: SDKFixtures.pubky) {
            sdk.setPublicFile(json, at: url)
        }
        // A profile save reads `/pub/social/v1/profile.json` first and merges into it: the viewer's, which then holds what the last save
        // sent. Every viewer has one (a live viewer too, or the check after sign-in would start the onboarding for them),
        // except in a new account's journeys, where the first save writes it.
        if newAccount {
            UserDefaults.standard.removeObject(forKey: AccountDefaults.profileExistsKey(liveViewer ?? SDKFixtures.pubky))
        } else {
            for viewer in Set([SDKFixtures.pubky, liveViewer ?? SDKFixtures.pubky]) {
                sdk.setPublicFile(SDKFixtures.profileJSON, at: SocialWriteService.profileURI(viewer))
            }
            if let liveViewer { UserDefaults.standard.set(true, forKey: AccountDefaults.profileExistsKey(liveViewer)) }
        }
        sdk.storeWrites(toURLsContaining: "/profile.json")
        // Saved feeds, bookmarks, mutes, and v1 posts (a collection is a post) stay on the fake homeserver afterwards.
        sdk.storeWrites(toURLsContaining: "/feeds/")
        sdk.storeWrites(toURLsContaining: "/bookmarks/")
        sdk.storeWrites(toURLsContaining: "/mutes/")
        sdk.storeWrites(toURLsContaining: "/pub/social/v1/posts/")
        if arguments.contains(Self.editFixturesArgument) {
            for (url, json) in NexusFixtures.editStoredFiles(for: SDKFixtures.pubky) {
                sdk.setPublicFile(json, at: url)
            }
        }
        if arguments.contains(Self.collectionFixturesArgument) {
            let versionURL = "pubky://\(SDKFixtures.pubky)/pub/social/v1/posts/\(NexusFixtures.readingListID)/\(NexusFixtures.readingListID).json"
            sdk.setPublicFile(NexusFixtures.readingListStoredJSON, at: versionURL)
        }
        if let viewer = liveViewer, let index = arguments.firstIndex(of: Self.liveMutesArgument), arguments.indices.contains(index + 2), let delay = Double(arguments[index + 2]) {
            let directory = "pubky://\(viewer)/priv/social/v1/mutes/"
            let files = arguments[index + 1].split(separator: ",").map { ("\(directory)\($0).json", "{\"created_at\":0}") }
            sdk.seedPublic(directory: directory, files: Dictionary(uniqueKeysWithValues: files))
            sdk.holdReads()
            Task {
                try? await Task.sleep(for: .seconds(delay))
                sdk.releaseReads()
            }
        }
        if let index = arguments.firstIndex(of: Self.failPostWritesArgument), arguments.indices.contains(index + 1), let count = Int(arguments[index + 1]) {
            sdk.failNextWrites(count, forURLsContaining: "/posts/")
        }
        if let index = arguments.firstIndex(of: Self.failProfileWritesArgument), arguments.indices.contains(index + 1), let count = Int(arguments[index + 1]) {
            sdk.failNextWrites(count, forURLsContaining: "/profile.json")
        }
        if let index = arguments.firstIndex(of: Self.failWritesToArgument), arguments.indices.contains(index + 2), let count = Int(arguments[index + 2]) {
            sdk.failNextWrites(count, forURLsContaining: arguments[index + 1])
        }
        let drafts = UserDefaultsComposerDraftStore(suiteName: Self.draftsSuiteName)
        if !arguments.contains(Self.keepDraftsArgument) {
            for viewer in Set([SDKFixtures.pubky, liveViewer ?? SDKFixtures.pubky]) { drafts.remove(pubky: viewer) }
        }
        // Always the fake web app, also with `-uiLiveViewer`: a simulator run must never file a real report.
        let supportFailures = arguments.firstIndex(of: Self.failSupportRequestsArgument).flatMap { index in
            arguments.indices.contains(index + 1) ? Int(arguments[index + 1]) : nil
        } ?? 0
        // Always the fake Homegate, also with `-uiLiveViewer`: a fixture run must never text a real phone.
        let smsInfo = arguments.firstIndex(of: Self.smsInfoArgument).flatMap { index in
            arguments.indices.contains(index + 1) ? arguments[index + 1] : nil
        }
        let failSmsSend = arguments.firstIndex(of: Self.failSmsSendArgument).flatMap { index in
            arguments.indices.contains(index + 1) ? arguments[index + 1] : nil
        }
        let pendingInvites = UserDefaultsPendingInviteStore(suiteName: Self.inviteSuiteName)
        if !arguments.contains(Self.keepInviteArgument) { pendingInvites.remove() }
        let dependencies = AppDependencies(
            model: model,
            nexus: nexus,
            linkPreviews: LinkPreviewService(http: http, webURL: AppConfiguration.production.webURL),
            preferences: InMemoryPreferencesStore(),
            feeds: CustomFeedsRepository(sdk: sdk, holder: holder, cache: cache),
            writes: { pubky in SocialWriteService(sdk: sdk, holder: holder, pubky: pubky) },
            preferencesSync: { pubky in PreferencesSyncService(sdk: sdk, holder: holder, pubky: pubky) },
            backgroundActivity: NoopBackgroundActivity(),
            support: SupportService(http: FakeHTTPClient(SupportFixtures.responder(failingFirst: supportFailures)), webURL: AppConfiguration.production.webURL),
            homegate: HomegateService(http: FakeHTTPClient(HomegateFixtures.responder(info: smsInfo, failSend: failSmsSend)), baseURL: AppConfiguration.production.homegateURL),
            // Offline images (ImageFixtures), except for a live viewer, whose real posts load from the CDN.
            imageLoader: moderation ? ModerationFixtures.imageLoader() : liveViewer == nil ? ImageFixtures.loader() : .shared,
            drafts: drafts,
            pendingInvites: pendingInvites
        )
        // Fixed answers, so Settings ▸ Help ▸ Network diagnostics never reaches the network in a fixture run, unless asked.
        let diagnostics: NetworkDiagnosticsContext = if arguments.contains(Self.liveNetworkDiagnosticsArgument) {
            NetworkDiagnosticsContext(client: LiveNetworkDiagnosticsClient(), defaultHomeserver: AppConfiguration.production.homeserver, boundHomeserver: { nil }, environment: NetworkDiagnosticsContext.currentEnvironment)
        } else {
            .live(holder: holder, client: FixtureNetworkDiagnosticsClient())
        }
        return dependencies.with(networkDiagnostics: diagnostics)
    }

    /// `-uiAttachSampleFiles` with a fixture: every composer opens with a video as if from Photos, a WAV and a PDF as if
    /// from Files, all drawn at launch (UI tests cannot drive the system pickers).
    static let sampleFilesArgument = "-uiAttachSampleFiles"

    /// Whether this run attaches `sampleFilePicks()` to every new composer.
    static var attachesSampleFiles: Bool {
        let arguments = ProcessInfo.processInfo.arguments
        return fromLaunchArguments(arguments) != nil && arguments.contains(sampleFilesArgument)
    }

    /// The three picks of `-uiAttachSampleFiles`, as the pickers would hand them over: a QuickTime movie as from
    /// Photos, the others as from Files.
    static func sampleFilePicks() -> [AttachmentPick] {
        let directory = MediaScratch.app.directory
        return [
            AttachmentPick(expected: .video) {
                (try? await MediaFixtures.quickTimeMovie(in: directory)).map { PickedFile(url: $0, name: "Sample video.mov", origin: .photos) }
            },
            AttachmentPick(expected: nil) {
                (try? MediaFixtures.wav(in: directory)).map { PickedFile(url: $0, name: "Sample audio.wav", origin: .files) }
            },
            AttachmentPick(expected: nil) {
                (try? MediaFixtures.pdf(in: directory)).map { PickedFile(url: $0, name: "Sample document.pdf", origin: .files) }
            },
        ]
    }
}
#endif
