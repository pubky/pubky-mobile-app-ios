#if DEBUG
import Foundation
import os
import PubkyAppSpecsKit

/// What a fake's scripted failure throws, with its message for `String(describing:)`: a script keeps the text it set.
struct FakeSessionFailure: Error, Equatable, Sendable, CustomStringConvertible {
    let message: String
    var description: String { message }
}

/// Scriptable `PubkySDKClient` and `GrantAuthClient` for unit tests and UI fixtures, with `FakeAppSession` for what a held
/// session does. Never compiled into release builds.
final class FakePubkySDKClient: PubkySDKClient, GrantAuthClient {
    enum AwaitBehavior: Sendable {
        /// Block until `resolveNextAwait` is called, or the flow is cancelled (the realistic default).
        case manual
        /// Return immediately.
        case immediate([String])
        /// Never return.
        case hang
    }

    enum RevalidateBehavior: Sendable {
        case respond([String])
        case hang
    }

    /// One `approve` waiting for `resolveNextAwait`.
    private struct PendingAwait {
        let flow: UUID
        let continuation: CheckedContinuation<[String], Never>
    }

    /// Where one `startFlow` was pointed.
    struct FlowStart: Equatable, Sendable {
        let kind: GrantFlowKind
        let clientID: String
        let relay: String
    }

    private struct State {
        var startResponse: [String]
        var awaitBehavior: AwaitBehavior
        var revalidateBehavior: RevalidateBehavior
        var signOutResponse: [String]
        var pendingAwaits: [PendingAwait] = []
        /// A flow's `cancel()` no longer ends its `approve`: a session can still arrive for a cancelled attempt.
        var cancelIsLate = false
        var startCalls: [String] = []
        var flowStarts: [FlowStart] = []
        var awaitCalls = 0
        var cancelledFlows = 0
        var restoredFlowStates: [String] = []
        /// `restoreFlow` fails with this.
        var restoreFlowFailure: SessionCallError?
        /// `save()` fails with this.
        var saveFailure: SessionCallError?
        var revalidateCalls: [String] = []
        var signOutCalls: [String] = []
        var revokedCookies: [String] = []
        /// `revokeLegacyCookie` fails with this.
        var revokeFailure: SessionCallError?
        /// `exportSecret` fails with this.
        var exportFailure: SessionCallError?
        var exportCalls = 0
        /// While set, the export of the session with this secret waits in `heldExport` until `releaseExport()`, others go
        /// through: lets a test stop one sign-in between its approval and its save.
        var exportHoldSecret: String?
        var heldExport: CheckedContinuation<Void, Never>?
        var heldExportWaiter: CheckedContinuation<Void, Never>?
        /// The next owned calls throw these, in order, ahead of any scripted write failure.
        var callErrors: [SessionCallError] = []
        var filePutCalls: [(url: String, fileURL: URL)] = []
        var writeCalls: [(method: String, url: String, content: String)] = []
        /// Public homeserver reads: directory URL → child URLs, file URL → content.
        var publicDirectories: [String: [String]] = [:]
        var publicFiles: [String: String] = [:]
        /// When set, PUT/DELETE answer with this SDK error message.
        var writeFailure: String?
        /// With `writeFailure`: only for URLs containing this fragment (nil: every write fails).
        var writeFailureFragment: String?
        /// The next writes to URLs containing `transientFailureFragment` fail, then writes succeed again.
        var transientFailures = 0
        var transientFailureFragment: String?
        var transientFailureMessage = "Request failed: 503"
        /// While set, PUT/DELETE wait in `heldWrites` until `releaseWrites()`: lets a test look at a
        /// write in flight without guessing how many scheduler turns it takes to get there.
        var holdWrites = false
        var heldWrites: [CheckedContinuation<Void, Never>] = []
        var heldWriteWaiters: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
        /// When set, `getPublic` fails with this for URLs containing `readFailureFragment` (nil: every URL).
        var readFailure: PublicReadError?
        var readFailureFragment: String?
        /// Successful PUTs to URLs containing one of these fragments are stored as public files, listed in their
        /// directory, and DELETEs of such URLs remove them, so a later `getPublic` or `listPublic` sees what was
        /// written, as from a homeserver.
        var storedWriteFragments: [String] = []
        /// Every `listPublic` / `getPublic` URL, in call order.
        var publicReadCalls: [String] = []
        /// While set, public reads after the first `readHoldAfter` calls wait in `heldReads` until
        /// `releaseReads()`: lets a test stop a loop of homeserver reads at an exact step.
        var readHoldAfter: Int?
        var heldReads: [CheckedContinuation<Void, Never>] = []
        var heldReadWaiters: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
        /// PKARR resolution: `getHomeserver` answers per user, `resolveHttps` per key. An unscripted user has no homeserver,
        /// and unscripted records are a published packet without HTTPS records. The crate fails the lookup for a key with no
        /// packet at all: script that as `.failure(.unreachable)`.
        var homeserverResponses: [String: Result<String?, PublicReadError>] = [:]
        var httpsResponses: [String: Result<[HTTPSRecord], PublicReadError>] = [:]
        /// Every `getHomeserver` / `resolveHttps` argument, in call order.
        var homeserverCalls: [String] = []
        var httpsCalls: [String] = []
        /// Social v1 migration scripting for unit/UI tests and `-uiMigrationGate`.
        var migrationFlagResult: Result<UInt32?, SessionCallError> = .success(SocialMigrationConstants.transformRev)
        var legacySocialDataResult: Result<Bool, SessionCallError> = .success(false)
        var migrationRunQueue: [Result<SocialMigrationReport, SessionCallError>] = []
        var migrationProgressSteps: [SocialMigrationProgress] = []
        var migrationStepDelay: Duration = .zero
        var migrationRunCalls = 0
        var migrationFlagCalls = 0
        var legacySocialDataCalls = 0
    }

    private let state: OSAllocatedUnfairLock<State>

    init(
        startResponse: [String] = SDKFixtures.authorizationURLResponse(),
        awaitBehavior: AwaitBehavior = .manual,
        revalidateBehavior: RevalidateBehavior = .respond(SDKFixtures.sessionResponse()),
        signOutResponse: [String] = ["false", "Sign out success"]
    ) {
        state = OSAllocatedUnfairLock(initialState: State(
            startResponse: startResponse,
            awaitBehavior: awaitBehavior,
            revalidateBehavior: revalidateBehavior,
            signOutResponse: signOutResponse
        ))
    }

    func startFlow(capabilities: String, kind: GrantFlowKind, clientID: String, relay: String, callbacks: XCallbackURLBuilder.Callbacks) async throws -> any GrantFlowHandle {
        let response = state.withLock { state -> [String] in
            state.startCalls.append(capabilities)
            state.flowStarts.append(FlowStart(kind: kind, clientID: clientID, relay: relay))
            return state.startResponse
        }
        guard response.count == 2, response[0] == "false", let base = URL(string: response[1]), base.scheme?.isEmpty == false else {
            throw Self.approvalError(response)
        }
        var link = base
        if case .signUp(let invite) = kind, let signup = URL(string: base.absoluteString.replacingOccurrences(of: "pubkyauth://signin_grant", with: "pubkyauth://signup_grant") + "&hs=\(invite.homeserver)&st=\(invite.code)") {
            link = signup
        }
        return FakeGrantFlow(sdk: self, url: XCallbackURLBuilder.appendingCallbacks(callbacks, to: link), savedState: SDKFixtures.flowState)
    }

    func restoreFlow(state flowState: String) async throws -> any GrantFlowHandle {
        let failure = state.withLock { state -> SessionCallError? in
            state.restoredFlowStates.append(flowState)
            return state.restoreFlowFailure
        }
        if let failure { throw failure }
        guard let url = URL(string: SDKFixtures.authorizationURL) else { throw SessionCallError.validation("fixture URL") }
        return FakeGrantFlow(sdk: self, url: url, savedState: flowState)
    }

    func restoreSession(secret: String) async throws -> any AuthenticatedSession {
        let behavior = state.withLock { state -> RevalidateBehavior in
            state.revalidateCalls.append(secret)
            return state.revalidateBehavior
        }
        switch behavior {
        case .respond(let response): return try session(from: response)
        case .hang: return await withCheckedContinuation { _ in }
        }
    }

    func revokeLegacyCookie(secret: String) async throws {
        let failure = state.withLock { state -> SessionCallError? in
            state.revokedCookies.append(secret)
            return state.revokeFailure
        }
        if let failure { throw failure }
    }

    /// `["false", session JSON]` as a session answering through this fake; `["true", message]` as what the crate throws.
    func session(from response: [String]) throws -> FakeAppSession {
        guard response.count == 2, response[0] == "false",
              let object = try? JSONSerialization.jsonObject(with: Data(response[1].utf8)) as? [String: Any],
              let pubky = object["pubky"] as? String, let secret = object["session_secret"] as? String
        else { throw Self.approvalError(response) }
        let capabilities = object["capabilities"] as? [String] ?? SDKFixtures.defaultCapabilities
        return FakeAppSession(pubky: pubky, secret: secret, capabilities: capabilities, sdk: self)
    }

    /// A fixture's `["true", message]`: the invalidated message is the refused grant, "Cancelled" a cancellation, others a
    /// network failure.
    private static func approvalError(_ response: [String]) -> SessionCallError {
        guard response.count == 2 else { return .network }
        switch response[1] {
        case SDKFixtures.invalidatedMessage: return .authRejected
        case SDKFixtures.cancelledMessage: return .cancelled
        default: return .network
        }
    }

    fileprivate func approve(flow: UUID) async throws -> FakeAppSession {
        let behavior = state.withLock { state -> AwaitBehavior in
            state.awaitCalls += 1
            return state.awaitBehavior
        }
        let response: [String]
        switch behavior {
        case .immediate(let immediate):
            response = immediate
        case .hang:
            response = await withCheckedContinuation { _ in }
        case .manual:
            response = await withCheckedContinuation { continuation in
                state.withLock { $0.pendingAwaits.append(PendingAwait(flow: flow, continuation: continuation)) }
            }
        }
        return try session(from: response)
    }

