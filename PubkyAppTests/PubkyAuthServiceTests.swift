import Foundation
import Testing
@testable import PubkyApp

@MainActor
struct PubkyAuthServiceTests {
    @MainActor
    struct Harness {
        let sdk: FakePubkySDKClient
        let store: InMemorySessionStore
        let clock: ManualDeadlineClock
        let service: PubkyAuthService

        init(policy: AuthPolicy = .production, sdk: FakePubkySDKClient = FakePubkySDKClient(), store: InMemorySessionStore = InMemorySessionStore()) {
            self.sdk = sdk
            self.store = store
            clock = ManualDeadlineClock()
            service = PubkyAuthService(sdk: sdk, store: store, clock: clock, policy: policy)
        }
    }

    // MARK: Start

    @Test func beginAttemptStartsFlowWithCapabilitiesAndDoesNotAwait() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()

        #expect(h.sdk.startCalls == ["/pub/pubky.app/:rw"])
        #expect(h.sdk.awaitCalls == 0, "lazy await: nothing blocks until there is evidence of approval")
        #expect(h.service.liveAttempt == attempt)
        #expect(attempt.authorizationURL.absoluteString.contains("x-success=pubkyapp%3A%2F%2Fauth%2Fsuccess%3Fattempt%3D\(attempt.id.uuidString.lowercased())"))
        #expect(attempt.deadline == h.clock.now.advanced(by: .seconds(300)))
    }

    @Test func duplicateStartIsRejected() async throws {
        let h = Harness()
        _ = try await h.service.beginAttempt()
        await #expect(throws: AuthServiceError.attemptInProgress) { try await h.service.beginAttempt() }
        #expect(h.sdk.startCalls.count == 1)
    }

    @Test func sdkStartFailureSurfaces() async {
        let h = Harness(sdk: FakePubkySDKClient(startResponse: SDKFixtures.errorResponse("Invalid capabilities: x")))
        await #expect(throws: AuthServiceError.sdk(.sdk(message: "Invalid capabilities: x"))) { try await h.service.beginAttempt() }
        #expect(h.service.liveAttempt == nil)
    }

    // MARK: Sign-up

    private func invite() throws -> SignupInvite {
        try #require(SignupInvite(homeserver: AppConfiguration.production.homeserver, code: "TEST-0000-0000"))
    }

    @Test func aSignUpAttemptOpensTheRewrittenLinkWithCallbacks() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt(signup: try invite())

        let url = attempt.authorizationURL.absoluteString
        #expect(url.hasPrefix("pubkyauth://signup?"))
        #expect(url.contains("&hs=\(AppConfiguration.production.homeserver)&st=TEST-0000-0000&x-source=Pubky%20App&x-success="))
        #expect(attempt.isSignUp)
        #expect(h.sdk.startCalls == ["/pub/pubky.app/:rw"])
        #expect(h.sdk.awaitCalls == 0, "a sign-up is awaited lazily too")
        #expect(h.service.liveAttempt == attempt)
    }

    @Test func aSignUpOnAnUnexpectedLinkStartsNoAttempt() async throws {
        let h = Harness(sdk: FakePubkySDKClient(startResponse: SDKFixtures.authorizationURLResponse("pubkyauth://signin_grant?caps=a&relay=b&secret=c")))
        let signup = try invite()
        await #expect(throws: AuthServiceError.sdk(.malformedPayload("signup link"))) { try await h.service.beginAttempt(signup: signup) }
        #expect(h.service.liveAttempt == nil)
        #expect(h.service.canStartAttempt)
    }

    @Test func aSignInAttemptIsNotASignUp() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        #expect(attempt.authorizationURL.absoluteString.hasPrefix("pubkyauth://signin?"))
        #expect(!attempt.authorizationURL.absoluteString.contains("&hs="))
        #expect(!attempt.isSignUp)
    }

    // MARK: Callbacks

    @Test func dispositionDistinguishesLiveStaleAndInvalid() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let live = XCallbackURLBuilder.callbackURL(policy: .production, kind: .success, attempt: attempt.id)
        let other = XCallbackURLBuilder.callbackURL(policy: .production, kind: .success, attempt: UUID())

        #expect(h.service.disposition(of: live) == .live(.success(attempt: attempt.id)))
        if case .stale(.success) = h.service.disposition(of: other) {} else { Issue.record("expected stale") }
        #expect(h.service.disposition(of: URL(string: "https://example.com")!) == .invalid)

        h.service.invalidateLiveAttempt()
        if case .stale = h.service.disposition(of: live) {} else { Issue.record("expected stale after invalidation") }
    }

    // MARK: Cancel paths leave nothing blocked

    @Test func cancelBeforeAwaitLeavesNoBlockedWorkerAndAllowsRestart() async throws {
        let h = Harness()
        _ = try await h.service.beginAttempt()
        h.service.invalidateLiveAttempt()

        #expect(h.sdk.awaitCalls == 0)
        #expect(h.service.blockedAbandonedAwaits == 0)
        #expect(h.service.canStartAttempt)
        _ = try await h.service.beginAttempt()
        #expect(h.sdk.startCalls.count == 2, "the second start replaces the SDK's stored flow")
    }

    @Test func deadlineExpiryUsesInjectedClock() async throws {
        let h = Harness()
        _ = try await h.service.beginAttempt()
        #expect(!h.service.expireLiveAttemptIfNeeded())
        h.clock.advance(by: .seconds(299))
        #expect(!h.service.expireLiveAttemptIfNeeded())
        h.clock.advance(by: .seconds(1))
        #expect(h.service.expireLiveAttemptIfNeeded())
        #expect(h.service.liveAttempt == nil)
        #expect(h.sdk.awaitCalls == 0)
    }

    // MARK: Await

    @Test func awaitReturnsSessionForLiveAttempt() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        #expect(h.service.isAwaiting(attempt))

        h.sdk.resolveNextAwait(with: SDKFixtures.sessionResponse())
        let outcome = await task.value
        #expect(outcome == .session(Session(pubky: SDKFixtures.pubky, capabilities: ["/pub/pubky.app/:rw"], sessionSecret: SDKFixtures.sessionSecret)))
        #expect(h.service.liveAttempt == nil)
        #expect(h.service.canStartAttempt)
    }

    @Test func awaitReportsSDKFailure() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("Auth approval failed: relay"))
        #expect(await task.value == .failure(.sdk(message: "Auth approval failed: relay")))
        #expect(h.service.liveAttempt == nil)
    }

    @Test func secondAwaitForSameAttemptIsDiscardedWithoutCallingSDK() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let first = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))

        #expect(await h.service.awaitApproval(for: attempt) == .discarded)
        #expect(h.sdk.awaitCalls == 1)

        h.sdk.resolveNextAwait(with: SDKFixtures.sessionResponse())
        _ = await first.value
    }

    @Test func awaitForNonLiveAttemptIsDiscarded() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        h.service.invalidateLiveAttempt()
        #expect(await h.service.awaitApproval(for: attempt) == .discarded)
        #expect(h.sdk.awaitCalls == 0)
    }

    @Test func lateSessionForInvalidatedAttemptIsDiscardedAndRevoked() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))

        h.service.invalidateLiveAttempt()
        #expect(h.service.blockedAbandonedAwaits == 1)

        h.sdk.resolveNextAwait(with: SDKFixtures.sessionResponse(sessionSecret: "late-secret"))
        #expect(await task.value == .discarded)
        #expect(h.service.blockedAbandonedAwaits == 0)
        #expect(!h.store.hasRecord, "a late session is never persisted")

        // Revocation is fire-and-forget on the general lane.
        var revoked = false
        for _ in 0..<200 where !revoked {
            revoked = h.sdk.signOutCalls == ["late-secret"]
            if !revoked { try await Task.sleep(for: .milliseconds(5)) }
        }
        #expect(revoked)
    }

    @Test func lateFailureForInvalidatedAttemptIsDiscardedWithoutRevocation() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.service.invalidateLiveAttempt()
        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("Auth approval failed: x"))
        #expect(await task.value == .discarded)
        #expect(h.sdk.signOutCalls.isEmpty)
    }

    // MARK: Blocked-worker cap

    @Test func lockoutAfterMaxBlockedAwaitsAndReleaseWhenOneReturns() async throws {
        var policy = AuthPolicy.production
        policy.maxBlockedAwaits = 2
        let h = Harness(policy: policy)

        var tasks: [Task<ApprovalOutcome, Never>] = []
        for _ in 0..<2 {
            let attempt = try await h.service.beginAttempt()
            tasks.append(Task { await h.service.awaitApproval(for: attempt) })
            #expect(await h.sdk.waitForPendingAwaits(tasks.count))
            h.service.invalidateLiveAttempt()
        }

        #expect(h.service.blockedAbandonedAwaits == 2)
        #expect(h.service.isLockedOut)
        #expect(!h.service.canStartAttempt)
        await #expect(throws: AuthServiceError.tooManyBlockedAwaits) { try await h.service.beginAttempt() }

        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("Auth approval failed: gave up"))
        _ = await tasks[0].value
        #expect(h.service.blockedAbandonedAwaits == 1)
        #expect(h.service.canStartAttempt)

        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("x"))
        _ = await tasks[1].value
    }

    @Test func liveAwaitDoesNotCountTowardTheCap() async throws {
        var policy = AuthPolicy.production
        policy.maxBlockedAwaits = 1
        let h = Harness(policy: policy)
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        #expect(h.service.blockedAbandonedAwaits == 0)
        #expect(!h.service.isLockedOut)
        h.sdk.resolveNextAwait(with: SDKFixtures.sessionResponse())
        _ = await task.value
    }

    @Test func generalLaneIsNotBlockedByPendingAwait() async throws {
        let h = Harness(store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)))
        let attempt = try await h.service.beginAttempt()
        let awaitTask = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))

        // restore and sign-out complete while the await is still blocked
        #expect(await h.service.restore() == .restored(Session(pubky: SDKFixtures.pubky, capabilities: ["/pub/pubky.app/:rw"], sessionSecret: SDKFixtures.sessionSecret)))
        await h.service.signOutStoredSession()
        #expect(h.sdk.signOutCalls == [SDKFixtures.sessionSecret])

        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("x"))
        _ = await awaitTask.value
    }

    // MARK: Persist before publish

    @Test func persistWritesRecord() async throws {
        let h = Harness()
        let session = Session(pubky: "p", capabilities: [], sessionSecret: "s")
        try await h.service.persist(session)
        #expect(h.store.storedSession == StoredSession(pubky: "p", sessionSecret: "s"))
        #expect(h.sdk.signOutCalls.isEmpty)
    }

    @Test func persistFailureRevokesSessionAndRethrows() async throws {
        let h = Harness()
        h.store.failNextWrite(with: .unavailable(status: -25300))
        let session = Session(pubky: "p", capabilities: [], sessionSecret: "s")
        await #expect(throws: SessionStoreError.unavailable(status: -25300)) { try await h.service.persist(session) }
        #expect(h.sdk.signOutCalls == ["s"])
        #expect(!h.store.hasRecord)
    }

    // MARK: Restore

    private func stored(_ secret: String = SDKFixtures.sessionSecret) -> StoredSession {
        StoredSession(pubky: SDKFixtures.pubky, sessionSecret: secret)
    }

    @Test func restoreWithoutRecord() async {
        let h = Harness()
        #expect(await h.service.restore() == .noSession)
        #expect(h.sdk.revalidateCalls.isEmpty)
    }

    @Test func restoreValidSession() async {
        let h = Harness(store: InMemorySessionStore(initial: stored()))
        #expect(await h.service.restore() == .restored(Session(pubky: SDKFixtures.pubky, capabilities: ["/pub/pubky.app/:rw"], sessionSecret: SDKFixtures.sessionSecret)))
        #expect(h.sdk.revalidateCalls == [SDKFixtures.sessionSecret])
        #expect(h.store.writeCount == 0, "identical secret is not re-persisted")
    }

    @Test func restoreRepersistsChangedSecret() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.sessionResponse(sessionSecret: "rotated")))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored()))
        _ = await h.service.restore()
        #expect(h.store.storedSession?.sessionSecret == "rotated")
    }

    @Test func restoreExplicitInvalidationClearsCredentials() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(RevalidationFailure.invalidatedMessage)))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored()))
        #expect(await h.service.restore() == .invalidated)
        #expect(!h.store.hasRecord)
    }

    @Test func restoreTransientFailureKeepsCredentials() async {
        for message in ["Failed to import session: pkarr", "Failed to revalidate session: 503", "something new"] {
            let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(message)))
            let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored()))
            if case .failed = await h.service.restore() {} else { Issue.record("expected failed for \(message)") }
            #expect(h.store.hasRecord, "credentials kept for: \(message)")
        }
    }

    @Test func restoreIdentityMismatchRejectsSession() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.sessionResponse(pubky: "someone-else")))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored()))
        #expect(await h.service.restore() == .invalidated)
        #expect(!h.store.hasRecord)
    }

    @Test func restoreMapsKeychainErrors() async {
        let locked = Harness()
        locked.store.failNextRead(with: .interactionNotAllowed)
        #expect(await locked.service.restore() == .keychainLocked)

        let broken = Harness()
        broken.store.failNextRead(with: .unavailable(status: -34018))
        #expect(await broken.service.restore() == .keychainUnavailable(status: -34018))
    }

    @Test func restoreUnsupportedRecordIsNotOverwritten() async {
        let raw = Data("{\"schema\":2,\"strategy\":\"grant\",\"pubky\":\"p\",\"grantSecret\":\"g\"}".utf8)
        let h = Harness(store: InMemorySessionStore(rawRecord: raw))
        #expect(await h.service.restore() == .unsupportedRecord(schema: 2, strategy: "grant"))
        #expect(h.store.hasRecord)
        #expect(h.sdk.revalidateCalls.isEmpty)
    }

    // MARK: Sign out

    @Test func signOutClearsLocallyThenRevokesRemotely() async {
        let h = Harness(store: InMemorySessionStore(initial: stored("to-revoke")))
        await h.service.signOutStoredSession()
        #expect(!h.store.hasRecord)
        #expect(h.sdk.signOutCalls == ["to-revoke"])
    }

    @Test func signOutWithoutRecordDoesNothingRemotely() async {
        let h = Harness()
        await h.service.signOutStoredSession()
        #expect(h.sdk.signOutCalls.isEmpty)
    }

    // MARK: Profile presence

    private static let profileURI = SocialWriteService.profileURI(SDKFixtures.pubky)

    @Test func profilePresenceIsExistsForAFile() async {
        let h = Harness()
        h.sdk.setPublicFile(SDKFixtures.profileJSON, at: Self.profileURI)
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .exists)
        #expect(h.sdk.publicReadCalls == [Self.profileURI], "one public read of the pubky's profile.json")
    }

    @Test func profilePresenceIsMissingForA404() async {
        let h = Harness()
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .missing, "the fake answers a missing file as pubky-core-ffi does")
        h.sdk.setReadFailure("Request failed: Server responded with an error: 404 Not Found - gone")
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .missing)
    }

    @Test(arguments: [
        "Request failed: Request failed: Server responded with an error: 503 Service Unavailable - x",
        "Request failed: Request failed: Server responded with an error: 500 Internal Server Error - x",
        "Request failed: error sending request",
        "Failed to resolve homeserver: No homeserver found for this public key",
    ])
    func profilePresenceIsUnknownForAnyOtherFailure(message: String) async {
        let h = Harness()
        h.sdk.setReadFailure(message)
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .unknown)
    }

    @Test func profilePresenceIsUnknownForAMalformedResponse() async {
        let service = PubkyAuthService(sdk: MalformedReadSDK(), store: InMemorySessionStore(), clock: ManualDeadlineClock(), policy: .production)
        #expect(await service.profilePresence(pubky: SDKFixtures.pubky) == .unknown)
    }
}

