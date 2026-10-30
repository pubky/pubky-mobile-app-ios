#if DEBUG
import Foundation
import os

/// Scriptable `PubkySDKClient` for unit tests and UI fixtures. Never compiled into release builds.
final class FakePubkySDKClient: PubkySDKClient {
    enum AwaitBehavior: Sendable {
        /// Block until `resolveNextAwait` is called (the realistic default).
        case manual
        /// Return immediately.
        case immediate([String])
        /// Never return: models a worker blocked in Rust forever.
        case hang
        /// Return a session (with an uploadable secret) for the pubky whose key `approveAuthorization` last approved,
        /// as the relay would deliver it. Before any approval, never return, like the SDK's wait for one.
        case sessionForApprovedKey
    }

    enum RevalidateBehavior: Sendable {
        case respond([String])
        case hang
    }

    private struct State {
        var startResponse: [String]
        var awaitBehavior: AwaitBehavior
        var revalidateBehavior: RevalidateBehavior
        var signOutResponse: [String]
        var approveResponse: [String] = ["false", "Authorization success"]
        /// `publicKey(secretKey:)` answers per secret; unscripted secrets answer with the SDK's decode error.
        var publicKeys: [String: String] = [:]
        /// The pubky of the secret the last successful approval signed with, when `publicKeys` knows it.
        var approvedPubky: String?
        var pendingAwaits: [CheckedContinuation<[String], Never>] = []
        var startCalls: [String] = []
        var awaitCalls = 0
        var revalidateCalls: [String] = []
        var signOutCalls: [String] = []
        var approveCalls: [(url: String, secretKey: String)] = []
        var publicKeyCalls: [String] = []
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
        /// When set, `getPublic` answers with this SDK error message for URLs containing `readFailureFragment` (nil:
        /// every URL).
        var readFailure: String?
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
        /// PKARR resolution: `getHomeserver` answers per user, `resolveHttps` per key. Unscripted keys answer
        /// with the SDK's own "not found" errors.
        var homeserverResponses: [String: [String]] = [:]
        var httpsResponses: [String: [String]] = [:]
        /// Every `getHomeserver` / `resolveHttps` argument, in call order.
        var homeserverCalls: [String] = []
        var httpsCalls: [String] = []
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

    func startCookieAuthFlow(capabilities: String) async -> [String] {
        state.withLock { state in
            state.startCalls.append(capabilities)
            return state.startResponse
        }
    }

    func awaitCookieAuthApproval() async -> [String] {
        let (behavior, approvedPubky) = state.withLock { state in
            state.awaitCalls += 1
            return (state.awaitBehavior, state.approvedPubky)
        }
        switch behavior {
        case .immediate(let response):
            return response
        case .sessionForApprovedKey:
            guard let approvedPubky else { return await withCheckedContinuation { _ in } }
            return SDKFixtures.sessionResponse(pubky: approvedPubky, sessionSecret: SDKFixtures.wellFormedSecret(for: approvedPubky))
        case .hang:
            return await withCheckedContinuation { _ in }
        case .manual:
            return await withCheckedContinuation { continuation in
                state.withLock { $0.pendingAwaits.append(continuation) }
            }
        }
    }

    func approveAuthorization(url: String, secretKey: String) async -> [String] {
        state.withLock { state in
            state.approveCalls.append((url, secretKey))
            if state.approveResponse.first == "false", let pubky = state.publicKeys[secretKey] {
                state.approvedPubky = pubky
            }
            return state.approveResponse
        }
    }

    func publicKey(secretKey: String) async -> [String] {
        state.withLock { state in
            state.publicKeyCalls.append(secretKey)
            guard let pubky = state.publicKeys[secretKey] else { return ["true", "Failed to decode secret key"] }
            return SDKFixtures.publicKeyResponse(pubky)
        }
    }

    /// Scripts `publicKey(secretKey:)`: `secretKey` derives `pubky`.
    func setPublicKey(_ pubky: String, forSecretKey secretKey: String) {
        state.withLock { $0.publicKeys[secretKey] = pubky }
    }

