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
        let service: PubkyAuthService
        let model: AppSessionModel

        init(
            policy: AuthPolicy = .production,
            sdk: FakePubkySDKClient = FakePubkySDKClient(),
            store: InMemorySessionStore = InMemorySessionStore(),
            http: FakeHTTPClient = FakeHTTPClient(status: 200, body: FakeHTTPClient.userDetailsJSON()),
            accountData: (any AccountScopedStore)? = nil,
            accountDefaults: UserDefaults? = nil,
            mediaScratch: MediaScratch? = nil
        ) {
            self.sdk = sdk
            self.store = store
            self.http = http
            clock = ManualDeadlineClock()
            opener = FakeURLOpener()
            service = PubkyAuthService(sdk: sdk, store: store, clock: clock, policy: policy)
            model = AppSessionModel(
                auth: service,
                profile: ProfileService(configuration: .production, http: http),
                urlOpener: opener,
                backgroundActivity: NoopBackgroundActivity(),
                clock: clock,
                accountData: accountData,
                accountDefaults: accountDefaults,
                mediaScratch: mediaScratch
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
}

/// Blocks a background caller until opened; used to hold a fake HTTP response in flight.
final class AsyncGate: @unchecked Sendable {
    private let semaphore = DispatchSemaphore(value: 0)
    func waitBlocking() { semaphore.wait() }
    func open() { semaphore.signal() }
}
