import Foundation
import Testing
@testable import PubkyApp

@MainActor
struct AppSessionModelTests {
    @MainActor
    struct Harness {
        let sdk: FakePubkySDKClient
        let store: InMemorySessionStore
        let pendingFlows: InMemoryPendingFlowStore
        let holder: SessionHolder
        let clock: ManualDeadlineClock
        let opener: FakeURLOpener
        let http: FakeHTTPClient
        let service: PubkyAuthService
        let model: AppSessionModel

        init(
            policy: AuthPolicy = .production,
            sdk: FakePubkySDKClient = FakePubkySDKClient(),
            store: InMemorySessionStore = InMemorySessionStore(),
            pendingFlows: InMemoryPendingFlowStore = InMemoryPendingFlowStore(),
            now: @escaping @Sendable () -> Date = { Date() },
            http: FakeHTTPClient = FakeHTTPClient(status: 200, body: FakeHTTPClient.userDetailsJSON()),
            accountData: (any AccountScopedStore)? = nil,
            accountDefaults: UserDefaults? = nil,
            mediaScratch: MediaScratch? = nil,
            checksProfile: Bool = FeatureFlags.onboarding,
            profileJSON: String? = SDKFixtures.profileJSON
        ) {
            self.sdk = sdk
            self.store = store
            self.pendingFlows = pendingFlows
            self.http = http
            holder = SessionHolder()
            // The fixture pubky has published a profile, unless a test says otherwise: the check after sign-in finds it.
            sdk.setPublicFile(profileJSON, at: SocialWriteService.profileURI(SDKFixtures.pubky))
            clock = ManualDeadlineClock()
            opener = FakeURLOpener()
            service = PubkyAuthService(sdk: sdk, client: sdk, store: store, pendingFlows: pendingFlows, holder: holder, clock: clock, policy: policy, now: now)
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

        /// Ring's success callback, then the approval arriving on the relay, and everything that follows it.
        func approve(_ attempt: AuthAttempt, with response: [String] = SDKFixtures.sessionResponse()) async {
            await model.handle(url: callback(.success, attempt: attempt.id))
            #expect(await sdk.waitForPendingAwaits(1))
            let approval = model.approvalTask
            sdk.resolveNextAwait(with: response)
            await approval?.value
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
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(SDKFixtures.invalidatedMessage)))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)))
        await h.model.start()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(!h.store.hasRecord)
    }

    @Test func launchWithACookieRecordMigratesToTheSignInScreen() async {
        let raw = Data("{\"schema\":1,\"strategy\":\"cookie\",\"pubky\":\"\(SDKFixtures.pubky)\",\"sessionSecret\":\"\(SDKFixtures.pubky):cookie\"}".utf8)
        let h = Harness(store: InMemorySessionStore(rawRecord: raw))
        await h.model.start()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(!h.store.hasRecord)
        #expect(h.sdk.revokedCookies == ["\(SDKFixtures.pubky):cookie"])
    }

    // MARK: Sign in, happy path via x-success

    @Test func signInWaitsForTheApprovalFromTheStartAndACallbackOnlySaysItIsFinishing() async throws {
        let h = Harness()
        await h.launchSignedOut()

        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        #expect(h.model.state == .waitingForRing(attempt, awaiting: false))
        #expect(h.opener.openedURLs == [attempt.authorizationURL])
        #expect(await h.sdk.waitForPendingAwaits(1), "the flow is waiting before Ring returns")

        await h.model.handle(url: h.callback(.success, attempt: attempt.id))
        #expect(h.model.state == .waitingForRing(attempt, awaiting: true))
        #expect(h.sdk.awaitCalls == 1)

        let approval = h.model.approvalTask
        h.sdk.resolveNextAwait(with: sessionResponse)
        await approval?.value

        if case .authenticated(let pubky, _) = h.model.state { #expect(pubky == SDKFixtures.pubky) } else { Issue.record("expected authenticated") }
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret), "persisted before publish")
        #expect(await h.waitForProfile() != nil)
    }

    @Test func aManualReturnSaysItIsFinishingAndStartsNoSecondWait() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        #expect(await h.sdk.waitForPendingAwaits(1))

        await h.model.sceneDidBecomeActive()
        #expect(h.model.state == .waitingForRing(attempt, awaiting: true))

        await h.model.sceneDidBecomeActive()
        await h.model.handle(url: h.callback(.success, attempt: attempt.id))
        #expect(h.sdk.awaitCalls == 1)

        let approval = h.model.approvalTask
        h.sdk.resolveNextAwait(with: sessionResponse)
        await approval?.value
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated") }
    }

    @Test func anApprovalBeforeTheCallbackSignsInAndTheLateCallbackChangesNothing() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        #expect(await h.sdk.waitForPendingAwaits(1))
        let approval = h.model.approvalTask
        h.sdk.resolveNextAwait(with: sessionResponse)
        await approval?.value
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated") }

        await h.model.handle(url: h.callback(.success, attempt: attempt.id))
        if case .authenticated = h.model.state {} else { Issue.record("a late callback changes nothing") }
    }

    // MARK: Cancel paths leave nothing blocked

    @Test func cancelBeforeApprovalReturnsToSignInAndNextSignInWorks() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        _ = try #require(h.liveAttempt)

        h.model.cancelSignIn()
        #expect(h.model.state == .signedOut(notice: .cancelled))
        #expect(h.pendingFlows.record == nil)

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
    }

    @Test func ringErrorCallbackMapsCodeAndIgnoresMessage() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.model.handle(url: h.callback(.error, attempt: attempt.id, extraQuery: "&errorCode=AUTH_FAILED&errorMessage=<script>"))
        #expect(h.model.state == .signedOut(notice: .ringDeclined(.authFailed)))
    }

    @Test func deadlineExpiryReturnsToSignIn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        _ = try #require(h.liveAttempt)

        h.clock.advance(by: .seconds(301))
        await h.model.sceneDidBecomeActive()
        #expect(h.model.state == .signedOut(notice: .expired))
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

        h.model.cancelSignIn()
        await h.model.handle(url: h.callback(.success, attempt: attempt.id))
        #expect(h.model.state == .signedOut(notice: .staleCallback))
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

    // MARK: Signing in with Bitkit

    @Test func aRingSignInOpensThePubkyauthLink() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()

        let attempt = try #require(h.liveAttempt)
        #expect(attempt.signer == .ring)
        let opened = try #require(h.opener.openedURLs.first)
        #expect(opened == attempt.authorizationURL)
        #expect(opened.absoluteString.hasPrefix("pubkyauth://signin_grant?"))
    }

    @Test func aBitkitSignInOpensBitkitWithTheSameQuery() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn(with: .bitkit)

        let attempt = try #require(h.liveAttempt)
        #expect(attempt.signer == .bitkit)
        #expect(h.model.state == .waitingForRing(attempt, awaiting: false))
        #expect(h.opener.openedURLs.count == 1)
        let prefix = "pubkyauth://signin_grant?"
        #expect(attempt.authorizationURL.absoluteString.hasPrefix(prefix))
        let query = String(attempt.authorizationURL.absoluteString.dropFirst(prefix.count))
        #expect(h.opener.openedURLs.first?.absoluteString == "bitkit://pubky-auth/signin?\(query)")
    }

    @Test func aBitkitSignInSavesThePubkyauthLink() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn(with: .bitkit)

        let attempt = try #require(h.liveAttempt)
        let record = try #require(h.pendingFlows.record)
        #expect(record.authorizationURL == attempt.authorizationURL.absoluteString)
        #expect(record.authorizationURL.hasPrefix("pubkyauth://signin_grant?"))
    }

    @Test func aSignUpIsAlwaysRings() async throws {
        let h = Harness()
        await h.launchSignedOut()
        let invite = try makeInvite()
        await h.model.signUp(with: invite)

        let attempt = try #require(h.liveAttempt)
        #expect(attempt.signer == .ring)
        #expect(h.opener.openedURLs.first?.scheme == "pubkyauth")
    }

    @Test func bitkitUnavailableShowsItsOwnNotice() async {
        let h = Harness()
        h.opener.result = false
        await h.launchSignedOut()
        await h.model.signIn(with: .bitkit)
        #expect(h.model.state == .signedOut(notice: .bitkitUnavailable))
        #expect(h.service.liveAttempt == nil)
        #expect(h.pendingFlows.record == nil)
    }

    @Test func aManualReturnDuringABitkitAttemptKeepsWaiting() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn(with: .bitkit)
        let attempt = try #require(h.liveAttempt)
        #expect(await h.sdk.waitForPendingAwaits(1))

        await h.model.sceneDidBecomeActive()
        #expect(h.model.state == .waitingForRing(attempt, awaiting: false), "a return from Bitkit is no evidence of approval")
        #expect(h.sdk.awaitCalls == 1)
    }

    @Test func aBitkitAttemptPastItsDeadlineExpiresOnReturn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn(with: .bitkit)
        _ = try #require(h.liveAttempt)

        h.clock.advance(by: .seconds(301))
        await h.model.sceneDidBecomeActive()
        #expect(h.model.state == .signedOut(notice: .expired))
    }

    @Test func aBitkitApprovalWithNoCallbackSignsInOnTheOneWait() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn(with: .bitkit)
        _ = try #require(h.liveAttempt)
        #expect(await h.sdk.waitForPendingAwaits(1))
        await h.model.sceneDidBecomeActive()

        let approval = h.model.approvalTask
        h.sdk.resolveNextAwait(with: sessionResponse)
        await approval?.value

        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.sdk.awaitCalls == 1)
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret))
    }

    @Test func aResumedAttemptHasTheDefaultSignerAndOpensNothing() async throws {
        let wall = Date(timeIntervalSince1970: 1_800_000_000)
        let h = Harness(pendingFlows: InMemoryPendingFlowStore(initial: pendingRecord(id: UUID(), createdAt: wall.addingTimeInterval(-60))), now: { wall })
        await h.model.start()

        let attempt = try #require(h.liveAttempt)
        #expect(attempt.signer == .ring)
        #expect(h.model.state == .waitingForRing(attempt, awaiting: true), "the finishing state, whoever was asked")
        #expect(h.opener.openedURLs.isEmpty)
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
        #expect(opened.absoluteString.hasPrefix("pubkyauth://signup_grant?"))
        #expect(opened.absoluteString.contains("&hs=\(invite.homeserver)&st=\(invite.code)&x-source="))
        #expect(attempt.isSignUp)
    }

    @Test func aSignUpWithoutAProfileGoesToTheOnboarding() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        await h.launchSignedOut()
        await h.model.signUp(with: try makeInvite())
        let attempt = try #require(h.liveAttempt)
        await h.approve(attempt)

        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.v1ProfileURI], "one public read of profile.json, and on its 404 one of the v1 profile")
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
    }

    @Test func aSignUpFlowThatCannotStartIsSDKFailedAndOpensNothing() async throws {
        let h = Harness(sdk: FakePubkySDKClient(startResponse: SDKFixtures.errorResponse("Failed to start auth flow: x")))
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

    // MARK: Late results

    @Test func cancelWhileWaitingDiscardsALateSessionAndRevokesIt() async throws {
        let h = Harness()
        h.sdk.makeCancelLate()
        await h.launchSignedOut()
        await h.model.signIn()
        _ = try #require(h.liveAttempt)
        #expect(await h.sdk.waitForPendingAwaits(1))
        let approval = h.model.approvalTask

        h.model.cancelSignIn()
        #expect(h.model.state == .signedOut(notice: .cancelled))

        h.sdk.resolveNextAwait(with: sessionResponse)
        await approval?.value
        #expect(h.model.state == .signedOut(notice: .cancelled), "a late session never signs the user in")
        #expect(!h.store.hasRecord)

        var revoked = false
        for _ in 0..<200 where !revoked {
            revoked = h.sdk.signOutCalls == [SDKFixtures.sessionSecret]
            if !revoked { try await Task.sleep(for: .milliseconds(5)) }
        }
        #expect(revoked)
    }

    /// An approval of attempt A stopped in its export, with A then cancelled: the moment a later attempt can start.
    private func cancelWhileExporting(_ h: Harness) async throws -> Task<Void, Never>? {
        h.sdk.holdExport(ofSecret: "session-a")
        await h.model.signIn()
        _ = try #require(h.liveAttempt)
        #expect(await h.sdk.waitForPendingAwaits(1))
        let approval = h.model.approvalTask
        h.sdk.resolveNextAwait(with: SDKFixtures.sessionResponse(sessionSecret: "session-a"))
        await h.sdk.waitUntilExportHeld()

        h.model.cancelSignIn()
        #expect(h.model.state == .signedOut(notice: .cancelled))
        return approval
    }

    @Test(.timeLimit(.minutes(1))) func aCancelledApprovalStillBeingSavedLeavesANewerLoginAlone() async throws {
        let h = Harness()
        await h.launchSignedOut()
        let approvalA = try await cancelWhileExporting(h)

        await h.model.signIn()
        let attemptB = try #require(h.liveAttempt)
        await h.approve(attemptB, with: SDKFixtures.sessionResponse(sessionSecret: "session-b"))
        let newer = try #require(await h.holder.login(owner: SDKFixtures.pubky))

        h.sdk.releaseExport()
        await approvalA?.value

        #expect(await h.holder.login(owner: SDKFixtures.pubky) == newer, "B's login is still the one held")
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: "session-b"), "and the one stored")
        #expect(h.sdk.signOutCalls == ["session-a"], "A's own session is revoked")
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
    }

    @Test(.timeLimit(.minutes(1))) func aFailedSaveOfACancelledApprovalLeavesTheNextAttemptAlone() async throws {
        let h = Harness()
        await h.launchSignedOut()
        let approvalA = try await cancelWhileExporting(h)

        await h.model.signIn()
        let attemptB = try #require(h.liveAttempt)
        h.sdk.setExportFailure(.network)
        h.sdk.releaseExport()
        await approvalA?.value
        h.sdk.setExportFailure(nil)

        #expect(h.model.state == .waitingForRing(attemptB, awaiting: false), "A's failure is not B's to report")
        #expect(h.service.liveAttempt == attemptB)
        await h.approve(attemptB, with: SDKFixtures.sessionResponse(sessionSecret: "session-b"))
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: "session-b"))
    }

    @Test func approvalFailureReturnsToSignIn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.approve(attempt, with: SDKFixtures.errorResponse("Auth approval failed: relay"))
        #expect(h.model.state == .signedOut(notice: .sdkFailed))
        #expect(h.pendingFlows.record == nil)
    }

    @Test func persistFailureRevokesAndReturnsToSignIn() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        h.store.failNextWrite(with: .unavailable(status: -1))
        await h.approve(attempt)
        #expect(h.model.state == .signedOut(notice: .persistenceFailed))
        #expect(h.sdk.signOutCalls == [SDKFixtures.sessionSecret])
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
    private static let v1ProfileURI = SocialEpochProbe.profileURL(SDKFixtures.pubky)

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
        await h.approve(attempt)

        #expect(h.model.state == .onboarding(pubky: SDKFixtures.pubky))
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.v1ProfileURI], "one public read of profile.json, and on its 404 one of the v1 profile")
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
        await h.approve(attempt)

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
        h.sdk.setReadFailure(.status(503))
        await h.model.start()

        #expect(h.model.state == .restoreFailed(message: "Could not determine the account profile. Try again."))
        #expect(h.store.hasRecord, "the session is kept")
        #expect(defaults.object(forKey: Self.markKey) == nil)
    }

    @Test func retryAfterAFailedCheckChecksAgain() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        h.sdk.setReadFailure(.unreachable)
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

    // MARK: Accounts migrated to social v1 on pubky.app

    @Test func aSignInOfAMigratedAccountWithoutAZeroXProfileIsNotOnboarded() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(accountDefaults: defaults, checksProfile: true, profileJSON: nil)
        h.sdk.setPublicFile("{}", at: Self.v1ProfileURI)
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.approve(attempt)

        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated (MainView then signs it out), got \(h.model.state)") }
    }

    @Test func signOutMigratedSignsTheCurrentAccountOutWithTheNotice() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        await h.model.start()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }

        await h.model.signOutMigrated(pubky: SDKFixtures.pubky)
        #expect(h.model.state == .signedOut(notice: .migratedOnWeb))
        #expect(!h.store.hasRecord, "the normal sign-out")
        #expect(defaults.object(forKey: Self.markKey) == nil)
    }

    @Test func signOutMigratedDoesNothingForAnotherAccountOrState() async {
        let h = Harness(store: storedSession())
        await h.model.start()
        await h.model.signOutMigrated(pubky: NexusFixtures.author)
        if case .authenticated = h.model.state {} else { Issue.record("a late answer for another account changes nothing, got \(h.model.state)") }
        #expect(h.store.hasRecord)

        let signedOut = Harness()
        await signedOut.launchSignedOut()
        await signedOut.model.signOutMigrated(pubky: SDKFixtures.pubky)
        #expect(signedOut.model.state == .signedOut(notice: nil), "not authenticated: nothing to do")

        let failed = Harness(store: storedSession(), checksProfile: true)
        failed.sdk.setReadFailure(.status(503))
        await failed.model.start()
        #expect(failed.model.state == .restoreFailed(message: AppSessionModel.profileCheckFailedMessage))
        await failed.model.signOutMigrated(pubky: SDKFixtures.pubky)
        #expect(failed.model.state == .restoreFailed(message: AppSessionModel.profileCheckFailedMessage), "only from authenticated")
        #expect(failed.store.hasRecord)
    }

    @Test func isMigratedAsksTheV1Profile() async {
        let h = Harness()
        #expect(await h.model.isMigrated(pubky: SDKFixtures.pubky) == false)
        h.sdk.setPublicFile("{}", at: Self.v1ProfileURI)
        #expect(await h.model.isMigrated(pubky: SDKFixtures.pubky) == true)
    }

    @Test func signOutIfMigratedSignsOutAMigratedAccountWithNoSettingsWrite() async {
        let h = Harness(store: storedSession())
        h.sdk.setPublicFile("{}", at: Self.v1ProfileURI)
        await h.model.start()
        let preferences = PreferencesModel(store: InMemoryPreferencesStore(), pubky: SDKFixtures.pubky, sync: PreferencesSyncService(sdk: h.sdk, holder: h.holder, pubky: SDKFixtures.pubky))

        let migrated = await h.model.signOutIfMigrated(pubky: SDKFixtures.pubky)
        if !migrated { await preferences.syncFromHomeserver() }

        #expect(migrated)
        #expect(h.model.state == .signedOut(notice: .migratedOnWeb))
        #expect(!h.store.hasRecord)
        #expect(h.sdk.writeCalls.isEmpty, "no settings write for a migrated account")
    }

    @Test func signOutIfMigratedReturnsFalseForANonMigratedAccount() async {
        let h = Harness(store: storedSession())
        await h.model.start()
        let preferences = PreferencesModel(store: InMemoryPreferencesStore(), pubky: SDKFixtures.pubky, sync: PreferencesSyncService(sdk: h.sdk, holder: h.holder, pubky: SDKFixtures.pubky))

        let migrated = await h.model.signOutIfMigrated(pubky: SDKFixtures.pubky)
        if !migrated { await preferences.syncFromHomeserver() }

        #expect(!migrated)
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.store.hasRecord)
        #expect(h.sdk.writeCalls.contains { $0.method == "PUT" && $0.url.hasSuffix("/pub/pubky.app/settings.json") }, "a non-migrated account proceeds to sync settings")
    }

    @Test func signOutIfMigratedReturnsFalseAndSignsNothingOutWhenProbeFails() async {
        let h = Harness(store: storedSession())
        await h.model.start()
        h.sdk.setReadFailure(.unreachable, forURLsContaining: "/pub/social/v1/")

        let migrated = await h.model.signOutIfMigrated(pubky: SDKFixtures.pubky)

        #expect(!migrated)
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.store.hasRecord)
    }

    @Test func theMigratedNoticeIsTheAgreedCopy() {
        #expect(SignInNotice.migratedOnWebMessage == "Pubky.app moved to a new data format that this app does not support yet, so you were signed out. Your account and posts are safe; keep using them on pubky.app until the next app update.")
    }

    @Test func restoreOfALegacyGrantSignsOutWithPermissionsUpgradeNoticeAndKeepsAccountDefaults() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: Self.markKey)

        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(
            SDKFixtures.sessionResponse(sessionSecret: "pre-v1", capabilities: ["/pub/pubky.app/:rw"])
        ))
        let h = Harness(
            sdk: sdk,
            store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: "pre-v1")),
            accountDefaults: defaults
        )
        await h.model.start()

        #expect(h.model.state == .signedOut(notice: .permissionsUpgradeRequired))
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: SDKFixtures.pubky) == nil)
        #expect(h.sdk.signOutCalls == ["pre-v1"])
        #expect(defaults.bool(forKey: Self.markKey), "account data is kept for the immediate re-sign-in")
    }

    @Test func freshApprovalMissingCapabilitiesIsRevokedAndShowsInsufficientPermissionsNotice() async {
        let h = Harness()
        await h.model.start()
        await h.model.signIn()
        guard case .waitingForRing(let attempt, _) = h.model.state else {
            Issue.record("expected waitingForRing, got \(h.model.state)")
            return
        }
        await h.approve(attempt, with: SDKFixtures.sessionResponse(sessionSecret: "trimmed", capabilities: ["/pub/pubky.app/:rw"]))

        #expect(h.model.state == .signedOut(notice: .insufficientPermissions))
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: SDKFixtures.pubky) == nil)
        #expect(h.sdk.signOutCalls == ["trimmed"])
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
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.v1ProfileURI], "the Retry waited for the check already out (its 404 and the v1 probe) instead of queueing another")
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
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.v1ProfileURI], "with no second check (the 404 and its v1 probe are one)")
    }

    @Test(.timeLimit(.minutes(1))) func aLateFailedAnswerAfterTheTimeoutIsReadAgainByRetry() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        let starting = await timedOut(h)
        h.sdk.setReadFailure(.unreachable)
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
        await h.approve(attempt)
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

        // The session is gone, and the Retry finds the grant refused by the homeserver: signed out, as by Sign Out.
        await h.holder.drop()
        h.sdk.setRevalidateBehavior(.respond(SDKFixtures.errorResponse(SDKFixtures.invalidatedMessage)))
        await h.model.retryRestore()
        #expect(h.model.state == .signedOut(notice: nil))

        // The same pubky again, with a profile made on the web meanwhile: the answer for the session that ended is not this one's.
        h.sdk.setPublicFile(SDKFixtures.profileJSON, at: Self.profileURI)
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.approve(attempt)
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, not a new profile over the web's, got \(h.model.state)") }
        #expect(h.sdk.publicReadCalls == [Self.profileURI, Self.v1ProfileURI, Self.profileURI], "a new session reads again (the first check's 404 also asked for the v1 profile)")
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

    // MARK: Pending flow (a sign-in the app was killed during)

    private func pendingRecord(id: UUID, createdAt: Date) -> PendingFlowRecord {
        let configuration = AppConfiguration.production
        return PendingFlowRecord(
            attemptID: id, isSignUp: false, createdAt: createdAt, authorizationURL: SDKFixtures.authorizationURL, flowState: SDKFixtures.flowState,
            clientID: configuration.authClientID, homeserver: configuration.homeserver, relay: configuration.authRelay, inviteCodeHash: nil
        )
    }

    @Test func aColdLaunchFromTheCallbackRebuildsTheAttemptAndKeepsWaiting() async throws {
        let id = UUID()
        let wall = Date(timeIntervalSince1970: 1_800_000_000)
        let h = Harness(pendingFlows: InMemoryPendingFlowStore(initial: pendingRecord(id: id, createdAt: wall.addingTimeInterval(-60))), now: { wall })

        // Ring's callback reaches the app before `start()`.
        await h.model.handle(url: h.callback(.success, attempt: id))
        #expect(h.model.state == .launching)
        await h.model.start()

        let attempt = try #require(h.liveAttempt)
        #expect(attempt.id == id, "the same attempt")
        #expect(attempt.deadline == h.clock.now.advanced(by: .seconds(120)))
        #expect(h.model.state == .waitingForRing(attempt, awaiting: true))
        #expect(h.sdk.restoredFlowStates == [SDKFixtures.flowState])
        #expect(h.pendingFlows.record != nil, "kept while the flow waits")

        #expect(await h.sdk.waitForPendingAwaits(1))
        let approval = h.model.approvalTask
        h.sdk.resolveNextAwait(with: sessionResponse)
        await approval?.value

        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(h.store.storedSession == StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret))
        #expect(h.pendingFlows.record == nil, "gone once the flow returned")
    }

    @Test func aResumedAttemptExpiresAtItsOriginalDeadline() async throws {
        let wall = Date(timeIntervalSince1970: 1_800_000_000)
        let h = Harness(pendingFlows: InMemoryPendingFlowStore(initial: pendingRecord(id: UUID(), createdAt: wall.addingTimeInterval(-170))), now: { wall })
        await h.model.start()
        _ = try #require(h.liveAttempt)
        h.clock.advance(by: .seconds(11))
        await h.model.sceneDidBecomeActive()
        #expect(h.model.state == .signedOut(notice: .expired))
        #expect(h.pendingFlows.record == nil)
    }

    @Test func aPendingFlowFromAnExpiredAttemptIsDropped() async {
        let wall = Date(timeIntervalSince1970: 1_800_000_000)
        let h = Harness(pendingFlows: InMemoryPendingFlowStore(initial: pendingRecord(id: UUID(), createdAt: wall.addingTimeInterval(-181))), now: { wall })
        await h.launchSignedOut()
        #expect(h.pendingFlows.record == nil)
        #expect(h.sdk.restoredFlowStates.isEmpty)
    }

    @Test func aLaunchWithASessionIgnoresAndDeletesAPendingFlow() async throws {
        let h = Harness(store: storedSession(), pendingFlows: InMemoryPendingFlowStore(initial: pendingRecord(id: UUID(), createdAt: Date())))
        await h.model.start()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated") }
        #expect(h.pendingFlows.record == nil)
        #expect(h.sdk.restoredFlowStates.isEmpty)
    }

    @Test func aLiveAttemptCancelledByRingDeletesTheSavedFlow() async throws {
        let h = Harness()
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        #expect(h.pendingFlows.record?.attemptID == attempt.id, "saved before Ring opened")
        await h.model.handle(url: h.callback(.cancel, attempt: attempt.id))
        #expect(h.pendingFlows.record == nil)
    }

    // MARK: A refused grant

    private func writes(_ h: Harness) -> SocialWriteService {
        SocialWriteService(sdk: h.sdk, holder: h.holder, pubky: SDKFixtures.pubky)
    }

    @Test func aRefusedGrantOnAWriteReturnsToSignInAndKeepsTheAccountsData() async throws {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: Self.markKey)
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        await h.model.start()
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated") }

        h.sdk.scriptCallErrors([.authRejected])
        await #expect(throws: SocialWriteError.notSignedIn) { try await writes(h).put(url: "/pub/x", json: "{}") }

        #expect(h.model.state == .signedOut(notice: nil))
        #expect(!h.store.hasRecord)
        #expect(defaults.bool(forKey: Self.markKey), "account data is kept (web parity)")
    }

    @Test func aRetryableFailureOnAWriteStaysSignedIn() async throws {
        let h = Harness(store: storedSession())
        await h.model.start()
        for failure in [SessionCallError.unauthorized, .network, .forbidden, .rateLimited, .server(status: 500)] {
            h.sdk.scriptCallErrors([failure])
            await #expect(throws: SocialWriteError.self) { try await writes(h).put(url: "/pub/x", json: "{}") }
            if case .authenticated = h.model.state {} else { Issue.record("expected authenticated after \(failure)") }
        }
        #expect(h.store.hasRecord)
    }

    // MARK: Account data

    @Test func accountDataIsKeptAfterARejectedRestoreAndARelaunchWithNoSession() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: Self.markKey)

        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(SDKFixtures.invalidatedMessage)))
        let rejected = Harness(sdk: sdk, store: storedSession(), accountDefaults: defaults)
        await rejected.model.start()
        #expect(rejected.model.state == .signedOut(notice: nil))
        #expect(defaults.bool(forKey: Self.markKey))

        let relaunch = Harness(accountDefaults: defaults)
        await relaunch.launchSignedOut()
        #expect(defaults.bool(forKey: Self.markKey), "a launch with no session is not a sign-out")
    }

    @Test func accountDataIsKeptAfterTheCookieMigration() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        defaults.set(true, forKey: Self.markKey)
        let raw = Data("{\"schema\":1,\"strategy\":\"cookie\",\"pubky\":\"\(SDKFixtures.pubky)\",\"sessionSecret\":\"\(SDKFixtures.pubky):cookie\"}".utf8)
        let h = Harness(store: InMemorySessionStore(rawRecord: raw), accountDefaults: defaults)
        await h.launchSignedOut()
        #expect(defaults.bool(forKey: Self.markKey))
    }

    @Test func anExplicitSignOutWipesTheAccountsDataAndRevokes() async {
        let (defaults, suite) = makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let h = Harness(store: storedSession(), accountDefaults: defaults, checksProfile: true)
        await h.model.start()
        #expect(defaults.bool(forKey: Self.markKey))

        await h.model.signOut()
        #expect(defaults.object(forKey: Self.markKey) == nil)
        #expect(h.sdk.signOutCalls == [SDKFixtures.sessionSecret])
        #expect(!h.store.hasRecord)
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
