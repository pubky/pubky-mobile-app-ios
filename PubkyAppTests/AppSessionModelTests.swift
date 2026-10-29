import Foundation
import Testing
@testable import PubkyApp

@MainActor
struct AppSessionModelTests {
    @MainActor
    struct Harness {
        let sdk: FakePubkySDKClient
        let store: InMemorySessionStore
        let clock: ManualDeadlineClock
        let opener: FakeURLOpener
        let http: FakeHTTPClient
        let keys: FakeSharedPubkyKeys
        let service: PubkyAuthService
        let model: AppSessionModel

        init(
            policy: AuthPolicy = .production,
            sdk: FakePubkySDKClient = FakePubkySDKClient(),
            store: InMemorySessionStore = InMemorySessionStore(),
            http: FakeHTTPClient = FakeHTTPClient(status: 200, body: FakeHTTPClient.userDetailsJSON()),
            keys: FakeSharedPubkyKeys = FakeSharedPubkyKeys(),
            accountData: (any AccountScopedStore)? = nil,
            accountDefaults: UserDefaults? = nil,
            mediaScratch: MediaScratch? = nil,
            checksProfile: Bool = FeatureFlags.onboarding,
            profileJSON: String? = SDKFixtures.profileJSON
        ) {
            self.sdk = sdk
            self.store = store
            self.http = http
            self.keys = keys
            // The fixture pubky has published a profile, unless a test says otherwise: the check after sign-in finds it.
            sdk.setPublicFile(profileJSON, at: SocialWriteService.profileURI(SDKFixtures.pubky))
            clock = ManualDeadlineClock()
            opener = FakeURLOpener()
            service = PubkyAuthService(sdk: sdk, store: store, sharedKeys: keys, clock: clock, policy: policy)
            model = AppSessionModel(
                auth: service,
                profile: ProfileService(configuration: .production, http: http),
                urlOpener: opener,
                backgroundActivity: NoopBackgroundActivity(),
                clock: clock,
                accountData: accountData,
                accountDefaults: accountDefaults,
                mediaScratch: mediaScratch,
                checksProfile: checksProfile
            )
        }

        /// Launches into the signed-out screen.
        func launchSignedOut() async {
            await model.start()
            #expect(model.state == .signedOut(notice: nil))
        }

        var liveAttempt: AuthAttempt? {
            if case .waitingForRing(let attempt, _) = model.state { return attempt }
            return nil
        }

        func callback(_ kind: AuthCallbackKind, attempt: UUID, extraQuery: String = "") -> URL {
            let base = XCallbackURLBuilder.callbackURL(policy: service.policy, kind: kind, attempt: attempt)
            return URL(string: base.absoluteString + extraQuery)!
        }

        /// Polls until the model reaches an authenticated state with a settled profile.
        func waitForProfile(timeout: Duration = .seconds(2)) async -> ProfileState? {
            let deadline = ContinuousClock.now.advanced(by: timeout)
            while ContinuousClock.now < deadline {
                if case .authenticated(_, let profile) = model.state, profile != .loading { return profile }
                try? await Task.sleep(for: .milliseconds(5))
            }
            return nil
        }
    }

    private let sessionResponse = SDKFixtures.sessionResponse()

    // MARK: Launch

    @Test func launchWithoutSessionShowsSignIn() async {
        let h = Harness()
        #expect(h.model.state == .launching)
        await h.launchSignedOut()
    }

