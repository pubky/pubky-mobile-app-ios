package app.pubky.nexus

import app.pubky.home.AUTHOR
import app.pubky.home.FakeNexus
import app.pubky.home.isFirstPage
import app.pubky.home.isOlderPage
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
    fun withoutASwitchTheFetchIsStoredAndReturned() = runTest(timeout = 10.seconds) {
        val setup = setup()
        val page = setup.reader.read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) }
        assertEquals(10, page.posts.size)
        assertNotNull(setup.cache.read(NexusRepository.Key.timeline(filter, viewer), TimelinePage.serializer()))
        assertNotNull(setup.cache.read(NexusRepository.Key.user(AUTHOR), NexusUserDetails.serializer()))
    }
}
