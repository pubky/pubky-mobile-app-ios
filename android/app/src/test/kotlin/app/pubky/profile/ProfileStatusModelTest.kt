package app.pubky.profile

import app.pubky.R
import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `ProfileStatusModelTests`, over the write service and a made-up homeserver. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileStatusModelTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(published: String? = PUBLISHED, body: suspend TestScope.(ProfileRig) -> Unit) = runTest {
        val rig = ProfileRig(this, disk.newFolder(), published)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    /** What the header shows while Nexus serves the profile it had indexed at 100. */
    private val ProfileRig.shown get() = status.shown(details("vacationing", 100))

    @Test
    fun aStatusShowsAtOnceAndUntilNexusHasANewerProfile() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        assertEquals("vacationing", rig.shown)
        rig.status.set("sick", indexedAt = 100)
        assertEquals("before the answer", "sick", rig.shown)
        assertEquals("also over a newer profile", "sick", rig.status.shown(rig.details("away", 101)))
        answer.complete(Unit)
        runCurrent()
        assertEquals("Nexus lags behind", "sick", rig.shown)
        assertEquals("a status set on another client since", "away", rig.status.shown(rig.details("away", 101)))
        assertEquals("", rig.status.shown(rig.details(null, 101)))
        assertEquals("nothing else is sent", json(PUBLISHED) - "status", rig.sent.single() - "status")
        assertNull(rig.profile.lastError)
    }

    @Test
    fun noStatusIsStoredByItsName() = onRig { rig ->
        rig.status.set("noStatus", indexedAt = 100)
        assertEquals(listOf<String?>("noStatus"), rig.sent("status"))
        assertEquals("noStatus", rig.shown)
    }

    @Test
    fun aFailureIsTakenBackAndSaysWhy() {
        fun assertFails(message: Int, published: String? = PUBLISHED, refuse: ProfileRig.() -> Unit = {}) = onRig(published) { rig ->
            rig.refuse()
            rig.status.set("away", indexedAt = 100)
            assertEquals("vacationing", rig.shown)
            assertEquals(message, rig.profile.lastError?.message)
            rig.profile.dismissError()
            assertNull(rig.profile.lastError)
        }
        assertFails(R.string.profile_status_failed) { session.beforeWrite = { throw GrantException.Server(503) } }
        assertFails(R.string.profile_status_failed) { session.afterWrite = { throw GrantException.Network() } }
        assertFails(R.string.profile_status_failed) { session.beforeWrite = { throw GrantException.NotFound() } }
        assertFails(R.string.profile_status_failed) { session.text = { throw GrantException.Network() } }
        assertFails(R.string.profile_status_failed, published = "not json")
        assertFails(R.string.profile_status_failed_gone, published = null)
        assertFails(R.string.profile_status_failed_session) { holder.drop() }
    }

    @Test
    fun aRefusedStatusSucceedsWhenRepeatedAndTheSameFailureIsToldAgain() = onRig { rig ->
        rig.status.set("away", indexedAt = 100)
        rig.session.beforeWrite = { throw GrantException.Server(503) }
        rig.status.set("sick", indexedAt = 100)
        assertEquals("back to what this login stored", "away", rig.shown)
        val first = rig.profile.lastError
        rig.status.set("sick", indexedAt = 100)
        assertNotSame(first, rig.profile.lastError)
        rig.session.beforeWrite = {}
        rig.status.set("sick", indexedAt = 100)
        assertEquals("sick", rig.shown)
    }

    @Test
    fun overlappingChoicesAreStoredInOrderAndTheLastOneShows() = onRig { rig ->
        val answers = List(2) { CompletableDeferred<Unit>() }
        rig.session.beforeWrite = { answers[rig.session.writes.size - 1].await() }
        rig.status.set("away", indexedAt = 100)
        rig.status.set("sick", indexedAt = 100)
        assertEquals("the second waits for the whole first", listOf<String?>("away"), rig.sent("status"))
        answers[0].complete(Unit)
        runCurrent()
        assertEquals(listOf<String?>("away", "sick"), rig.sent("status"))
        assertEquals("the first one's answer does not end the wait of the second", "sick", rig.status.shown(rig.details("working", 101)))
        answers[1].complete(Unit)
        runCurrent()
        assertEquals("sick", rig.shown)
        assertEquals("working", rig.status.shown(rig.details("working", 101)))
    }

    @Test
    fun aFailureDoesNotStopTheNextChoice() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = {
            answer.await()
            if (rig.session.writes.size == 1) throw GrantException.Network()
        }
        rig.status.set("away", indexedAt = 100)
        rig.status.set("sick", indexedAt = 100)
        answer.complete(Unit)
        runCurrent()
        assertEquals("sick", rig.shown)
        assertEquals("sick", rig.stored.text("status"))
        assertEquals(R.string.profile_status_failed, rig.profile.lastError?.message)
    }

    @Test
    fun aStatusWaitsForAnotherChangeOfTheProfileAndKeepsIt() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        launch(UnconfinedTestDispatcher(testScheduler)) { rig.service.update { it.copy(name = "Edited") } }
        rig.status.set("away", indexedAt = 100)
        assertEquals("away", rig.shown)
        assertEquals("nothing is read meanwhile", 1, rig.session.reads.size)
        answer.complete(Unit)
        runCurrent()
        assertEquals(listOf<String?>("Edited", "Edited"), rig.sent("name"))
        assertEquals(listOf<String?>("working", "away"), rig.sent("status"))
    }

    @Test
    fun aLateAnswerOfAnEndedLoginShowsNothing() {
        for (fails in listOf(false, true)) onRig { rig ->
            val answer = CompletableDeferred<Unit>()
            rig.session.beforeWrite = {
                answer.await()
                if (fails) throw GrantException.Network()
            }
            rig.own.fill(listOf("activated"))
            rig.status.set("away", indexedAt = 100)
            rig.own.reader.close()
            rig.own.cache.endReads()
            assertEquals("vacationing", rig.shown)
            answer.complete(Unit)
            runCurrent()
            assertEquals("vacationing", rig.shown)
            assertNull(rig.profile.lastError)
            rig.status.set("sick", indexedAt = 100)
            assertEquals(1, rig.session.writes.size)
        }
    }

    /** The end of the process's scope: nobody knows the answer, so what Nexus says is shown. */
    @Test
    fun aCancelledChoiceIsTakenBackWithoutAnError() = onRig { rig ->
        rig.session.beforeWrite = { CompletableDeferred<Unit>().await() }
        rig.status.set("away", indexedAt = 100)
        rig.scope.cancel()
        runCurrent()
        assertTrue(rig.shown == "vacationing" && rig.profile.lastError == null)
    }
}