    fileprivate func cancel(flow: UUID) {
        let waiting = state.withLock { state -> [CheckedContinuation<[String], Never>] in
            state.cancelledFlows += 1
            guard !state.cancelIsLate else { return [] }
            let matching = state.pendingAwaits.filter { $0.flow == flow }
            state.pendingAwaits.removeAll { $0.flow == flow }
            return matching.map(\.continuation)
        }
        waiting.forEach { $0.resume(returning: SDKFixtures.errorResponse(SDKFixtures.cancelledMessage)) }
    }

    fileprivate func saveState(_ saved: String) throws -> String {
        if let failure = state.withLock({ $0.saveFailure }) { throw failure }
        return saved
    }

    fileprivate func recordSignOut(secret: String) throws {
        let response = state.withLock { state -> [String] in
            state.signOutCalls.append(secret)
            return state.signOutResponse
        }
        if response.first == "true" { throw Self.approvalError(response) }
    }

    fileprivate func recordExport() throws {
        let failure = state.withLock { state -> SessionCallError? in
            state.exportCalls += 1
            return state.exportFailure
        }
        if let failure { throw failure }
    }

    fileprivate func waitWhileExportHeld(secret: String) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let outcome = state.withLock { state -> (proceed: Bool, waiter: CheckedContinuation<Void, Never>?) in
                guard state.exportHoldSecret == secret else { return (true, nil) }
                state.heldExport = continuation
                defer { state.heldExportWaiter = nil }
                return (false, state.heldExportWaiter)
            }
            outcome.waiter?.resume()
            if outcome.proceed { continuation.resume() }
        }
    }

    private func throwScriptedFailure(for url: String) throws {
        if let error = state.withLock({ state -> SessionCallError? in state.callErrors.isEmpty ? nil : state.callErrors.removeFirst() }) { throw error }
        if let failure = writeFailure(for: url) { throw FakeSessionFailure(message: failure) }
    }

    fileprivate func put(url: String, content: String) async throws {
        state.withLock { $0.writeCalls.append(("PUT", url, content)) }
        await waitWhileWritesHeld()
        try throwScriptedFailure(for: url)
        state.withLock { state in
            guard state.storedWriteFragments.contains(where: { url.contains($0) }) else { return }
            state.publicFiles[url] = content
            let directory = Self.directory(of: url)
            var children = state.publicDirectories[directory] ?? []
            if !children.contains(url) {
                children.append(url)
                state.publicDirectories[directory] = children.sorted()
            }
        }
    }

    fileprivate func putFile(url: String, fileURL: URL) async throws {
        state.withLock { $0.filePutCalls.append((url, fileURL)) }
        await waitWhileWritesHeld()
        try throwScriptedFailure(for: url)
    }

    fileprivate func delete(url: String) async throws {
        state.withLock { $0.writeCalls.append(("DELETE", url, "")) }
        await waitWhileWritesHeld()
        try throwScriptedFailure(for: url)
        state.withLock { state in
            guard state.storedWriteFragments.contains(where: { url.contains($0) }) else { return }
            state.publicFiles[url] = nil
            let directory = Self.directory(of: url)
            state.publicDirectories[directory]?.removeAll { $0 == url }
        }
    }

    /// The directory a file URL lives in, with its trailing slash: the key `listPublic` looks up.
    private static func directory(of url: String) -> String {
        guard let slash = url.lastIndex(of: "/") else { return url + "/" }
        return String(url[...slash])
    }

    /// Makes every write fail with `message` (nil restores success). With `fragment`, only writes to URLs
    /// containing it fail (e.g. `/tags/` to fail tags but not the post).
    func setWriteFailure(_ message: String?, forURLsContaining fragment: String? = nil) {
        state.withLock {
            $0.writeFailure = message
            $0.writeFailureFragment = fragment
        }
    }

    /// Makes the next `count` writes to URLs containing `fragment` fail, then lets writes succeed: a
    /// homeserver that hiccups once, for retry journeys.
    func failNextWrites(_ count: Int, forURLsContaining fragment: String, message: String = "Request failed: 503") {
        state.withLock {
            $0.transientFailures = count
            $0.transientFailureFragment = fragment
            $0.transientFailureMessage = message
        }
    }

    /// Makes `getPublic` fail with `failure` (nil restores the files), only for URLs containing `fragment` when given.
    func setReadFailure(_ failure: PublicReadError?, forURLsContaining fragment: String? = nil) {
        state.withLock {
            $0.readFailure = failure
            $0.readFailureFragment = fragment
        }
    }

    /// From now on, successful PUTs to URLs containing `fragment` replace the public file at that URL and list it in its
    /// directory, and DELETEs of such URLs remove it. Adds to the fragments already stored.
    func storeWrites(toURLsContaining fragment: String) {
        state.withLock { state in
            if !state.storedWriteFragments.contains(fragment) { state.storedWriteFragments.append(fragment) }
        }
    }

    private func waitWhileWritesHeld() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let outcome = state.withLock { state -> (proceed: Bool, waiters: [CheckedContinuation<Void, Never>]) in
                guard state.holdWrites else { return (true, []) }
                state.heldWrites.append(continuation)
                let held = state.heldWrites.count
                let ready = state.heldWriteWaiters.filter { $0.count <= held }
                state.heldWriteWaiters.removeAll { $0.count <= held }
                return (false, ready.map(\.continuation))
            }
            outcome.waiters.forEach { $0.resume() }
            if outcome.proceed { continuation.resume() }
        }
    }

    private func writeFailure(for url: String) -> String? {
        state.withLock { state in
            if state.transientFailures > 0, let fragment = state.transientFailureFragment, url.contains(fragment) {
                state.transientFailures -= 1
                return state.transientFailureMessage
            }
            guard let failure = state.writeFailure else { return nil }
            if let fragment = state.writeFailureFragment, !url.contains(fragment) { return nil }
            return failure
        }
    }

    func listPublic(url: String) async throws(PublicReadError) -> [String] {
        state.withLock { $0.publicReadCalls.append(url) }
        await waitWhileReadsHeld()
        let key = url.hasSuffix("/") ? url : url + "/"
        guard let children = state.withLock({ $0.publicDirectories[key] }) else { throw .notFound }
        return children
    }

    func getPublic(url: String) async throws(PublicReadError) -> String {
        state.withLock { $0.publicReadCalls.append(url) }
        await waitWhileReadsHeld()
        let (content, failure) = state.withLock { state -> (String?, PublicReadError?) in
            let fails = state.readFailure != nil && (state.readFailureFragment.map { url.contains($0) } ?? true)
            return (state.publicFiles[url], fails ? state.readFailure : nil)
        }
        if let failure { throw failure }
        guard let content else { throw .notFound }
        return content
    }

    private func waitWhileReadsHeld() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let ready = state.withLock { state -> [CheckedContinuation<Void, Never>]? in
                guard let after = state.readHoldAfter, state.publicReadCalls.count > after else { return nil }
                state.heldReads.append(continuation)
                let held = state.heldReads.count
                let waiting = state.heldReadWaiters.filter { $0.count <= held }
                state.heldReadWaiters.removeAll { $0.count <= held }
                return waiting.map(\.continuation)
            }
            if let ready {
                ready.forEach { $0.resume() }
            } else {
                continuation.resume()
            }
        }
    }

    func getHomeserver(pubky: String) async throws(PublicReadError) -> String? {
        let response = state.withLock { state -> Result<String?, PublicReadError> in
            state.homeserverCalls.append(pubky)
            return state.homeserverResponses[pubky] ?? .success(nil)
        }
        switch response {
        case .success(let key): return key
        case .failure(let failure): throw failure
        }
    }

    func resolveHttps(publicKey: String) async throws(PublicReadError) -> [HTTPSRecord] {
        let response = state.withLock { state -> Result<[HTTPSRecord], PublicReadError> in
            state.httpsCalls.append(publicKey)
            return state.httpsResponses[publicKey] ?? .success([])
        }
        switch response {
        case .success(let records): return records
        case .failure(let failure): throw failure
        }
    }

    /// Scripts `getHomeserver(pubky:)` (e.g. `SDKFixtures.homeserverResponse()`).
    func setHomeserverResponse(_ response: Result<String?, PublicReadError>, for pubky: String) {
        state.withLock { $0.homeserverResponses[pubky] = response }
    }

    /// Scripts `resolveHttps(publicKey:)` (e.g. `SDKFixtures.httpsRecordsResponse()`).
    func setHTTPSResponse(_ response: Result<[HTTPSRecord], PublicReadError>, for publicKey: String) {
        state.withLock { $0.httpsResponses[publicKey] = response }
    }

    var homeserverCalls: [String] { state.withLock { $0.homeserverCalls } }
    var httpsCalls: [String] { state.withLock { $0.httpsCalls } }

    /// Sets (or with nil removes) one public file for `getPublic`, without a directory listing.
    func setPublicFile(_ content: String?, at url: String) {
        state.withLock { $0.publicFiles[url] = content }
    }

    /// Seeds a public directory and its files for `listPublic` / `getPublic`.
    func seedPublic(directory: String, files: [String: String]) {
        let dir = directory.hasSuffix("/") ? directory : directory + "/"
        state.withLock {
            $0.publicDirectories[dir] = files.keys.sorted()
            for (url, content) in files { $0.publicFiles[url] = content }
        }
    }

    // MARK: Test controls

    var startCalls: [String] { state.withLock { $0.startCalls } }
    var flowStarts: [FlowStart] { state.withLock { $0.flowStarts } }
    var awaitCalls: Int { state.withLock { $0.awaitCalls } }
    var cancelledFlows: Int { state.withLock { $0.cancelledFlows } }
    var restoredFlowStates: [String] { state.withLock { $0.restoredFlowStates } }
    var revokedCookies: [String] { state.withLock { $0.revokedCookies } }
    var exportCalls: Int { state.withLock { $0.exportCalls } }
    var filePutCalls: [(url: String, fileURL: URL)] { state.withLock { $0.filePutCalls } }
    var revalidateCalls: [String] { state.withLock { $0.revalidateCalls } }
    var signOutCalls: [String] { state.withLock { $0.signOutCalls } }
    var writeCalls: [(method: String, url: String, content: String)] { state.withLock { $0.writeCalls } }
    var publicReadCalls: [String] { state.withLock { $0.publicReadCalls } }
    var pendingAwaitCount: Int { state.withLock { $0.pendingAwaits.count } }

    func setStartResponse(_ response: [String]) { state.withLock { $0.startResponse = response } }
    func setAwaitBehavior(_ behavior: AwaitBehavior) { state.withLock { $0.awaitBehavior = behavior } }
    func setRevalidateBehavior(_ behavior: RevalidateBehavior) { state.withLock { $0.revalidateBehavior = behavior } }
    func setRestoreFlowFailure(_ failure: SessionCallError?) { state.withLock { $0.restoreFlowFailure = failure } }
    func setSaveFailure(_ failure: SessionCallError?) { state.withLock { $0.saveFailure = failure } }
    func setRevokeFailure(_ failure: SessionCallError?) { state.withLock { $0.revokeFailure = failure } }
    func setExportFailure(_ failure: SessionCallError?) { state.withLock { $0.exportFailure = failure } }
    /// From now on a flow's `cancel()` leaves its `approve` waiting, so a session can arrive for a cancelled attempt.
    func makeCancelLate() { state.withLock { $0.cancelIsLate = true } }
    /// The next owned calls (text PUT, file PUT, DELETE) throw these, in order.
    func scriptCallErrors(_ errors: [SessionCallError]) { state.withLock { $0.callErrors = errors } }

    /// Resolves the oldest waiting `approve`. Returns false when none is pending.
    @discardableResult
    func resolveNextAwait(with response: [String]) -> Bool {
        let pending = state.withLock { state -> PendingAwait? in
            state.pendingAwaits.isEmpty ? nil : state.pendingAwaits.removeFirst()
        }
        guard let pending else { return false }
        pending.continuation.resume(returning: response)
        return true
    }

    /// The export of the session with `secret` waits until `releaseExport()`.
    func holdExport(ofSecret secret: String) { state.withLock { $0.exportHoldSecret = secret } }

    /// Lets the held export through.
    func releaseExport() {
        let held = state.withLock { state -> CheckedContinuation<Void, Never>? in
            state.exportHoldSecret = nil
            defer { state.heldExport = nil }
            return state.heldExport
        }
        held?.resume()
    }

    /// Suspends until the export is held; no polling. A test that never gets there is stopped by its time limit.
    func waitUntilExportHeld() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = state.withLock { state -> Bool in
                if state.heldExport != nil { return true }
                state.heldExportWaiter = continuation
                return false
            }
            if reached { continuation.resume() }
        }
    }

    /// Writes from now on wait until `releaseWrites()`.
    func holdWrites() { state.withLock { $0.holdWrites = true } }

    /// Lets every held write (and later ones) through.
    func releaseWrites() {
        let held = state.withLock { state -> [CheckedContinuation<Void, Never>] in
            state.holdWrites = false
            defer { state.heldWrites = [] }
            return state.heldWrites
        }
        held.forEach { $0.resume() }
    }

    /// Lets the oldest held write through and keeps holding the others and the later ones: a test that needs two
    /// writes to finish in a given order.
    func releaseNextWrite() {
        let next = state.withLock { state -> CheckedContinuation<Void, Never>? in
            state.heldWrites.isEmpty ? nil : state.heldWrites.removeFirst()
        }
        next?.resume()
    }

    /// Public reads (`listPublic`, `getPublic`) after the first `afterCalls` wait until `releaseReads()`.
    func holdReads(afterCalls: Int = 0) { state.withLock { $0.readHoldAfter = afterCalls } }

    /// Lets every held read (and later ones) through.
    func releaseReads() {
        let held = state.withLock { state -> [CheckedContinuation<Void, Never>] in
            state.readHoldAfter = nil
            defer { state.heldReads = [] }
            return state.heldReads
        }
        held.forEach { $0.resume() }
    }

    /// Suspends until `count` reads are held; no polling. A test that never gets there is stopped by its time limit.
    func waitUntilReadsHeld(_ count: Int) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = state.withLock { state -> Bool in
                if state.heldReads.count >= count { return true }
                state.heldReadWaiters.append((count, continuation))
                return false
            }
            if reached { continuation.resume() }
        }
    }

    /// Suspends until `count` writes are held; no polling. A test that never gets there is stopped by its time limit.
    func waitUntilWritesHeld(_ count: Int) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = state.withLock { state -> Bool in
                if state.heldWrites.count >= count { return true }
                state.heldWriteWaiters.append((count, continuation))
                return false
            }
            if reached { continuation.resume() }
        }
    }

    /// Waits until `count` writes are held, or times out.
    func waitForHeldWrites(_ count: Int, timeout: Duration = .seconds(2)) async -> Bool {
        let deadline = ContinuousClock.now.advanced(by: timeout)
        while ContinuousClock.now < deadline {
            if state.withLock({ $0.heldWrites.count }) >= count { return true }
            try? await Task.sleep(for: .milliseconds(5))
        }
        return state.withLock { $0.heldWrites.count } >= count
    }

    var migrationRunCalls: Int { state.withLock { $0.migrationRunCalls } }
    var migrationFlagCalls: Int { state.withLock { $0.migrationFlagCalls } }
    var legacySocialDataCalls: Int { state.withLock { $0.legacySocialDataCalls } }

    func configureMigration(
        flag: Result<UInt32?, SessionCallError> = .success(nil),
        hasLegacyData: Result<Bool, SessionCallError> = .success(false),
        runs: [Result<SocialMigrationReport, SessionCallError>] = [.success(.done())],
        progressSteps: [SocialMigrationProgress] = [],
        stepDelay: Duration = .zero
    ) {
        state.withLock {
            $0.migrationFlagResult = flag
            $0.legacySocialDataResult = hasLegacyData
            $0.migrationRunQueue = runs
            $0.migrationProgressSteps = progressSteps
            $0.migrationStepDelay = stepDelay
        }
    }

    fileprivate func readMigrationFlag() throws -> UInt32? {
        let result = state.withLock { state -> Result<UInt32?, SessionCallError> in
            state.migrationFlagCalls += 1
            return state.migrationFlagResult
        }
        return try result.get()
    }

    fileprivate func hasLegacySocialData() throws -> Bool {
        try state.withLock { state -> Result<Bool, SessionCallError> in
            state.legacySocialDataCalls += 1
            return state.legacySocialDataResult
        }.get()
    }

    fileprivate func runSocialV1Migration(
        stopOnLegacyData _: Bool,
        onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void
    ) async throws -> SocialMigrationReport {
        let (steps, delay, next) = state.withLock { state -> ([SocialMigrationProgress], Duration, Result<SocialMigrationReport, SessionCallError>) in
            state.migrationRunCalls += 1
            let result: Result<SocialMigrationReport, SessionCallError>
            if state.migrationRunQueue.count > 1 {
                result = state.migrationRunQueue.removeFirst()
            } else if let only = state.migrationRunQueue.first {
                result = only
            } else {
                result = .success(.done())
            }
            return (state.migrationProgressSteps, state.migrationStepDelay, result)
        }
        for step in steps {
            try Task.checkCancellation()
            onProgress(step)
            if delay > .zero { try await Task.sleep(for: delay) }
        }
        return try next.get()
    }

    fileprivate func sessionGetText(url: String) async throws -> String? {
        state.withLock { $0.publicReadCalls.append(url) }
        await waitWhileReadsHeld()
        if let scripted = state.withLock({ $0.callErrors.isEmpty ? nil : $0.callErrors.removeFirst() }) {
            throw scripted
        }
        let (content, failure) = state.withLock { state -> (String?, PublicReadError?) in
            let fails = state.readFailure != nil && (state.readFailureFragment.map { url.contains($0) } ?? true)
            return (state.publicFiles[url], fails ? state.readFailure : nil)
        }
        if let failure {
            switch failure {
            case .notFound: return nil
            case .unreachable, .invalid: throw SessionCallError.network
            case .status(let code): throw SessionCallError.server(status: code)
            }
        }
        return content
    }

    fileprivate func sessionList(
        prefix: String,
        cursor: String?,
        limit: UInt16?,
        reverse: Bool,
        shallow: Bool
    ) async throws -> [String] {
        state.withLock { $0.publicReadCalls.append(prefix) }
        await waitWhileReadsHeld()
        if let scripted = state.withLock({ $0.callErrors.isEmpty ? nil : $0.callErrors.removeFirst() }) {
            throw scripted
        }
        let key = prefix.hasSuffix("/") ? prefix : prefix + "/"
        let (entries, failure) = state.withLock { state -> ([String], PublicReadError?) in
            let fails = state.readFailure != nil && (state.readFailureFragment.map { key.contains($0) } ?? true)
            var found: Set<String> = []
            for (dir, children) in state.publicDirectories where dir.hasPrefix(key) {
                for child in children where child.hasPrefix(key) {
                    found.insert(child)
                }
            }
            for file in state.publicFiles.keys where file.hasPrefix(key) {
                found.insert(file)
            }
            return (Array(found), fails ? state.readFailure : nil)
        }
        if let failure {
            switch failure {
            case .notFound: return []
            case .unreachable, .invalid: throw SessionCallError.network
            case .status(let code): throw SessionCallError.server(status: code)
            }
        }
        var items: [String]
        if shallow {
            var shallowSet: Set<String> = []
            for entry in entries {
                let tail = String(entry.dropFirst(key.count))
                if let slash = tail.firstIndex(of: "/") {
                    shallowSet.insert(key + String(tail[...slash]))
                } else if !tail.isEmpty {
                    shallowSet.insert(entry)
                }
            }
            items = Array(shallowSet)
        } else {
            items = entries
        }
        items.sort()
        if reverse { items.reverse() }
        if let cursor {
            if reverse {
                items = items.filter { $0 < cursor }
            } else {
                items = items.filter { $0 > cursor }
            }
        }
        if let limit {
            items = Array(items.prefix(Int(limit)))
        }
        return items
    }

    fileprivate func sessionExists(url: String) async throws -> Bool {
        try await sessionGetText(url: url) != nil
    }

    /// Waits until `count` awaits are blocked, or times out.
    func waitForPendingAwaits(_ count: Int, timeout: Duration = .seconds(2)) async -> Bool {
        let deadline = ContinuousClock.now.advanced(by: timeout)
        while ContinuousClock.now < deadline {
            if pendingAwaitCount >= count { return true }
            try? await Task.sleep(for: .milliseconds(5))
        }
        return pendingAwaitCount >= count
    }
}

