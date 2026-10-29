import Foundation

/// One sign-in attempt: the URL handed to Ring and the deadline after which any result is stale.
struct AuthAttempt: Identifiable, Equatable, Sendable {
    let id: UUID
    /// The SDK's `pubkyauth://` URL (a sign-up link carries the invite code) with x-callback parameters appended; for a
    /// local approval, the bare SDK URL this app signs itself. Never log it.
    let authorizationURL: URL
    let deadline: ContinuousClock.Instant
    /// Ring was asked to create and sign up a pubky (a sign-up link), not to sign one in.
    let isSignUp: Bool
    /// The app approved the URL itself with a key Ring shares through the keychain; nothing was sent to Ring.
    let isLocalApproval: Bool
}