    @Test func launchWithSessionRestoresThroughRestoring() async {
        let h = Harness(store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)))
        await h.model.start()
        if case .authenticated(let pubky, _) = h.model.state { #expect(pubky == SDKFixtures.pubky) } else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.sdk.awaitCalls == 0, "restore never touches the auth flow")
        let profile = await h.waitForProfile()
        if case .loaded(let userProfile)? = profile { #expect(userProfile.name == "Satoshi") } else { Issue.record("expected loaded profile") }
    }

    @Test func launchWithLockedKeychainStaysRestoringThenRetriesOnActive() async {
        let h = Harness(store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)))
        h.store.failNextRead(with: .interactionNotAllowed)
        await h.model.start()
        #expect(h.model.state == .restoring)

        await h.model.sceneDidBecomeActive()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated after retry, got \(h.model.state)") }
    }

    @Test func launchWithTransientFailureOffersRetryAndSignOut() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse("Failed to revalidate session: 503")))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)))
        await h.model.start()
        if case .restoreFailed = h.model.state {} else { Issue.record("expected restoreFailed") }
        #expect(h.store.hasRecord)

        h.sdk.setRevalidateBehavior(.respond(sessionResponse))
        await h.model.retryRestore()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated after retry") }
    }

    @Test func launchWithUnsupportedRecordOffersSignOutOnly() async {
        let h = Harness(store: InMemorySessionStore(rawRecord: Data("{\"schema\":9}".utf8)))
        await h.model.start()
        #expect(h.model.state == .unsupportedSession)
        await h.model.signOut()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(!h.store.hasRecord)
    }

    @Test func launchWithExpiredSessionSignsOut() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(RevalidationFailure.invalidatedMessage)))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)))
        await h.model.start()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(!h.store.hasRecord)
    }

    // MARK: Sign in, happy path via x-success

    @Test func signInOpensRingWithoutAwaitingThenAwaitsOnSuccessCallback() async throws {
        let h = Harness()
        await h.launchSignedOut()

        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        #expect(h.model.state == .waitingForRing(attempt, awaiting: false))
        #expect(h.opener.openedURLs == [attempt.authorizationURL])
        #expect(h.sdk.awaitCalls == 0)

        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        #expect(h.model.state == .waitingForRing(attempt, awaiting: true))

        h.sdk.resolveNextAwait(with: sessionResponse)
        await handling.value

        if case .authenticated(let pubky, _) = h.model.state { #expect(pubky == SDKFixtures.pubky) } else { Issue.record("expected authenticated") }
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret), "persisted before publish")
        #expect(await h.waitForProfile() != nil)
    }

    @Test func manualReturnStartsTheAwait() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)

        let activation = Task { await h.model.sceneDidBecomeActive() }
        #expect(await h.sdk.waitForPendingAwaits(1))
        #expect(h.model.state == .waitingForRing(attempt, awaiting: true))

        // a second activation or a late x-success must not start another await
        await h.model.sceneDidBecomeActive()
        await h.model.handle(url: h.callback(.success, attempt: attempt.id))
        #expect(h.sdk.awaitCalls == 1)

        h.sdk.resolveNextAwait(with: sessionResponse)
        await activation.value
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated") }
    }

    // MARK: Cancel paths leave nothing blocked

    @Test func cancelBeforeApprovalReturnsToSignInAndNextSignInWorks() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        _ = try #require(h.liveAttempt)

        h.model.cancelSignIn()
        #expect(h.model.state == .signedOut(notice: .cancelled))
        #expect(h.sdk.awaitCalls == 0)

        await h.model.signIn()
        #expect(h.liveAttempt != nil)
        #expect(h.sdk.startCalls.count == 2)
    }

    @Test func ringCancelCallbackReturnsToSignIn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.model.handle(url: h.callback(.cancel, attempt: attempt.id))
        #expect(h.model.state == .signedOut(notice: .cancelled))
        #expect(h.sdk.awaitCalls == 0)
    }

    @Test func ringErrorCallbackMapsCodeAndIgnoresMessage() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.model.handle(url: h.callback(.error, attempt: attempt.id, extraQuery: "&errorCode=AUTH_FAILED&errorMessage=<script>"))
        #expect(h.model.state == .signedOut(notice: .ringDeclined(.authFailed)))
        #expect(h.sdk.awaitCalls == 0)
    }

    @Test func deadlineExpiryReturnsToSignIn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        _ = try #require(h.liveAttempt)

        h.clock.advance(by: .seconds(301))
        await h.model.sceneDidBecomeActive()
        #expect(h.model.state == .signedOut(notice: .expired))
        #expect(h.sdk.awaitCalls == 0, "an expired attempt is never awaited")
    }

    @Test func deadlineTimerFiresWithoutUserAction() async throws {
        var policy = AuthPolicy.production
        policy.attemptTimeout = .milliseconds(50)
        let h = Harness(policy: policy)
        await h.launchSignedOut()
        await h.model.signIn()
        _ = try #require(h.liveAttempt)

        h.clock.advance(by: .milliseconds(60))
        let deadline = ContinuousClock.now.advanced(by: .seconds(2))
        while h.model.state != .signedOut(notice: .expired), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(h.model.state == .signedOut(notice: .expired))
    }

    @Test func staleCallbacksAreIgnoredWhileWaitingAndNoticedWhenSignedOut() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)

        await h.model.handle(url: h.callback(.success, attempt: UUID()))
        #expect(h.model.state == .waitingForRing(attempt, awaiting: false))
        #expect(h.sdk.awaitCalls == 0)

        h.model.cancelSignIn()
        await h.model.handle(url: h.callback(.success, attempt: attempt.id))
        #expect(h.model.state == .signedOut(notice: .staleCallback))
        #expect(h.sdk.awaitCalls == 0, "a stale x-success never triggers an await")
    }

    @Test func staleCallbackOnColdStartShowsNoticeAfterRestore() async {
        let h = Harness()
        await h.model.handle(url: h.callback(.success, attempt: UUID()))
        #expect(h.model.state == .launching)
        await h.model.start()
        #expect(h.model.state == .signedOut(notice: .staleCallback))
    }

    @Test func ringUnavailableShowsNotice() async {
        let h = Harness()
        h.opener.result = false
        await h.launchSignedOut()
        await h.model.signIn()
        #expect(h.model.state == .signedOut(notice: .ringUnavailable))
        #expect(h.service.liveAttempt == nil)
    }

    @Test func sdkStartFailureShowsNotice() async {
        let h = Harness(sdk: FakePubkySDKClient(startResponse: SDKFixtures.errorResponse("Failed to start auth flow: x")))
        await h.launchSignedOut()
        await h.model.signIn()
        #expect(h.model.state == .signedOut(notice: .sdkFailed))
    }

    // MARK: Sign-up (Install's Continue, after Fair Access)

    private func makeInvite() throws -> SignupInvite {
        try #require(SignupInvite(homeserver: AppConfiguration.production.homeserver, code: "TEST-0000-0000"))
    }

    @Test func signUpOpensRingWithTheSignUpLink() async throws {
        let h = Harness()
        await h.launchSignedOut()
        let invite = try makeInvite()
        await h.model.signUp(with: invite)

        let attempt = try #require(h.liveAttempt)
        #expect(h.model.state == .waitingForRing(attempt, awaiting: false))
        let opened = try #require(h.opener.openedURLs.first)
        #expect(opened == attempt.authorizationURL)
        #expect(opened.absoluteString.hasPrefix("pubkyauth://signup?"))
        #expect(opened.absoluteString.contains("&hs=\(invite.homeserver)&st=\(invite.code)&x-source="))
        #expect(attempt.isSignUp)
        #expect(h.sdk.awaitCalls == 0)
    }

    @Test func aSignUpWithoutAProfileGoesToTheOnboarding() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.launchSignedOut()
        await h.model.signUp(with: try makeInvite())
        let attempt = try #require(h.liveAttempt)
        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: sessionResponse)
        await handling.value

        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))
        #expect(h.sdk.publicReadCalls == [Self.profileURI], "one public read of profile.json")
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret), "the session is kept")
    }

    @Test func aSignUpRingCannotOpenIsRingUnavailable() async throws {
        let h = Harness()
        h.opener.result = false
        await h.launchSignedOut()
        await h.model.signUp(with: try makeInvite())
        #expect(h.model.state == .signedOut(notice: .ringUnavailable))
        #expect(h.service.liveAttempt == nil)
    }

    @Test func aSignUpRingRefusesIsRingDeclined() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signUp(with: try makeInvite())
        let attempt = try #require(h.liveAttempt)
        await h.model.handle(url: h.callback(.error, attempt: attempt.id, extraQuery: "&errorCode=SIGNUP_FAILED"))
        #expect(h.model.state == .signedOut(notice: .ringDeclined(.unknown("SIGNUP_FAILED"))))
        #expect(h.sdk.awaitCalls == 0)
    }

    @Test func aSignUpOnAnUnexpectedLinkIsSDKFailedAndOpensNothing() async throws {
        let h = Harness(sdk: FakePubkySDKClient(startResponse: SDKFixtures.authorizationURLResponse("pubkyauth://signin_grant?caps=a&relay=b&secret=c")))
        await h.launchSignedOut()
        await h.model.signUp(with: try makeInvite())
        #expect(h.model.state == .signedOut(notice: .sdkFailed))
        #expect(h.opener.openedURLs.isEmpty)
        #expect(h.service.liveAttempt == nil)
    }

    @Test func dismissNoticeClearsOnlyASignedOutNotice() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        h.model.cancelSignIn()
        #expect(h.model.state == .signedOut(notice: .cancelled))

        h.model.dismissNotice()
        #expect(h.model.state == .signedOut(notice: nil))

        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        h.model.dismissNotice()
        #expect(h.model.state == .waitingForRing(attempt, awaiting: false))
    }

    // MARK: Late results and the blocked-worker cap

    @Test func cancelWhileAwaitingDiscardsLateSessionAndRevokesIt() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        _ = try #require(h.liveAttempt)
        let activation = Task { await h.model.sceneDidBecomeActive() }
        #expect(await h.sdk.waitForPendingAwaits(1))

        h.model.cancelSignIn()
        #expect(h.model.state == .signedOut(notice: .cancelled))

        h.sdk.resolveNextAwait(with: sessionResponse)
        await activation.value
        #expect(h.model.state == .signedOut(notice: .cancelled), "a late session never signs the user in")
        #expect(!h.store.hasRecord)

        var revoked = false
        for _ in 0..<200 where !revoked {
            revoked = h.sdk.signOutCalls == [SDKFixtures.sessionSecret]
            if !revoked { try await Task.sleep(for: .milliseconds(5)) }
        }
        #expect(revoked)
    }

    @Test func lockoutAtCapAndReleaseWhenWorkerReturns() async throws {
        var policy = AuthPolicy.production
        policy.maxBlockedAwaits = 1
        let h = Harness(policy: policy)
        await h.launchSignedOut()

        await h.model.signIn()
        _ = try #require(h.liveAttempt)
        let activation = Task { await h.model.sceneDidBecomeActive() }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.model.cancelSignIn()

        await h.model.signIn()
        #expect(h.model.state == .finishingPrevious)
        #expect(h.sdk.startCalls.count == 1, "no new flow is started while locked out")

        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("Auth approval failed: gave up"))
        await activation.value
        #expect(h.model.state == .signedOut(notice: nil), "lockout releases when the blocked worker returns")

        await h.model.signIn()
        #expect(h.liveAttempt != nil)
    }

    @Test func approvalFailureReturnsToSignIn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("Auth approval failed: relay"))
        await handling.value
        #expect(h.model.state == .signedOut(notice: .sdkFailed))
    }

    @Test func persistFailureRevokesAndReturnsToSignIn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        h.store.failNextWrite(with: .unavailable(status: -1))
        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: sessionResponse)
        await handling.value
        #expect(h.model.state == .signedOut(notice: .persistenceFailed))
        #expect(h.sdk.signOutCalls == [SDKFixtures.sessionSecret])
    }

    // MARK: Signing in with a key Ring shares

    private static let ringSecret = String(repeating: "ab", count: 32)

    /// Ring shares the fixture pubky with `ringSecret`, which derives it, and the pubky has a homeserver.
    private func ringHarness(
        policy: AuthPolicy = .production,
        store: InMemorySessionStore = InMemorySessionStore(),
        accountDefaults: UserDefaults? = nil,
        checksProfile: Bool = FeatureFlags.onboarding,
        profileJSON: String? = SDKFixtures.profileJSON
    ) -> Harness {
        let h = Harness(
            policy: policy,
            store: store,
            keys: FakeSharedPubkyKeys(secrets: [SDKFixtures.pubky: Self.ringSecret]),
            accountDefaults: accountDefaults,
            checksProfile: checksProfile,
            profileJSON: profileJSON
        )
        h.sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: SDKFixtures.pubky)
        h.sdk.setPublicKey(SDKFixtures.pubky, forSecretKey: Self.ringSecret)
        return h
    }

    /// Taps the fixture pubky and waits until its sign-in awaits the relay.
    private func startRingSignIn(_ h: Harness) async -> Task<Void, Never> {
        let signing = Task { await h.model.signIn(ringPubky: SDKFixtures.pubky) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        #expect(h.model.state == .signingInWithRing(pubky: SDKFixtures.pubky))
        return signing
    }

    @Test func aRingKeySignInPersistsThenAuthenticatesWithoutOpeningRing() async {
        let h = ringHarness()
        await h.launchSignedOut()
        let signing = await startRingSignIn(h)
        #expect(!h.store.hasRecord, "nothing is stored before the session exists")

        h.sdk.resolveNextAwait(with: sessionResponse)
        await signing.value

        if case .authenticated(let pubky, _) = h.model.state { #expect(pubky == SDKFixtures.pubky) } else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret), "persisted before publish")
        #expect(h.opener.openedURLs.isEmpty, "Ring is never opened")
        #expect(h.sdk.approveCalls.count == 1)
        #expect(await h.waitForProfile() != nil)
    }

    @Test func aRingKeyWithoutAProfileGoesToTheOnboarding() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = ringHarness(accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.launchSignedOut()
        let signing = await startRingSignIn(h)
        h.sdk.resolveNextAwait(with: sessionResponse)
        await signing.value

        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))
        #expect(h.store.hasRecord)
    }

    @Test func anUnreadableRingKeyShowsItsNotice() async {
        let h = ringHarness()
        h.keys.secrets = [SDKFixtures.pubky: "not-a-key"]
        await h.launchSignedOut()
        await h.model.signIn(ringPubky: SDKFixtures.pubky)

        #expect(h.model.state == .signedOut(notice: .ringKeyUnreadable))
        #expect(h.sdk.approveCalls.isEmpty)
        #expect(h.sdk.awaitCalls == 0)
    }

    @Test func aRingKeyWithoutAHomeserverShowsItsNotice() async {
        let h = ringHarness()
        h.sdk.setHomeserverResponse(SDKFixtures.errorResponse(HomeserverStorageResolver.noHomeserverMessage), for: SDKFixtures.pubky)
        await h.launchSignedOut()
        await h.model.signIn(ringPubky: SDKFixtures.pubky)

        #expect(h.model.state == .signedOut(notice: .ringKeyNotSignedUp))
        #expect(h.keys.secretReads.isEmpty)
    }

    @Test func aRefusedRingKeyApprovalIsSDKFailed() async {
        let h = ringHarness()
        h.sdk.setApproveResponse(SDKFixtures.errorResponse("Authorization failure: relay"))
        await h.launchSignedOut()
        await h.model.signIn(ringPubky: SDKFixtures.pubky)

        #expect(h.model.state == .signedOut(notice: .sdkFailed))
        #expect(h.sdk.awaitCalls == 0)
        #expect(h.service.canStartAttempt)
    }

    @Test func aRingKeySessionThatCannotBeStoredIsRevoked() async {
        let h = ringHarness()
        await h.launchSignedOut()
        h.store.failNextWrite(with: .unavailable(status: -1))
        let signing = await startRingSignIn(h)
        h.sdk.resolveNextAwait(with: sessionResponse)
        await signing.value

        #expect(h.model.state == .signedOut(notice: .persistenceFailed))
        #expect(h.sdk.signOutCalls == [SDKFixtures.sessionSecret])
        #expect(!h.store.hasRecord)
    }

    @Test func cancellingARingKeySignInDiscardsAndRevokesItsSession() async throws {
        let h = ringHarness()
        await h.launchSignedOut()
        let signing = await startRingSignIn(h)

        h.model.cancelRingSignIn()
        #expect(h.model.state == .signedOut(notice: .cancelled))

        h.sdk.resolveNextAwait(with: sessionResponse)
        await signing.value
        #expect(h.model.state == .signedOut(notice: .cancelled), "a late session never signs the user in")
        #expect(!h.store.hasRecord)

        var revoked = false
        for _ in 0..<200 where !revoked {
            revoked = h.sdk.signOutCalls == [SDKFixtures.sessionSecret]
            if !revoked { try await Task.sleep(for: .milliseconds(5)) }
        }
        #expect(revoked)
    }

    @Test func aRingKeySignInExpiresAtTheDeadline() async throws {
        var policy = AuthPolicy.production
        policy.attemptTimeout = .milliseconds(50)
        let h = ringHarness(policy: policy)
        await h.launchSignedOut()
        let signing = await startRingSignIn(h)

        h.clock.advance(by: .milliseconds(60))
        let deadline = ContinuousClock.now.advanced(by: .seconds(2))
        while h.model.state != .signedOut(notice: .expired), ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(h.model.state == .signedOut(notice: .expired))
        #expect(h.service.liveAttempt == nil)

        h.sdk.resolveNextAwait(with: sessionResponse)
        await signing.value
        #expect(h.model.state == .signedOut(notice: .expired))
        #expect(!h.store.hasRecord)
    }

    @Test func sceneActivationAndCallbacksDuringARingKeySignInStartNoSecondAwait() async throws {
        let h = ringHarness()
        await h.launchSignedOut()
        let signing = await startRingSignIn(h)
        let attempt = try #require(h.service.liveAttempt)
        #expect(attempt.isLocalApproval)

        await h.model.sceneDidBecomeActive()
        await h.model.handle(url: h.callback(.success, attempt: attempt.id))
        #expect(h.sdk.awaitCalls == 1)
        #expect(h.model.state == .signingInWithRing(pubky: SDKFixtures.pubky))
        h.model.cancelSignIn()
        #expect(h.model.state == .signingInWithRing(pubky: SDKFixtures.pubky), "the Ring hand-off's cancel is not this one's")

        h.sdk.resolveNextAwait(with: sessionResponse)
        await signing.value
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
    }

    @Test func aRingKeySignInAtTheCapIsFinishingPrevious() async {
        var policy = AuthPolicy.production
        policy.maxBlockedAwaits = 0
        let h = ringHarness(policy: policy)
        await h.launchSignedOut()
        await h.model.signIn(ringPubky: SDKFixtures.pubky)

        #expect(h.model.state == .finishingPrevious)
        #expect(h.sdk.homeserverCalls.isEmpty)
        #expect(h.keys.secretReads.isEmpty)
    }

    @Test func aRingKeySignInOnlyStartsSignedOut() async {
        let h = ringHarness(store: storedSession())
        await h.model.start()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }

        await h.model.signIn(ringPubky: SDKFixtures.pubky)
        #expect(h.sdk.homeserverCalls.isEmpty)
        #expect(h.keys.secretReads.isEmpty)
    }

    @Test func theRingSecretNeverShowsInTheModelState() async {
        let h = ringHarness()
        await h.launchSignedOut()
        let signing = await startRingSignIn(h)
        var states = [String(reflecting: h.model.state)]
        h.sdk.resolveNextAwait(with: sessionResponse)
        await signing.value
        states.append(String(reflecting: h.model.state))

        let refused = ringHarness()
        refused.sdk.setPublicKey(SDKFixtures.productionHomeserver, forSecretKey: Self.ringSecret)
        await refused.launchSignedOut()
        await refused.model.signIn(ringPubky: SDKFixtures.pubky)
        states.append(String(reflecting: refused.model.state))

        for state in states { #expect(!state.contains(Self.ringSecret)) }
    }

    // MARK: Profile and sign-out

    @Test func profileFailureKeepsSessionAndRetryWorks() async {
        let http = FakeHTTPClient { _ in .failure }
        let h = Harness(store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)), http: http)
        await h.model.start()
        #expect(await h.waitForProfile() == .failed)
        #expect(h.store.hasRecord)
    }

    @Test func profileNotFound() async {
        let h = Harness(store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)), http: FakeHTTPClient(status: 404, body: Data()))
        await h.model.start()
        #expect(await h.waitForProfile() == .notFound)
    }

    @Test(.timeLimit(.minutes(1))) func signOutDuringInFlightProfileCannotRepopulate() async {
        let gate = AsyncGate()
        let http = FakeHTTPClient { _ in
            gate.waitBlocking()
            return .http(status: 200, body: FakeHTTPClient.userDetailsJSON())
        }
        let h = Harness(store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)), http: http)
        await h.model.start()
        if case .authenticated(_, .loading) = h.model.state {} else { Issue.record("expected loading profile") }
        let inFlight = h.model.profileTask

        await h.model.signOut()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(!h.store.hasRecord)
        #expect(h.sdk.signOutCalls == [SDKFixtures.sessionSecret])

        // The request cannot be stopped: its answer arrives, and the load that asked for it has to finish before
        // "it changed nothing" means anything.
        gate.open()
        await inFlight?.value
        #expect(h.model.state == .signedOut(notice: nil))
    }

    // MARK: New accounts (the profile.json check)

    private static let profileURI = SocialWriteService.profileURI(SDKFixtures.pubky)
    private static let markKey = AccountDefaults.profileExistsKey(SDKFixtures.pubky)

    private func storedSession() -> InMemorySessionStore {
        InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret))
    }

    /// A suite of its own for the account marks. The test removes it when it is done: `defer { defaults.removePersistentDomain(forName: suite) }`.
    private func makeDefaults() -> (defaults: UserDefaults, suite: String) {
        let suite = "AppSessionModelTests-\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        return (defaults, suite)
    }

    @Test func aSignInWithoutAProfileGoesToTheOnboarding() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: sessionResponse)
        await handling.value

        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))
        #expect(h.sdk.publicReadCalls == [Self.profileURI], "one public read of profile.json")
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret), "the session is kept")
        #expect(defaults.object(forKey: Self.markKey) == nil, "no profile, no mark")
    }

    @Test func aSignInWithAProfileGoesHomeAndRemembersIt() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(accountDefaults: defaults, checksProfile: true)
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: sessionResponse)
        await handling.value

        if case .authenticated(let pubky, _) = h.model.state { #expect(pubky == SDKFixtures.pubky) } else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(defaults.bool(forKey: Self.markKey), "the web persists hasProfile")
    }

    @Test func aRestoreWithoutAProfileGoesToTheOnboarding() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.model.start()
        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))

        // Until its Finish, every launch starts it again.
        let again = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await again.model.start()
        #expect(again.model.state == .onboarding(pubky: SDKFixtures.pubky))
    }

    @Test func aProfileCheckThatFailsIsRestoreFailedWithTheWebsMessage() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        h.sdk.setReadFailure("Request failed: Request failed: Server responded with an error: 503 Service Unavailable - x")
        await h.model.start()

        #expect(h.model.state == .restoreFailed(message: "Could not determine the account profile. Try again."))
        #expect(h.store.hasRecord, "the session is kept")
        #expect(defaults.object(forKey: Self.markKey) == nil)
    }

    @Test func retryAfterAFailedCheckChecksAgain() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        h.sdk.setReadFailure("Request failed: error sending request")
        await h.model.start()
        #expect(h.model.state == .restoreFailed(message: AppSessionModel.profileCheckFailedMessage))

        h.sdk.setReadFailure(nil)
        await h.model.retryRestore()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated after the retry, got \(h.model.state)") }
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.profileURI], "a failed read is not remembered: the retry reads again")
        #expect(defaults.bool(forKey: Self.markKey))
    }

    @Test func aKnownProfileIsNotCheckedAgain() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: Self.markKey)
        // With no profile.json on the homeserver a check would start the onboarding: the mark is what keeps this launch home.
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.model.start()

        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.sdk.publicReadCalls.isEmpty, "no read of profile.json")
    }

    @Test func finishingTheOnboardingRemembersTheProfileAndAuthenticates() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.model.start()
        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))

        h.model.finishOnboarding(pubky: SDKFixtures.pubky)
        if case .authenticated(let pubky, _) = h.model.state { #expect(pubky == SDKFixtures.pubky) } else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(defaults.bool(forKey: Self.markKey))
        #expect(await h.waitForProfile() != nil, "Home loads the profile Nexus has")
    }

    @Test func finishingTheOnboardingOfAnotherPubkyDoesNothing() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.model.start()
        h.model.finishOnboarding(pubky: "someone-else")
        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))
        #expect(defaults.object(forKey: AccountDefaults.profileExistsKey("someone-else")) == nil)
        #expect(defaults.object(forKey: Self.markKey) == nil)

        // And outside the onboarding it is not a way into the app.
        let signedOut = Harness(accountDefaults: defaults, checksProfile: true)
        await signedOut.launchSignedOut()
        signedOut.model.finishOnboarding(pubky: SDKFixtures.pubky)
        #expect(signedOut.model.state == .signedOut(notice: nil))
    }

    @Test func withTheFlagOffAMissingProfileStillLandsOnHome() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), http: FakeHTTPClient(status: 404, body: Data()), accountDefaults: defaults, checksProfile: false, profileJSON: nil)
        await h.model.start()

        #expect(await h.waitForProfile() == .notFound)
        #expect(h.sdk.publicReadCalls.isEmpty, "no check")
        #expect(defaults.object(forKey: Self.markKey) == nil)
        await h.model.ingestTask?.value
        #expect(!h.http.requests.contains { $0.httpMethod == "PUT" }, "and no ingest")
    }

    @Test func signOutForgetsTheKnownProfile() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        await h.model.start()
        #expect(defaults.bool(forKey: Self.markKey))

        await h.model.signOut()
        #expect(defaults.object(forKey: Self.markKey) == nil, "nothing recorded for the account may stay")
    }

    // MARK: The profile check's deadline

    /// A restore whose `profile.json` read is held, until the 12 s deadline has passed.
    private func timedOut(_ h: Harness) async -> Task<Void, Never> {
        h.sdk.holdReads()
        let starting = Task { await h.model.start() }
        await h.sdk.waitUntilReadsHeld(1)
        #expect(h.model.state == .restoring, "\"Restoring your session…\" while the read runs")
        h.clock.advance(by: .seconds(12))
        await h.model.profileCheckDeadline?.value
        return starting
    }

    @Test(.timeLimit(.minutes(1))) func aHeldProfileCheckTimesOutWithTheWebsMessage() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        let starting = await timedOut(h)
        #expect(h.model.state == .restoreFailed(message: "Your session is saved, but account data is still loading. Try again."))
        #expect(h.store.hasRecord)

        h.sdk.releaseReads()
        await starting.value
        #expect(h.model.state == .restoreFailed(message: AppSessionModel.profileCheckTimedOutMessage), "a late answer does not move on by itself")
    }

    @Test(.timeLimit(.minutes(1))) func retryAfterATimeoutWaitsForTheSameRead() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        let starting = await timedOut(h)

        let retrying = Task { await h.model.retryRestore() }
        while case .restoreFailed = h.model.state { await Task.yield() }
        h.sdk.releaseReads()
        await starting.value
        await retrying.value

        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))
        #expect(h.sdk.publicReadCalls == [Self.profileURI], "the Retry waited for the read already out instead of queueing another")
    }

    @Test(.timeLimit(.minutes(1))) func aLateAnswerAfterTheTimeoutWaitsForRetry() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        let starting = await timedOut(h)
        h.sdk.releaseReads()
        await starting.value
        #expect(h.model.state == .restoreFailed(message: AppSessionModel.profileCheckTimedOutMessage), "the answer is in, and not applied")
        #expect(defaults.object(forKey: Self.markKey) == nil)

        await h.model.retryRestore()
        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky), "Retry reads the finished answer")
        #expect(h.sdk.publicReadCalls == [Self.profileURI], "with no second read")
    }

    @Test(.timeLimit(.minutes(1))) func aLateFailedAnswerAfterTheTimeoutIsReadAgainByRetry() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        let starting = await timedOut(h)
        h.sdk.setReadFailure("Request failed: error sending request")
        h.sdk.releaseReads()
        await starting.value
        #expect(h.model.state == .restoreFailed(message: AppSessionModel.profileCheckTimedOutMessage))

        // The read that came back failed is not what Retry answers with: it reads again.
        h.sdk.setReadFailure(nil)
        await h.model.retryRestore()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.profileURI])
    }

    @Test(.timeLimit(.minutes(1))) func aSignInAfterSignOutReadsTheProfileAgain() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        let starting = await timedOut(h)
        await h.model.signOut()
        h.sdk.releaseReads()
        await starting.value
        #expect(h.model.state == .signedOut(notice: nil))

        // The same pubky again: the read of the session that ended is not the answer for this one.
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: sessionResponse)
        await handling.value
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.profileURI], "a new session reads again")
    }

    @Test(.timeLimit(.minutes(1))) func aSignInAfterARetryEndedTheSessionReadsTheProfileAgain() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        let starting = await timedOut(h)
        h.sdk.releaseReads()
        await starting.value
        #expect(h.model.state == .restoreFailed(message: AppSessionModel.profileCheckTimedOutMessage), "the late answer, no profile, waits for Retry")

        // The Retry finds the session rejected by the homeserver: signed out, as by Sign Out.
        h.sdk.setRevalidateBehavior(.respond(SDKFixtures.errorResponse(RevalidationFailure.invalidatedMessage)))
        await h.model.retryRestore()
        #expect(h.model.state == .signedOut(notice: nil))

        // The same pubky again, with a profile made on the web meanwhile: the answer for the session that ended is not this one's.
        h.sdk.setPublicFile(SDKFixtures.profileJSON, at: Self.profileURI)
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        let handling = Task { await h.model.handle(url: h.callback(.success, attempt: attempt.id)) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: sessionResponse)
        await handling.value
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, not a new profile over the web's, got \(h.model.state)") }
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.profileURI], "a new session reads again")
    }

    @Test(.timeLimit(.minutes(1))) func aLateAnswerAfterSignOutChangesNothing() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        let starting = await timedOut(h)
        await h.model.signOut()
        #expect(h.model.state == .signedOut(notice: nil))

        h.sdk.releaseReads()
        await starting.value
        #expect(h.model.state == .signedOut(notice: nil), "the answer is for a session that is gone")
        #expect(defaults.object(forKey: Self.markKey) == nil, "and writes no mark")
    }

    // MARK: Asking Nexus to index the account

    private func isIngest(_ request: URLRequest) -> Bool {
        request.httpMethod == "PUT" && request.url?.path.hasSuffix("/v0/ingest/\(SDKFixtures.pubky)") == true
    }

    @Test(.timeLimit(.minutes(1))) func aProfileNexusDoesNotKnowIsIngestedAgain() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: Self.markKey)
        // Nexus has no details for the account, as after a first ingest that failed.
        let http = FakeHTTPClient { request in
            request.httpMethod == "PUT" ? .http(status: 204, body: Data()) : .http(status: 404, body: Data())
        }
        http.hold(matching: { $0.httpMethod == "PUT" })
        let h = Harness(store: storedSession(), http: http, accountDefaults: defaults, checksProfile: true)
        await h.model.start()
        #expect(await h.waitForProfile() == .notFound)

        await http.waitUntilHeld(1)
        #expect(http.requests.filter(isIngest).count == 1, "PUT /v0/ingest/<pubky>")
        http.releaseHeld()
    }

    @Test func aProfileNexusKnowsIsNotIngested() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: Self.markKey)
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        await h.model.start()
        if case .loaded? = await h.waitForProfile() {} else { Issue.record("expected a loaded profile") }
        await h.model.ingestTask?.value
        #expect(!h.http.requests.contains(where: isIngest))
    }
}

/// Blocks a background caller until opened; used to hold a fake HTTP response in flight.
final class AsyncGate: @unchecked Sendable {
    private let semaphore = DispatchSemaphore(value: 0)
    func waitBlocking() { semaphore.wait() }
    func open() { semaphore.signal() }
}
