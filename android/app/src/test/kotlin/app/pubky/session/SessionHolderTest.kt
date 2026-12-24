package app.pubky.session

import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionHolderTest {
    private val rejected = mutableListOf<SessionLogin>()
    private val holder = SessionHolder().apply { onRejected = { rejected += it } }

    private suspend inline fun <reified E : Exception> assertFails(call: () -> Unit) {
        try {
            call()
        } catch (error: Exception) {
            assertTrue("got $error", error is E)
            return
        }
        fail("did not fail")
    }

    @Test
    fun aCallRunsOnTheSessionOfItsLogin() = runTest {
        val session = FakeSession()
        val login = holder.install(session)
        assertEquals(PUBKY, login.owner)
        assertSame(session, holder.perform(login) { it })
    }

    @Test
    fun aCallPinnedToAnEarlierLoginDoesNotRun() = runTest {
        val first = holder.install(FakeSession())
        holder.drop()
        assertFails<NotSignedInException> { holder.perform(first) { fail("ran signed out") } }

        val second = holder.install(FakeSession())
        assertNotEquals("the same pubky again is another login", first, second)
        assertFails<NotSignedInException> { holder.perform(first) { fail("ran as a later login") } }
    }

    @Test
    fun aRefusedGrantEndsTheCurrentLogin() = runTest {
        val session = FakeSession()
        val login = holder.install(session)
        assertFails<GrantException.AuthRejected> { holder.perform(login) { throw GrantException.AuthRejected() } }
        assertEquals(listOf(login), rejected)
        assertTrue(session.closed)
        assertNull(holder.drop())
    }

    @Test
    fun everyOtherFailureKeepsTheSession() = runTest {
        val login = holder.install(FakeSession())
        val failures = listOf(
            GrantException.Network(), GrantException.Unauthorized(), GrantException.Forbidden(), GrantException.NotFound(),
            GrantException.RateLimited(), GrantException.Server(500), GrantException.Invalid(), GrantException.Cancelled(),
            GrantException.RecordUnresolved(), GrantException.HomeserverUnreachable(),
        )
        for (failure in failures) {
            assertFails<GrantException> { holder.perform(login) { throw failure } }
            holder.perform(login) { }
        }
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun aLateRefusalOfAnEarlierLoginLeavesTheLaterOne() = runTest {
        val gate = CompletableDeferred<Unit>()
        val first = holder.install(FakeSession())
        val call = async {
            runCatching {
                holder.perform(first) {
                    gate.await()
                    throw GrantException.AuthRejected()
                }
            }
        }
        runCurrent()
        holder.drop()
        val later = FakeSession()
        val second = holder.install(later)
        gate.complete(Unit)

        assertTrue(call.await().exceptionOrNull() is GrantException.AuthRejected)
        assertTrue(rejected.isEmpty())
        assertFalse(later.closed)
        holder.perform(second) { }
    }

    @Test
    fun aSessionClosedUnderACallIsNotSignedIn() = runTest {
        val login = holder.install(FakeSession())
        assertFails<NotSignedInException> { holder.perform(login) { throw GrantException.Closed() } }
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun droppingHandsTheSessionBackOpenAndReplacingClosesIt() {
        val first = FakeSession()
        holder.install(first)
        assertSame(first, holder.drop())
        assertFalse("still to be revoked", first.closed)
        assertNull(holder.drop())

        val second = FakeSession()
        holder.install(second)
        holder.install(FakeSession())
        assertTrue(second.closed)
    }

    @Test
    fun aPrintedLoginNamesNobody() = assertEquals("SessionLogin(<redacted>)", SessionLogin("synthetic-pubky", 1).toString())
}
