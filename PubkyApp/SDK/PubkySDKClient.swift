import Foundation

/// Why a public read failed. Fixed cases: no SDK text is kept.
enum PublicReadError: Error, Equatable, Sendable {
    /// The homeserver answered 404.
    case notFound
    /// Any other HTTP status.
    case status(Int)
    /// No answer: transport, PKARR, body read.
    case unreachable
    /// The SDK refused the address or key, or a listing line.
    case invalid
}

/// Thin, async boundary over the crate's public reads, which need no session. Authenticated calls are `GrantAuthClient` and
/// `AuthenticatedSession`.
///
/// Fakes exist only for tests and debug fixtures.
protocol PubkySDKClient: Sendable {
    /// Lists a public `pubky://…/pub/…/` directory: the homeserver's default page of `pubky://` URLs, in its order.
    func listPublic(url: String) async throws(PublicReadError) -> [String]

    /// Reads a public `pubky://…/pub/…` file: its UTF-8 text (or `base64:` for binary).
    func getPublic(url: String) async throws(PublicReadError) -> String
}
