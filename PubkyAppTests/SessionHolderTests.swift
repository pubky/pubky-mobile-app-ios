import Foundation
import os
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky

/// A session whose calls answer from a script, ignoring `FakePubkySDKClient`'s bookkeeping.
private final class ScriptedSession: AuthenticatedSession {
    let pubky: String
    let capabilities = SDKFixtures.defaultCapabilities
    private let outcomes: OSAllocatedUnfairLock<[SessionCallError?]>
    private let calls = OSAllocatedUnfairLock(initialState: 0)

    /// One entry per call, nil for success; past the end calls succeed.
    init(pubky: String = viewer, outcomes: [SessionCallError?] = []) {
        self.pubky = pubky
        self.outcomes = OSAllocatedUnfairLock(initialState: outcomes)
    }

    var callCount: Int { calls.withLock { $0 } }

    private func answer() throws {
        calls.withLock { $0 += 1 }
        let next = outcomes.withLock { $0.isEmpty ? nil : $0.removeFirst() }
        if let next { throw next }
    }

    func exportSecret() async throws -> String { "secret" }
    func putText(path: String, text: String) async throws { try answer() }
    func getText(path: String) async throws -> String? { try answer(); return nil }
    func list(path: String, cursor: String?, limit: UInt16?, reverse: Bool, shallow: Bool) async throws -> [String] { try answer(); return [] }
    func exists(path: String) async throws -> Bool { try answer(); return false }
    func putFile(path: String, fileURL: URL) async throws { try answer() }
    func delete(path: String) async throws { try answer() }
    func signOut() async throws {}
    func readMigrationFlag() async throws -> UInt32? { SocialMigrationConstants.transformRev }
    func hasLegacySocialData() async throws -> Bool { false }
    func runSocialV1Migration(
        stopOnLegacyData: Bool,
        onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void
    ) async throws -> SocialMigrationReport {
        .done()
    }
}

/// What the holder records of a refused grant.
private final class Rejections: Sendable {
    private let logins = OSAllocatedUnfairLock<[SessionLogin]>(initialState: [])
    var all: [SessionLogin] { logins.withLock { $0 } }
    func handler(_ holder: SessionHolder) {
        holder.setRejectionHandler { [logins] login in logins.withLock { $0.append(login) } }
    }
}

/// The retry and refresh rules themselves run inside the session (the crate's tests in `src/auth/`): a call comes back here
/// only after them. These pin what the holder does with the answer.
struct SessionHolderTests {
    private func write(_ holder: SessionHolder, epoch: UInt64? = nil, owner: String = viewer) async throws {
        try await holder.perform(owner: owner, epoch: epoch) { session in
            try await session.putText(path: "/pub/x", text: "{}")
        }
    }

    @Test func aRetryableFailureLeavesTheSessionAndTheLogin() async throws {
        let failures: [SessionCallError] = [
            .unauthorized, .network, .recordUnresolved, .homeserverUnreachable, .forbidden, .rateLimited, .server(status: 500), .notFound,
            .validation("x"), .cancelled,
        ]
        for failure in failures {
            let session = ScriptedSession(outcomes: [failure])
            let holder = SessionHolder(installed: session)
            let before = await holder.login(owner: viewer)
            await #expect(throws: failure) { try await write(holder) }
            #expect(await holder.login(owner: viewer) == before, "still signed in after \(failure)")
            try await write(holder)
            #expect(session.callCount == 2, "and the same session answers the next call")
        }
    }

    @Test func aRefusedGrantEndsTheLoginAndReportsIt() async throws {
        let holder = SessionHolder(installed: ScriptedSession(outcomes: [.authRejected]))
        let rejections = Rejections()
        rejections.handler(holder)
        let login = try #require(await holder.login(owner: viewer))

        await #expect(throws: SessionCallError.authRejected) { try await write(holder) }
        #expect(await holder.login(owner: viewer) == nil)
        #expect(rejections.all == [login])
        await #expect(throws: SessionCallError.notSignedIn) { try await write(holder) }
    }

