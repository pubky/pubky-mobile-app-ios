package app.pubky.rustadapter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * [RustObjectOwner] with a stand-in for the UniFFI object that counts its closes. Calls in flight are held open by
 * gates; the cross-thread cases start both threads at a barrier and repeat, and check the outcome every time.
 */
class RustObjectOwnerTest {
    /** A safety net, not an ordering: a test whose race goes wrong fails here instead of hanging the build. */
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private class FakeObject : AutoCloseable {
        val closes = AtomicInteger()

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private val fake = FakeObject()
    private val owner = RustObjectOwner(fake, "FakeObject")

    @Test
    fun aCallGetsTheObjectAndItsResult() {
        assertEquals(42, owner.borrow { assertTrue(it === fake); 42 })
        assertEquals(0, fake.closes.get())
    }

    @Test
    fun closeWithNoCallRunningClosesAtOnceAndOnce() {
        owner.close()
        assertEquals(1, fake.closes.get())
        owner.close()
        assertEquals(1, fake.closes.get())
    }

    @Test
    fun aCallAfterCloseIsRefusedWithoutRunning() {
        owner.close()
        try {
            owner.borrow { fail("ran after close") }
            fail("not refused")
        } catch (expected: RustObjectClosedException) {
            assertEquals("FakeObject was closed", expected.message)
        }
    }

    @Test
    fun closeDuringACallWaitsForItThenClosesOnce() = runBlocking {
        val inCall = CompletableDeferred<Unit>()
        val rustAnswers = CompletableDeferred<String>()
        val call = async {
            owner.borrow {
                inCall.complete(Unit)
                rustAnswers.await()
            }
        }
        inCall.await()
        owner.close()
        // The call in flight keeps the object open; a new one is refused.
        assertEquals(0, fake.closes.get())
        try {
            owner.borrow { fail("ran after close") }
            fail("not refused")
        } catch (expected: RustObjectClosedException) {
        }
        rustAnswers.complete("answer")
        assertEquals("answer", call.await())
        assertEquals(1, fake.closes.get())
    }

    @Test
    fun theLastOfSeveralCallsClosesIt() = runBlocking {
        val gates = List(3) { CompletableDeferred<Unit>() }
        val entered = List(3) { CompletableDeferred<Unit>() }
        val calls = gates.mapIndexed { index, gate ->
            async {
                owner.borrow {
                    entered[index].complete(Unit)
                    gate.await()
                }
            }
        }
        entered.forEach { it.await() }
        owner.close()
        gates[2].complete(Unit)
        calls[2].await()
        gates[0].complete(Unit)
        calls[0].await()
        assertEquals(0, fake.closes.get())
        gates[1].complete(Unit)
        calls[1].await()
        assertEquals(1, fake.closes.get())
    }

    @Test
    fun aCallThatThrowsStillLetsCloseClose() {
        try {
            owner.borrow { throw IllegalArgumentException("call failed") }
        } catch (expected: IllegalArgumentException) {
        }
        owner.close()
        assertEquals(1, fake.closes.get())
    }

    @Test
    fun aCallThatThrowsKeepsItsErrorWhenTheCloseAfterItFails() {
        val closeFailure = IllegalStateException("close failed")
        val failing = object : AutoCloseable {
            override fun close() = throw closeFailure
        }
        val owner = RustObjectOwner(failing, "Failing")
        val callFailure = IllegalArgumentException("call failed")
        try {
            owner.borrow {
                owner.close() // the object is closed when this call ends, and that close fails
                throw callFailure
            }
            fail("not thrown")
        } catch (error: Exception) {
            assertSame(callFailure, error)
            assertTrue(error.suppressed.contains(closeFailure))
        }
    }

    @Test
    fun closeFromTwoThreadsClosesOnce() {
        repeat(REPEATS) { round ->
            val fake = FakeObject()
            val owner = RustObjectOwner(fake, "FakeObject")
            val barrier = CyclicBarrier(2)
            val threads = List(2) { thread(isDaemon = true) { barrier.await(); owner.close() } }
            threads.forEach { it.join() }
            assertEquals("round $round", 1, fake.closes.get())
        }
    }

    @Test
    fun closeRacingTheEndOfACallClosesOnceAndOnlyAfterIt() {
        repeat(REPEATS) { round ->
            val fake = FakeObject()
            val owner = RustObjectOwner(fake, "FakeObject")
            val barrier = CyclicBarrier(2)
            val closedDuringCall = AtomicInteger()
            val caller = thread(isDaemon = true) {
                owner.borrow {
                    barrier.await()
                    closedDuringCall.set(fake.closes.get())
                }
            }
            val closer = thread(isDaemon = true) {
                barrier.await()
                owner.close()
            }
            caller.join()
            closer.join()
            assertEquals("round $round", 0, closedDuringCall.get())
            assertEquals("round $round", 1, fake.closes.get())
        }
    }

    @Test
    fun aCallRacingCloseEitherRunsBeforeTheCloseOrIsRefused() {
        repeat(REPEATS) { round ->
            val fake = FakeObject()
            val owner = RustObjectOwner(fake, "FakeObject")
            val barrier = CyclicBarrier(2)
            var sawClosedObject = false
            val caller = thread(isDaemon = true) {
                barrier.await()
                try {
                    owner.borrow { sawClosedObject = fake.closes.get() != 0 }
                } catch (expected: RustObjectClosedException) {
                    // Refused: the close came first. Either order is allowed.
                }
            }
            val closer = thread(isDaemon = true) {
                barrier.await()
                owner.close()
            }
            caller.join()
            closer.join()
            assertFalse("round $round: a call saw the closed object", sawClosedObject)
            assertEquals("round $round", 1, fake.closes.get())
        }
    }

    private companion object {
        const val REPEATS = 2_000
    }
}
