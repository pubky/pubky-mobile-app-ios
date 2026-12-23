package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppException
import kotlinx.coroutines.CancellationException
import java.nio.charset.CharacterCodingException

/**
 * How a grant call failed: iOS `SessionCallError`, from the crate's `AppError` (`rust/pubky-app-specs-ffi/src/auth.rs`).
 * Fixed cases with no message, cause or suppressed error, so a secret, a link or a server's text cannot ride along.
 */
sealed class GrantException : Exception() {
    /** A connection failure the crate cannot say more about, or anything else that comes out of the bindings. */
    class Network : GrantException()

    /**
     * No usable discovery record for the user or the homeserver, or nobody answered the lookup. Retryable, as [Network]:
     * never a sign-out.
     */
    class RecordUnresolved : GrantException()

    /** The homeserver was found and did not answer. Retryable, as [Network]: never a sign-out. */
    class HomeserverUnreachable : GrantException()

    /** A 401 after the crate's retries. Retryable: another refresh may have replaced the bearer. Never a sign-out. */
    class Unauthorized : GrantException()

    /** The grant itself is expired, revoked or unusable. The only terminal failure. */
    class AuthRejected : GrantException()
    class Forbidden : GrantException()
    class NotFound : GrantException()
    class RateLimited : GrantException()
    class Server(val status: Int) : GrantException()

    /** The crate refused the input. Its text, which is fixed, is dropped. */
    class Invalid : GrantException()

    /** The flow or the call was cancelled in the crate. A cancelled coroutine gets its own [CancellationException]. */
    class Cancelled : GrantException()

    /** The [GrantFlow] or [GrantSession] was closed before the call began. */
    class Closed : GrantException()
}

/**
 * Has the wallet make a pubky, sign it up on [homeserver] (a bare z-base-32 key) with [inviteCode], and approve with it. The
 * code makes an account: this prints as redacted. The binding's `FlowKind.Signup` made from it does not, being generated code:
 * it is only ever the argument of the call that starts the flow, never kept, printed or logged.
 */
data class SignUpTarget(val homeserver: String, val inviteCode: String) {
    override fun toString(): String = "SignUpTarget(<redacted>)"
}

/**
 * What a sign-in asks of the wallet, and the links it opens to come back (`XCallback` in the crate). It prints as
 * redacted: the links hold the attempt's id, and whoever knows that can cancel the attempt.
 */
data class SignInRequest(
    /** A comma-separated capability list. */
    val capabilities: String,
    val clientId: String,
    val relay: String,
    /** The requesting app's name, as the wallet shows it. */
    val source: String,
    val successLink: String,
    val errorLink: String,
    val cancelLink: String,
    /** Null to sign in with a pubky the wallet already has. */
    val signUp: SignUpTarget? = null,
) {
    override fun toString(): String = "SignInRequest(<redacted>)"
}

/**
 * The crate's grant sign-in and session restore: iOS `GrantAuthClient`. Every suspending call here, and on what it
 * returns, throws [GrantException]. An interface so that tests can stand in for the crate; the app's is
 * [RustGrantClient].
 */
interface GrantClient {
    /** Starts a sign-in, or a sign-up when the request has a target for one. Its relay listener runs from now until the flow is cancelled or closed. */
    suspend fun startSignIn(request: SignInRequest): GrantFlow

    /** The flow [GrantFlow.save] gave [state] for. */
    suspend fun restoreFlow(state: String): GrantFlow

    /**
     * The session [GrantSession.exportSecret] gave [secret] for. One mint, which is also the validation:
     * [GrantException.AuthRejected] when the grant is malformed, expired or refused.
     */
    suspend fun restoreSession(secret: String): GrantSession

    /** Whether [granted] covers every scope and action of the comma-separated [required]. False for malformed input. */
    fun covers(granted: List<String>, required: String): Boolean

    /** The social v1 transform revision this build migrates to: an account whose flag says less has to be migrated. */
    fun migrationRevision(): Long
}

/** One sign-in attempt. [close] it when it is over; that waits for nothing and takes effect once running calls end. */
interface GrantFlow : AutoCloseable {
    /** The `pubkyauth://` link for the wallet. Holds the relay secret: never log it. */
    suspend fun authorizationLink(): String

    /** What [GrantClient.restoreFlow] takes back. Holds the flow's keys: encrypted storage only, never log it. */
    suspend fun save(): String

    /**
     * Waits for the wallet's approval and exchanges it for a session. Once, and until [cancel]. A session that arrives
     * for a cancelled coroutine is closed without being revoked, so to end an attempt call [cancel] and let this return.
     */
    suspend fun approve(): GrantSession

    /** Stops the flow, and an [approve] waiting on it, which then throws [GrantException.Cancelled]. */
    suspend fun cancel()
}

/** A grant session in memory. [close] frees it once running calls end; it does not sign out. */
interface GrantSession : AutoCloseable {
    /** The signed-in user (bare z-base32). */
    val pubky: String

