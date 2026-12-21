package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.CancelToken
import app.pubky.rustadapter.ffi.CancelTokenInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Runs a crate call that takes a [CancelToken], and stops it when the calling coroutine is cancelled. The iPhone app's
 * `withCancelToken` (`PubkyApp/SDK/LiveGrantAuthClient.swift`).
 *
 * UniFFI 0.25.3 never stops the crate's work when a coroutine is cancelled: the generated call returns at once and
 * frees its Rust future, but the work the crate spawned on its own runtime runs on until it ends, unless its token is
 * cancelled. So here the call runs outside the caller's cancellation; when the caller is cancelled the token is
 * cancelled, this waits until Rust has answered, and only then is the token closed.
 *
 * - Cancelled before the call: no token is made and the crate is not called.
 * - Cancelled during the call, or after Rust answered but before the caller resumed: the caller's
 *   [CancellationException] is thrown once Rust has answered, never Rust's own answer. A value Rust returned anyway is
 *   handed to [discard], which closes it (a UniFFI object returned to a cancelled caller would otherwise leak).
 * - Not cancelled: Rust's value, or its error, as is. An `AppException.Cancelled` the caller did not cause stays that
 *   typed error.
 *
 * A cancelled caller still waits for Rust: as long as the crate takes to notice the token, or the whole call when the
 * call does not read it (the iPhone app waits the same way).
 */
internal suspend fun <T> withCancelToken(discard: (T) -> Unit = {}, call: suspend (CancelToken) -> T): T =
    withCancelToken(::CancelToken, discard, call)

/** [withCancelToken] with the token made by [newToken]: the crate's [CancelToken], or a test's stand-in. */
internal suspend fun <K, T> withCancelToken(newToken: () -> K, discard: (T) -> Unit, call: suspend (K) -> T): T
    where K : CancelTokenInterface, K : AutoCloseable {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    val token = newToken()
    try {
        // A Job of its own, not a child of the caller's: cancelling the caller must not cancel the generated call,
        // which would return at once and leave Rust running. Started in place, so the Rust future exists before the
        // first suspension. It never throws: the outcome, error included, is its result.
        val work = CoroutineScope(caller + Job()).async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { call(token) }
        }
        val outcome = try {
            work.await()
        } catch (cancelled: CancellationException) {
            // Only the caller can have been cancelled: `work` has no other way to end than with its result.
            token.cancel()
            withContext(NonCancellable) { work.await() }
        }
        // Rust has answered. Checked here as well as above: a call that answered without suspending, or a caller
        // cancelled while it resumed, reaches this line with the caller cancelled.
        if (!caller.isActive) {
            try {
                caller.ensureActive()
            } catch (cancelled: CancellationException) {
                outcome.onSuccess { value ->
                    runCatching { discard(value) }.exceptionOrNull()?.let(cancelled::addSuppressed)
                }
                throw cancelled
            }
        }
        return outcome.getOrThrow()
    } finally {
        // After Rust answered: closing the token while the crate could still read it is UniFFI's use-after-free window
        // (an object argument is not held by its call counter while it crosses).
        token.close()
    }
}