/// `FakePubkySDKClient`'s side of a held session: the owned calls, recorded and scripted there.
final class FakeAppSession: AuthenticatedSession {
    let pubky: String
    let secret: String
    let capabilities: [String]
    private let sdk: FakePubkySDKClient

    init(pubky: String, secret: String, capabilities: [String] = SDKFixtures.defaultCapabilities, sdk: FakePubkySDKClient) {
        self.pubky = pubky
        self.secret = secret
        self.capabilities = capabilities
        self.sdk = sdk
    }

    func exportSecret() async throws -> String {
        await sdk.waitWhileExportHeld(secret: secret)
        try sdk.recordExport()
        return secret
    }

    private func fullURL(_ path: String) -> String {
        path.hasPrefix("pubky://") ? path : "pubky://\(pubky)\(path.hasPrefix("/") ? path : "/\(path)")"
    }

    func putText(path: String, text: String) async throws { try await sdk.put(url: fullURL(path), content: text) }
    func getText(path: String) async throws -> String? { try await sdk.sessionGetText(url: fullURL(path)) }
    func list(path: String, cursor: String?, limit: UInt16?, reverse: Bool, shallow: Bool) async throws -> [String] {
        try await sdk.sessionList(prefix: fullURL(path), cursor: cursor, limit: limit, reverse: reverse, shallow: shallow)
    }

