import Foundation

/// Product-wide sign-in policy. Values are injected so tests can shrink them; production uses
/// `AuthPolicy.production`.
struct AuthPolicy: Sendable {
    /// Capabilities requested from Ring; matches the web app's `CAPABILITIES`.
    var capabilities = "/pub/pubky.app/:rw"
    /// Shown by Ring as the requesting app's name (`x-source`).
    var sourceName = "Pubky App"
    /// URL scheme this app registers for x-callback returns.
    var callbackScheme = "pubkyapp"
    /// Host of every callback URL (`pubkyapp://auth/...`).
    var callbackHost = "auth"
    /// Wall-clock budget for one attempt, measured with `ContinuousClock` so background time counts.
    var attemptTimeout: Duration = .seconds(5 * 60)
    /// How many abandoned `awaitCookieAuthApproval` workers may stay blocked before sign-in is
    /// disabled for the rest of the process lifetime.
    var maxBlockedAwaits = 3

    static let production = AuthPolicy()
}