/// A fake SDK whose public reads answer with something that is not `[flag, payload]`.
private struct MalformedReadSDK: PubkySDKClient {
    let inner = FakePubkySDKClient()

    func startCookieAuthFlow(capabilities: String) async -> [String] { await inner.startCookieAuthFlow(capabilities: capabilities) }
    func awaitCookieAuthApproval() async -> [String] { await inner.awaitCookieAuthApproval() }
    func approveAuthorization(url: String, secretKey: String) async -> [String] { await inner.approveAuthorization(url: url, secretKey: secretKey) }
    func publicKey(secretKey: String) async -> [String] { await inner.publicKey(secretKey: secretKey) }
    func revalidateSession(sessionSecret: String) async -> [String] { await inner.revalidateSession(sessionSecret: sessionSecret) }
    func signOut(sessionSecret: String) async -> [String] { await inner.signOut(sessionSecret: sessionSecret) }
    func putWithSession(url: String, content: String, sessionSecret: String) async -> [String] { await inner.putWithSession(url: url, content: content, sessionSecret: sessionSecret) }
    func deleteWithSession(url: String, sessionSecret: String) async -> [String] { await inner.deleteWithSession(url: url, sessionSecret: sessionSecret) }
    func listPublic(url: String) async -> [String] { await inner.listPublic(url: url) }
    func getPublic(url: String) async -> [String] { ["oops"] }
    func getHomeserver(pubky: String) async -> [String] { await inner.getHomeserver(pubky: pubky) }
    func resolveHttps(publicKey: String) async -> [String] { await inner.resolveHttps(publicKey: publicKey) }
}