    func exists(path: String) async throws -> Bool { try await sdk.sessionExists(url: fullURL(path)) }
    func putFile(path: String, fileURL: URL) async throws { try await sdk.putFile(url: fullURL(path), fileURL: fileURL) }
    func delete(path: String) async throws { try await sdk.delete(url: fullURL(path)) }
    func signOut() async throws { try sdk.recordSignOut(secret: secret) }
    func readMigrationFlag() async throws -> UInt32? { try sdk.readMigrationFlag() }
    func hasLegacySocialData() async throws -> Bool { try sdk.hasLegacySocialData() }
    func runSocialV1Migration(
        stopOnLegacyData: Bool,
        onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void
    ) async throws -> SocialMigrationReport {
        try await sdk.runSocialV1Migration(stopOnLegacyData: stopOnLegacyData, onProgress: onProgress)
    }
}

private final class FakeGrantFlow: GrantFlowHandle {
    private let id = UUID()
    private let sdk: FakePubkySDKClient
    private let url: URL
    private let savedState: String

    init(sdk: FakePubkySDKClient, url: URL, savedState: String) {
        self.sdk = sdk
        self.url = url
        self.savedState = savedState
    }

    func authorizationURL() async throws -> URL { url }
    func save() async throws -> String { try sdk.saveState(savedState) }
    func approve() async throws -> any AuthenticatedSession { try await sdk.approve(flow: id) }
    func cancel() async { sdk.cancel(flow: id) }
}

extension FakePubkySDKClient {
    /// A holder for `pubky`, signed in with a session answering through this fake when `store` has that user's record. A
    /// store without one is signed out.
    func holder(store: any SessionStore, pubky: String) -> SessionHolder {
        guard case .supported(let stored)? = try? store.read(), stored.pubky == pubky else { return SessionHolder() }
        return SessionHolder(installed: FakeAppSession(pubky: pubky, secret: stored.sessionSecret, sdk: self))
    }
}

extension SocialWriteService {
    /// Tests' and fixtures' wiring: signed in when `store` has `pubky`'s record.
    init(sdk: FakePubkySDKClient, store: any SessionStore, pubky: String) {
        self.init(sdk: sdk, holder: sdk.holder(store: store, pubky: pubky), pubky: pubky)
    }
}

extension PreferencesSyncService {
    /// Tests' and fixtures' wiring: signed in when `store` has `pubky`'s record.
    init(sdk: FakePubkySDKClient, store: any SessionStore, pubky: String) {
        self.init(sdk: sdk, holder: sdk.holder(store: store, pubky: pubky), pubky: pubky)
    }
}

extension XCallbackURLBuilder {
    /// Characters left unencoded by JavaScript's `encodeURIComponent` (ASCII only).
    static let unreserved: CharacterSet = {
        var set = CharacterSet()
        set.insert(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789")
        set.insert(charactersIn: "-_.!~*'()")
        return set
    }()

    static func encode(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: unreserved) ?? value
    }

    /// The link a fake flow hands out, built as the SDK's `XCallbackParams::append_to_url` does: unreserved characters plus
    /// `-_.!~*'()` pass through, everything else is percent-encoded and a space is `%20`, never `+`; keys in the SDK's order.
    static func appendingCallbacks(_ callbacks: Callbacks, to authorizationURL: URL) -> URL {
        let pairs: [(String, String)] = [
            ("x-source", callbacks.source),
            ("x-success", callbacks.success.absoluteString),
            ("x-error", callbacks.error.absoluteString),
            ("x-cancel", callbacks.cancel.absoluteString),
        ]
        let encoded = pairs.map { "\($0)=\(encode($1))" }.joined(separator: "&")

        var absolute = authorizationURL.absoluteString
        let fragment: String?
        if let hashIndex = absolute.firstIndex(of: "#") {
            fragment = String(absolute[absolute.index(after: hashIndex)...])
            absolute = String(absolute[..<hashIndex])
        } else {
            fragment = nil
        }

        let hasQuery = authorizationURL.query != nil
        var result = absolute + (hasQuery ? "&" : "?") + encoded
        if let fragment { result += "#" + fragment }
        return URL(string: result) ?? authorizationURL
    }
}

/// Canned responses for the fakes' scripts, and fixed session material.
enum SDKFixtures {
    static let pubky = "8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo"
    static let sessionSecret = "fixture-session-secret"
    static let wellFormedSessionSecret = wellFormedSecret(for: pubky)

    static func wellFormedSecret(for pubky: String) -> String {
        "pubky-grant-credential-v1:\(pubky):fixture"
    }

    static let defaultCapabilities = [AuthPolicy.appCapabilities] + AuthPolicy.socialV1Capabilities

    static let authorizationURL =
        "pubkyauth://signin_grant?caps=\(AuthPolicy.defaultCapabilities)&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox&cid=pubky.app&cpk=fixture"
    /// What a fake flow saves.
    static let flowState = "fixture-flow-state"
    /// A response that means the grant was refused (`SessionCallError.authRejected`).
    static let invalidatedMessage = "The grant was refused"
    /// A response that means the call was cancelled (`SessionCallError.cancelled`).
    static let cancelledMessage = "Cancelled"

    static func authorizationURLResponse(_ url: String = authorizationURL) -> [String] {
        ["false", url]
    }

    static func sessionResponse(
        pubky: String = pubky,
        sessionSecret: String = sessionSecret,
        capabilities: [String] = defaultCapabilities
    ) -> [String] {
        let encodedCaps = capabilities.map { "\"\($0)\"" }.joined(separator: ",")
        return ["false", "{\"pubky\":\"\(pubky)\",\"capabilities\":[\(encodedCaps)],\"session_secret\":\"\(sessionSecret)\"}"]
    }

    static func errorResponse(_ message: String) -> [String] {
        ["true", message]
    }

    /// homeserver.pubky.app's key.
    static let productionHomeserver = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"

    static func homeserverResponse(_ key: String = productionHomeserver) -> Result<String?, PublicReadError> {
        .success(key)
    }

    /// `resolveHttps` for homeserver.pubky.app. The records are those of its signed packet read from the
    /// pkarr.pubky.app relay on 2026-09-30: a direct PubkyTLS endpoint (priority 1, port 6287, empty target) and the
    /// ICANN one (priority 10, `homeserver.pubky.app`, no port), TTL 3600.
    static let productionHTTPSRecords = [
        HTTPSRecord(name: productionHomeserver, priority: 1, target: "", port: 6287),
        HTTPSRecord(name: productionHomeserver, priority: 10, target: "homeserver.pubky.app"),
    ]

    static func httpsRecordsResponse(_ records: [HTTPSRecord] = productionHTTPSRecords) -> Result<[HTTPSRecord], PublicReadError> {
        .success(records)
    }

    /// The fixture viewer's `profile.json` on the fake homeserver, as Nexus has them (`NexusFixtures.userJSON`): one
    /// `bitcoin.org` link, no avatar, status "🌴 Vacationing".
    static let profileJSON = #"{"name":"Satoshi","bio":"","links":[{"title":"bitcoin.org","url":"https://bitcoin.org"}],"status":"🌴 Vacationing"}"#

    /// What `pubky`'s app directory holds on the fake homeserver, for the fake blob transport's listing (an account
    /// deletion lists it): one file of each kind a journey might write, as `pubky://` URLs.
    static func accountListing(for pubky: String = pubky) -> [String] {
        [
            "blobs/F9YN1FRPBR0WHXM88VKZAQ49ER",
            "files/0035Q4D3H1SF0",
            "follows/\(NexusFixtures.author)",
            "posts/0034A0X7NJ52G",
            "posts/0034A0X7NJ52H",
            "profile.json",
            "settings.json",
            "tags/3DQ0VGE9B2SY8KJ4N7PXM5HT6W",
        ].map { "pubky://\(pubky)/pub/pubky.app/\($0)" }
    }
}

/// Scriptable `HTTPClient`.
final class FakeHTTPClient: HTTPClient {
    enum Response: Sendable {
        case http(status: Int, body: Data)
        case failure
    }

    private struct Held {
        let id: UUID
        let continuation: CheckedContinuation<Bool, Never>
    }

