import Foundation

/// Thin, async boundary over the pubky-core-ffi free functions this app uses.
///
/// Implementations return the SDK's raw `[flag, payload]` arrays untouched; decoding lives in
/// `SDKResponseDecoder`. The live implementation owns the execution lanes; fakes exist only for
/// tests and debug fixtures.
protocol PubkySDKClient: Sendable {
    /// Starts a cookie auth flow and returns the `pubkyauth://` URL. The SDK stores the flow in a
    /// process-wide slot and starts polling the relay immediately; a later start replaces (and
    /// thereby cancels) an un-awaited flow.
    func startCookieAuthFlow(capabilities: String) async -> [String]

    /// Takes the stored flow and blocks until approval, or until the relay poller gives up after
    /// three consecutive transport failures. There is no timeout and no cancellation.
    func awaitCookieAuthApproval() async -> [String]

    /// Signs the auth token the `pubkyauth://signin` URL asks for with `secretKey`, granting exactly the URL's
    /// capabilities, and posts it, encrypted, to the URL's relay. The payload is only an acknowledgement.
    ///
    /// `url` may only ever be the URL this process just got from `startCookieAuthFlow`, re-checked to ask for this
    /// app's capabilities: this call approves whatever capabilities and relay the URL names, so a URL from anywhere
    /// else (an opened link, a pasteboard) would hand a session to whoever wrote it. Never log or keep `secretKey`.
    func approveAuthorization(url: String, secretKey: String) async -> [String]

    /// Derives the public key of a hex secret key; payload is JSON (`{"public_key": <bare z-base32>, "uri"}`). No
    /// network. Never log or keep `secretKey`.
    func publicKey(secretKey: String) async -> [String]

    /// Restores a session from its secret and asks the homeserver whether it is still valid.
    func revalidateSession(sessionSecret: String) async -> [String]

    /// Restores a session from its secret and signs it out on the homeserver.
    func signOut(sessionSecret: String) async -> [String]

    /// PUTs UTF-8 content at a `pubky://…/pub/…` URL owned by the session's user.
    func putWithSession(url: String, content: String, sessionSecret: String) async -> [String]

    /// DELETEs a `pubky://…/pub/…` URL owned by the session's user.
    func deleteWithSession(url: String, sessionSecret: String) async -> [String]

    /// Lists a public `pubky://…/pub/…/` directory; payload is a JSON array of `pubky://` URLs.
    func listPublic(url: String) async -> [String]

    /// Reads a public `pubky://…/pub/…` file; payload is its UTF-8 text (or `base64:` for binary).
    func getPublic(url: String) async -> [String]

    /// Resolves the user's `_pubky` record; payload is the homeserver's public key (bare z-base32).
    func getHomeserver(pubky: String) async -> [String]

    /// Resolves a key's signed packet; payload is JSON with its HTTPS records
    /// (`{"public_key", "https_records": [{"name", "class", "ttl", "priority", "target", "port"?, "alpn"?}], …}`).
    func resolveHttps(publicKey: String) async -> [String]
}
