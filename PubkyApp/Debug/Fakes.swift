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
        var pendingAwaits: [CheckedContinuation<[String], Never>] = []
        var startCalls: [String] = []
        var awaitCalls = 0
        var revalidateCalls: [String] = []
        var signOutCalls: [String] = []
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
        let behavior = state.withLock { state in
            state.awaitCalls += 1
            return state.awaitBehavior
        }
        switch behavior {
        case .immediate(let response):
            return response
        case .hang:
            return await withCheckedContinuation { _ in }
        case .manual:
            return await withCheckedContinuation { continuation in
                state.withLock { $0.pendingAwaits.append(continuation) }
            }
        }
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

    // MARK: Test controls

    var startCalls: [String] { state.withLock { $0.startCalls } }
    var awaitCalls: Int { state.withLock { $0.awaitCalls } }
    var revalidateCalls: [String] { state.withLock { $0.revalidateCalls } }
    var signOutCalls: [String] { state.withLock { $0.signOutCalls } }
    var pendingAwaitCount: Int { state.withLock { $0.pendingAwaits.count } }

    func setStartResponse(_ response: [String]) { state.withLock { $0.startResponse = response } }
    func setAwaitBehavior(_ behavior: AwaitBehavior) { state.withLock { $0.awaitBehavior = behavior } }
    func setRevalidateBehavior(_ behavior: RevalidateBehavior) { state.withLock { $0.revalidateBehavior = behavior } }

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
    static let sessionSecret = "fixture-session-secret"
    static let authorizationURL =
        "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox"

    static func authorizationURLResponse(_ url: String = authorizationURL) -> [String] {
        ["false", url]
    }

    static func sessionResponse(pubky: String = pubky, sessionSecret: String = sessionSecret) -> [String] {
        ["false", "{\"pubky\":\"\(pubky)\",\"capabilities\":[\"/pub/pubky.app/:rw\"],\"session_secret\":\"\(sessionSecret)\"}"]
    }

    static func errorResponse(_ message: String) -> [String] {
        ["true", message]
    }
}

/// Scriptable `HTTPClient`.
final class FakeHTTPClient: HTTPClient {
    enum Response: Sendable {
        case http(status: Int, body: Data)
        case failure
    }

    private struct State {
        var responder: @Sendable (URLRequest) -> Response
        var requests: [URLRequest] = []
    }

    private let state: OSAllocatedUnfairLock<State>

    init(_ responder: @escaping @Sendable (URLRequest) -> Response) {
        state = OSAllocatedUnfairLock(initialState: State(responder: responder))
    }

    convenience init(status: Int, body: Data) {
        self.init { _ in .http(status: status, body: body) }
    }

    func data(for request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        let response = state.withLock { state in
            state.requests.append(request)
            return state.responder(request)
        }
        switch response {
        case .failure:
            throw URLError(.notConnectedToInternet)
        case .http(let status, let body):
            let http = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: nil)!
            return (body, http)
        }
    }

    var requests: [URLRequest] { state.withLock { $0.requests } }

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
#endif