    private struct State {
        var responder: @Sendable (URLRequest) -> Response
        var requests: [URLRequest] = []
        /// While set, matching requests wait in `held` until `releaseHeld()`: lets a test decide exactly when
        /// a response lands relative to other events, without sleeping.
        var holdPredicate: (@Sendable (URLRequest) -> Bool)?
        var held: [Held] = []
        var heldWaiters: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
    }

    private let state: OSAllocatedUnfairLock<State>

    init(_ responder: @escaping @Sendable (URLRequest) -> Response) {
        state = OSAllocatedUnfairLock(initialState: State(responder: responder))
    }

    convenience init(status: Int, body: Data) {
        self.init { _ in .http(status: status, body: body) }
    }

    func data(for request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        state.withLock { $0.requests.append(request) }
        // A held request behaves like `URLSession`'s: cancelling the task that awaits it ends it with
        // `URLError.cancelled`.
        guard await waitWhileHeld(request) else { throw URLError(.cancelled) }
        let response = state.withLock { $0.responder(request) }
        switch response {
        case .failure:
            throw URLError(.notConnectedToInternet)
        case .http(let status, let body):
            let http = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!
            return (body, http)
        }
    }

    var requests: [URLRequest] { state.withLock { $0.requests } }

    /// Requests that `predicate` matches, from now on, wait until `releaseHeld()`.
    func hold(matching predicate: @escaping @Sendable (URLRequest) -> Bool) {
        state.withLock { $0.holdPredicate = predicate }
    }

    /// Answers every held request (and any later one) as usual.
    func releaseHeld() {
        let held = state.withLock { state -> [Held] in
            state.holdPredicate = nil
            defer { state.held = [] }
            return state.held
        }
        held.forEach { $0.continuation.resume(returning: true) }
    }

    /// Suspends until `count` requests are held; no polling. A test that never gets there is stopped by its
    /// time limit.
    func waitUntilHeld(_ count: Int) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = state.withLock { state -> Bool in
                if state.held.count >= count { return true }
                state.heldWaiters.append((count, continuation))
                return false
            }
            if reached { continuation.resume() }
        }
    }

    /// `true` to go on and answer, `false` when the awaiting task was cancelled while the request was held.
    private func waitWhileHeld(_ request: URLRequest) async -> Bool {
        let id = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
                let outcome = state.withLock { state -> (proceed: Bool?, waiters: [CheckedContinuation<Void, Never>]) in
                    guard let predicate = state.holdPredicate, predicate(request) else { return (true, []) }
                    if Task.isCancelled { return (false, []) }
                    state.held.append(Held(id: id, continuation: continuation))
                    let held = state.held.count
                    let ready = state.heldWaiters.filter { $0.count <= held }
                    state.heldWaiters.removeAll { $0.count <= held }
                    return (nil, ready.map(\.continuation))
                }
                outcome.waiters.forEach { $0.resume() }
                if let proceed = outcome.proceed { continuation.resume(returning: proceed) }
            }
        } onCancel: {
            let cancelled = state.withLock { state -> Held? in
                guard let index = state.held.firstIndex(where: { $0.id == id }) else { return nil }
                return state.held.remove(at: index)
            }
            cancelled?.continuation.resume(returning: false)
        }
    }

    static func userDetailsJSON(
        id: String = SDKFixtures.pubky,
        name: String = "Satoshi",
        image: String? = "pubky://\(SDKFixtures.pubky)/pub/pubky.app/files/avatar",
        indexedAt: Int64 = 1_757_000_000_000
    ) -> Data {
        var object: [String: Any] = [
            "id": id,
            "name": name,
            "bio": "Building things.",
            "links": [["title": "Site", "url": "https://pubky.app"]],
            "status": NSNull(),
            "indexed_at": indexedAt,
        ]
        object["image"] = image ?? NSNull()
        return try! JSONSerialization.data(withJSONObject: object)
    }
}

/// Canned Nexus payloads and a path-based responder for fixtures and tests.
enum NexusFixtures {
    static let author = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy"
    static let fileURI = "pubky://\(author)/pub/pubky.app/files/0035Q2WK2N3QG"

    static func postJSON(
        id: String,
        author: String = author,
        content: String,
        indexedAt: Int64,
        kind: String = "note",
        attachments: [String] = [],
        replies: Int = 0,
        tags: [(String, Int)] = [],
        replied: String? = nil,
        reposted: String? = nil,
        bookmarked: Bool = false,
        deleted: Bool = false,
        uri: String? = nil
    ) -> [String: Any] {
        var details: [String: Any] = [
            "id": id, "content": content, "indexed_at": indexedAt, "author": author, "kind": kind,
            "uri": uri ?? "pubky://\(author)/pub/social/v1/posts/\(id)", "attachments": attachments,
        ]
        // Nexus's tombstone flag, sent only on a deleted post, as Nexus does.
        if deleted { details["deleted"] = true }
        return [
            "details": details,
            "counts": ["tags": tags.reduce(0) { $0 + $1.1 }, "unique_tags": tags.count, "replies": replies, "reposts": 0],
            "tags": tags.map { ["label": $0.0, "taggers": [author], "taggers_count": $0.1, "relationship": false] },
            "relationships": ["replied": (replied as Any?) ?? NSNull(), "reposted": (reposted as Any?) ?? NSNull(), "mentioned": []],
            "bookmark": bookmarked ? ["id": "2GN0JCHX9NYXPECQDS8KSMSE7M", "indexed_at": indexedAt] as [String: Any] : NSNull(),
        ]
    }

    static func userJSON(id: String, name: String, image: String? = nil, following: Bool = true) -> [String: Any] {
        [
            "details": ["name": name, "bio": "", "id": id, "links": [["title": "bitcoin.org", "url": "https://bitcoin.org"]], "status": "🌴 Vacationing", "image": (image as Any?) ?? NSNull(), "indexed_at": 1_757_000_000_000],
            "counts": ["tagged": 1, "tags": 0, "unique_tags": 1, "posts": 1, "replies": 0, "collections": 0, "following": 1, "followers": 1, "friends": 1, "bookmarks": 0],
            "tags": [["label": "seems-human", "taggers": [author], "taggers_count": 1, "relationship": false]],
            "relationship": ["following": following, "followed_by": false],
        ]
    }

    static func fileJSON(uri: String = fileURI, owner: String = author, id: String = "0035Q2WK2N3QG", urlsAsString: Bool = true) -> [String: Any] {
        let urls: [String: String] = ["main": "\(owner)/\(id)/main", "feed": "\(owner)/\(id)/feed", "small": "\(owner)/\(id)/small"]
        let urlsValue: Any
        if urlsAsString {
            urlsValue = String(decoding: try! JSONSerialization.data(withJSONObject: urls), as: UTF8.self)
        } else {
            urlsValue = urls
        }
        return [
            "id": id, "uri": uri, "owner_id": owner, "indexed_at": 1_789_504_888_072, "created_at": 1_789_504_886_490_000,
            "src": "pubky://\(owner)/pub/pubky.app/blobs/8DRN1DN5GFVPVKDPFR2GA0744R", "name": "photo.png",
            "size": 563_263, "content_type": "image/png", "urls": urlsValue, "metadata": NSNull(),
        ]
    }

    /// What `/api/og-metadata` answers for a link: the fixture feed's `pubky.app/about` link has a page
    /// title and social image (with an entity, as the real proxy leaves them), any other page nothing.
    static func ogMetadata(for url: String) -> [String: Any] {
        if url.contains("youtube.com") {
            return ["url": url, "title": "Big Buck Bunny", "image": "https://pubky.app/preview.webp", "type": "website"]
        }
        guard url == "https://pubky.app/about" else { return ["url": url, "title": NSNull(), "image": NSNull(), "type": "website"] }
        return ["url": url, "title": "Unlock the web &amp; own your data", "image": "https://pubky.app/preview.webp", "type": "website"]
    }

    static func data(_ object: Any) -> Data {
        try! JSONSerialization.data(withJSONObject: object)
    }

    /// Timeline of three posts (one with an image, one reply-tagged) by two authors. The image post and the collection
    /// are the viewer's bookmarks, the two the fake bookmarks stream returns (`responder`).
    static var timelinePosts: [[String: Any]] {
        [
            postJSON(id: "0035Q4D3H1SF0", content: "Hello from the fixture feed. Read https://pubky.app/about and follow #pubky and pk:\(SDKFixtures.pubky)", indexedAt: 1_789_530_927_344, replies: 2, tags: [("pubky", 3), ("bitcoin", 21)]),
            postJSON(id: "0035Q2WK2N3QG", content: "A picture is worth a thousand words.", indexedAt: 1_789_504_888_072, kind: "image", attachments: [fileURI], bookmarked: true),
            postJSON(id: "0035Q1AAAAAAA", author: SDKFixtures.pubky, content: "Second author checking in.", indexedAt: 1_789_400_000_000),
            postJSON(id: "0035Q0ART1CLE", content: articleContent, indexedAt: 1_789_300_000_000, kind: "article", attachments: [fileURI], tags: [("pubky-weekly", 1)]),
            postJSON(id: "0035Q0C0LLECT", content: collectionContent, indexedAt: 1_789_200_000_000, kind: "collection", tags: [("bitcoin", 4)], bookmarked: true),
            postJSON(id: "0035Q0REP0ST0", author: SDKFixtures.pubky, content: "", indexedAt: 1_789_100_000_000, reposted: "pubky://\(author)/pub/social/v1/posts/0035Q2WK2N3QG"),
        ]
    }

    /// A post to reply to for the composer's parent preview, put first in the feed (`-uiReplyParent <name>`):
    /// `image` has no text and one picture, `link` is only a link to a page with a title.
    static func replyParent(named name: String) -> [String: Any]? {
        switch name {
        case "image":
            return postJSON(id: "0035Q5IMAGE00", content: "", indexedAt: 1_789_540_000_000, kind: "image", attachments: [fileURI])
        case "link":
            return postJSON(id: "0035Q5L1NK000", content: "youtube.com", indexedAt: 1_789_540_000_000, kind: "link")
        default:
            return nil
        }
    }

