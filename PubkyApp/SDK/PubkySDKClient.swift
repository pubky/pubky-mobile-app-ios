import Foundation

/// Thin, async boundary over the pubky-core-ffi free functions this app still uses: the public reads, which need no session.
/// Authenticated calls are `GrantAuthClient` and `AuthenticatedSession`.
///
/// Implementations return the SDK's raw `[flag, payload]` arrays untouched; decoding lives in
/// `SDKResponseDecoder`. The live implementation owns the execution lane; fakes exist only for
/// tests and debug fixtures.
protocol PubkySDKClient: Sendable {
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