    /** The capabilities granted, one entry each. */
    val capabilities: List<String>

    /** What [GrantClient.restoreSession] takes back. A credential: encrypted storage only, never log it. */
    suspend fun exportSecret(): String

    /** Revokes the grant on the homeserver. */
    suspend fun signOut()

    /** A UTF-8 file of the user's under `/pub/` or `/priv/`, by its `pubky://` URL. Null when there is none (404 only). */
    suspend fun getText(url: String): String?

    /**
     * Everything under a directory of the user's ([url] ends in `/`), as `pubky://` URLs in the homeserver's order. Empty
     * when there is no such directory. It is all of it or a [GrantException]: never the pages read before a failure.
     */
    suspend fun listAll(url: String): List<String>

    /**
     * Stores [text] as a UTF-8 file of the user's, by its `pubky://` URL, over whatever is there. After any failure, a
     * cancellation included, the file may have been stored all the same: only its answer was lost. Sending the same text to
     * the same URL again is always safe.
     */
    suspend fun putText(url: String, text: String)

    /**
     * Whether the user has a file at this `pubky://` URL. False only when the homeserver says that there is none (404 or 410); every
     * other answer, and none, is a [GrantException].
     */
    suspend fun exists(url: String): Boolean

    /**
     * Stores the file at [filePath] as the user's, by its `pubky://` URL, over whatever is there. The crate streams it from disk: no
     * copy of it is ever in the JVM. A failure leaves as much open as one of [putText]. [GrantException.NotFound] can also mean that
     * there is no whole file at [filePath].
     */
    suspend fun putFile(url: String, filePath: String)

    /**
     * Deletes a file of the user's, by its `pubky://` URL. [GrantException.NotFound] when there is none, which is also what
     * a second try gets when the first one's answer was lost.
     */
    suspend fun delete(url: String)

    /** The revision the account's migration flag records: null when there is none, 0 when it cannot be understood. */
    suspend fun readMigrationFlag(): Long?

    /** Whether the account has anything in the 0.x layout. */
    suspend fun hasLegacySocialData(): Boolean

    /**
     * Copies the account's 0.x data to social v1, and marks it as migrated last. It can be stopped and run again: a run
     * skips what it finds in social v1 already. With [stopOnLegacyData] it only marks an account that has nothing to
     * copy, and otherwise writes nothing ([MigrationOutcome.LegacyDataFound]).
     *
     * [onProgress] is called in order, on a thread of the crate's, and must return at once: the run waits for it. What it
     * throws is dropped. A cancelled caller gets its cancellation once the crate has stopped, and no progress after that.
     */
    suspend fun runSocialV1Migration(stopOnLegacyData: Boolean, onProgress: (MigrationProgress) -> Unit): MigrationReport
}

/** How many entries a page of [listAllPages] asks for, as on iOS. Homeservers allow up to 1000. */
internal const val LIST_PAGE_LIMIT = 500

/**
 * Reads a listing page by page, each from the last entry of the one before: iOS `listAll`. As there, a page shorter than
 * [LIST_PAGE_LIMIT] is the last one.
 *
 * iOS returns what it has when a later page is a 404 or a cursor comes back a second time. Here both are failures, because
 * the caller could not tell such a list from a complete one.
 */
internal suspend fun listAllPages(page: suspend (cursor: String?) -> List<String>): List<String> {
    val entries = mutableListOf<String>()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    while (true) {
        val next = try {
            page(cursor)
        } catch (missing: AppException.NotFound) {
            if (cursor == null) return emptyList()
            throw missing
        }
        entries += next
        if (next.size < LIST_PAGE_LIMIT) return entries
        cursor = next.last()
        if (!cursors.add(cursor)) throw AppException.Network()
    }
}

/** Runs a crate call and lets only [GrantException] and the caller's own cancellation out. */
internal inline fun <T> grantCall(call: () -> T): T = try {
    call()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    throw grantException(error)
}

internal fun grantException(error: Exception): GrantException = when (error) {
    is AppException.Network -> GrantException.Network()
    is AppException.RecordUnresolved -> GrantException.RecordUnresolved()
    is AppException.HomeserverUnreachable -> GrantException.HomeserverUnreachable()
    is AppException.Unauthorized -> GrantException.Unauthorized()
    is AppException.AuthRejected -> GrantException.AuthRejected()
    is AppException.Forbidden -> GrantException.Forbidden()
    is AppException.NotFound -> GrantException.NotFound()
    is AppException.RateLimited -> GrantException.RateLimited()
    is AppException.Server -> GrantException.Server(error.status.toInt())
    is AppException.Validation -> GrantException.Invalid()
    is AppException.Cancelled -> GrantException.Cancelled()
    is RustObjectClosedException -> GrantException.Closed()
    // A string that is not valid Unicode never reaches Rust.
    is CharacterCodingException -> GrantException.Invalid()
    else -> GrantException.Network()
}
