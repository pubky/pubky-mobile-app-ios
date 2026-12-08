import Foundation
import Testing
@testable import PubkyApp

@MainActor
struct PubkyAuthServiceTests {
    /// Now, for the wall clock a pending flow's age is measured with; a test moves it by hand.
    final class WallClock: @unchecked Sendable {
        private let lock = NSLock()
        private var date = Date(timeIntervalSince1970: 1_800_000_000)
        var now: Date { lock.withLock { date } }
        func advance(by seconds: TimeInterval) { lock.withLock { date += seconds } }
    }

    @MainActor
    struct Harness {
        let sdk: FakePubkySDKClient
        let store: InMemorySessionStore
        let pendingFlows: InMemoryPendingFlowStore
        let holder: SessionHolder
        let clock: ManualDeadlineClock
        let wallClock = WallClock()
        let service: PubkyAuthService

        init(
            policy: AuthPolicy = .production,
            sdk: FakePubkySDKClient = FakePubkySDKClient(),
            store: InMemorySessionStore = InMemorySessionStore(),
            pendingFlows: InMemoryPendingFlowStore = InMemoryPendingFlowStore(),
            configuration: AppConfiguration = .production,
            inviteCode: String? = nil
        ) {
            self.sdk = sdk
            self.store = store
            self.pendingFlows = pendingFlows
            holder = SessionHolder()
            clock = ManualDeadlineClock()
            let wallClock = self.wallClock
            service = PubkyAuthService(
                sdk: sdk, client: sdk, store: store, pendingFlows: pendingFlows, holder: holder, clock: clock, policy: policy, configuration: configuration,
                now: { wallClock.now }, currentInviteCode: { inviteCode }
            )
        }

        /// What `beginAttempt` saved for a flow, as a record for a later launch.
        func record(createdAt: Date, attemptID: UUID = UUID(), isSignUp: Bool = false, inviteHash: String? = nil, configuration: AppConfiguration = .production) -> PendingFlowRecord {
            PendingFlowRecord(
                attemptID: attemptID, isSignUp: isSignUp, createdAt: createdAt, authorizationURL: SDKFixtures.authorizationURL, flowState: SDKFixtures.flowState,
                clientID: configuration.authClientID, homeserver: configuration.homeserver, relay: configuration.authRelay, inviteCodeHash: inviteHash
            )
        }
    }

    // MARK: Start

    @Test func beginAttemptStartsTheFlowAndSavesItBeforeReturning() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()

        #expect(h.sdk.startCalls == [AuthPolicy.defaultCapabilities])
        #expect(AuthPolicy.defaultCapabilities == "/pub/pubky.app/:rw,/pub/social/v1/:rw,/priv/social/v1/:rw,/priv/app.pubky/v1/:rw")
        #expect(h.sdk.flowStarts == [FakePubkySDKClient.FlowStart(kind: .signIn, clientID: "pubky.app", relay: "https://httprelay.pubky.app/inbox")])
        #expect(h.service.liveAttempt == attempt)
        #expect(attempt.authorizationURL.absoluteString.contains("x-success=pubkyapp%3A%2F%2Fauth%2Fsuccess%3Fattempt%3D\(attempt.id.uuidString.lowercased())"))
        #expect(attempt.deadline == h.clock.now.advanced(by: .seconds(300)))

