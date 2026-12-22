package app.pubky.debug

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI
import kotlin.time.Duration.Companion.seconds

/**
 * The debug build's synthetic feed, through the real client, repository and cache: what Home's journeys rely on.
 * Debug-only (`src/testDebug/`), as the source is.
 */
class SyntheticNexusTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val now = 1_800_000_000_000L

    /** Home's reads over [nexus], as the debug build wires them, with the cache activated for the synthetic viewer. */
    private suspend fun repository(nexus: SyntheticNexus): NexusRepository {
        val source = syntheticHomeFeed(folder.root, nexus)
        val repository = NexusRepository(
            client = NexusClient(source.transport),
            endpoints = NexusEndpoints(source.configuration),
            v1MediaNames = source.v1MediaNames,
            cache = NexusCache(source.cacheDirectory, now = { now }),
        )
        return NexusReader(source.viewer, repository).activated()
    }

    private fun source(script: SyntheticNexus.Script = SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0)) =
        SyntheticNexus(clock = { now }, latencyMillis = 0, script = script)

    @Test
    fun itsCacheIsNotTheOneRealAccountsUseAndItsHostNeverResolves() {
        val feed = syntheticHomeFeed(folder.root, source())
        assertNotEquals(NexusCache.DIRECTORY_NAME, feed.cacheDirectory.name)
        assertEquals(folder.root, feed.cacheDirectory.parentFile)
        assertTrue(URI(SyntheticNexus.CONFIGURATION.nexusUrl).host.endsWith(".invalid"))
        assertTrue(URI(SyntheticNexus.CONFIGURATION.cdnUrl).host.endsWith(".invalid"))
    }

    @Test
    fun pagesOverlapByTwoAndTheLastIsShort() = runTest(timeout = 10.seconds) {
        val nexus = source()
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id
        var last = repository.fetchTimeline(FeedFilter(), viewer).posts
        assertEquals(nexus.compositeIds.take(10), last.map { it.id })

        val seen = last.map { it.id }.toMutableList()
        var pages = 0
        while (true) {
            val page = repository.fetchMoreTimeline(FeedFilter(), viewer, before = last.last().details.indexedAt, skip = seen.size)
            pages += 1
            assertEquals("each older page repeats the two posts before its cursor", seen.takeLast(2), page.take(2).map { it.id })
            seen += page.map { it.id }.filter { it !in seen }
            if (page.size < SyntheticNexus.PAGE) break
            last = page
        }
        assertEquals(nexus.compositeIds, seen)
        assertEquals(SyntheticNexus.POST_COUNT, seen.size)
        assertEquals(5, pages)
    }

    @Test
    fun scriptedFailuresAreNetworkFailuresAndNewPostsArriveOnTop() = runTest(timeout = 10.seconds) {
        val nexus = source(SyntheticNexus.Script(failFirstPages = 1, failOlderPages = setOf(1), newPostsPerRefresh = 1))
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id

        assertTrue(runCatching { repository.fetchTimeline(FeedFilter(), viewer) }.exceptionOrNull() is NexusException.Network)
        val first = repository.fetchTimeline(FeedFilter(), viewer).posts
        assertEquals("a failed request finds nothing new", nexus.compositeIds.take(10), first.map { it.id })
        assertTrue(
            runCatching { repository.fetchMoreTimeline(FeedFilter(), viewer, before = first.last().details.indexedAt, skip = 10) }
                .exceptionOrNull() is NexusException.Network,
        )

        val refreshed = repository.fetchTimeline(FeedFilter(), viewer).posts.map { it.id }
        assertEquals(nexus.compositeIds.take(10), refreshed)
        assertEquals("one new post on top", first.map { it.id }.take(9), refreshed.drop(1))
    }

    @Test
    fun aSourceBuiltLaterTheSameDayAnswersTheSamePostsAsItsCacheHolds() = runTest(timeout = 10.seconds) {
        val morning = SyntheticNexus(clock = { now }, latencyMillis = 0)
        val evening = SyntheticNexus(clock = { now + 5 * 3_600_000 }, latencyMillis = 0)
        val viewer = SyntheticNexus.VIEWER.id
        val cached = repository(morning).fetchTimeline(FeedFilter(), viewer).posts
        val answered = repository(evening).fetchTimeline(FeedFilter(), viewer).posts
        assertEquals(cached.map { it.id to it.details.indexedAt }, answered.map { it.id to it.details.indexedAt })
    }

    @Test
    fun everyRequestIsAnsweredWithoutLeavingTheSource() = runTest(timeout = 10.seconds) {
        val nexus = source()
        repository(nexus).fetchTimeline(FeedFilter(), SyntheticNexus.VIEWER.id)
        assertTrue(nexus.requests.isNotEmpty())
        assertTrue(nexus.requests.all { URI(it.url).host == "synthetic-nexus.invalid" })
    }
}
