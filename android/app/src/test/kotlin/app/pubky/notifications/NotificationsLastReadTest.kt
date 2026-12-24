package app.pubky.notifications

import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The read mark that web, iOS and this app share: iOS's `NotificationsLastReadTests`, and what it takes that the mark never moves back. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsLastReadTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(home: LastReadHome = LastReadHome(), body: suspend TestScope.(NotificationsRig) -> Unit) = runTest {
        val rig = NotificationsRig(this, disk.root, home = home)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private fun json(mark: Long) = """{"timestamp":$mark}"""

    @Test
    fun openingTheListWritesTheNewestTimeToTheWebsPathAsTheWebWritesIt() = onRig { rig ->
        rig.load()
        assertEquals("no shared mark yet", 3, rig.state.unreadCount)
        rig.markSeen()
        assertEquals(0, rig.state.unreadCount)
        val write = rig.session.writes.single()
        assertEquals("pubky://$VIEWER/priv/app.pubky/v1/last_read.json", write.url)
        assertEquals("""{"timestamp":1789600000000}""", write.text)
        assertEquals(NEWEST, rig.saved())
        rig.markSeen()
        assertEquals("nothing newer, nothing to write", 1, rig.session.writes.size)
    }

    @Test
    fun whatWasNewWhenTheListOpenedKeepsItsDot() = onRig { rig ->
        rig.home.mark = NEWEST - 1_000
        rig.load()
        rig.markSeen()
        assertEquals(listOf(true, false, false), rig.state.items.map(rig.state::isNew))
        rig.nexus.newest = NEWEST + 1_000
        rig.model.refresh()
        runCurrent()
        rig.markSeen()
        assertEquals(0, rig.state.unreadCount)
        assertEquals("also after another", listOf(true, true, false), rig.state.items.map(rig.state::isNew))
    }

    @Test
    fun whatWasReadOnAnotherDeviceIsNotNewHere() = onRig { rig ->
        rig.home.mark = NEWEST - 1_000
        rig.load()
        assertEquals(1, rig.state.unreadCount)
        assertEquals(NEWEST - 1_000, rig.saved())
    }

    @Test
    fun anEarlierSharedMarkDoesNotBringBackWhatWasReadHere() = onRig { rig ->
        rig.store.of(VIEWER).write(NEWEST)
        rig.home.mark = NEWEST - 2_000
        rig.load()
        assertEquals(NEWEST, rig.state.lastSeen)
        assertEquals(0, rig.state.unreadCount)
        assertEquals(NEWEST, rig.saved())
    }

    @Test
    fun comingBackTakesOverWhatWasReadElsewhereMeanwhile() = onRig { rig ->
        rig.load()
        rig.home.mark = NEWEST
        rig.model.syncLastRead()
        runCurrent()
        assertEquals(0, rig.state.unreadCount)
        assertEquals("read elsewhere, so nothing to write", emptyList<String>(), rig.session.marksWritten)
    }

    @Test
    fun aLaterSharedMarkIsNotMovedBack() = onRig { rig ->
        rig.load()
        // Another device reads further while this one is open.
        rig.home.mark = NEWEST + 5_000
        rig.markSeen()
        assertEquals(emptyList<String>(), rig.session.marksWritten)
        assertEquals(NEWEST + 5_000, rig.home.mark)
        assertEquals(NEWEST + 5_000, rig.state.lastSeen)
    }

    @Test
    fun anOlderAnswerThatComesAfterANewerMarkChangesNothing() = onRig { rig ->
        rig.load()
        val slow = CompletableDeferred<Unit>()
        val answer = rig.session.text
        rig.session.text = { slow.await().let { _ -> json(NEWEST - 2_000) } }
        rig.model.syncLastRead()
        runCurrent()
        rig.session.text = answer
        rig.markSeen()
        assertEquals(NEWEST, rig.state.lastSeen)

        slow.complete(Unit)
        runCurrent()
        assertEquals(NEWEST, rig.state.lastSeen)
        assertEquals(NEWEST, rig.saved())
        assertEquals(NEWEST, rig.home.mark)
    }

    @Test
    fun ofTwoAnswersInTheWrongOrderTheLaterMarkStays() = onRig { rig ->
        rig.load()
        val first = CompletableDeferred<Unit>()
        rig.session.text = { first.await().let { _ -> json(NEWEST - 1_000) } }
        rig.model.syncLastRead()
        runCurrent()
        rig.session.text = { json(NEWEST) }
        rig.model.syncLastRead()
        runCurrent()
        first.complete(Unit)
        runCurrent()
        assertEquals(NEWEST, rig.state.lastSeen)
        assertEquals(NEWEST, rig.saved())
    }

    @Test
    fun aMarkIsNotWrittenOverALaterOneThatOvertookTheReadBeforeIt() = onRig { rig ->
        rig.load()
        val held = holdNextRead(rig)
        rig.markSeen()
        // Meanwhile another device reads on, and this one hears of it.
        rig.home.mark = NEWEST + 2_000
        rig.model.syncLastRead()
        runCurrent()
        assertEquals(NEWEST + 2_000, rig.state.lastSeen)
        held.complete(json(NEWEST - 2_000))
        runCurrent()
        assertEquals(emptyList<String>(), rig.session.marksWritten)
        assertEquals(NEWEST + 2_000, rig.home.mark)
    }

    @Test
    fun aMarkThatWaitsIsWrittenAfterTheOneBeforeItWasLeftOut() = onRig { rig ->
        rig.load()
        val held = holdNextRead(rig)
        rig.markSeen()
        rig.home.mark = NEWEST + 2_000
        rig.nexus.newest = NEWEST + 5_000
        rig.model.refresh()
        runCurrent()
        rig.markSeen()
        assertEquals(NEWEST + 5_000, rig.state.lastSeen)
        held.complete(json(NEWEST - 2_000))
        runCurrent()
        assertEquals(listOf(json(NEWEST + 5_000)), rig.session.marksWritten)
        assertEquals(NEWEST + 5_000, rig.home.mark)
    }

    /** A mark this device has yet to write says nothing of what the homeserver has. */
    @Test
    fun aMarkIsWrittenAlsoWhileALaterOneOfThisDeviceWaits() = onRig { rig ->
        rig.load()
        val held = holdNextRead(rig)
        rig.markSeen()
        rig.nexus.newest = NEWEST + 5_000
        rig.model.refresh()
        runCurrent()
        rig.markSeen()
        var writes = 0
        rig.session.beforeWrite = { if (++writes == 2) throw GrantException.Network() }
        held.complete(json(NEWEST - 2_000))
        runCurrent()
        assertEquals("the later one failed", NEWEST, rig.home.mark)
        assertEquals(2, writes)
    }

    /** The next read of the mark is answered with what the result is completed with; those after it at once, by the homeserver. */
    private fun holdNextRead(rig: NotificationsRig): CompletableDeferred<String> {
        val held = CompletableDeferred<String>()
        val online = rig.session.text
        rig.session.text = {
            rig.session.text = online
            held.await()
        }
        return held
    }

    @Test
    fun aLaterMarkWaitsForTheOneBeforeIt() = onRig { rig ->
        rig.load()
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        rig.markSeen()
        rig.nexus.newest = NEWEST + 5_000
        rig.model.refresh()
        runCurrent()
        rig.markSeen()
        assertEquals("the later one has not been sent", listOf(json(NEWEST)), rig.session.marksWritten)

        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(json(NEWEST), json(NEWEST + 5_000)), rig.session.marksWritten)
        assertEquals(NEWEST + 5_000, rig.home.mark)
    }

    @Test
    fun whenTheMarkCannotBeReadNothingIsWrittenAndTheNextMarkCarriesIt() = onRig { rig ->
        val online = rig.session.text
        rig.session.text = { throw GrantException.Server(503) }
        rig.load()
        assertEquals("the list does not wait on the mark", 3, rig.state.items.size)
        rig.markSeen()
        assertEquals(0, rig.state.unreadCount)
        assertEquals(NEWEST, rig.saved())
        assertEquals(emptyList<String>(), rig.session.marksWritten)

        rig.session.text = online
        rig.nexus.newest = NEWEST + 1_000
        rig.model.refresh()
        runCurrent()
        rig.markSeen()
        assertEquals(listOf(json(NEWEST + 1_000)), rig.session.marksWritten)
    }

    @Test
    fun aFailedWriteKeepsThisDevicesMark() = onRig { rig ->
        rig.load()
        rig.session.beforeWrite = { throw GrantException.Network() }
        rig.markSeen()
        assertNull(rig.home.mark)
        rig.session.beforeWrite = {}
        rig.model.refresh()
        runCurrent()
        assertEquals(0, rig.state.unreadCount)
        assertEquals(NEWEST, rig.saved())
    }

    @Test
    fun theOldMarkCountsWhereThereIsNoNewOneAndAFailureToReadItIsNotItsAbsence() = onRig { rig ->
        rig.home.legacy = { json(NEWEST - 1_000) }
        rig.load()
        assertEquals(1, rig.state.unreadCount)

        rig.home.legacy = { throw PublicReadException.HomeserverUnreachable() }
        rig.markSeen()
        assertEquals("the old mark could be later", emptyList<String>(), rig.session.marksWritten)
    }

    @Test
    fun aMarkThatHoldsNoTimeIsNeitherTakenOverNorReplaced() = onRig { rig ->
        for (damaged in listOf("", "[]", "{}", """{"timestamp":"1"}""", """{"timestamp":null}""")) {
            rig.session.text = { damaged }
            assertTrue(damaged, runCatching { rig.service.read() }.exceptionOrNull() is MalformedLastReadException)
        }
        rig.session.text = { """{"timestamp":1.7896e12}""" }
        assertEquals(NEWEST, rig.service.read())
        rig.session.text = { "{}" }
        rig.load()
        rig.markSeen()
        assertEquals(emptyList<String>(), rig.session.marksWritten)
    }

    @Test
    fun twoDevicesThatReadInTurnAgreeOnTheLaterMark() = runTest {
        val home = LastReadHome()
        val one = NotificationsRig(this, disk.root.resolve("one"), home = home)
        val other = NotificationsRig(this, disk.root.resolve("other"), home = home)
        try {
            one.load()
            other.load()
            assertEquals(3 to 3, one.state.unreadCount to other.state.unreadCount)

            one.markSeen()
            other.model.syncLastRead()
            runCurrent()
            assertEquals("read on one, not new on the other", 0, other.state.unreadCount)

            other.nexus.newest = NEWEST + 1_000
            other.model.refresh()
            runCurrent()
            assertEquals(1, other.state.unreadCount)
            other.markSeen()
            assertEquals(NEWEST + 1_000, home.mark)

            // One has not heard of that and has something older to mark.
            one.nexus.newest = NEWEST + 500
            one.model.refresh()
            one.model.markSeen()
            runCurrent()
            one.markSeen()
            assertEquals(NEWEST + 1_000, home.mark)
            assertEquals(NEWEST + 1_000, one.state.lastSeen)
        } finally {
            one.scope.cancel()
            other.scope.cancel()
        }
    }

    @Test
    fun aLoginThatEndsDuringTheReadBeforeAWriteWritesNothing() = onRig { rig ->
        rig.load()
        val gate = CompletableDeferred<Unit>()
        rig.session.text = { gate.await().let { _ -> json(NEWEST + 9_000) } }
        rig.model.syncLastRead()
        rig.markSeen()
        // The holder first, as a sign-out does; the feed ends a moment later.
        rig.holder.drop()
        gate.complete(Unit)
        runCurrent()
        assertEquals(emptyList<String>(), rig.session.marksWritten)
        assertEquals("nor is the answer taken over", NEWEST, rig.state.lastSeen)
        assertEquals("nor saved", NEWEST, rig.saved())
    }

    @Test
    fun aLoginThatEndsDuringThePublicReadTakesNothingOver() = onRig { rig ->
        val gate = CompletableDeferred<Unit>()
        rig.home.legacy = { gate.await().let { _ -> json(NEWEST) } }
        rig.load()
        rig.holder.drop()
        gate.complete(Unit)
        runCurrent()
        assertEquals(3, rig.state.unreadCount)
        assertNull(rig.saved())
    }

    @Test
    fun aLoginThatEndsDuringAWriteSendsNotTheNextAndShowsNothing() = onRig { rig ->
        rig.load()
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        rig.markSeen()
        rig.nexus.newest = NEWEST + 5_000
        rig.model.refresh()
        runCurrent()
        rig.markSeen()
        rig.holder.drop()
        rig.reader.close()
        rig.model.end()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(json(NEWEST)), rig.session.marksWritten)

        rig.load()
        rig.markSeen()
        assertEquals("over for good", NotificationsState(), rig.state)
        assertEquals(1, rig.session.writes.size)
    }

    @Test
    fun aWriteOfALoginThatHasEndedMeanwhileIsNotSaved() = onRig { rig ->
        var isCurrent = true
        val ended = rig.store.of("ada") { isCurrent }
        rig.scope.launch(start = CoroutineStart.UNDISPATCHED) { ended.write(1) }
        // Waits for the one before it.
        rig.scope.launch(start = CoroutineStart.UNDISPATCHED) { ended.write(2) }
        isCurrent = false
        runCurrent()
        assertEquals(1L, rig.store.of("ada").read())
        rig.store.of("ada").write(3)
        ended.write(4)
        assertEquals("the next login's", 3L, rig.store.of("ada").read())
    }

    @Test
    fun theMarksOfThisDeviceAreEachAccountsAndGoTogether() = onRig { rig ->
        val ended = rig.store.of("ada")
        ended.write(1)
        rig.store.of("bo").write(2)
        assertEquals(1L to 2L, rig.store.of("ada").read() to rig.store.of("bo").read())
        val files = disk.root.resolve("marks")
        files.resolve("ada.json").writeText("""{"pubky":"bo","lastSeen":5}""")
        assertNull("another account's", rig.store.of("ada").read())

        rig.store.removeAll()
        ended.write(3)
        assertEquals(emptyList<String>(), files.list().orEmpty().toList())
        rig.store.of("ada").write(4)
        assertEquals(4L, rig.store.of("ada").read())
    }
}
