import Foundation

/// Product-wide sign-in policy. Values are injected so tests can shrink them; production uses
/// `AuthPolicy.production`.
struct AuthPolicy: Sendable {
    /// The 0.x public tree: legacy reads, migrator listing, and deletes of migrated objects (`APP_CAPABILITIES`).
    static let appCapabilities = "/pub/pubky.app/:rw"
    /// The social v1 public/private trees and the app's own private namespace (`SOCIAL_V1_APP_CAPABILITIES`).
    static let socialV1Capabilities = [
        "/pub/social/v1/:rw",
        "/priv/social/v1/:rw",
        "/priv/app.pubky/v1/:rw",
    ]
    /// Ordered capability list requested from Ring/Bitkit at sign-in and sign-up (web `APP_CAPABILITIES` +
    /// `SOCIAL_V1_APP_CAPABILITIES`).
    static let defaultCapabilities = ([appCapabilities] + socialV1Capabilities).joined(separator: ",")

    /// Capabilities requested from Ring/Bitkit; matches the web app's social v1 capabilities.
    var capabilities = AuthPolicy.defaultCapabilities
    /// Shown by Ring as the requesting app's name (`x-source`).
    var sourceName = "Pubky App"
    /// URL scheme this app registers for x-callback returns.
    var callbackScheme = "pubkyapp"
    /// Host of every callback URL (`pubkyapp://auth/...`).
    var callbackHost = "auth"
    /// Wall-clock budget for one attempt, measured with `ContinuousClock` so background time counts.
    var attemptTimeout: Duration = .seconds(5 * 60)
    /// How long a sign-in in progress survives the app being killed (web `PENDING_GRANT_RESUME_WINDOW_MS`).
    var pendingFlowWindow: TimeInterval = 3 * 60

    static let production = AuthPolicy()
}
