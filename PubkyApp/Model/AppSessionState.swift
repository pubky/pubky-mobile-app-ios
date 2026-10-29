import Foundation

/// Why the signed-out screen shows a notice. Copy is static; nothing user- or Ring-provided is
/// interpolated.
enum SignInNotice: Equatable, Sendable {
    case cancelled
    case expired
    case ringDeclined(RingErrorCode)
    /// `UIApplication.open` returned false: Ring is not installed or the scheme is blocked.
    case ringUnavailable
    /// The SDK reported an error while starting or awaiting the flow.
    case sdkFailed
    /// The session could not be written to the Keychain; it was revoked.
    case persistenceFailed
    /// A well-formed callback arrived for an attempt that is no longer live.
    case staleCallback
    /// The key Pubky Ring shares for the pubky could not be read or used (missing, malformed, locked, or not the pubky's).
    case ringKeyUnreadable
    /// The pubky Ring shares has no homeserver yet.
    case ringKeyNotSignedUp
}

enum ProfileState: Equatable, Sendable {
    case loading
    case loaded(UserProfile)
    case notFound
    case failed
}

enum AppSessionState: Equatable, Sendable {
    /// Before `start()` has run.
    case launching
    case signedOut(notice: SignInNotice?)
    /// `startCookieAuthFlow` in progress.
    case starting
    /// Ring has the URL. `awaiting` is true once `awaitCookieAuthApproval` has been called.
    case waitingForRing(AuthAttempt, awaiting: Bool)
    /// Signing in with the key Pubky Ring shares for `pubky` through the keychain; Ring is not opened.
    case signingInWithRing(pubky: String)
    /// The blocked-worker cap is reached; sign-in is disabled until a worker returns or the app
    /// is relaunched.
    case finishingPrevious
    case restoring
    /// Credentials kept. Offers Retry and Sign Out.
    case restoreFailed(message: String)
    /// A stored record this build cannot read. Offers Sign Out only.
    case unsupportedSession
    case authenticated(pubky: String, profile: ProfileState)
    /// Signed in, but the homeserver has no `profile.json` for this pubky (web `NEEDS_PROFILE_CREATION`): the onboarding
    /// runs, and starts again at every launch until the first profile is saved.
    case onboarding(pubky: String)
}