    /// `kind: long` envelope with a heading, list, link and an inline image in slot 1 (slot 0 is the cover).
    static let articleContent: String = {
        let body = "Public posts from the last seven days across tracked Pubky-ecosystem projects.\n\n## Loopky\n\n- Loopky is used as a flashcard app on Pubky, see [the post](https://pubky.app/post/\(author)/0035Q4D3H1SF0).\n- Another **bold** item.\n\n> Claimant posts, not a changelog.\n\nRead more at https://pubky.app/about."
        return String(decoding: try! JSONSerialization.data(withJSONObject: ["title": "Pubky weekly, 7 Sep 2026", "body": body]), as: UTF8.self)
    }()

    /// `kind: collection` envelope with two items and no cover.
    static let collectionContent: String = String(decoding: try! JSONSerialization.data(withJSONObject: [
        "name": "Lightning Leaders",
        "description": "Recent developments from Lightning Network pioneers.",
        "items": ["pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0", "pubky://\(author)/pub/pubky.app/posts/0035Q2WK2N3QG"],
        "layout": "list",
    ]), as: UTF8.self)

    static var replyPosts: [[String: Any]] {
        [
            postJSON(id: "0035Q4E00R3P0", author: SDKFixtures.pubky, content: "First reply.", indexedAt: 1_789_531_000_000, replied: "pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0"),
            postJSON(id: "0035Q4E00R3P2", author: SDKFixtures.pubky, content: "Second reply.", indexedAt: 1_789_531_100_000, replied: "pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0"),
        ]
    }

    /// The viewer's own collection for the collection journeys (`-uiCollectionFixtures`): "Reading list", holding the
    /// feed's first post (valid 13-char Crockford timestamp id for v1 edits).
    static let readingListID = "0035QC0000000"
    static let readingListContent: String = String(decoding: try! JSONSerialization.data(withJSONObject: [
        "name": "Reading list",
        "items": [["uri": "pubky://\(author)/pub/social/v1/posts/0035Q4D3H1SF0"]],
        "layout": "grid",
    ] as [String: Any]), as: UTF8.self)

    /// The collection as Nexus lists it, after the regular feed.
    static var collectionPosts: [[String: Any]] {
        [postJSON(id: readingListID, author: SDKFixtures.pubky, content: readingListContent, indexedAt: 1_789_700_000_000, kind: "collection")]
    }

    /// The same post as the viewer's homeserver stores it in social v1, which a membership write reads back.
    static var readingListStoredJSON: String {
        String(decoding: try! JSONSerialization.data(withJSONObject: [
            "content": readingListContent, "kind": "collection",
        ] as [String: Any]), as: UTF8.self)
    }

    /// Private v1 bookmark files matching the two bookmarked fixture items (`0035Q2WK2N3QG` and `0035Q0C0LLECT`).
    static func bookmarkFiles(for owner: String) -> [String: String] {
        var files: [String: String] = [:]
        for target in [v1PostURI("0035Q2WK2N3QG"), v1PostURI("0035Q0C0LLECT")] {
            if let obj = try? v1CreateBookmark(author: owner, target: target) {
                files[obj.url] = obj.json
            }
        }
        return files
    }

    /// Stored v1 post versions for `-uiEditFixtures` so `publishedPostVersion` finds the head version.
    static func editStoredFiles(for owner: String) -> [String: String] {
        let article = String(decoding: try! JSONSerialization.data(withJSONObject: ["title": "An article I will edit", "body": "The first paragraph."]), as: UTF8.self)
        let noteJSON = String(decoding: try! JSONSerialization.data(withJSONObject: ["content": "A post I will edit", "kind": "note"]), as: UTF8.self)
        let articleJSON = String(decoding: try! JSONSerialization.data(withJSONObject: ["content": article, "kind": "article"]), as: UTF8.self)
        return [
            "pubky://\(owner)/pub/social/v1/posts/\(editablePostID)/\(editablePostID).json": noteJSON,
            "pubky://\(owner)/pub/social/v1/posts/\(editableArticleID)/\(editableArticleID).json": articleJSON,
        ]
    }

    /// Posts for the deleting and tombstone journeys (`-uiDeletionFixtures`), listed before the regular feed: one of
    /// the viewer's own that nothing points at (deleted for good), one of the viewer's own with a tag (Nexus keeps it
    /// as a tombstone), somebody else's tombstone with a reply under it, and a repost of that tombstone.
    static let deletablePostID = "0035QDE000002"
    static let taggedOwnPostID = "0035QDE000004"
    static let tombstonePostID = "0035QDE000006"
    static let repostOfTombstoneID = "0035QDE000008"

    static var deletionPosts: [[String: Any]] {
        [
            postJSON(id: deletablePostID, author: SDKFixtures.pubky, content: "A post I will delete", indexedAt: 1_789_600_000_000),
            postJSON(id: taggedOwnPostID, author: SDKFixtures.pubky, content: "A tagged post of mine", indexedAt: 1_789_599_000_000, tags: [("keeper", 1)]),
            // How Nexus sends a tombstone since 2026-12: the flag and empty content (`[DELETED]` is the older form).
            postJSON(id: tombstonePostID, content: "", indexedAt: 1_789_598_000_000, replies: 1, deleted: true),
            postJSON(id: repostOfTombstoneID, content: "", indexedAt: 1_789_597_000_000, reposted: "pubky://\(author)/pub/social/v1/posts/\(tombstonePostID)"),
        ]
    }

    static var deletionReplies: [[String: Any]] {
        [postJSON(id: "0035QDE00000A", content: "A reply under the deleted post", indexedAt: 1_789_598_500_000, replied: "pubky://\(author)/pub/social/v1/posts/\(tombstonePostID)")]
    }

    // MARK: Social v1 (`-uiV1Fixtures`)

    /// The picture and the video of the v1 posts: `files/{hash}.{ext}` under the author's v1 tree, which Nexus serves with
    /// no metadata (the app synthesises the rows) from its v1 static route.
    static let v1ImageFilename = "AKSZ57W2RFKHV1EHK007FQQ8TW.png"
    static let v1VideoFilename = "7BKXG1FPF2D680NCPW5D82BAGM.mp4"
    static var v1ImageURI: String { "pubky://\(author)/pub/social/v1/files/\(v1ImageFilename)" }
    static var v1VideoURI: String { "pubky://\(author)/pub/social/v1/files/\(v1VideoFilename)" }
    static let v1ImagePostID = "0035QV1A00001"
    static let v1VideoPostID = "0035QV1A00002"
    static let v1RepostID = "0035QV1A00003"
    static let v1ReplyID = "0035QV1A00004"
    static let v1CollectionID = "0035QV1A00005"
    static let v1DeletedPostID = "0035QV1A00006"

    /// `pubky://{author}/pub/social/v1/posts/{id}`, how Nexus spells a migrated user's post.
    static func v1PostURI(_ id: String, author: String = author) -> String { "pubky://\(author)/pub/social/v1/posts/\(id)" }

    /// A migrated user's posts as Nexus serves them since 2026-12-01, on top of the feed: a picture, a video, a repost of
    /// the picture post, a reply to it (by a v1 version URI), a collection with a v1 envelope (`{uri, note}` items and a v1
    /// cover) and a deleted post (`deleted: true`, empty content). Every reference uses the v1 spelling.
    static var v1Posts: [[String: Any]] {
        let collection = String(decoding: try! JSONSerialization.data(withJSONObject: [
            "name": "Migrated picks",
            "description": "A collection written on pubky.app 1.15",
            "items": [["uri": v1PostURI(v1ImagePostID), "note": "the picture"], ["uri": v1PostURI(v1VideoPostID), "note": ""]],
            "cover_image": v1ImageURI,
            "layout": "grid",
        ] as [String: Any], options: [.sortedKeys]), as: UTF8.self)
        return [
            postJSON(id: v1ImagePostID, content: "A picture from the v1 tree", indexedAt: 1_789_700_006_000, kind: "image", attachments: [v1ImageURI], uri: v1PostURI(v1ImagePostID)),
            postJSON(id: v1VideoPostID, content: "A video from the v1 tree", indexedAt: 1_789_700_005_000, kind: "video", attachments: [v1VideoURI], uri: v1PostURI(v1VideoPostID)),
            postJSON(id: v1RepostID, author: "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy", content: "", indexedAt: 1_789_700_004_000, reposted: v1PostURI(v1ImagePostID), uri: v1PostURI(v1RepostID, author: "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy")),
            postJSON(id: v1ReplyID, content: "A reply to the v1 picture", indexedAt: 1_789_700_003_000, replied: "\(v1PostURI(v1ImagePostID))/0035QV1A00009.json", uri: v1PostURI(v1ReplyID)),
            postJSON(id: v1CollectionID, content: collection, indexedAt: 1_789_700_002_000, kind: "collection", uri: v1PostURI(v1CollectionID)),
            postJSON(id: v1DeletedPostID, content: "", indexedAt: 1_789_700_001_000, replies: 1, deleted: true, uri: v1PostURI(v1DeletedPostID)),
        ]
    }

    /// Posts for the editing journeys (`-uiEditFixtures`), the viewer's own and newest in the feed: a short post and an
    /// article. The ids are valid timestamps (2026-09-18), as `pubky-app-specs` checks the id of an edit; the deletion ids
    /// above contain an `L`, which Crockford base32 has no digit for.
    static let editablePostID = "0035QEDT00002"
    static let editableArticleID = "0035QEDT00004"

    static var editPosts: [[String: Any]] {
        let article = String(decoding: try! JSONSerialization.data(withJSONObject: ["title": "An article I will edit", "body": "The first paragraph."]), as: UTF8.self)
        return [
            postJSON(id: editablePostID, author: SDKFixtures.pubky, content: "A post I will edit", indexedAt: 1_789_700_000_000),
            postJSON(id: editableArticleID, author: SDKFixtures.pubky, content: article, indexedAt: 1_789_699_000_000, kind: "article"),
        ]
    }