    func revalidateSession(sessionSecret: String) async -> [String] {
        let behavior = state.withLock { state in
            state.revalidateCalls.append(sessionSecret)
            return state.revalidateBehavior
        }
        switch behavior {
        case .respond(let response): return response
        case .hang: return await withCheckedContinuation { _ in }
        }
    }

    func signOut(sessionSecret: String) async -> [String] {
        state.withLock { state in
            state.signOutCalls.append(sessionSecret)
            return state.signOutResponse
        }
    }

    func putWithSession(url: String, content: String, sessionSecret: String) async -> [String] {
        state.withLock { $0.writeCalls.append(("PUT", url, content)) }
        await waitWhileWritesHeld()
        if let failure = writeFailure(for: url) { return ["true", failure] }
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
        return ["false", url]
    }

    func deleteWithSession(url: String, sessionSecret: String) async -> [String] {
        state.withLock { $0.writeCalls.append(("DELETE", url, "")) }
        await waitWhileWritesHeld()
        if let failure = writeFailure(for: url) { return ["true", failure] }
        state.withLock { state in
            guard state.storedWriteFragments.contains(where: { url.contains($0) }) else { return }
            state.publicFiles[url] = nil
            let directory = Self.directory(of: url)
            state.publicDirectories[directory]?.removeAll { $0 == url }
        }
        return ["false", "Deleted successfully"]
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

    /// Makes `getPublic` fail with `message` (nil restores the files), only for URLs containing `fragment` when given.
    func setReadFailure(_ message: String?, forURLsContaining fragment: String? = nil) {
        state.withLock {
            $0.readFailure = message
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

    func listPublic(url: String) async -> [String] {
        state.withLock { $0.publicReadCalls.append(url) }
        await waitWhileReadsHeld()
        let key = url.hasSuffix("/") ? url : url + "/"
        guard let children = state.withLock({ $0.publicDirectories[key] }) else { return ["true", "Request failed: 404"] }
        return ["false", String(decoding: try! JSONSerialization.data(withJSONObject: children), as: UTF8.self)]
    }

    func getPublic(url: String) async -> [String] {
        state.withLock { $0.publicReadCalls.append(url) }
        await waitWhileReadsHeld()
        let (content, failure) = state.withLock { state -> (String?, String?) in
            let fails = state.readFailure != nil && (state.readFailureFragment.map { url.contains($0) } ?? true)
            return (state.publicFiles[url], fails ? state.readFailure : nil)
        }
        if let failure { return ["true", failure] }
        // What pubky-core-ffi's `get` answers for a missing file (`FFIHTTPStatus`): its own "Request failed: " before
        // pubky's, which starts the same, and the homeserver's "Not Found" body.
        guard let content else { return ["true", "Request failed: Request failed: Server responded with an error: 404 Not Found - Not Found"] }
        return ["false", content]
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

    func getHomeserver(pubky: String) async -> [String] {
        state.withLock { state in
            state.homeserverCalls.append(pubky)
            return state.homeserverResponses[pubky] ?? ["true", "No homeserver found for this public key"]
        }
    }

    func resolveHttps(publicKey: String) async -> [String] {
        state.withLock { state in
            state.httpsCalls.append(publicKey)
            return state.httpsResponses[publicKey] ?? ["true", "No HTTPS records found"]
        }
    }

    /// Scripts `getHomeserver(pubky:)` (e.g. `SDKFixtures.homeserverResponse()`).
    func setHomeserverResponse(_ response: [String], for pubky: String) {
        state.withLock { $0.homeserverResponses[pubky] = response }
    }

    /// Scripts `resolveHttps(publicKey:)` (e.g. `SDKFixtures.httpsRecordsResponse()`).
    func setHTTPSResponse(_ response: [String], for publicKey: String) {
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
    var awaitCalls: Int { state.withLock { $0.awaitCalls } }
    var revalidateCalls: [String] { state.withLock { $0.revalidateCalls } }
    var signOutCalls: [String] { state.withLock { $0.signOutCalls } }
    var approveCalls: [(url: String, secretKey: String)] { state.withLock { $0.approveCalls } }
    var publicKeyCalls: [String] { state.withLock { $0.publicKeyCalls } }
    var writeCalls: [(method: String, url: String, content: String)] { state.withLock { $0.writeCalls } }
    var publicReadCalls: [String] { state.withLock { $0.publicReadCalls } }
    var pendingAwaitCount: Int { state.withLock { $0.pendingAwaits.count } }

    func setStartResponse(_ response: [String]) { state.withLock { $0.startResponse = response } }
    func setAwaitBehavior(_ behavior: AwaitBehavior) { state.withLock { $0.awaitBehavior = behavior } }
    func setRevalidateBehavior(_ behavior: RevalidateBehavior) { state.withLock { $0.revalidateBehavior = behavior } }
    func setApproveResponse(_ response: [String]) { state.withLock { $0.approveResponse = response } }

    /// Resolves the oldest blocked `awaitCookieAuthApproval`. Returns false when none is pending.
    @discardableResult
    func resolveNextAwait(with response: [String]) -> Bool {
        let continuation = state.withLock { state -> CheckedContinuation<[String], Never>? in
            state.pendingAwaits.isEmpty ? nil : state.pendingAwaits.removeFirst()
        }
        guard let continuation else { return false }
        continuation.resume(returning: response)
        return true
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

/// Canned SDK responses in the exact `[flag, payload]` shape the FFI produces.
enum SDKFixtures {
    static let pubky = "8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo"
    /// A pubky that neither the fake Nexus nor the fake homeserver knows, and that has no homeserver: a key Pubky Ring
    /// holds that was never signed up (`-uiRingKeys`).
    static let unknownPubky = "hqs71m75ftoj5qeozgxfwtch3cc8gmugp914ee5h635y9n157ieh"
    /// Not `<pubky>:<cookie>`, so `SessionCookie` refuses it: fine for everything but uploads (and for the tests that
    /// check a malformed secret is refused).
    static let sessionSecret = "fixture-session-secret"
    /// A secret `SessionCookie` accepts, for journeys and tests that upload.
    static let wellFormedSessionSecret = wellFormedSecret(for: pubky)

    static func wellFormedSecret(for pubky: String) -> String {
        "\(pubky):fixture-cookie"
    }
    static let authorizationURL =
        "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox"

    static func authorizationURLResponse(_ url: String = authorizationURL) -> [String] {
        ["false", url]
    }

    static func sessionResponse(pubky: String = pubky, sessionSecret: String = sessionSecret) -> [String] {
        ["false", "{\"pubky\":\"\(pubky)\",\"capabilities\":[\"/pub/pubky.app/:rw\"],\"session_secret\":\"\(sessionSecret)\"}"]
    }

    /// What `getPublicKeyFromSecretKey` answers for a secret of `pubky`: its key bare, as pubky-core-ffi 74fea50 renders it.
    static func publicKeyResponse(_ pubky: String = pubky) -> [String] {
        ["false", "{\"public_key\":\"\(pubky)\",\"uri\":\"pubky://\(pubky)\"}"]
    }

    static func errorResponse(_ message: String) -> [String] {
        ["true", message]
    }

    /// homeserver.pubky.app's key.
    static let productionHomeserver = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"

    static func homeserverResponse(_ key: String = productionHomeserver) -> [String] {
        ["false", key]
    }

    /// `resolveHttps` for homeserver.pubky.app, in pubky-core-ffi's JSON shape. The records are those of its signed
    /// packet read from the pkarr.pubky.app relay on 2026-09-30: a direct PubkyTLS endpoint (priority 1, port 6287,
    /// empty target) and the ICANN one (priority 10, `homeserver.pubky.app`, no port), TTL 3600.
    static let productionHTTPSRecordsJSON = #"{"public_key":"8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty","https_records":[{"name":"8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty","class":"IN","ttl":3600,"priority":1,"target":"","port":6287},{"name":"8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty","class":"IN","ttl":3600,"priority":10,"target":"homeserver.pubky.app"}],"last_seen":1790173800000000,"timestamp":1790173744819933}"#

    static func httpsRecordsResponse(_ json: String = productionHTTPSRecordsJSON) -> [String] {
        ["false", json]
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
        kind: String = "short",
        attachments: [String] = [],
        replies: Int = 0,
        tags: [(String, Int)] = [],
        replied: String? = nil,
        reposted: String? = nil,
        bookmarked: Bool = false
    ) -> [String: Any] {
        [
            "details": [
                "id": id, "content": content, "indexed_at": indexedAt, "author": author, "kind": kind,
                "uri": "pubky://\(author)/pub/pubky.app/posts/\(id)", "attachments": attachments,
            ],
            "counts": ["tags": tags.count, "unique_tags": tags.count, "replies": replies, "reposts": 0],
            "tags": tags.map { ["label": $0.0, "taggers": [SDKFixtures.pubky], "taggers_count": $0.1, "relationship": false] },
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
        postJSON(id: "0035Q0ART1CLE", content: articleContent, indexedAt: 1_789_300_000_000, kind: "long", attachments: [fileURI], tags: [("pubky-weekly", 1)]),
        postJSON(id: "0035Q0C0LLECT", content: collectionContent, indexedAt: 1_789_200_000_000, kind: "collection", tags: [("bitcoin", 4)], bookmarked: true),
        postJSON(id: "0035Q0REP0ST0", author: SDKFixtures.pubky, content: "", indexedAt: 1_789_100_000_000, reposted: "pubky://\(author)/pub/pubky.app/posts/0035Q2WK2N3QG"),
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
        postJSON(id: "0035Q4E00R3P1", author: SDKFixtures.pubky, content: "Second reply.", indexedAt: 1_789_531_100_000, replied: "pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0"),
        ]
    }

    /// The viewer's own collection for the collection journeys (`-uiCollectionFixtures`): "Reading list", holding the
    /// feed's first post.
    static let readingListID = "0035QCOLL0001"
    static let readingListContent: String = String(decoding: try! JSONSerialization.data(withJSONObject: [
        "name": "Reading list",
        "description": "",
        "items": ["pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0"],
        "layout": "grid",
    ] as [String: Any]), as: UTF8.self)

    /// The collection as Nexus lists it, after the regular feed.
    static var collectionPosts: [[String: Any]] {
        [postJSON(id: readingListID, author: SDKFixtures.pubky, content: readingListContent, indexedAt: 1_789_700_000_000, kind: "collection")]
    }

    /// The same post as the viewer's homeserver stores it, which a membership write reads back.
    static var readingListStoredJSON: String {
        String(decoding: try! JSONSerialization.data(withJSONObject: [
            "content": readingListContent, "kind": "collection", "parent": NSNull(), "embed": NSNull(), "attachments": NSNull(),
        ] as [String: Any]), as: UTF8.self)
    }

    /// Posts for the deleting and tombstone journeys (`-uiDeletionFixtures`), listed before the regular feed: one of
    /// the viewer's own that nothing points at (deleted for good), one of the viewer's own with a tag (Nexus keeps it
    /// as a tombstone), somebody else's tombstone with a reply under it, and a repost of that tombstone.
    static let deletablePostID = "0035QDEL00001"
    static let taggedOwnPostID = "0035QDEL00002"
    static let tombstonePostID = "0035QDEL00003"
    static let repostOfTombstoneID = "0035QDEL00005"

    static var deletionPosts: [[String: Any]] {
        [
        postJSON(id: deletablePostID, author: SDKFixtures.pubky, content: "A post I will delete", indexedAt: 1_789_600_000_000),
        postJSON(id: taggedOwnPostID, author: SDKFixtures.pubky, content: "A tagged post of mine", indexedAt: 1_789_599_000_000, tags: [("keeper", 1)]),
        postJSON(id: tombstonePostID, content: PostTombstone.content, indexedAt: 1_789_598_000_000, replies: 1),
        postJSON(id: repostOfTombstoneID, content: "", indexedAt: 1_789_597_000_000, reposted: "pubky://\(author)/pub/pubky.app/posts/\(tombstonePostID)"),
        ]
    }

    static var deletionReplies: [[String: Any]] {
        [postJSON(id: "0035QDEL00004", content: "A reply under the deleted post", indexedAt: 1_789_598_500_000, replied: "pubky://\(author)/pub/pubky.app/posts/\(tombstonePostID)")]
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
            postJSON(id: editableArticleID, author: SDKFixtures.pubky, content: article, indexedAt: 1_789_699_000_000, kind: "long"),
        ]
    }

    /// Two saved feeds on the fixture user's homeserver.
    static var customFeedFiles: [String: String] {
        let dir = CustomFeedsRepository.directory(for: SDKFixtures.pubky)
        func file(_ id: String, _ object: [String: Any]) -> (String, String) {
            (dir + id, String(decoding: try! JSONSerialization.data(withJSONObject: object), as: UTF8.self))
        }
        return Dictionary(uniqueKeysWithValues: [
            file("FEED0000000001", ["name": "Mining", "icon": "pickaxe", "created_at": 1_789_000_000_000, "feed": ["tags": ["mining"], "reach": "all", "sort": "recent", "layout": "columns", "content": NSNull()]]),
            file("FEED0000000002", ["name": "Bitcoin", "icon": "bitcoin", "created_at": 1_789_100_000_000, "feed": ["tags": ["bitcoin"], "reach": "following", "sort": "popularity", "layout": "columns", "content": "image"]]),
        ])
    }

    static var notificationsJSON: [[String: Any]] {
        [
            ["timestamp": 1_789_600_000_000, "body": ["type": "follow", "followed_by": author]],
            ["timestamp": 1_789_590_000_000, "body": ["type": "mention", "mentioned_by": author, "post_uri": "pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0", "post_kind": "short"]],
            ["timestamp": 1_789_580_000_000, "body": ["type": "tag_profile", "tagged_by": author, "tag_label": "seems-human"]],
        ]
    }

    /// Responds to the Nexus routes the read side uses; anything else is a 404.
    /// `replyParent` (see `replyParent(named:)`) adds a post at the top of the feed; `deletionFixtures` adds the
    /// deleting journeys' posts (`deletionPosts`, `deletionReplies`); `editFixtures` the editing journeys' (`editPosts`);
    /// `collectionFixtures` adds the viewer's own collection at the end of it (`collectionPosts`). `newAccount` is a
    /// viewer Nexus does not know yet (`-uiNewAccount`): no profile details and no user view for them, nobody followed,
    /// and the two people the onboarding suggests, each with a `bitcoin` tag.
    static func responder(profileDetails: Data = FakeHTTPClient.userDetailsJSON(), replyParent: String? = nil, deletionFixtures: Bool = false, editFixtures: Bool = false, collectionFixtures: Bool = false, newAccount: Bool = false) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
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
            let timelinePosts = parent + edits + feed + collections
            let replyPosts = deletionFixtures ? Self.replyPosts + deletionReplies : Self.replyPosts
            let path = url.path
            let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            func param(_ name: String) -> String? { query.first { $0.name == name }?.value }

            // The web app's link preview proxy: the device never fetches the linked page itself.
            if path == "/api/og-metadata" {
                return .http(status: 200, body: data(ogMetadata(for: param("url") ?? "")))
            }
            // Asking Nexus to index a pubky it does not know; answered, with nothing to read.
            if request.httpMethod == "PUT", path.contains("/v0/ingest/") {
                return .http(status: 204, body: Data())
            }
            if path.hasSuffix("/details") {
                let unknown = newAccount || path.hasSuffix("/v0/user/\(SDKFixtures.unknownPubky)/details")
                return unknown ? .http(status: 404, body: Data()) : .http(status: 200, body: profileDetails)
            }
            if path.hasSuffix("/v0/bootstrap/\(SDKFixtures.pubky)") {
                return .http(status: 404, body: Data())
            }
            if path.hasSuffix("/v0/stream/posts") {
                if param("source") == "post_replies" {
                    // Only the first post has replies; a new reply to another one comes back from Nexus never.
                    if param("post_id") == tombstonePostID { return .http(status: 200, body: data(deletionReplies)) }
                    return .http(status: 200, body: data(param("post_id") == nil || param("post_id") == "0035Q4D3H1SF0" ? Self.replyPosts : []))
                }
                if param("source") == "bookmarks" {
                    // The viewer's bookmarks: the picture post and the collections of other people (not the viewer's own "Reading list").
                    func detail(_ post: [String: Any], _ key: String) -> String? { (post["details"] as? [String: Any])?[key] as? String }
                    let saved = timelinePosts.filter { detail($0, "id") == "0035Q2WK2N3QG" || (detail($0, "kind") == "collection" && detail($0, "id") != readingListID) }
                    return .http(status: 200, body: data(param("kind") == nil ? saved : saved.filter { detail($0, "kind") == param("kind") }))
                }
                if param("start") != nil || param("skip") != nil { return .http(status: 200, body: data([])) }
                if let kind = param("kind") {
                    return .http(status: 200, body: data(timelinePosts.filter { ($0["details"] as? [String: Any])?["kind"] as? String == kind }))
                }
                return .http(status: 200, body: data(timelinePosts))
            }
            if path.hasSuffix("/v0/stream/users") {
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
            if path.hasSuffix("/v0/stream/users/ids") {
                return .http(status: 200, body: data([author, "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"]))
            }
            if path.hasSuffix("/notifications") {
                if param("end") != nil { return .http(status: 200, body: data([])) }
                return .http(status: 200, body: data(notificationsJSON))
            }
            if path.contains("/v0/search/tags/by_prefix/") {
                let prefix = path.split(separator: "/").last.map(String.init) ?? ""
                return .http(status: 200, body: data(["bitcoin", "pubky", "seems-human"].filter { $0.hasPrefix(prefix.lowercased()) }))
            }
            if path.contains("/v0/search/users/by_name/") {
                return .http(status: 200, body: data([author]))
            }
            if path.contains("/v0/search/users/by_id/") {
                let prefix = path.split(separator: "/").last.map(String.init) ?? ""
                return .http(status: 200, body: data([author, SDKFixtures.pubky].filter { $0.hasPrefix(prefix.lowercased()) }))
            }
            if path.hasSuffix("/v0/search/users/by_tags") {
                return .http(status: 200, body: data([["user_id": author, "score": 5]]))
            }
            if path.hasSuffix("/v0/search/posts/by_content") {
                // With the deleting fixtures the viewer's own deletable post matches too, so a journey can search
                // for a post it just deleted (Nexus keeps returning it for a while).
                var hits: [[String: Any]] = [["post_key": "\(author):0035Q4D3H1SF0", "score": 1.0]]
                if deletionFixtures { hits.append(["post_key": "\(SDKFixtures.pubky):\(deletablePostID)", "score": 0.9]) }
                return .http(status: 200, body: data(hits))
            }
            if path.hasSuffix("/v0/tags/hot") {
                return .http(status: 200, body: data([
                    ["label": "bitcoin", "taggers_id": [author], "tagged_count": 16, "taggers_count": 4],
                    ["label": "keys", "taggers_id": [author], "tagged_count": 176, "taggers_count": 40],
                    ["label": "pubky", "taggers_id": [author], "tagged_count": 149, "taggers_count": 30],
                ]))
            }
            if newAccount, path.hasSuffix("/v0/user/\(SDKFixtures.pubky)") {
                return .http(status: 404, body: Data())
            }
            if path.contains("/v0/user/"), path.hasSuffix("/tags") {
                // Every user's tags are the one their user view carries (`userJSON`), on the first page only.
                let skip = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "skip_tags" }?.value
                return .http(status: 200, body: data(skip == nil || skip == "0" ? userJSON(id: author, name: "Fixture Author")["tags"] ?? [] : []))
            }
            if path.contains("/v0/user/"), !path.hasSuffix("/details") {
                let pubky = path.split(separator: "/").last.map(String.init) ?? ""
                return .http(status: 200, body: data(userJSON(id: pubky, name: pubky == author ? "Fixture Author" : "Satoshi")))
            }
            if path.hasSuffix("/v0/stream/posts/by_ids") {
                let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
                let ids = Set(body?["post_ids"] as? [String] ?? [])
                let posts = (timelinePosts + replyPosts).filter { post in
                    guard let details = post["details"] as? [String: Any], let id = details["id"] as? String, let author = details["author"] as? String else { return false }
                    return ids.contains("\(author):\(id)")
                }
                return .http(status: 200, body: data(posts))
            }
            if path.hasSuffix("/v0/stream/users/by_ids") {
                if newAccount { return .http(status: 200, body: data(suggestedUsers())) }
                return .http(status: 200, body: data([
                    userJSON(id: author, name: "Fixture Author"),
                    userJSON(id: SDKFixtures.pubky, name: "Satoshi"),
                ]))
            }
            if path.hasSuffix("/v0/files/by_ids") {
                return .http(status: 200, body: data([fileJSON()]))
            }
            if path.contains("/v0/post/") {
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
    /// What `canOpen(_:)` answers, for every URL.
    var canOpenResult = true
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

    func canOpen(_ url: URL) -> Bool {
        canOpenResult
    }

    /// Extracts the `x-success` (or other) callback Ring would open for this authorization URL.
    static func callbackURL(in authorizationURL: URL, key: String) -> URL? {
        guard let components = URLComponents(url: authorizationURL, resolvingAgainstBaseURL: false),
              let value = components.queryItems?.first(where: { $0.name == key })?.value
        else { return nil }
        return URL(string: value)
    }
}

/// `SharedPubkyKeys` over an in-memory pubky → secret map, validated like the live keychain records, and recording
/// every secret read.
final class FakeSharedPubkyKeys: SharedPubkyKeys {
    /// A keychain failure that both calls answer with, ahead of the records.
    enum Outage: Sendable {
        case locked
        case unavailable(status: Int32)
    }

    private struct State {
        var secrets: [String: String]
        var outage: Outage?
        var secretReads: [String] = []
    }

    private let state: OSAllocatedUnfairLock<State>

    /// `secrets` maps a bare pubky to its record's data; a value that is not 64 lowercase hex reads as `.malformed`.
    init(secrets: [String: String] = [:]) {
        state = OSAllocatedUnfairLock(initialState: State(secrets: secrets))
    }

    func listRingPubkys() -> SharedPubkyListing {
        state.withLock { state in
            switch state.outage {
            case .locked: .locked
            case .unavailable(let status): .unavailable(status: status)
            case nil: .pubkys(state.secrets.keys.sorted())
            }
        }
    }

    func secretKey(for pubky: String) -> SharedSecretKeyRead {
        state.withLock { state in
            state.secretReads.append(pubky)
            switch state.outage {
            case .locked: return .locked
            case .unavailable(let status): return .unavailable(status: status)
            case nil:
                guard let record = state.secrets[pubky] else { return .missing }
                return SharedSecretKey(validating: record).map { .found($0) } ?? .malformed
            }
        }
    }

    // MARK: Test controls

    var secrets: [String: String] {
        get { state.withLock { $0.secrets } }
        set { state.withLock { $0.secrets = newValue } }
    }

    var outage: Outage? {
        get { state.withLock { $0.outage } }
        set { state.withLock { $0.outage = newValue } }
    }

    /// Every pubky whose secret was asked for, in call order.
    var secretReads: [String] { state.withLock { $0.secretReads } }
}

/// Scriptable `BlobTransport`: answers from queues (then defaults), records every call, and can hold PUTs so a test
/// can act while one is in flight.
final class FakeBlobTransport: BlobTransport {
    struct PutCall: Equatable, Sendable {
        let upload: BlobUpload
        /// Only the cookie's owner is recorded, never its value.
        let cookieOwner: String
        let route: StorageRoute
        let host: String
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
    func put(_ upload: BlobUpload, cookie: SessionCookie, at storage: ResolvedStorage, progress: UploadProgress?) async throws(BlobTransportError) -> PutOutcome {
        let call = PutCall(upload: upload, cookieOwner: cookie.owner, route: storage.route, host: storage.endpoint.host)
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
        progress?(upload.byteCount, upload.byteCount)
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
