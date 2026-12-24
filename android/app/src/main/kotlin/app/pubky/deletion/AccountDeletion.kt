package app.pubky.deletion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * "Delete Account" of one login: its sheet, and the deletion the user confirmed there. iOS `DeleteAccountModel`. On the main thread.
 *
 * It runs in [scope], which outlives the screen: a rotation or a visit to another app stops nothing. The end of the process does; the user then
 * starts again, and it goes on with what is left.
 */
class AccountDeletion(
    /** [AccountDeletionService.deleteAll]. */
    private val deleteAll: suspend (progress: (Int) -> Unit) -> Unit,
    /**
     * Runs its argument while nothing else writes a file the deletion could then have missed: a write under way ends first, and one asked
     * for meanwhile waits until the login has ended or the deletion has failed. Throws [AccountDeletionException] when one does not end in time.
     */
    private val withoutOtherWrites: suspend (suspend () -> Unit) -> Unit,
    /** The ordinary sign-out. Returns once the login has ended. */
    private val signOut: suspend () -> Unit,
    private val scope: CoroutineScope,
) {
    /** One failed deletion. Each is another, so that the same failure again is shown again. */
    class Failure

    /** Whether the sheet is asked for. */
    var isOpen by mutableStateOf(false)
        private set

    /** How much is deleted, in percent, from the confirmation until the login has ended; null while nothing runs. */
    var progress: Int? by mutableStateOf(null)
        private set

    /** Why the sheet is back at its question, until it is dismissed or tried again. */
    var failure: Failure? by mutableStateOf(null)
        private set

    val isRunning get() = progress != null

    fun open() {
        if (isRunning) return
        failure = null
        isOpen = true
    }

    /** Not while it runs. */
    fun close() {
        if (!isRunning) isOpen = false
    }

    fun dismissFailure() {
        failure = null
    }

    /** The user has confirmed. Only on the open sheet: one that slides away after Cancel takes no tap any more. */
    fun delete() {
        if (isRunning || !isOpen) return
        failure = null
        progress = 0
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var failed: AccountDeletionException? = null
            try {
                withoutOtherWrites {
                    deleteAll { progress = it }
                    // Before the other writes go on: they then find no login to write as.
                    signOut()
                }
                isOpen = false
            } catch (error: AccountDeletionException) {
                failed = error
            } finally {
                progress = null
            }
            when (failed?.reason) {
                null -> Unit
                // The app says so itself, with the screen that signs in.
                AccountDeletionException.Reason.NOT_SIGNED_IN -> isOpen = false
                else -> failure = Failure()
            }
        }
    }
}