    /// Two saved feeds on the fixture user's homeserver (`/priv/social/v1/feeds/*.json`).
    static var customFeedFiles: [String: String] {
        let dir = CustomFeedsRepository.directory(for: SDKFixtures.pubky)
        func file(_ id: String, _ object: [String: Any]) -> (String, String) {
            (dir + id + ".json", String(decoding: try! JSONSerialization.data(withJSONObject: object), as: UTF8.self))
        }
        return Dictionary(uniqueKeysWithValues: [
            file("FEED0000000000000000000004", ["name": "Mining", "icon": "pickaxe", "created_at": 1_789_000_000_000, "feed": ["tags": ["mining"], "reach": "all", "sort": "recent", "layout": "columns", "content": NSNull()]]),
            file("FEED0000000000000000000008", ["name": "Bitcoin", "icon": "bitcoin", "created_at": 1_789_100_000_000, "feed": ["tags": ["bitcoin"], "reach": "following", "sort": "popularity", "layout": "columns", "content": "image"]]),
        ])
    }

    static var notificationsJSON: [[String: Any]] {
        [
            ["timestamp": 1_789_600_000_000, "body": ["type": "follow", "followed_by": author]],
            ["timestamp": 1_789_590_000_000, "body": ["type": "mention", "mentioned_by": author, "post_uri": "pubky://\(author)/pub/social/v1/posts/0035Q4D3H1SF0", "post_kind": "note"]],
            ["timestamp": 1_789_580_000_000, "body": ["type": "tag_profile", "tagged_by": author, "tag_label": "seems-human"]],
        ]
    }

    /// Responds to the Nexus routes the read side uses; anything else is a 404.
    /// `replyParent` (see `replyParent(named:)`) adds a post at the top of the feed; `deletionFixtures` adds the
    /// deleting journeys' posts (`deletionPosts`, `deletionReplies`); `editFixtures` the editing journeys' (`editPosts`);
    /// `collectionFixtures` adds the viewer's own collection at the end of it (`collectionPosts`). `newAccount` is a
    /// viewer Nexus does not know yet (`-uiNewAccount`): no profile details and no user view for them, nobody followed,
    /// and the two people the onboarding suggests, each with a `bitcoin` tag. `v1Fixtures` puts a migrated user's posts
    /// on top of the feed (`v1Posts`, `-uiV1Fixtures`).
    static func responder(profileDetails: Data = FakeHTTPClient.userDetailsJSON(), replyParent: String? = nil, deletionFixtures: Bool = false, editFixtures: Bool = false, collectionFixtures: Bool = false, newAccount: Bool = false, v1Fixtures: Bool = false) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
        { request in
            guard let url = request.url else { return .http(status: 404, body: Data()) }
            // Nexus users as the viewer sees them: a new account follows nobody.
            func userJSON(id: String, name: String) -> [String: Any] {
                Self.userJSON(id: id, name: name, following: !newAccount)
            }
            // The people the onboarding suggests (the starter pack and the most active users).
            func suggestedUsers() -> [[String: Any]] {
                [(author, "Fixture Author"), ("zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy", "Metamick")].map { id, name in
                    var object = userJSON(id: id, name: name)
                    object["tags"] = [["label": "bitcoin", "taggers": [author], "taggers_count": 1, "relationship": false] as [String: Any]]
                    return object
                }
            }
            let parent: [[String: Any]] = replyParent.flatMap { Self.replyParent(named: $0) }.map { [$0] } ?? []
            let edits: [[String: Any]] = editFixtures ? editPosts : []
            let feed: [[String: Any]] = deletionFixtures ? deletionPosts + Self.timelinePosts : Self.timelinePosts
            let collections: [[String: Any]] = collectionFixtures ? collectionPosts : []
            let v1: [[String: Any]] = v1Fixtures ? v1Posts : []
            let timelinePosts = v1 + parent + edits + feed + collections
            let replyPosts = deletionFixtures ? Self.replyPosts + deletionReplies : Self.replyPosts
            let path = url.path
            let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            func param(_ name: String) -> String? { query.first { $0.name == name }?.value }

            // The web app's link preview proxy: the device never fetches the linked page itself.
            if path == "/api/og-metadata" {
                return .http(status: 200, body: data(ogMetadata(for: param("url") ?? "")))
            }
            // Asking Nexus to index a pubky it does not know; answered, with nothing to read.
            if request.httpMethod == "PUT", path.contains("/v1/ingest/") {
                return .http(status: 204, body: Data())
            }
            if path.hasSuffix("/details") {
                return newAccount ? .http(status: 404, body: Data()) : .http(status: 200, body: profileDetails)
            }
            if path.hasSuffix("/v1/bootstrap/\(SDKFixtures.pubky)") {
                return .http(status: 404, body: Data())
            }
            if path.hasSuffix("/v1/stream/posts") {
                if param("source") == "post_replies" {
                    // Only the first post has replies; a new reply to another one comes back from Nexus never.
                    if param("post_id") == tombstonePostID { return .http(status: 200, body: data(deletionReplies)) }
                    return .http(status: 200, body: data(param("post_id") == nil || param("post_id") == "0035Q4D3H1SF0" ? Self.replyPosts : []))
                }
                if param("source") == "bookmarks" {
                    // Legacy fallback for tests without a homeserver bookmark provider.
                    func detail(_ post: [String: Any], _ key: String) -> String? { (post["details"] as? [String: Any])?[key] as? String }
                    let saved = timelinePosts.filter { detail($0, "id") == "0035Q2WK2N3QG" || (detail($0, "kind") == "collection" && detail($0, "id") != readingListID) }
                    return .http(status: 200, body: data(param("kind") == nil ? saved : saved.filter { detail($0, "kind") == param("kind") }))
                }
                if param("start") != nil || param("skip") != nil { return .http(status: 200, body: data([])) }
                if let kind = param("kind") {
                    let expected = PostKind(wireValue: kind)
                    return .http(status: 200, body: data(timelinePosts.filter { post in
                        guard let raw = (post["details"] as? [String: Any])?["kind"] as? String else { return false }
                        return expected != nil ? PostKind(wireValue: raw) == expected : raw == kind
                    }))
                }
                return .http(status: 200, body: data(timelinePosts))
            }
            if path.hasSuffix("/v1/stream/users") {
                if param("skip") != nil { return .http(status: 200, body: data([])) }
                switch param("source") {
                case "followers": return .http(status: 200, body: data([userJSON(id: "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy", name: "Metamick")]))
                case "following": return .http(status: 200, body: data([userJSON(id: author, name: "Fixture Author")]))
                case "friends": return .http(status: 200, body: data([]))
                default: break
                }
                if newAccount { return .http(status: 200, body: data(suggestedUsers())) }
                return .http(status: 200, body: data([
                    userJSON(id: "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy", name: "Metamick"),
                    userJSON(id: author, name: "Fixture Author"),
                ]))
            }
            // The starter pack: the people to follow for the interests picked.
            if path.hasSuffix("/v1/stream/users/ids") {
                return .http(status: 200, body: data([author, "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"]))
            }
            if path.hasSuffix("/notifications") {
                if param("end") != nil { return .http(status: 200, body: data([])) }
                return .http(status: 200, body: data(notificationsJSON))
            }
            if path.contains("/v1/search/tags/by_prefix/") {
                let prefix = path.split(separator: "/").last.map(String.init) ?? ""
                return .http(status: 200, body: data(["bitcoin", "pubky", "seems-human"].filter { $0.hasPrefix(prefix.lowercased()) }))
            }
            if path.contains("/v1/search/users/by_name/") {
                return .http(status: 200, body: data([author]))
            }
            if path.contains("/v1/search/users/by_id/") {
                let prefix = path.split(separator: "/").last.map(String.init) ?? ""
                return .http(status: 200, body: data([author, SDKFixtures.pubky].filter { $0.hasPrefix(prefix.lowercased()) }))
            }
            if path.hasSuffix("/v1/search/users/by_tags") {
                return .http(status: 200, body: data([["user_id": author, "score": 5]]))
            }
            if path.hasSuffix("/v1/search/posts/by_content") {
                // With the deleting fixtures the viewer's own deletable post matches too, so a journey can search
                // for a post it just deleted (Nexus keeps returning it for a while).
                var hits: [[String: Any]] = [["post_key": "\(author):0035Q4D3H1SF0", "score": 1.0]]
                if deletionFixtures { hits.append(["post_key": "\(SDKFixtures.pubky):\(deletablePostID)", "score": 0.9]) }
                return .http(status: 200, body: data(hits))
            }
            if path.hasSuffix("/v1/tags/hot") {
                return .http(status: 200, body: data([
                    ["label": "bitcoin", "taggers_id": [author], "tagged_count": 16, "taggers_count": 4],
                    ["label": "keys", "taggers_id": [author], "tagged_count": 176, "taggers_count": 40],
                    ["label": "pubky", "taggers_id": [author], "tagged_count": 149, "taggers_count": 30],
                ]))
            }
            if newAccount, path.hasSuffix("/v1/user/\(SDKFixtures.pubky)") {
                return .http(status: 404, body: Data())
            }
            if path.contains("/v1/user/"), path.hasSuffix("/tags") {
                // Every user's tags are the one their user view carries (`userJSON`), on the first page only.
                let skip = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "skip_tags" }?.value
                return .http(status: 200, body: data(skip == nil || skip == "0" ? userJSON(id: author, name: "Fixture Author")["tags"] ?? [] : []))
            }
            if path.contains("/v1/user/"), !path.hasSuffix("/details") {
                let pubky = path.split(separator: "/").last.map(String.init) ?? ""
                return .http(status: 200, body: data(userJSON(id: pubky, name: pubky == author ? "Fixture Author" : "Satoshi")))
            }
            if path.hasSuffix("/v1/stream/posts/by_ids") {
                let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
                let ids = Set(body?["post_ids"] as? [String] ?? [])
                let posts = (timelinePosts + replyPosts).filter { post in
                    guard let details = post["details"] as? [String: Any], let id = details["id"] as? String, let author = details["author"] as? String else { return false }
                    return ids.contains("\(author):\(id)")
                }
                return .http(status: 200, body: data(posts))
            }
            if path.hasSuffix("/v1/stream/users/by_ids") {
                if newAccount { return .http(status: 200, body: data(suggestedUsers())) }
                return .http(status: 200, body: data([
                    userJSON(id: author, name: "Fixture Author"),
                    userJSON(id: SDKFixtures.pubky, name: "Satoshi"),
                ]))
            }
            if path.hasSuffix("/v0/files/by_ids") {
                return .http(status: 200, body: data([fileJSON()]))
            }
            if path.contains("/v1/post/"), path.hasSuffix("/tags") {
                // A post's tags are the ones its view carries, on the first page only.
                let id = path.split(separator: "/").dropLast().last.map(String.init) ?? ""
                guard let post = (timelinePosts + replyPosts).first(where: { ($0["details"] as? [String: Any])?["id"] as? String == id }) else {
                    return .http(status: 404, body: Data())
                }
                return .http(status: 200, body: data(param("skip_tags") == nil || param("skip_tags") == "0" ? post["tags"] ?? [] : []))
            }
            if path.contains("/v1/post/") {
                let parts = path.split(separator: "/")
                if let id = parts.last, let post = (timelinePosts + replyPosts).first(where: { ($0["details"] as? [String: Any])?["id"] as? String == String(id) }) {
                    return .http(status: 200, body: data(post))
                }
                return .http(status: 404, body: Data())
            }
            return .http(status: 404, body: Data())
        }
    }
}