    @Test func aLateRefusalFromAnEarlierLoginIsIgnored() async throws {
        let first = HeldSession()
        let holder = SessionHolder(installed: first)
        let rejections = Rejections()
        rejections.handler(holder)
        let call = Task { try await write(holder) }
        await first.waitUntilHeld()

        let second = ScriptedSession()
        let current = await holder.install(second)
        first.finish(with: .authRejected)
        await #expect(throws: SessionCallError.authRejected) { try await call.value }

        #expect(await holder.login(owner: viewer) == current, "the newer login stays")
        #expect(rejections.all.isEmpty)
        try await write(holder)
        #expect(second.callCount == 1)
    }

    @Test func callsRunConcurrently() async throws {
        let session = HeldSession()
        let holder = SessionHolder(installed: session)
        let one = Task { try await write(holder) }
        let two = Task { try await write(holder) }
        await session.waitUntilHeld(2)
        session.finish(with: nil)
        session.finish(with: nil)
        try await one.value
        try await two.value
    }

    @Test func aPinnedCallNeedsTheSameLogin() async throws {
        let holder = SessionHolder(installed: ScriptedSession())
        let login = try #require(await holder.login(owner: viewer))
        try await write(holder, epoch: login.epoch)

        await holder.drop()
        await holder.install(ScriptedSession())
        await #expect(throws: SessionCallError.notSignedIn) { try await write(holder, epoch: login.epoch) }
        try await write(holder)
    }

    @Test func anotherOwnerIsNotSignedIn() async throws {
        let holder = SessionHolder(installed: ScriptedSession())
        await #expect(throws: SessionCallError.notSignedIn) { try await write(holder, owner: NexusFixtures.author) }
        await #expect(throws: SessionCallError.notSignedIn) { try await write(SessionHolder()) }
    }

    @Test func dropEndsTheLoginAndHandsBackTheSession() async {
        let session = ScriptedSession()
        let holder = SessionHolder(installed: session)
        let dropped = await holder.drop()
        #expect((dropped as? ScriptedSession) === session)
        let nothing = await holder.drop()
        #expect(nothing == nil)
    }

    @Test func droppingALoginThatIsNoLongerCurrentLeavesTheLaterOne() async {
        let holder = SessionHolder()
        let first = await holder.install(ScriptedSession())
        let later = ScriptedSession()
        let second = await holder.install(later)

        let nothing = await holder.drop(ifCurrent: first)
        #expect(nothing == nil)
        #expect(await holder.login(owner: viewer) == second)

        let dropped = await holder.drop(ifCurrent: second)
        #expect((dropped as? ScriptedSession) === later)
        #expect(await holder.login(owner: viewer) == nil)
    }

    @Test func installingAgainIsANewEpoch() async {
        let holder = SessionHolder()
        let first = await holder.install(ScriptedSession())
        let second = await holder.install(ScriptedSession())
        #expect(second.epoch > first.epoch)
        #expect(first.owner == second.owner)
    }

    // MARK: Through the services

    @Test func aPublishSpanningAServiceRecoveryContinues() async throws {
        // The crate refreshed in place: from here the same session answers, and the login did not change.
        let sdk = FakePubkySDKClient()
        let session = FakeAppSession(pubky: viewer, secret: "s", sdk: sdk)
        let holder = SessionHolder(installed: session)
        let writes = SocialWriteService(sdk: sdk, holder: holder, pubky: viewer)
        let pinned = try await writes.pinned()

        sdk.scriptCallErrors([.unauthorized])
        await #expect(throws: SocialWriteError.self) { try await pinned.put(url: "/pub/a", json: "{}") }
        try await pinned.put(url: "/pub/a", json: "{}")
        try await pinned.put(url: "/pub/b", json: "{}")
        #expect(sdk.writeCalls.count == 3)
    }

    @Test func aPublishAcrossSignOutAndSignInToTheSamePubkyStops() async throws {
        let sdk = FakePubkySDKClient()
        let holder = SessionHolder(installed: FakeAppSession(pubky: viewer, secret: "s1", sdk: sdk))
        let writes = SocialWriteService(sdk: sdk, holder: holder, pubky: viewer)
        let pinned = try await writes.pinned()

        await holder.drop()
        await holder.install(FakeAppSession(pubky: viewer, secret: "s2", sdk: sdk))

        await #expect(throws: SocialWriteError.notSignedIn) { try await pinned.put(url: "/pub/a", json: "{}") }
        #expect(sdk.writeCalls.isEmpty)
        try await writes.put(url: "/pub/a", json: "{}")
        #expect(sdk.writeCalls.count == 1, "an unpinned write goes in the new login")
    }

