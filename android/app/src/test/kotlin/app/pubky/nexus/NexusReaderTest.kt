package app.pubky.nexus

import app.pubky.home.AUTHOR
import app.pubky.home.Answer
import app.pubky.home.FakeNexus
import app.pubky.home.isFirstPage
import app.pubky.home.isOlderPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

/**
 * A reader's ownership of the cache against an account switch at each point of a read: nothing the old account fetches
 * is stored in the next account's cache (its `user:` keys are shared by every viewer, so they would be read), and the
 * old account's result is dropped.
 */
class NexusReaderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val filter = FeedFilter()
    private val viewer = Fixtures.VIEWER
    private val next = Fixtures.AUTHOR_B

    private class Setup(val nexus: FakeNexus, val cache: NexusCache, val reader: NexusReader)

    private fun TestScope.setup(): Setup {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val nexus = FakeNexus()
        val cache = NexusCache(folder.newFolder(), now = { 1_800_000_000_000L }, ioDispatcher = dispatcher)
        val repository = NexusRepository(
            NexusClient(nexus, dispatcher),
            NexusEndpoints(NexusConfiguration.PRODUCTION),
            CrateRulesV1MediaNames,
            cache,
        )
        return Setup(nexus, cache, NexusReader(viewer, repository))
    }

    /** Nothing of the old account's fetch is in the cache, which now belongs to [next]. */
    private suspend fun Setup.assertNothingStored() {
        assertNull(cache.read(NexusRepository.Key.timeline(filter, viewer), TimelinePage.serializer()))
        assertNull("a profile key is shared by every viewer", cache.read(NexusRepository.Key.user(AUTHOR), NexusUserDetails.serializer()))
    }

    private suspend fun cancelled(block: suspend () -> Unit): Boolean = try {
        block()
        false
    } catch (_: NexusException.Cancelled) {
        true
    }

    @Test
    fun aSwitchBetweenTheCachedReadAndTheFirstPageFetchStoresAndReturnsNothing() = runTest(timeout = 10.seconds) {
        val setup = setup()
        val reader = setup.reader
        assertEquals(LocalFirstRead.Miss, reader.read { repository, _ -> repository.cachedTimeline(filter, viewer) })

        val dropped = cancelled {
            reader.read { repository, epoch ->
                // The next account activates the cache after this read's ownership check, before its fetch starts.
                setup.cache.activate(next)
                repository.fetchTimeline(filter, viewer, epoch)
            }
        }

        assertTrue("the old account's page is not returned", dropped)
        assertEquals("the fetch did run", 1, setup.nexus.firstPageRequests.size)
        setup.assertNothingStored()
        assertTrue("and the reader is closed", cancelled { reader.read { _, _ -> Unit } })
    }

    @Test
    fun aSwitchBeforeAPageFetchStoresAndReturnsNothing() = runTest(timeout = 10.seconds) {
        val setup = setup()
        val reader = setup.reader
        val first = reader.read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) }

        val dropped = cancelled {
            reader.read { repository, epoch ->
                setup.cache.activate(next)
                repository.fetchMoreTimeline(filter, viewer, first.posts.last().details.indexedAt, first.posts.size, epoch)
            }
        }

        assertTrue(dropped)
        assertEquals(1, setup.nexus.olderPageRequests.size)
        setup.assertNothingStored()
    }

    @Test
    fun aSwitchWhileTheRequestIsOutStoresAndReturnsNothing() = runTest(timeout = 10.seconds) {
        val setup = setup()
        val reader = setup.reader
        val first = reader.read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) }
        setup.nexus.hold { it.isFirstPage() || it.isOlderPage() }

        val refresh = async { cancelled { reader.read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) } } }
        val page = async {
            cancelled {
                reader.read { repository, epoch ->
                    repository.fetchMoreTimeline(filter, viewer, first.posts.last().details.indexedAt, first.posts.size, epoch)
                }
            }
        }
        advanceUntilIdle()
        assertEquals(2, setup.nexus.heldCount)
        setup.cache.activate(next)
        setup.nexus.releaseHeld()

        assertTrue(refresh.await())
        assertTrue(page.await())
        setup.assertNothingStored()
    }

    @Test
    fun aRequestThatFailsAfterTheSwitchIsDroppedNotToldAsAFailure() = runTest(timeout = 10.seconds) {
        val setup = setup()
        setup.nexus.firstPage = { Answer.Failure }
        val before = runCatching { setup.reader.read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) } }
        assertTrue("without a switch the failure is told", before.exceptionOrNull() is NexusException.Network)

        setup.nexus.hold { it.isFirstPage() }
        val held = async { cancelled { setup.reader.read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) } } }
        advanceUntilIdle()
        assertEquals(1, setup.nexus.heldCount)
        setup.cache.activate(next)
        setup.nexus.releaseHeld()

        assertTrue(held.await())
    }

    @Test
    fun aCancelledReadStaysACoroutineCancellationEvenAfterASwitch() = runTest(timeout = 10.seconds) {
        val setup = setup()
        var thrown: Throwable? = null
        val read = launch {
            try {
                setup.reader.read { _, _ -> awaitCancellation() }
            } catch (error: Throwable) {
                thrown = error
                throw error
            }
        }
        advanceUntilIdle()
        setup.cache.activate(next)
        read.cancelAndJoin()

        assertTrue("$thrown", thrown is CancellationException)
    }

    @Test
    fun withoutASwitchTheFetchIsStoredAndReturned() = runTest(timeout = 10.seconds) {
        val setup = setup()
        val page = setup.reader.read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) }
        assertEquals(10, page.posts.size)
        assertNotNull(setup.cache.read(NexusRepository.Key.timeline(filter, viewer), TimelinePage.serializer()))
        assertNotNull(setup.cache.read(NexusRepository.Key.user(AUTHOR), NexusUserDetails.serializer()))
    }

    /**
     * Two readers for different accounts take the same cache on their first reads, the second account's activation
     * running in the moment right after the first one's: the first reader must keep the epoch its own activation left.
     * Had it read the cache's epoch after activating, it would hold the second account's and both reads would stand,
     * the first one's fetches committed as if the cache were still its account's. Each read waits in its block until
     * both readers are in, so both activations are done before either read ends: only the later account's read stands.
     *
     * The schedule is fixed by [Gate]: the first activation is held inside the cache's lock, the second reader queues
     * for the lock, and the lock's release runs the second reader at once, in place, up to its own block, before the
     * first reader takes another step.
     */
    @Test
    fun aSecondAccountTakingTheCacheJustAfterTheFirstNeverLendsTheFirstReaderItsEpoch() = runBlocking {
        val gate = Gate(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        val cache = NexusCache(folder.newFolder(), ioDispatcher = gate)
        val (first, second) = listOf(viewer, next).map { account ->
            NexusReader(account, NexusRepository(NexusClient(FakeNexus()), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache))
        }
        val inBlock = AtomicInteger(0)
        val bothIn = CompletableDeferred<Unit>()
        suspend fun NexusReader.epochOfARead(): Long? = try {
            read { _, epoch ->
                if (inBlock.incrementAndGet() == 2) bothIn.complete(Unit)
                withTimeout(10.seconds) { bothIn.await() }
                epoch
            }
        } catch (_: NexusException.Cancelled) {
            null
        }

        val firstRead = async { first.epochOfARead() }
        // The first activation now holds the cache's lock, its work queued on this thread.
        yield()
        // The second waits for the lock; once it is released, it runs in place.
        val secondRead = async(Dispatchers.Unconfined) { second.epochOfARead() }
        gate.inline = true

        assertNull("the first reader's cache was taken over: its read does not stand", firstRead.await())
        assertEquals(cache.epoch(), secondRead.await())
    }

    /** Dispatches to [loop] until [inline] is set, then runs in place. */
    private class Gate(private val loop: CoroutineDispatcher) : CoroutineDispatcher() {
        @Volatile var inline = false

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = !inline

        override fun dispatch(context: CoroutineContext, block: Runnable) = loop.dispatch(context, block)
    }
}
