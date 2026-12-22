package app.pubky.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class AuthCallbackInboxTest {
    private val pending = UUID.randomUUID()
    private val inbox = AuthCallbackInbox()
    private val more = AuthCallbackInbox.CAPACITY + 5

    private fun flood() = repeat(more) { inbox.offer(AuthCallback.Success(UUID.randomUUID())) }

    /** What a collector that starts now is given. */
    private fun TestScope.collected(): List<AuthCallback> {
        val seen = mutableListOf<AuthCallback>()
        backgroundScope.launch { inbox.callbacks.collect(seen::add) }
        runCurrent()
        return seen
    }

    @Test
    fun othersCannotPushOutThePendingAttemptsCancelWhileNothingCollects() = runTest {
        inbox.setPending(pending)
        flood()
        inbox.offer(AuthCallback.Cancel(pending))
        flood()
        assertEquals(listOf(AuthCallback.Cancel(pending)), collected())
    }

    @Test
    fun theCallbackThatStartedTheAppWaitsForTheLaunchToDecide() = runTest {
        inbox.offer(AuthCallback.Cancel(pending))
        flood()
        val seen = collected()
        assertEquals("nothing before the decision", emptyList<AuthCallback>(), seen)

        inbox.setPending(pending)
        runCurrent()
        assertEquals(listOf(AuthCallback.Cancel(pending)), seen)
    }

    @Test
    fun withNothingPendingOneStaleCallbackIsKept() = runTest {
        inbox.setPending(null)
        flood()
        assertEquals(1, collected().size)
    }

    @Test
    fun aNewAttemptDropsWhatWaitedForTheLastOne() = runTest {
        inbox.setPending(pending)
        inbox.offer(AuthCallback.Cancel(pending))
        inbox.setPending(UUID.randomUUID())
        assertEquals(emptyList<AuthCallback>(), collected())
    }

    @Test
    fun anAttemptsCallbacksArriveOnceAndInOrder() = runTest {
        inbox.setPending(pending)
        repeat(more) { inbox.offer(AuthCallback.Success(pending)) }
        inbox.offer(AuthCallback.Error(pending, RingErrorCode.AUTH_FAILED))
        assertEquals(
            listOf(AuthCallback.Success(pending), AuthCallback.Error(pending, RingErrorCode.AUTH_FAILED)),
            collected(),
        )
    }
}
