package app.pubky.account

import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.WalletOpenOutcome
import app.pubky.migration.MigrationStage
import app.pubky.session.SessionLogin
import java.util.UUID

/**
 * Where the app stands with its account: iOS `AppSessionState`, for a screen to draw. No case holds copy, a link or a
 * secret.
 */
sealed interface AccountState {
    /** [AccountEngine.start] has not run. */
    data object Launching : AccountState

    /** The saved session is being read and checked, or an approved sign-in saved and checked, up to its profile. */
    data object Restoring : AccountState

    data class SignedOut(val notice: SignInNotice? = null) : AccountState

    /** The sign-in is being started; no wallet has been opened. */
    data object Starting : AccountState

    /**
     * A wallet has the request. [finishing] is true once Ring is back (its callback, or the user returning by hand) and
     * for a sign-in picked up after the app was killed. [signer] is null for that one: the saved record does not say.
     * [isSignUp]: the wallet was asked to make the pubky first.
     */
    data class WaitingForWallet(
        val attempt: UUID,
        val signer: AuthSigner?,
        val finishing: Boolean,
        val isSignUp: Boolean = false,
    ) : AccountState

    /** Nothing was deleted. [AccountEngine.retryRestore] and [AccountEngine.signOut] are possible. */
    data class RestoreFailed(val reason: RestoreFailure) : AccountState

    /** A saved session that can never be used. Left as it is; only [AccountEngine.signOut] is possible. */
    data class UnusableSession(val reason: UnusableReason) : AccountState

    /**
     * The session is saved and valid, and the account has to be migrated to social v1 before it can be used. Not signed
     * in. The user's answers are [AccountEngine.startMigration], [AccountEngine.retryMigration],
     * [AccountEngine.acknowledgeMigrationSummary] and [AccountEngine.signOutFromMigration].
     */
    data class Migrating(val pubky: String, val stage: MigrationStage) : AccountState {
        override fun toString(): String = "Migrating(<redacted>, $stage)"
    }

    /**
     * The session is valid and migrated, and the homeserver has no `profile.json` for its account: iOS `onboarding`. The
     * session is in the holder, and what creates the profile runs as [login]. [AccountEngine.finishOnboarding] goes on,
     * [AccountEngine.retryRestore] looks again, [AccountEngine.signOut] leaves.
     */
    data class ProfileMissing(val login: SessionLogin) : AccountState

    /** The session is in the holder and its profile exists; authenticated calls run as [login]. */
    data class SignedIn(val login: SessionLogin) : AccountState
}

/** Why the signed-out screen has something to say: iOS `SignInNotice`. */
sealed interface SignInNotice {
    data object Cancelled : SignInNotice

    /** A sign-in took too long, or the grant was refused while the account was being migrated. One case, as on iOS. */
    data object Expired : SignInNotice

    /** Ring said it could not approve. */
    data class WalletDeclined(val code: RingErrorCode) : SignInNotice

    /** [outcome] is never [WalletOpenOutcome.OPENED]. */
    data class WalletNotOpened(val signer: AuthSigner, val outcome: WalletOpenOutcome) : SignInNotice

    /** The sign-in could not be started or saved, or failed while it waited for the approval. */
    data object Failed : SignInNotice

    /** The approved session could not be saved; it was revoked. */
    data object SessionNotSaved : SignInNotice

    /** A callback came for a sign-in that is no longer waiting. */
    data object StaleCallback : SignInNotice

    /** The saved session lacks permissions this build needs, so it was cleared and revoked. */
    data object PermissionsUpgradeRequired : SignInNotice

    /** The wallet approved less than was asked, so the approval was revoked and not saved. */
    data object InsufficientPermissions : SignInNotice
}

enum class RestoreFailure {
    /** The saved session cannot be read right now. It may stay so: what to offer then is an open product question. */
    SESSION_STORE_UNAVAILABLE,

    /**
     * There is no saved session, and a pending sign-in cannot be read or resumed right now. Its record is kept: a retry
     * resumes it, or deletes it once its time has passed.
     */
    PENDING_SIGN_IN_UNAVAILABLE,
    HOMESERVER_UNREACHABLE,

    /** The homeserver answered, and neither accepted nor refused the session. */
    SESSION_NOT_CHECKED,

    /** Whether the account is migrated to social v1 could not be found out. */
    MIGRATION_NOT_CHECKED,

    /** Whether the account has a profile could not be found out. Its session is held. */
    PROFILE_NOT_CHECKED,

    /** As [PROFILE_NOT_CHECKED], and the read has not ended yet: a retry waits for the same one. */
    PROFILE_CHECK_TIMED_OUT,
}

enum class UnusableReason {
    /** Written by a build this one does not understand. */
    UNSUPPORTED,

    /** Its key is gone from the Android Keystore. */
    KEY_LOST,
    DAMAGED,
}
