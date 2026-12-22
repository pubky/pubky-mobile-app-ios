import Foundation

/// How an authenticated call ended, from the crate's `AppError` (`rust/pubky-app-specs-ffi/src/auth.rs`). Fixed cases only,
/// so a secret, a URL or a server's own text cannot ride along.
enum SessionCallError: Error, Equatable, Sendable {
    /// No session for this owner, or the login it was pinned to has ended.
    case notSignedIn
    /// A connection failure the crate cannot say more about.
    case network
    /// No usable discovery record for the user or the homeserver, or nobody answered the lookup. Retryable, as `network`.
    case recordUnresolved
    /// The homeserver was found and did not answer. Retryable, as `network`.
    case homeserverUnreachable
    /// A 401 after the crate's retries. Retryable: another refresh may have replaced the bearer in flight. Never a sign-out.
    case unauthorized
    /// The grant itself is expired, revoked or unusable. The only terminal failure.
    case authRejected
    case forbidden
    case notFound
    case rateLimited
    case server(status: Int)
    /// Fixed text from the crate.
    case validation(String)
    case cancelled
}

/// A held grant session, in app types. `SessionHolder` keeps the one the signed-in user has; nothing else stores one.
/// Every method throws `SessionCallError`, or a fake's own error in tests.
protocol AuthenticatedSession: Sendable {
    /// The signed-in user (bare z-base32).
    var pubky: String { get }
    /// The capability entries granted to this session (e.g. `["/pub/pubky.app/:rw", ...]`).
    var capabilities: [String] { get }
    /// The key (bare z-base32) of the homeserver that issued the session, which every owned request goes to. A public
    /// key, not a secret. Read only by the Debug network diagnostics screen; nil when a fake does not say.
    var homeserver: String? { get }
    /// What `GrantAuthClient.restoreSession` takes back. A bearer-equivalent secret: Keychain only.
    func exportSecret() async throws -> String
    /// PUT of UTF-8 content at a `pubky://…/pub/…` or `/priv/…` path of the session's own user.
    func putText(path: String, text: String) async throws
    /// Authenticated GET of a UTF-8 file under `/pub/…` or `/priv/…`; `nil` on a 404 only (a 410 is `.server(status: 410)`).
    func getText(path: String) async throws -> String?
    /// Authenticated directory listing (`path` ends in `/`), returning `pubky://` URLs; empty on 404.
    func list(path: String, cursor: String?, limit: UInt16?, reverse: Bool, shallow: Bool) async throws -> [String]
    /// Authenticated `HEAD` existence check under `/pub/…` or `/priv/…`.
    func exists(path: String) async throws -> Bool
    /// Streamed PUT of a local file; the crate has the watchdog and the retries.
    func putFile(path: String, fileURL: URL) async throws
    func delete(path: String) async throws
    /// Revokes the grant on the homeserver.
    func signOut() async throws
    /// Reads `/priv/social/v1/_migrated.json` (nil on 404, 0 if malformed, else `transform_rev`).
    func readMigrationFlag() async throws -> UInt32?
    /// Whether `/pub/pubky.app/` has any entries (bounded 1-entry LIST).
    func hasLegacySocialData() async throws -> Bool
    /// Runs the 0.x → social v1 migration engine over this session.
    func runSocialV1Migration(
        stopOnLegacyData: Bool,
        onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void
    ) async throws -> SocialMigrationReport
}

extension AuthenticatedSession {
    var homeserver: String? { nil }

    /// Lists every entry under `path` (ending in `/`) across cursor pages. Returns `[]` on 404.
    func listAll(path: String, limit: UInt16 = 500, reverse: Bool = false, shallow: Bool = false) async throws -> [String] {
        var results: [String] = []
        var cursor: String?
        var seenCursors: Set<String> = []
        while true {
            let page: [String]
            do {
                page = try await list(path: path, cursor: cursor, limit: limit, reverse: reverse, shallow: shallow)
            } catch SessionCallError.notFound {
                break
            }
            if page.isEmpty { break }
            results.append(contentsOf: page)
            if page.count < Int(limit) { break }
            guard let last = page.last, seenCursors.insert(last).inserted else { break }
            cursor = last
        }
        return results
    }
}

/// One sign-in or sign-up attempt (the crate's `GrantAuthFlow`). The relay listener runs from the moment it exists.
protocol GrantFlowHandle: Sendable {
    /// The `pubkyauth://` link for Ring. Holds the relay secret, and for a sign-up the invite: never log it.
    func authorizationURL() async throws -> URL
    /// Local state for `GrantAuthClient.restoreFlow`. Holds the client and relay keys: Keychain only.
    func save() async throws -> String
    /// Waits for approval and exchanges the grant. Cancelling the calling task, or `cancel()`, stops it.
    func approve() async throws -> any AuthenticatedSession
    /// Stops the flow, and any `approve` waiting on it.
    func cancel() async
}

enum GrantFlowKind: Equatable, Sendable {
    case signIn
    case signUp(SignupInvite)
}

/// Starting and restoring what `AuthenticatedSession` and `GrantFlowHandle` wrap. The public reads are on `PubkySDKClient`.
protocol GrantAuthClient: Sendable {
    func startFlow(capabilities: String, kind: GrantFlowKind, clientID: String, relay: String, callbacks: XCallbackURLBuilder.Callbacks) async throws -> any GrantFlowHandle
    func restoreFlow(state: String) async throws -> any GrantFlowHandle
    /// One mint, which is also the validation. `.authRejected` when the stored grant is malformed, expired or refused.
    func restoreSession(secret: String) async throws -> any AuthenticatedSession
    /// Migration only: revokes a stored cookie session, best effort, with a short bound in the crate. Cookies are never used.
    func revokeLegacyCookie(secret: String) async throws
}