    @Test func aPinnedWriteDoesNotNeedTheKeychain() async throws {
        let sdk = FakePubkySDKClient()
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: "s"))
        let holder = sdk.holder(store: store, pubky: viewer)
        let writes = SocialWriteService(sdk: sdk, holder: holder, pubky: viewer)
        store.failNextRead(with: .interactionNotAllowed)
        let pinned = try await writes.pinned()
        store.failNextRead(with: .interactionNotAllowed)
        try await pinned.put(url: "/pub/a", json: "{}")
        sdk.scriptCallErrors([.unauthorized])
        await #expect(throws: SocialWriteError.self) { try await pinned.put(url: "/pub/b", json: "{}") }
        #expect(sdk.writeCalls.count == 2)
    }

    @Test func aFailureMapsToTheServicesErrors() async throws {
        let cases: [(SessionCallError, SocialWriteError)] = [
            (.notSignedIn, .notSignedIn),
            (.authRejected, .notSignedIn),
            (.forbidden, .homeserver("\(FFIHTTPStatus.marker)403")),
            (.notFound, .homeserver("\(FFIHTTPStatus.marker)404")),
            (.rateLimited, .homeserver("\(FFIHTTPStatus.marker)429")),
            (.server(status: 507), .homeserver("\(FFIHTTPStatus.marker)507")),
            (.validation("Invalid input"), .invalid("Invalid input")),
            (.network, .homeserver("Could not reach the homeserver")),
            (.recordUnresolved, .homeserver("Could not reach the homeserver")),
            (.homeserverUnreachable, .homeserver("Could not reach the homeserver")),
        ]
        for (scripted, expected) in cases {
            #expect(SocialWriteError(sessionFailure: scripted) == expected)
            #expect(SocialWriteError(sessionFailure: scripted).httpStatus == expected.httpStatus)
        }
        #expect(SocialWriteError(sessionFailure: SessionCallError.unauthorized).httpStatus == nil, "a retryable 401 is not a lost session")
        for failure in [PublicReadError.unreachable, .recordUnresolved, .homeserverUnreachable] {
            #expect(SocialWriteError(publicRead: failure) == .homeserver("Could not reach the homeserver"))
        }
    }
}

/// A session whose calls wait until the test finishes them.
private final class HeldSession: AuthenticatedSession {
    private struct State {
        var held: [CheckedContinuation<Void, any Error>] = []
        var waiters: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
    }

    let pubky = viewer
    let capabilities = SDKFixtures.defaultCapabilities
    private let state = OSAllocatedUnfairLock(initialState: State())

    func waitUntilHeld(_ count: Int = 1) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = state.withLock { state -> Bool in
                if state.held.count >= count { return true }
                state.waiters.append((count, continuation))
                return false
            }
            if reached { continuation.resume() }
        }
    }

    /// Finishes the oldest held call.
    func finish(with failure: SessionCallError?) {
        let next = state.withLock { state -> CheckedContinuation<Void, any Error>? in
            state.held.isEmpty ? nil : state.held.removeFirst()
        }
        if let failure { next?.resume(throwing: failure) } else { next?.resume() }
    }

    private func hold() async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            let ready = state.withLock { state -> [CheckedContinuation<Void, Never>] in
                state.held.append(continuation)
                let held = state.held.count
                let ready = state.waiters.filter { $0.count <= held }
                state.waiters.removeAll { $0.count <= held }
                return ready.map(\.continuation)
            }
            ready.forEach { $0.resume() }
        }
    }

    func exportSecret() async throws -> String { "secret" }
    func putText(path: String, text: String) async throws { try await hold() }
    func getText(path: String) async throws -> String? { try await hold(); return nil }
    func list(path: String, cursor: String?, limit: UInt16?, reverse: Bool, shallow: Bool) async throws -> [String] { try await hold(); return [] }
    func exists(path: String) async throws -> Bool { try await hold(); return false }
    func putFile(path: String, fileURL: URL) async throws { try await hold() }
    func delete(path: String) async throws { try await hold() }
    func signOut() async throws {}
    func readMigrationFlag() async throws -> UInt32? { SocialMigrationConstants.transformRev }
    func hasLegacySocialData() async throws -> Bool { false }
    func runSocialV1Migration(
        stopOnLegacyData: Bool,
        onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void
    ) async throws -> SocialMigrationReport {
        .done()
    }
}
