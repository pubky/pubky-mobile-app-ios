package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppException
import app.pubky.rustadapter.ffi.CancelTokenInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [withCancelToken] with a stand-in token and stand-in crate calls. Every race is staged with gates the test opens,
 * never with sleeps: `runBlocking` runs the caller, the call and the test on one thread, in the order the gates allow.
 */
class CancelTokensTest {
    /** Records what happened, in order, across the token, the stand-in crate call and the returned objects. */
    private val events = mutableListOf<String>()

    private inner class FakeToken : CancelTokenInterface, AutoCloseable {
        val cancelled = CompletableDeferred<Unit>()

        override fun cancel() {
            events += "token cancelled"
            cancelled.complete(Unit)
        }

        override fun close() {
            events += "token closed"
        }
    }

    /** Stands in for a UniFFI object the crate returns, such as an `AppSession`. */
    private inner class FakeObject : AutoCloseable {
        override fun close() {
            events += "object closed"
        }
    }

    private var tokensMade = 0

    private fun newToken(): FakeToken {
        tokensMade += 1
        return FakeToken()
    }

    private suspend fun <T> callCrate(discard: (T) -> Unit = {}, call: suspend (FakeToken) -> T): T =
        withCancelToken(::newToken, discard, call)

    /** Runs [body] in a new coroutine and returns what it threw, or fails when it returned. */
    private suspend fun thrownBy(start: CoroutineStart = CoroutineStart.DEFAULT, body: suspend () -> Unit): Throwable =
        coroutineScope {
            val thrown = CompletableDeferred<Throwable>()
            launch(start = start) {
                try {
                    body()
                    thrown.completeExceptionally(AssertionError("returned instead of throwing"))
                } catch (error: Throwable) {
                    thrown.complete(error)
                }
            }.join()
            thrown.await()
        }

    @Test
    fun aValueComesBackAndTheTokenIsClosedUncancelled() = runBlocking {
        val result = callCrate { "value" }
        assertEquals("value", result)
        assertEquals(listOf("token closed"), events)
    }

    @Test
    fun cancelledBeforeTheCallMakesNoTokenAndNoCall() = runBlocking {
        val error = thrownBy {
            currentCoroutineContext().job.cancel()
            callCrate<String> { fail("the crate was called"); "value" }
        }
        assertTrue(error is CancellationException)
        assertEquals(0, tokensMade)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun cancelledDuringTheCallCancelsTheTokenWaitsForRustThenClosesIt() = runBlocking {
        val rustAnswers = CompletableDeferred<Unit>()
        val started = CompletableDeferred<FakeToken>()
        val caller = launch {
            try {
                callCrate<String> {
                    started.complete(it)
                    rustAnswers.await()
                    events += "rust answered"
                    throw AppException.Cancelled()
                }
                fail("returned")
            } catch (error: CancellationException) {
                events += "caller cancelled"
            }
        }
        val token = started.await()
        caller.cancel()
        token.cancelled.await()
        // The caller is waiting for Rust: still running, and the token still open.
        assertFalse(caller.isCompleted)
        assertEquals(listOf("token cancelled"), events)
        rustAnswers.complete(Unit)
        caller.join()
        assertEquals(listOf("token cancelled", "rust answered", "token closed", "caller cancelled"), events)
    }

    @Test
    fun theCallerSeesItsOwnCancellationNotRustsCancelledError() = runBlocking {
        lateinit var callerJob: Job
        val error = thrownBy(CoroutineStart.UNDISPATCHED) {
            callerJob = currentCoroutineContext().job
            callCrate<String> { token ->
                callerJob.cancel()
                token.cancelled.await()
                throw AppException.Cancelled()
            }
        }
        assertTrue("got $error", error is CancellationException)
        assertFalse(error is AppException)
    }

    @Test
    fun rustsCancelledErrorWithoutCancellationStaysTyped() = runBlocking {
        val error = thrownBy { callCrate<String> { throw AppException.Cancelled() } }
        assertTrue("got $error", error is AppException.Cancelled)
        assertEquals(listOf("token closed"), events)
    }

    @Test
    fun anotherTypedErrorComesBackAsIs() = runBlocking {
        val network = AppException.Network()
        val error = thrownBy { callCrate<String> { throw network } }
        assertSame(network, error)
        assertEquals(listOf("token closed"), events)
    }

    @Test
    fun anObjectRustReturnedToACallerCancelledDuringTheCallIsClosed() = runBlocking {
        val rustAnswers = CompletableDeferred<Unit>()
        val started = CompletableDeferred<FakeToken>()
        val caller = launch {
            try {
                callCrate(FakeObject::close) {
                    started.complete(it)
                    // Rust ignores the token (or had already finished): it returns an object anyway.
                    rustAnswers.await()
                    FakeObject()
                }
                fail("returned")
            } catch (error: CancellationException) {
                events += "caller cancelled"
            }
        }
        val token = started.await()
        caller.cancel()
        token.cancelled.await()
        rustAnswers.complete(Unit)
        caller.join()
        assertEquals(listOf("token cancelled", "object closed", "token closed", "caller cancelled"), events)
    }

    @Test
    fun anObjectReturnedWithoutSuspendingToACallerCancelledMeanwhileIsClosed() = runBlocking {
        // Cancelled after Rust completed: the call answers without ever suspending, so no wait sees the cancellation.
        lateinit var callerJob: Job
        val error = thrownBy(CoroutineStart.UNDISPATCHED) {
            callerJob = currentCoroutineContext().job
            callCrate(FakeObject::close) {
                callerJob.cancel()
                FakeObject()
            }
        }
        assertTrue("got $error", error is CancellationException)
        assertEquals(listOf("object closed", "token closed"), events)
    }

    @Test
    fun aDiscardThatThrowsStillEndsInTheCancellation() = runBlocking {
        lateinit var callerJob: Job
        val broken = IllegalStateException("close failed")
        val error = thrownBy(CoroutineStart.UNDISPATCHED) {
            callerJob = currentCoroutineContext().job
            callCrate<FakeObject>({ throw broken }) {
                callerJob.cancel()
                FakeObject()
            }
        }
        assertTrue("got $error", error is CancellationException)
        assertTrue(error.suppressed.contains(broken))
        assertEquals(listOf("token closed"), events)
    }
}
