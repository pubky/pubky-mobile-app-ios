package app.pubky.deletion

import app.pubky.deletion.AccountDeletionException.Reason
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val OTHER = "synthetic-other"

/** iOS `AccountDeletionServiceTests`: what goes, in which order, and what stops it. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountDeletionServiceTest {
    private val root = "pubky://$PUBKY"
    private val legacy = "$root/pub/pubky.app/"
    private val v1 = "$root/pub/social/v1/"
    private val private = "$root/priv/social/v1/"
    private val own = "$root/priv/app.pubky/v1/"

    private val session = FakeSession().apply { listing = { tree -> stored.keys.filter { it.startsWith(tree) } } }
    private val holder = SessionHolder()
    private val service = AccountDeletionService(holder, holder.install(session))
    private val progress = mutableListOf<Int>()

    /** The DELETEs in order, whatever came of them. */
    private val deletes get() = session.writes.map { check(it.text == null); it.url }

    private fun store(vararg urls: String) = urls.forEach { session.stored[it] = "{}" }

    /** Why it stopped, or null when it did not. */
    private suspend fun delete(service: AccountDeletionService = this.service): Reason? = try {
        service.deleteAll { progress += it }
        null
    } catch (error: AccountDeletionException) {
        assertFalse("no address in the message", PUBKY in error.toString())
        error.reason
    }

    @Test
    fun theFilesOfAllFourTreesGoInWebsOrderWithBothProfilesLast() = runTest {
        store(
            "${legacy}blobs/B", "${legacy}feeds/F", "${legacy}posts/OLD", "${legacy}profile.json", "${legacy}tags/T",
            "${v1}feeds/F.json", "${v1}files/cover.jpg", "${v1}follows/f.json", "${v1}posts/P1/1.json", "${v1}posts/P2/2.json", "${v1}profile.json", "${v1}tags/t.json",
            "${private}bookmarks/b.json", "${private}feeds/F.json", "${private}mutes/m.json", "${own}last_read.json", "${own}settings.json",
        )
        assertNull(delete())
        assertEquals(listOf(legacy, v1, private, own), session.reads)
        assertEquals(
            listOf(
                "${v1}tags/t.json", "${v1}posts/P2/2.json", "${v1}posts/P1/1.json", "${v1}follows/f.json", "${v1}files/cover.jpg", "${v1}feeds/F.json",
                "${legacy}tags/T", "${legacy}posts/OLD", "${legacy}feeds/F", "${legacy}blobs/B",
                "${private}mutes/m.json", "${private}feeds/F.json", "${private}bookmarks/b.json", "${own}settings.json", "${own}last_read.json",
                "${legacy}profile.json", "${v1}profile.json",
            ),
            deletes,
        )
        assertEquals(emptyMap<String, String>(), session.stored)
    }

    @Test
    fun theOrderIsJavaScriptsWhichComparesUtf16Units() {
        // By code point the emoji would come after U+FF5E, by UTF-16 unit before it.
        assertEquals(listOf("a/\uFF5E", "a/\uD83D\uDE00", "a/b", "a/B", "a"), AccountDeletionService.deletionOrder(listOf("a/B", "a/\uD83D\uDE00", "a", "a/\uFF5E", "a/b")))
    }

    @Test
    fun anAccountWithoutFilesHasItsProfileDeletedAllTheSame() = runTest {
        assertNull(delete())
        assertEquals(listOf("${v1}profile.json"), deletes)
        assertEquals(listOf(100), progress)
    }

    @Test
    fun aFileListedTwiceIsDeletedOnce() = runTest {
        session.listing = { tree -> if (tree == v1) listOf("${v1}a", "${v1}a") else emptyList() }
        store("${v1}a")
        assertNull(delete())
        assertEquals(listOf("${v1}a", "${v1}profile.json"), deletes)
    }

    @Test
    fun progressIsWebsRoundedPercentage() = runTest {
        store("${v1}a", "${v1}b", "${v1}c", "${v1}d", "${v1}e", "${v1}f", "${v1}g")
        assertNull(delete())
        // 12.5 and 37.5 round up, as Math.round does.
        assertEquals(listOf(13, 25, 38, 50, 63, 75, 88, 100), progress)
    }

    @Test
    fun aFileIsTriedThreeTimesWithWebsPauses() = runTest {
        store("${v1}a")
        val times = mutableListOf<Long>()
        session.beforeWrite = {
            times += currentTime
            if (it.url == "${v1}a" && times.size < 3) throw GrantException.Network()
        }
        assertNull(delete())
        assertEquals(listOf(0L, 500L, 1_500L, 1_500L), times)
    }

    @Test
    fun aFileThatIsGoneAlreadyCountsAsDeleted() = runTest {
        store("${v1}a", "${v1}b")
        // Another client was faster with one, and the answer to the other was lost.
        session.beforeWrite = { if (it.url == "${v1}b") session.stored -= "${v1}b" }
        var isLost = false
        session.afterWrite = { if (it.url == "${v1}a" && !isLost) { isLost = true; throw GrantException.Network() } }
        assertNull(delete())
        assertEquals(listOf("${v1}b", "${v1}a", "${v1}a", "${v1}profile.json"), deletes)
        assertEquals(listOf(33, 67, 100), progress)
    }

    @Test
    fun aFileThatStaysStopsItBeforeAnyProfileAndTheNextTryGoesOnWithWhatIsLeft() = runTest {
        store("${v1}a", "${v1}b", "${v1}c", "${v1}profile.json", "${legacy}profile.json")
        session.beforeWrite = { if (it.url == "${v1}b") throw GrantException.Server(500) }
        assertEquals(Reason.DELETE, delete())
        assertEquals(listOf("${v1}c", "${v1}b", "${v1}b", "${v1}b"), deletes)
        assertEquals(1_500L, currentTime)
        assertEquals(setOf("${v1}a", "${v1}b", "${v1}profile.json", "${legacy}profile.json"), session.stored.keys)

        session.beforeWrite = {}
        session.writes.clear()
        progress.clear()
        assertNull(delete())
        assertEquals(listOf("${v1}b", "${v1}a", "${legacy}profile.json", "${v1}profile.json"), deletes)
        assertEquals(listOf(25, 50, 75, 100), progress)
    }

    @Test
    fun aProfileThatStaysCanBeTriedAgain() = runTest {
        store("${legacy}profile.json", "${v1}profile.json")
        for (stays in listOf("${legacy}profile.json", "${v1}profile.json")) {
            session.beforeWrite = { if (it.url == stays) throw GrantException.Network() }
            assertEquals(Reason.DELETE, delete())
            assertTrue("${v1}profile.json" in session.stored)
        }
        session.beforeWrite = {}
        assertNull(delete())
        assertTrue(session.stored.isEmpty())
    }

    /** An address outside in any tree, on whichever page it came, however it is made to look inside. */
    @Test
    fun anAddressOutsideTheTreeStopsItBeforeTheFirstDelete() = runTest {
        for (tree in listOf(legacy, v1, private, own)) {
            val outside = listOf(
                "pubky://$OTHER/${tree.removePrefix("$root/")}a", "$root/pub/other.app/a", "$root/pub/social/v2/a", tree, tree.dropLast(1),
                tree.dropLast(1) + "x/a", "/pub/social/v1/a", "https://example.com/a", "",
                "$tree../v2/a", "${tree}posts/../../../x", "$tree%2e%2E/a", "$tree.%2e/a", "$tree..", "$tree..\\a", "$tree./a", "${tree}a\n", "$tree.\t./a",
            )
            for (address in outside) {
                session.listing = { asked -> List(600) { "$asked$it" } + if (asked == tree) listOf(address, "${asked}last") else emptyList() }
                assertEquals(address, Reason.FOREIGN_ADDRESS, delete())
            }
        }
        assertEquals(emptyList<SentWrite>(), session.writes)
        assertEquals(emptyList<Int>(), progress)
    }

    @Test
    fun namesWithDotsAreFiles() = runTest {
        store("$v1..a/b..", "$v1...", "${v1}a.b%2ec")
        assertNull(delete())
        assertTrue(session.stored.isEmpty())
    }

    /** Also a listing whose cursor comes back or whose later page is missing, which [app.pubky.rustadapter.GrantSession.listAll] answers with a failure. */
    @Test
    fun aTreeThatCannotBeListedStopsItBeforeTheFirstDelete() = runTest {
        for (tree in listOf(legacy, v1, private, own)) {
            for (failure in listOf(GrantException.Network(), GrantException.Server(500))) {
                session.listing = { if (it == tree) throw failure else listOf("${it}a") }
                assertEquals(Reason.LISTING, delete())
            }
        }
        assertEquals(emptyList<SentWrite>(), session.writes)
    }

    @Test
    fun aRefusedGrantStopsItWhereverItComes() = runTest {
        session.listing = { throw GrantException.AuthRejected() }
        assertEquals(Reason.NOT_SIGNED_IN, delete())
        assertEquals(emptyList<SentWrite>(), session.writes)

        val next = FakeSession().apply { listing = { tree -> if (tree == v1) listOf("${v1}a", "${v1}b") else emptyList() } }
        next.beforeWrite = { throw GrantException.AuthRejected() }
        assertEquals(Reason.NOT_SIGNED_IN, delete(AccountDeletionService(holder, holder.install(next))))
        assertEquals(listOf(SentWrite("${v1}b", null)), next.writes)
    }

    /** Whether while a file is on its way, or between two attempts, and also when the same account is the next. */
    @Test
    fun nothingIsSentOnceTheLoginEndedNorEverAsTheNextOne() = runTest {
        for (nextOwner in listOf(OTHER, PUBKY)) {
            for (isBetweenAttempts in listOf(false, true)) {
                val first = FakeSession().apply { listing = { tree -> if (tree == v1) listOf("${v1}a", "${v1}b") else emptyList() } }
                first.stored += mapOf("${v1}a" to "", "${v1}b" to "")
                val sent = CompletableDeferred<Unit>()
                first.beforeWrite = { if (isBetweenAttempts) throw GrantException.Network() else sent.await() }
                val service = AccountDeletionService(holder, holder.install(first))
                var stopped: Reason? = null
                val running = launch { stopped = delete(service) }
                runCurrent()
                assertEquals(1, first.writes.size)

                holder.drop()
                val next = FakeSession(nextOwner)
                holder.install(next)
                sent.complete(Unit)
                running.join()
                assertEquals(Reason.NOT_SIGNED_IN, stopped)
                assertEquals(listOf(SentWrite("${v1}b", null)), first.writes)
                assertEquals(emptyList<String>() to emptyList<SentWrite>(), next.reads to next.writes)
            }
        }
    }

    @Test
    fun aLoginThatEndedDuringTheListingDeletesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        session.listing = { tree -> gate.await(); listOf("${tree}a") }
        var stopped: Reason? = null
        val running = launch { stopped = delete() }
        runCurrent()
        holder.drop()
        gate.complete(Unit)
        running.join()
        assertEquals(Reason.NOT_SIGNED_IN, stopped)
        assertEquals(emptyList<SentWrite>(), session.writes)
        assertEquals(listOf(legacy), session.reads)
    }

    /** The last turn is granted in the very moment the time is up, a tick before or after the timer's own: whatever comes of it, nothing stays held. */
    @Test
    fun aTurnThatIsGrantedAsTheTimeRunsOutDoesNotStayHeld() = runTest {
        val limit = AccountDeletionService.WAIT_LIMIT
        for (isFreedFirst in listOf(true, false)) {
            val first = Mutex()
            val last = Mutex(locked = true)
            var runs = 0
            val freeing: suspend () -> Unit = {
                delay(limit)
                last.unlock()
            }
            if (isFreedFirst) launch { freeing() }
            runCurrent()
            val waiting = async { runCatching { service.withoutOtherWrites(listOf(first, last)) { runs += 1 } } }
            runCurrent()
            if (!isFreedFirst) launch { freeing() }
            val ended = waiting.await()
            runCurrent()
            assertEquals("run, or refused", if (ended.isSuccess) 1 else 0, runs)
            ended.exceptionOrNull()?.let { assertEquals(Reason.BUSY, (it as AccountDeletionException).reason) }
            assertFalse(first.isLocked || last.isLocked)
        }
    }

    @Test
    fun aLoginThatEndedDuringTheWaitIsToldAsThat() = runTest {
        val never = Mutex(locked = true)
        launch {
            delay(1_000)
            holder.drop()
        }
        val ended = runCatching { service.withoutOtherWrites(listOf(never)) { error("not without the turn") } }
        assertEquals(Reason.NOT_SIGNED_IN, (ended.exceptionOrNull() as AccountDeletionException).reason)
    }
}