        let record = try #require(h.pendingFlows.record)
        #expect(record.attemptID == attempt.id)
        #expect(record.authorizationURL == attempt.authorizationURL.absoluteString)
        #expect(record.flowState == SDKFixtures.flowState)
        #expect(record.createdAt == h.wallClock.now)
        #expect(record.clientID == "pubky.app")
        #expect(!record.isSignUp)
    }

    @Test func aPendingRecordNeverPrintsItsSecrets() {
        let h = Harness()
        let record = h.record(createdAt: Date())
        for text in [String(describing: record), String(reflecting: record)] {
            #expect(!text.contains(SDKFixtures.flowState))
            #expect(!text.contains("secret"))
        }
    }

    @Test func aPendingFlowThatCannotBeSavedOpensNothing() async {
        let h = Harness()
        h.pendingFlows.failNextWrite(with: .unavailable(status: -25300))
        await #expect(throws: AuthServiceError.pendingFlowNotSaved) { try await h.service.beginAttempt() }
        #expect(h.service.liveAttempt == nil)
        #expect(h.sdk.cancelledFlows == 1, "the flow it started is stopped")
    }

    @Test func aFlowThatCannotBeSavedByTheSDKIsAFailedStart() async {
        let h = Harness()
        h.sdk.setSaveFailure(.network)
        await #expect(throws: AuthServiceError.flowFailed) { try await h.service.beginAttempt() }
        #expect(h.pendingFlows.record == nil)
    }

    @Test func duplicateStartIsRejected() async throws {
        let h = Harness()
        _ = try await h.service.beginAttempt()
        await #expect(throws: AuthServiceError.attemptInProgress) { try await h.service.beginAttempt() }
        #expect(h.sdk.startCalls.count == 1)
    }

    @Test func aFlowThatFailsToStartSurfaces() async {
        let h = Harness(sdk: FakePubkySDKClient(startResponse: SDKFixtures.errorResponse("Invalid capabilities: x")))
        await #expect(throws: AuthServiceError.flowFailed) { try await h.service.beginAttempt() }
        #expect(h.service.liveAttempt == nil)
    }

    // MARK: Sign-up

    private func invite() throws -> SignupInvite {
        try #require(SignupInvite(homeserver: AppConfiguration.production.homeserver, code: "TEST-0000-0000"))
    }

    @Test func aSignUpAttemptStartsASignUpFlow() async throws {
        let h = Harness()
        let signup = try invite()
        let attempt = try await h.service.beginAttempt(signup: signup)

        let url = attempt.authorizationURL.absoluteString
        #expect(url.hasPrefix("pubkyauth://signup_grant?"))
        #expect(url.contains("&hs=\(AppConfiguration.production.homeserver)&st=TEST-0000-0000&x-source=Pubky%20App&x-success="))
        #expect(attempt.isSignUp)
        #expect(h.sdk.startCalls == [AuthPolicy.defaultCapabilities])
        #expect(h.sdk.flowStarts.first?.kind == .signUp(signup))
        #expect(h.service.liveAttempt == attempt)

        let record = try #require(h.pendingFlows.record)
        #expect(record.isSignUp)
        #expect(record.inviteCodeHash?.count == 64, "a SHA-256 of the code, in hex")
        #expect(record.inviteCodeHash != "TEST-0000-0000")
    }

    @Test func aSignInAttemptIsNotASignUp() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        #expect(attempt.authorizationURL.absoluteString.hasPrefix("pubkyauth://signin_grant?"))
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

    // MARK: Ending an attempt

    @Test func invalidatingCancelsTheFlowDeletesTheRecordAndAllowsRestart() async throws {
        let h = Harness()
        _ = try await h.service.beginAttempt()
        h.service.invalidateLiveAttempt()

        #expect(h.pendingFlows.record == nil)
        #expect(h.service.liveAttempt == nil)
        // The flow's cancel is fire-and-forget.
        var cancelled = false
        for _ in 0..<200 where !cancelled {
            cancelled = h.sdk.cancelledFlows == 1
            if !cancelled { try await Task.sleep(for: .milliseconds(5)) }
        }
        #expect(cancelled)
        _ = try await h.service.beginAttempt()
        #expect(h.sdk.startCalls.count == 2)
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
        #expect(h.pendingFlows.record == nil)
    }

    // MARK: Await

    @Test func awaitReturnsTheSessionAndDeletesTheRecord() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))

        h.sdk.resolveNextAwait(with: SDKFixtures.sessionResponse())
        guard case .session(let session) = await task.value else {
            Issue.record("expected a session")
            return
        }
        #expect(session.pubky == SDKFixtures.pubky)
        #expect(h.service.liveAttempt == nil)
        #expect(h.pendingFlows.record == nil, "past this point it cannot be resumed")
    }

    @Test func awaitReportsAFailureAndDeletesTheRecord() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.sdk.resolveNextAwait(with: SDKFixtures.errorResponse("relay gave up"))
        guard case .failure(.network) = await task.value else {
            Issue.record("expected a network failure")
            return
        }
        #expect(h.service.liveAttempt == nil)
        #expect(h.pendingFlows.record == nil)
    }

    @Test func awaitForNonLiveAttemptIsDiscarded() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        h.service.invalidateLiveAttempt()
        guard case .discarded = await h.service.awaitApproval(for: attempt) else {
            Issue.record("expected discarded")
            return
        }
        #expect(h.sdk.awaitCalls == 0)
    }

    @Test func cancellingEndsTheWaitingFlow() async throws {
        let h = Harness()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))
        h.service.invalidateLiveAttempt()
        guard case .discarded = await task.value else {
            Issue.record("expected discarded")
            return
        }
    }

    @Test func aLateSessionForAnInvalidatedAttemptIsRevoked() async throws {
        let h = Harness()
        h.sdk.makeCancelLate()
        let attempt = try await h.service.beginAttempt()
        let task = Task { await h.service.awaitApproval(for: attempt) }
        #expect(await h.sdk.waitForPendingAwaits(1))

        h.service.invalidateLiveAttempt()
        h.sdk.resolveNextAwait(with: SDKFixtures.sessionResponse(sessionSecret: "late-secret"))
        guard case .discarded = await task.value else {
            Issue.record("expected discarded")
            return
        }
        #expect(!h.store.hasRecord, "a late session is never persisted")

        // Revocation is fire-and-forget.
        var revoked = false
        for _ in 0..<200 where !revoked {
            revoked = h.sdk.signOutCalls == ["late-secret"]
            if !revoked { try await Task.sleep(for: .milliseconds(5)) }
        }
        #expect(revoked)
    }

    // MARK: Persist before publish

    @Test func persistWritesTheRecordThenInstallsTheSession() async throws {
        let h = Harness()
        let session = FakeAppSession(pubky: "p", secret: "s", sdk: h.sdk)
        let login = try await h.service.persist(session, isCurrent: { true })
        #expect(h.store.storedSession == StoredSession(pubky: "p", sessionSecret: "s"))
        #expect(h.sdk.signOutCalls.isEmpty)
        #expect(login != nil)
        #expect(await h.holder.login(owner: "p") == login)
    }

    @Test func aFailedCredentialSaveRevokesTheGrantAndRethrows() async throws {
        let h = Harness()
        h.store.failNextWrite(with: .unavailable(status: -25300))
        let session = FakeAppSession(pubky: "p", secret: "s", sdk: h.sdk)
        await #expect(throws: SessionStoreError.unavailable(status: -25300)) { try await h.service.persist(session, isCurrent: { true }) }
        #expect(h.sdk.signOutCalls == ["s"])
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: "p") == nil, "never installed")
    }

    @Test func aSessionWhoseAttemptEndedIsRevokedAndNeitherSavedNorInstalled() async throws {
        let h = Harness()
        let session = FakeAppSession(pubky: "p", secret: "s", sdk: h.sdk)
        let login = try await h.service.persist(session, isCurrent: { false })
        #expect(login == nil)
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: "p") == nil)
        #expect(h.sdk.signOutCalls == ["s"])
    }

    @Test func discardingEndsALoginOnlyWhileItIsStillTheInstalledOne() async throws {
        let h = Harness()
        let older = FakeAppSession(pubky: "p", secret: "older", sdk: h.sdk)
        let olderLogin = try await h.service.persist(older, isCurrent: { true })
        let newer = FakeAppSession(pubky: "p", secret: "newer", sdk: h.sdk)
        let newerLogin = try await h.service.persist(newer, isCurrent: { true })

        await h.service.discard(older, installed: olderLogin)
        #expect(await h.holder.login(owner: "p") == newerLogin, "the later sign-in stays")
        #expect(h.store.storedSession == StoredSession(pubky: "p", sessionSecret: "newer"))
        #expect(h.sdk.signOutCalls == ["older"])

        await h.service.discard(newer, installed: newerLogin)
        #expect(await h.holder.login(owner: "p") == nil)
        #expect(!h.store.hasRecord)
        #expect(h.sdk.signOutCalls == ["older", "newer"])
    }

    @Test func discardingASessionThatWasNeverInstalledOnlyRevokesIt() async throws {
        let h = Harness()
        let current = FakeAppSession(pubky: "p", secret: "current", sdk: h.sdk)
        let login = try await h.service.persist(current, isCurrent: { true })

        await h.service.discard(FakeAppSession(pubky: "p", secret: "late", sdk: h.sdk))
        #expect(await h.holder.login(owner: "p") == login)
        #expect(h.store.storedSession == StoredSession(pubky: "p", sessionSecret: "current"))
        #expect(h.sdk.signOutCalls == ["late"])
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

    @Test func restoreInstallsTheSessionWithOneMint() async {
        let h = Harness(store: InMemorySessionStore(initial: stored()))
        #expect(await h.service.restore() == .restored(pubky: SDKFixtures.pubky))
        #expect(h.sdk.revalidateCalls == [SDKFixtures.sessionSecret])
        #expect(h.store.writeCount == 0, "identical secret is not re-persisted")
        #expect(await h.holder.login(owner: SDKFixtures.pubky) != nil)
    }

    @Test func restoreRepersistsAChangedSecret() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.sessionResponse(sessionSecret: "rotated")))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored()))
        _ = await h.service.restore()
        #expect(h.store.storedSession?.sessionSecret == "rotated")
    }

    @Test func aHeldSessionIsNotRestoredAgain() async {
        let h = Harness(store: InMemorySessionStore(initial: stored()))
        _ = await h.service.restore()
        #expect(await h.service.restore() == .restored(pubky: SDKFixtures.pubky))
        #expect(h.sdk.revalidateCalls.count == 1, "a Retry after the profile check does not mint again")
    }

    @Test func aRefusedOrMalformedGrantClearsTheCredential() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(SDKFixtures.invalidatedMessage)))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored()))
        #expect(await h.service.restore() == .invalidated)
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: SDKFixtures.pubky) == nil)
    }

    @Test func aNetworkFailureKeepsTheCredentialForARetry() async {
        for message in ["Failed to import session: pkarr", "503", "something new"] {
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

    @Test func restoreClearsAndRevokesAGrantMissingSocialV1Capabilities() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(
            SDKFixtures.sessionResponse(sessionSecret: "legacy-secret", capabilities: ["/pub/pubky.app/:rw"])
        ))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored("legacy-secret")))
        #expect(await h.service.restore() == .insufficientCapabilities)
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: SDKFixtures.pubky) == nil, "never installed")
        #expect(h.sdk.signOutCalls == ["legacy-secret"], "old grant revoked best-effort")
    }

    @Test func restoreAcceptsARootGrant() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(
            SDKFixtures.sessionResponse(capabilities: ["/:rw"])
        ))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored()))
        #expect(await h.service.restore() == .restored(pubky: SDKFixtures.pubky))
        #expect(await h.holder.login(owner: SDKFixtures.pubky) != nil)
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

    @Test func aLaunchWithASessionDeletesAPendingFlow() async {
        let h = Harness(store: InMemorySessionStore(initial: stored()))
        try? h.pendingFlows.write(h.record(createdAt: h.wallClock.now))
        _ = await h.service.restore()
        #expect(h.pendingFlows.record == nil)
    }

    // MARK: Legacy cookie migration

    private static let legacyRecord = Data("{\"schema\":1,\"strategy\":\"cookie\",\"pubky\":\"\(SDKFixtures.pubky)\",\"sessionSecret\":\"\(SDKFixtures.pubky):cookie\"}".utf8)

    @Test func aCookieRecordIsRevokedAndDeletedAndNeverAdopted() async {
        let h = Harness(store: InMemorySessionStore(rawRecord: Self.legacyRecord))
        #expect(await h.service.restore() == .noSession)
        #expect(h.sdk.revokedCookies == ["\(SDKFixtures.pubky):cookie"])
        #expect(h.sdk.revalidateCalls.isEmpty, "a cookie is never restored as a session")
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: SDKFixtures.pubky) == nil)
    }

    @Test func aCookieThatCannotBeRevokedIsDeletedAnyway() async {
        let h = Harness(store: InMemorySessionStore(rawRecord: Self.legacyRecord))
        h.sdk.setRevokeFailure(.network)
        #expect(await h.service.restore() == .noSession)
        #expect(!h.store.hasRecord, "no retry queue")
    }

    // MARK: Sign out

    @Test func signOutClearsLocallyThenRevokesRemotely() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.sessionResponse(sessionSecret: "to-revoke")))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored("to-revoke")))
        _ = await h.service.restore()
        let revokeRemotely = await h.service.clearLocalSession()
        #expect(!h.store.hasRecord)
        #expect(await h.holder.login(owner: SDKFixtures.pubky) == nil)
        #expect(h.sdk.signOutCalls.isEmpty, "the network comes after")

        await revokeRemotely()
        #expect(h.sdk.signOutCalls == ["to-revoke"])
    }

    @Test func signOutOfAFailedRestoreRevokesFromTheStoredSecret() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse("offline")))
        let h = Harness(sdk: sdk, store: InMemorySessionStore(initial: stored("to-revoke")))
        _ = await h.service.restore()
        sdk.setRevalidateBehavior(.respond(SDKFixtures.sessionResponse(sessionSecret: "to-revoke")))
        let revokeRemotely = await h.service.clearLocalSession()
        #expect(!h.store.hasRecord)

        await revokeRemotely()
        #expect(h.sdk.signOutCalls == ["to-revoke"], "a session restored from the record is revoked, the record already gone")
    }

    @Test func signOutWithoutRecordDoesNothingRemotely() async {
        let h = Harness()
        let revokeRemotely = await h.service.clearLocalSession()
        await revokeRemotely()
        #expect(h.sdk.signOutCalls.isEmpty)
    }

    // MARK: Pending flow

    @Test func aFreshPendingFlowIsTheSameAttemptWithItsOriginalDeadline() async throws {
        let h = Harness()
        let id = UUID()
        try h.pendingFlows.write(h.record(createdAt: h.wallClock.now.addingTimeInterval(-60), attemptID: id))

        let attempt = try #require(await h.service.resumePendingAttempt())
        #expect(attempt.id == id)
        #expect(attempt.deadline == h.clock.now.advanced(by: .seconds(120)), "created 60 s ago, a 180 s window")
        #expect(attempt.authorizationURL.absoluteString == SDKFixtures.authorizationURL)
        #expect(h.sdk.restoredFlowStates == [SDKFixtures.flowState])
        #expect(h.service.liveAttempt == attempt)
        #expect(h.pendingFlows.record != nil, "kept until the flow returns")

        let url = XCallbackURLBuilder.callbackURL(policy: .production, kind: .success, attempt: id)
        #expect(h.service.disposition(of: url) == .live(.success(attempt: id)))
    }

    @Test func aPendingFlowAtTheWindowIsExpired() async throws {
        let h = Harness()
        try h.pendingFlows.write(h.record(createdAt: h.wallClock.now.addingTimeInterval(-180)))
        #expect(await h.service.resumePendingAttempt() == nil)
        #expect(h.pendingFlows.record == nil)
        #expect(h.sdk.restoredFlowStates.isEmpty)
    }

    @Test func aPendingFlowJustInsideTheWindowResumes() async throws {
        let h = Harness()
        try h.pendingFlows.write(h.record(createdAt: h.wallClock.now.addingTimeInterval(-179.5)))
        #expect(await h.service.resumePendingAttempt() != nil)
    }

    @Test func aPendingFlowFromTheFutureIsNotResumed() async throws {
        let h = Harness()
        try h.pendingFlows.write(h.record(createdAt: h.wallClock.now.addingTimeInterval(30)))
        #expect(await h.service.resumePendingAttempt() == nil)
        #expect(h.pendingFlows.record == nil)
    }

    @Test func aPendingFlowForAnotherEnvironmentIsDeleted() async throws {
        let other = AppConfiguration(nexusURL: AppConfiguration.production.nexusURL, cdnURL: AppConfiguration.production.cdnURL, webURL: AppConfiguration.production.webURL, appHosts: AppConfiguration.production.appHosts, moderationID: AppConfiguration.production.moderationID, moderatedTags: AppConfiguration.production.moderatedTags, homegateURL: AppConfiguration.production.homegateURL, homeserver: AppConfiguration.production.homeserver, authClientID: "staging.pubky.app", authRelay: AppConfiguration.production.authRelay)
        let h = Harness(configuration: other)
        try h.pendingFlows.write(h.record(createdAt: h.wallClock.now))
        #expect(await h.service.resumePendingAttempt() == nil)
        #expect(h.pendingFlows.record == nil)
    }

    @Test func aPendingFlowThatCannotBeRestoredIsDeleted() async throws {
        let h = Harness()
        h.sdk.setRestoreFlowFailure(.validation("Invalid input"))
        try h.pendingFlows.write(h.record(createdAt: h.wallClock.now))
        #expect(await h.service.resumePendingAttempt() == nil)
        #expect(h.pendingFlows.record == nil)
    }

    @Test func aPendingSignUpNeedsTheSameInvite() async throws {
        let code = "TEST-0000-0000"
        let signup = Harness(inviteCode: code)
        let attempt = try await signup.service.beginAttempt(signup: try invite())
        let saved = try #require(signup.pendingFlows.record)
        #expect(attempt.isSignUp)

        let sameInvite = Harness(inviteCode: code)
        try sameInvite.pendingFlows.write(saved)
        let resumed = try #require(await sameInvite.service.resumePendingAttempt())
        #expect(resumed.isSignUp)

        let anotherInvite = Harness(inviteCode: "TEST-1111-1111")
        try anotherInvite.pendingFlows.write(saved)
        #expect(await anotherInvite.service.resumePendingAttempt() == nil)
        #expect(anotherInvite.pendingFlows.record == nil)
    }

    @Test func noPendingFlowStartsNothing() async {
        let h = Harness()
        #expect(await h.service.resumePendingAttempt() == nil)
        #expect(h.sdk.restoredFlowStates.isEmpty)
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
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .missing, "the fake answers a missing file with a 404")
        h.sdk.setReadFailure(.notFound)
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .missing)
    }

    @Test func profilePresenceOfAMigratedAccountWithoutAZeroXProfileExists() async {
        let h = Harness()
        h.sdk.setPublicFile("{}", at: SocialEpochProbe.profileURL(SDKFixtures.pubky))
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .exists, "a web account made or migrated since 2026-12-01: never onboarded")
        #expect(h.sdk.publicReadCalls == [Self.profileURI, SocialEpochProbe.profileURL(SDKFixtures.pubky)])
    }

    @Test func profilePresenceIsUnknownWhenTheV1ProbeHasNoAnswer() async {
        let h = Harness()
        h.sdk.setReadFailure(.unreachable, forURLsContaining: "/pub/social/v1/")
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .unknown, "a 404, then no answer from the probe")
    }

    @Test func profilePresenceDoesNotProbeWhenTheZeroXReadFails() async {
        let h = Harness()
        h.sdk.setReadFailure(.status(503), forURLsContaining: "/pub/pubky.app/")
        h.sdk.setPublicFile("{}", at: SocialEpochProbe.profileURL(SDKFixtures.pubky))
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .unknown)
        #expect(h.sdk.publicReadCalls == [Self.profileURI])
    }

    // MARK: Social epoch probe

    @Test func theProbeReadsTheV1Profile() async {
        let sdk = FakePubkySDKClient()
        let probe = SocialEpochProbe(sdk: sdk)
        #expect(await probe.isMigrated(pubky: SDKFixtures.pubky) == false, "404")
        #expect(sdk.publicReadCalls == ["pubky://\(SDKFixtures.pubky)/pub/social/v1/profile.json"])

        sdk.setPublicFile("{}", at: SocialEpochProbe.profileURL(SDKFixtures.pubky))
        #expect(await probe.isMigrated(pubky: SDKFixtures.pubky) == true, "200")

        for failure in [PublicReadError.status(503), .unreachable, .invalid] {
            sdk.setReadFailure(failure)
            #expect(await probe.isMigrated(pubky: SDKFixtures.pubky) == nil, "\(failure)")
        }
    }

    @Test(arguments: [PublicReadError.status(503), .status(500), .unreachable])
    func profilePresenceIsUnknownForAnyOtherFailure(failure: PublicReadError) async {
        let h = Harness()
        h.sdk.setReadFailure(failure)
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .unknown)
    }

    @Test func profilePresenceIsUnknownWhenTheSDKRefusesTheRead() async {
        let h = Harness()
        h.sdk.setReadFailure(.invalid)
        #expect(await h.service.profilePresence(pubky: SDKFixtures.pubky) == .unknown)
    }
}
