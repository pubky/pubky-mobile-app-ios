import Foundation

/// One sign-in attempt: the URL handed to Ring and the deadline after which any result is stale.
struct AuthAttempt: Identifiable, Equatable, Sendable {
    let id: UUID
    /// The SDK's `pubkyauth://` URL with x-callback parameters appended. Never log it.
    let authorizationURL: URL
    let deadline: ContinuousClock.Instant
}
