package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.CancelToken
import app.pubky.rustadapter.ffi.CancelTokenInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Runs a crate call that takes a [CancelToken], and stops it when the calling coroutine is cancelled.
 *
 * UniFFI 0.25.3 never stops the crate's work when a coroutine is cancelled: the generated call returns at once and
 * frees its Rust future, but the work the crate spawned on its own runtime runs on until it ends, unless its token is
 * cancelled. So here the call runs outside the caller's cancellation; when the caller is cancelled the token is
 * cancelled, this waits until Rust has answered, and only then is the token closed.
 *
 * - Cancelled before the call: no token is made and the crate is not called.
 * - Cancelled during the call, or after Rust answered but before the caller resumed: the caller's
 *   [CancellationException] is thrown once Rust has answered, never Rust's own answer. A value Rust returned anyway is
 *   handed to [discard], which closes it (a UniFFI object returned to a cancelled caller would otherwise leak). A
 *   failure to cancel the token, or of [discard], is added to that exception as suppressed.
 * - Not cancelled: Rust's value, or its error, as is. An `AppException.Cancelled` the caller did not cause stays that
 *   typed error.
 * - Closing the token never hides an error already being thrown: a failure to close is added to it as suppressed, as
 *   Kotlin's `use` does.
 *
 * [call] starts on the caller's thread and, after its first suspension, resumes on [Dispatchers.Default], never on
 * the caller's dispatcher: a dispatcher whose executor refuses a task cancels the coroutine it was resuming, which
 * would end the call while Rust still runs. The wait for Rust survives that refusal too. A cancelled caller still waits
 * for Rust: as long as the crate takes to notice the token, or the whole call when the call does not read it.
 *
 * The iPhone app's `withCancelToken` (`PubkyApp/SDK/LiveGrantAuthClient.swift`) also cancels the token when its task is
 * cancelled and waits for Rust. Unlike it, this checks for cancellation before the call (the iPhone app calls the crate
 * with a token already cancelled), puts the caller's cancellation before Rust's answer, and discards a value returned
 * to a cancelled caller; the iPhone app returns Rust's answer and maps errors to `SessionCallError`.
 */
internal suspend fun <T> withCancelToken(discard: (T) -> Unit = {}, call: suspend (CancelToken) -> T): T =
    withCancelToken(::CancelToken, discard, call)

/** [withCancelToken] with the token made by [newToken]: the crate's [CancelToken], or a test's stand-in. */
internal suspend fun <K, T> withCancelToken(newToken: () -> K, discard: (T) -> Unit, call: suspend (K) -> T): T
    where K : CancelTokenInterface, K : AutoCloseable {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    val token = newToken()
    var failure: Throwable? = null
    try {
        // A Job of its own, not a child of the caller's, and Dispatchers.Default, not the caller's dispatcher: nothing
        // but its own end may finish the generated call, which on cancellation would return at once and leave Rust
        // running. Started in place, so the Rust future exists before the first suspension. It never throws: the
        // outcome, error included, is stored before it ends.
        val answer = Answer<T>()
        val work = CoroutineScope(Dispatchers.Default + Job()).launch(start = CoroutineStart.UNDISPATCHED) {
            answer.outcome = runCatching { call(token) }
        }
        val suppressed = mutableListOf<Throwable>()
        try {
            work.join()
        } catch (cancelled: CancellationException) {
            // The caller was cancelled (nothing cancels `work`); join throws so even when `work` had already ended,
            // and then there is nothing to cancel. Rust is waited for whatever cancel() does.
            if (!work.isCompleted) runCatching { token.cancel() }.exceptionOrNull()?.let(suppressed::add)
        }
        // Until `work` has really ended. A dispatcher that refuses to resume this wait cancels the wait's own job,
        // which makes it throw however the wait ended: then it waits again. It throws only on resumption, so this
        // never spins.
        while (!work.isCompleted) {
            try {
                withContext(NonCancellable) { work.join() }
            } catch (refused: CancellationException) {
                // Checked again above.
            }
        }
        val outcome = checkNotNull(answer.outcome)
        // Rust has answered. Checked here as well as above: a call that answered without suspending, or a caller
        // cancelled while it resumed, reaches this line with the caller cancelled.
        if (!caller.isActive) {
            try {
                caller.ensureActive()
            } catch (cancelled: CancellationException) {
                outcome.onSuccess { value -> runCatching { discard(value) }.exceptionOrNull()?.let(suppressed::add) }
                suppressed.forEach(cancelled::addSuppressed)
                throw cancelled
            }
        }
        return outcome.getOrThrow()
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        // After Rust answered: closing the token while the crate could still read it is UniFFI's use-after-free window
        // (an object argument is not held by its call counter while it crosses).
        token.closeAfter(failure)
    }
}

/** What the call answered: set by the call's own coroutine before it ends, read once it has ended. */
private class Answer<T> {
    @Volatile
    var outcome: Result<T>? = null
}

/** Closes this as Kotlin's `use` does: a failure to close never replaces [failure], it is added to it as suppressed. */
internal fun AutoCloseable.closeAfter(failure: Throwable?) {
    if (failure == null) {
        close()
    } else {
        try {
            close()
        } catch (closeFailure: Throwable) {
            failure.addSuppressed(closeFailure)
        }
    }
}