/// `URLOpener` that records opens and optionally simulates Ring by calling back with a URL.
@MainActor
final class FakeURLOpener: URLOpener {
    var result = true
    private(set) var openedURLs: [URL] = []
    /// Invoked after each open with the opened URL; fixtures use it to drive x-callbacks.
    var onOpen: ((URL) -> Void)?

    init(result: Bool = true) {
        self.result = result
    }

    func open(_ url: URL) async -> Bool {
        openedURLs.append(url)
        onOpen?(url)
        return result
    }

    /// Extracts the `x-success` (or other) callback Ring would open for this authorization URL.
    static func callbackURL(in authorizationURL: URL, key: String) -> URL? {
        guard let components = URLComponents(url: authorizationURL, resolvingAgainstBaseURL: false),
              let value = components.queryItems?.first(where: { $0.name == key })?.value
        else { return nil }
        return URL(string: value)
    }
}

/// Scriptable `BlobTransport`: answers from queues (then defaults), records every call, and can hold PUTs so a test
/// can act while one is in flight.
final class FakeBlobTransport: BlobTransport {
    struct PutCall: Equatable, Sendable {
        let upload: BlobUpload
        /// The user of the session it went through.
        let owner: String
    }

    /// One `listPage` call.
    struct ListCall: Equatable, Sendable {
        let owner: String
        let cursor: String?
        let limit: Int
        let route: StorageRoute
    }

    private struct State {
        var features: Set<String> = [StorageFeature.pathAddressedStorage]
        /// When set, `/info` answers this instead of a 200 with `features`.
        var infoResponse: ProbeResponse?
        var presences: [BlobPresence] = []
        var puts: [Result<PutOutcome, BlobTransportError>] = []
        var featureCalls: [HomeserverEndpoint] = []
        var presenceCalls: [(upload: BlobUpload, route: StorageRoute)] = []
        var putCalls: [PutCall] = []
        /// The directory's files (`pubky://` URLs), served sorted, `limit` at a time after the cursor.
        var listing: [String] = []
        /// The next `listPage` calls fail with these, in order, ahead of the listing.
        var listFailures: [BlobTransportError] = []
        var listCalls: [ListCall] = []
        var holdPuts = false
        var heldPuts: [CheckedContinuation<Void, Never>] = []
        var heldPutWaiters: [(count: Int, continuation: CheckedContinuation<Void, Never>)] = []
        /// Per blob id, ahead of the queues: parallel uploads take the queues in no fixed order.
        var presenceByBlob: [String: BlobPresence] = [:]
        var putByBlob: [String: Result<PutOutcome, BlobTransportError>] = [:]
        /// HEADs and PUTs under way, and the most there ever were at once.
        var inFlight = 0
        var maxInFlight = 0

        mutating func begin() {
            inFlight += 1
            maxInFlight = max(maxInFlight, inFlight)
        }
    }

    private let state = OSAllocatedUnfairLock(initialState: State())

    /// A 200 with the scripted features.
    func info(at endpoint: HomeserverEndpoint) async -> ProbeResponse {
        state.withLock { state in
            state.featureCalls.append(endpoint)
            return state.infoResponse ?? ProbeResponse(status: 200, features: state.features)
        }
    }

    /// Scripted presences in order, then `.absent`, answered as the HEAD a homeserver would send for each.
    func head(_ upload: BlobUpload, at storage: ResolvedStorage) async -> ProbeResponse {
        let presence = state.withLock { state -> BlobPresence in
            state.presenceCalls.append((upload, storage.route))
            state.begin()
            if let scripted = state.presenceByBlob[upload.blobID] { return scripted }
            return state.presences.isEmpty ? .absent : state.presences.removeFirst()
        }
        // Let the other uploads run, so concurrency shows in `maxInFlight`.
        await Task.yield()
        state.withLock { $0.inFlight -= 1 }
        switch presence {
        case .matching: return ProbeResponse(status: 200, etag: "\"\(upload.contentHash)\"")
        case .absent: return ProbeResponse(status: 404)
        case .differs: return ProbeResponse(status: 200, etag: "\"another\"")
        case .unknown: return ProbeResponse(status: 500)
        }
    }

    /// Scripted results in order, then `.created`.
    func put(_ upload: BlobUpload, through writes: SocialWriteService) async throws(BlobTransportError) -> PutOutcome {
        let call = PutCall(upload: upload, owner: writes.pubky)
        // Recording, deciding to hold and parking happen under one lock, so a `release()` in between cannot miss it.
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let (proceed, ready) = state.withLock { state -> (Bool, [CheckedContinuation<Void, Never>]) in
                state.putCalls.append(call)
                state.begin()
                guard state.holdPuts else { return (true, []) }
                state.heldPuts.append(continuation)
                let held = state.heldPuts.count
                let ready = state.heldPutWaiters.filter { $0.count <= held }
                state.heldPutWaiters.removeAll { $0.count <= held }
                return (false, ready.map(\.continuation))
            }
            ready.forEach { $0.resume() }
            if proceed { continuation.resume() }
        }
        await Task.yield()
        defer { state.withLock { $0.inFlight -= 1 } }
        guard !Task.isCancelled else { throw .cancelled }
        let result = state.withLock { state -> Result<PutOutcome, BlobTransportError> in
            if let scripted = state.putByBlob[upload.blobID] { return scripted }
            return state.puts.isEmpty ? .success(.created) : state.puts.removeFirst()
        }
        return try result.get()
    }

    /// A page of `listing` in a homeserver's order: the URLs after `cursor`, ascending, at most `limit`. An empty listing
    /// is a missing directory, which the homeserver answers with a 404.
    func listPage(owner: String, cursor: String?, limit: Int, at storage: ResolvedStorage) async throws(BlobTransportError) -> [String] {
        let result = state.withLock { state -> Result<[String], BlobTransportError> in
            state.listCalls.append(ListCall(owner: owner, cursor: cursor, limit: limit, route: storage.route))
            if !state.listFailures.isEmpty { return .failure(state.listFailures.removeFirst()) }
            if state.listing.isEmpty { return .failure(.http(status: 404, contentType: "text/plain", bodyPrefix: "Directory Not Found")) }
            let after = state.listing.sorted().filter { cursor == nil || $0 > cursor! }
            return .success(Array(after.prefix(limit)))
        }
        return try result.get()
    }

    // MARK: Test controls

    func setFeatures(_ features: Set<String>) { state.withLock { $0.features = features } }
    func scriptInfo(_ response: ProbeResponse) { state.withLock { $0.infoResponse = response } }
    func scriptPresence(_ answers: [BlobPresence]) { state.withLock { $0.presences = answers } }
    func scriptPuts(_ results: [Result<PutOutcome, BlobTransportError>]) { state.withLock { $0.puts = results } }
    /// What the HEAD of one blob answers, whatever order the uploads run in.
    func scriptPresence(_ presence: BlobPresence, forBlob blobID: String) { state.withLock { $0.presenceByBlob[blobID] = presence } }
    /// What the PUT of one blob answers, whatever order the uploads run in.
    func scriptPut(_ result: Result<PutOutcome, BlobTransportError>, forBlob blobID: String) { state.withLock { $0.putByBlob[blobID] = result } }

    /// The most HEADs and PUTs that were ever under way at once.
    var maxInFlight: Int { state.withLock { $0.maxInFlight } }

    var featureCalls: [HomeserverEndpoint] { state.withLock { $0.featureCalls } }
    var presenceCalls: [(upload: BlobUpload, route: StorageRoute)] { state.withLock { $0.presenceCalls } }
    var putCalls: [PutCall] { state.withLock { $0.putCalls } }

    /// The files `listPage` serves (UI fixtures and tests).
    func setListing(_ listing: [String]) { state.withLock { $0.listing = listing } }
    /// The next `listPage` calls fail with these, in order.
    func scriptListingFailures(_ failures: [BlobTransportError]) { state.withLock { $0.listFailures = failures } }
    var listCalls: [ListCall] { state.withLock { $0.listCalls } }
    var heldPutCount: Int { state.withLock { $0.heldPuts.count } }

    /// PUTs from now on wait until `release()`.
    func hold() { state.withLock { $0.holdPuts = true } }

    /// Suspends until `count` PUTs are held; no polling. A test that never gets there is stopped by its time limit.
    func waitUntilPutsHeld(_ count: Int) async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let reached = state.withLock { state -> Bool in
                if state.heldPuts.count >= count { return true }
                state.heldPutWaiters.append((count, continuation))
                return false
            }
            if reached { continuation.resume() }
        }
    }

    /// Lets every held PUT (and later ones) through.
    func release() {
        let held = state.withLock { state -> [CheckedContinuation<Void, Never>] in
            state.holdPuts = false
            defer { state.heldPuts = [] }
            return state.heldPuts
        }
        held.forEach { $0.resume() }
    }
}

#endif
