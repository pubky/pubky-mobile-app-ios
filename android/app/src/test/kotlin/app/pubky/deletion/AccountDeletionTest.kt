package app.pubky.deletion

import app.pubky.deletion.AccountDeletionException.Reason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `DeleteAccountModelTests`: what the sheet shows and takes. What it is joined to is `AccountDeletionGraphTest`'s. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountDeletionTest {
    private inner class Rig(test: TestScope) {
        val events = mutableListOf<String>()
        var gate = CompletableDeferred<Unit>()
        var tell: (Int) -> Unit = {}
        var signOutGate: CompletableDeferred<Unit>? = null
        val deletion = AccountDeletion(
            deleteAll = {
                events += "delete"
                tell = it
                gate.await()
            },
            withoutOtherWrites = {
                events += "hold"
                try {
                    it()
                } finally {
                    events += "release"
                }
            },
            signOut = {
                events += "sign out"
                signOutGate?.await()
            },
            CoroutineScope(test.backgroundScope.coroutineContext + UnconfinedTestDispatcher(test.testScheduler)),
        )

        fun fail(reason: Reason) {
            val failing = gate
            gate = CompletableDeferred()
            failing.completeExceptionally(AccountDeletionException(reason))
        }
    }

    private fun onRig(body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this)) }

    @Test
    fun onlyTheOpenSheetDeletes() = onRig { rig ->
        rig.deletion.delete()
        rig.deletion.open()
        rig.deletion.close()
        // The sheet still slides away.
        rig.deletion.delete()
        assertFalse(rig.deletion.isOpen || rig.deletion.isRunning)
        assertEquals(emptyList<String>(), rig.events)
    }

    @Test
    fun itSignsOutAfterTheLastFileAndBeforeOtherWritesGoOn() = onRig { rig ->
        val signedOut = CompletableDeferred<Unit>().also { rig.signOutGate = it }
        rig.deletion.open()
        rig.deletion.delete()
        assertEquals(0, rig.deletion.progress)
        rig.tell(63)
        assertEquals(63, rig.deletion.progress)
        assertEquals(listOf("hold", "delete"), rig.events)

        rig.tell(100)
        rig.gate.complete(Unit)
        assertEquals("busy until the login has ended", 100, rig.deletion.progress)
        assertTrue(rig.deletion.isOpen)
        assertEquals(listOf("hold", "delete", "sign out"), rig.events)

        signedOut.complete(Unit)
        assertEquals(listOf("hold", "delete", "sign out", "release"), rig.events)
        assertFalse(rig.deletion.isOpen || rig.deletion.isRunning)
    }

    @Test
    fun whileItRunsASecondTapAndEveryWayToCloseDoNothing() = onRig { rig ->
        rig.deletion.open()
        rig.deletion.delete()
        rig.tell(10)
        rig.deletion.delete()
        rig.deletion.open()
        rig.deletion.close()
        assertTrue(rig.deletion.isOpen)
        assertEquals(10, rig.deletion.progress)
        assertEquals(listOf("hold", "delete"), rig.events)
    }

    @Test
    fun aFailureIsShownWithTheQuestionUntilItIsDismissedOrTriedAgain() = onRig { rig ->
        rig.deletion.open()
        rig.deletion.delete()
        rig.tell(40)
        rig.fail(Reason.DELETE)
        val first = rig.deletion.failure
        assertNotNull(first)
        assertTrue(rig.deletion.isOpen)
        assertNull(rig.deletion.progress)
        assertEquals("never signed out", listOf("hold", "delete", "release"), rig.events)

        rig.deletion.delete()
        assertNull(rig.deletion.failure)
        assertEquals(0, rig.deletion.progress)
        rig.fail(Reason.LISTING)
        assertNotSame(first, rig.deletion.failure)
        rig.deletion.dismissFailure()
        assertNull(rig.deletion.failure)

        rig.deletion.delete()
        rig.fail(Reason.FOREIGN_ADDRESS)
        rig.deletion.close()
        rig.deletion.open()
        assertNull("opened again it starts clean", rig.deletion.failure)
    }

    @Test
    fun aLoginThatEndedIsNoFailureOfTheDeletion() = onRig { rig ->
        rig.deletion.open()
        rig.deletion.delete()
        rig.fail(Reason.NOT_SIGNED_IN)
        assertNull(rig.deletion.failure)
        assertFalse(rig.deletion.isOpen || rig.deletion.isRunning)
        assertEquals(listOf("hold", "delete", "release"), rig.events)
    }
}
