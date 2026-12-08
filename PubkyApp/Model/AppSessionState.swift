import Foundation

/// Why the signed-out screen shows a notice. Copy is static; nothing user- or signer-provided is
/// interpolated.
enum SignInNotice: Equatable, Sendable {
    case cancelled
    case expired
    case ringDeclined(RingErrorCode)
    /// `UIApplication.open` returned false: Ring is not installed or the scheme is blocked.
    case ringUnavailable
    /// The same for Bitkit. There is no store link: the web has none on sign-in.
    case bitkitUnavailable
    /// The flow could not be started, or failed while waiting for approval.
    case sdkFailed
    /// The session could not be written to the Keychain; it was revoked.
    case persistenceFailed
    /// A well-formed callback arrived for an attempt that is no longer live.
    case staleCallback
    /// The account moved to the social v1 data layout on pubky.app, which this build cannot write: it was signed out
    /// (`AppSessionModel.signOutMigrated`).
    case migratedOnWeb
    /// A saved grant restored without the capabilities this build requires (e.g. a pre-social-v1 grant from an earlier
    /// build): it was cleared and revoked so the user can sign in again and approve the updated scopes.
    case permissionsUpgradeRequired
    /// A fresh sign-in or sign-up approval did not include all capabilities requested by the app (trimmed scopes or an
    /// outdated signer): it was revoked and not persisted.
    case insufficientPermissions
}

extension SignInNotice {
    /// Adapted from the web's `SIGNING_OUT_COPY` (`SocialMigration.tsx`).
    static let migratedOnWebMessage = "Pubky.app moved to a new data format that this app does not support yet, so you were signed out. Your account and posts are safe; keep using them on pubky.app until the next app update."
    static let permissionsUpgradeMessage = "Pubky needs updated permissions for the new data format, so you were signed out. Sign in again to approve them."
    static let insufficientPermissionsMessage = "Pubky needs all requested permissions to sign in. Make sure Pubky Ring or Bitkit is up to date and approve all permissions when you try again."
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
    /// The grant flow is being started.
    case starting
    /// Ring has the URL and the flow is waiting for its approval. `awaiting` is true once Ring is back (a callback, or the
    /// user returning to the app), when the screen says the sign-in is finishing.
    case waitingForRing(AuthAttempt, awaiting: Bool)
    case restoring
    /// Credentials kept. Offers Retry and Sign Out.
    case restoreFailed(message: String)
    /// A stored record this build cannot read. Offers Sign Out only.
    case unsupportedSession
    /// Blocking social v1 migration gate (ADR-0026): runs before `SessionHolder.install(session)`.
    case migrating(SocialMigrationModel)
    case authenticated(pubky: String, profile: ProfileState)
    /// Signed in, but the homeserver has no `profile.json` for this pubky (web `NEEDS_PROFILE_CREATION`): the onboarding
    /// runs, and starts again at every launch until the first profile is saved.
    case onboarding(pubky: String)

    static func == (lhs: AppSessionState, rhs: AppSessionState) -> Bool {
        switch (lhs, rhs) {
        case (.launching, .launching), (.starting, .starting), (.restoring, .restoring), (.unsupportedSession, .unsupportedSession):
            return true
        case (.signedOut(let l), .signedOut(let r)): return l == r
        case (.waitingForRing(let la, let lw), .waitingForRing(let ra, let rw)): return la == ra && lw == rw
        case (.restoreFailed(let l), .restoreFailed(let r)): return l == r
        case (.migrating(let l), .migrating(let r)): return l === r
        case (.authenticated(let lp, let lpr), .authenticated(let rp, let rpr)): return lp == rp && lpr == rpr
        case (.onboarding(let l), .onboarding(let r)): return l == r
        default: return false
        }
    }
}
