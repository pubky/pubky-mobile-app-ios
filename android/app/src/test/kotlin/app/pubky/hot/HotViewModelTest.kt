package app.pubky.hot

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import app.pubky.home.LoadPhase
import app.pubky.home.queryValue
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.Fixtures
import app.pubky.nexus.HotFilter
import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.notFound
import app.pubky.nexus.ok
import app.pubky.nexus.path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/** Hot's state holder against a fake Nexus, the real repository and a real cache: iOS's `HotAndSearchModelTests`, and what Android adds. */
@OptIn(ExperimentalCoroutinesApi::class)
class HotViewModelTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    private var now = 1_800_000_000_000L
    private lateinit var directory: File

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        directory = folder.newFolder("nexus-cache")
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun test(body: suspend TestScope.() -> Unit) = runTest(timeout = 10.seconds) { body() }

    /**
     * Hot tags, people and posts that say which filter asked for them, and [round]. A request [holding] matches waits until [release]; it then
     * answers whatever became of who asked, as a server does.
     */
    private class FakeHotNexus : NexusTransport {
        val requests = mutableListOf<NexusHttpRequest>()
        var round = ""
        var fails: (NexusHttpRequest) -> Boolean = { false }
        var isEmpty = false
        var holding: (NexusHttpRequest) -> Boolean = { false }
        private val held = mutableListOf<CompletableDeferred<Unit>>()
        val heldCount: Int get() = held.count { !it.isCompleted }

        fun release(index: Int) = held[index].complete(Unit)

        fun releaseAll() = held.forEach { it.complete(Unit) }

        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            requests += request
            val answered = round
            val failed = fails(request)
            if (holding(request)) {
                val gate = CompletableDeferred<Unit>().also { held += it }
                withContext(NonCancellable) { gate.await() }
            }
            if (failed) throw IOException("no route to host")
            val filter = "${request.queryValue("reach") ?: request.queryValue("source")?.takeIf { it != "influencers" } ?: "all"}-${request.queryValue("timeframe")}$answered"
            return when {
                request.path == "/v1/stream/users/by_ids" ->
                    ok(request.bodyStrings("user_ids").joinToString(",", "[", "]") { Fixtures.userJson(it, "Name of ${it.take(4)}") })
                isEmpty -> ok("[]")
                request.path == "/v1/tags/hot" -> ok(
                    (1..5).joinToString(",", "[", "]") {
                        """{"label":"$filter-$it","taggers_id":["${Fixtures.AUTHOR_A}","${Fixtures.AUTHOR_B}"],"tagged_count":$it,"taggers_count":2}"""
                    },
                )
                request.path == "/v1/stream/users" -> ok("[${Fixtures.userJson(Fixtures.AUTHOR_C, filter)}]")
                request.path == "/v1/stream/posts" -> ok("[${Fixtures.postJson(Fixtures.AUTHOR_A, filter, 1)}]")
                else -> notFound
            }
        }

        fun urls(path: String): List<String> = requests.filter { it.path == path }.map { it.url.removePrefix("https://nexus.pubky.app") }
    }

    private fun TestScope.reader(nexus: NexusTransport): NexusReader {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = NexusCache(directory, now = { now }, ioDispatcher = dispatcher)
        val client = NexusClient(nexus, dispatcher)
        return NexusReader(Fixtures.VIEWER, NexusRepository(client, NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache))
    }

    private fun TestScope.hot(nexus: NexusTransport, saved: SavedStateHandle = SavedStateHandle()) = HotViewModel(reader(nexus), saved)

    private val HotViewModel.labels get() = state.value.tags.items.map { it.label }
    private val HotViewModel.names get() = state.value.users.items.map { it.details.name }
    private val HotViewModel.postIds get() = posts.state.value.posts.map { it.details.id }
    private fun labels(filter: String) = (1..5).map { "$filter-$it" }

    private val today = HotFilter(FeedReach.FRIENDS, HotTimeframe.TODAY)

    @Test
    fun hotLoadsTagsUsersAndPostsForTheFilter() = test {
        val nexus = FakeHotNexus()
        val holder = hot(nexus)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loaded to LoadPhase.Loaded, holder.state.value.tags.phase to holder.state.value.users.phase)
        assertEquals(labels("all-this_month").take(3) to labels("all-this_month").drop(3), holder.state.value.run { featured.map { it.label } to overview.map { it.label } })
        assertEquals(listOf("all-this_month"), holder.names)
        assertEquals(FeedSort.POPULARITY, holder.posts.filter.sort)
        assertEquals("everyone's have no reach", listOf("/v1/tags/hot?limit=40&taggers_limit=3&timeframe=this_month"), nexus.urls("/v1/tags/hot"))
        val viewer = Fixtures.VIEWER
        assertEquals(
            listOf("/v1/stream/users?source=influencers&user_id=$viewer&viewer_id=$viewer&timeframe=this_month&limit=10"),
            nexus.urls("/v1/stream/users"),
        )
        assertEquals(listOf("/v1/stream/posts?source=all&viewer_id=$viewer&sorting=total_engagement&limit=10"), nexus.urls("/v1/stream/posts"))
        assertEquals("the people on the cards, once each", setOf(Fixtures.AUTHOR_A, Fixtures.AUTHOR_B), holder.state.value.taggers.keys)

        nexus.requests.clear()
        holder.change { today }
        advanceUntilIdle()
        assertEquals(listOf("/v1/tags/hot?limit=40&taggers_limit=3&timeframe=today&reach=friends&user_id=$viewer"), nexus.urls("/v1/tags/hot"))
        assertEquals(
            listOf("/v1/stream/users?source=influencers&user_id=$viewer&viewer_id=$viewer&reach=friends&timeframe=today&limit=10"),
            nexus.urls("/v1/stream/users"),
        )
        assertEquals(
            listOf("/v1/stream/posts?source=friends&observer_id=$viewer&viewer_id=$viewer&sorting=total_engagement&limit=10"),
            nexus.urls("/v1/stream/posts"),
        )
        assertEquals(labels("friends-today"), holder.labels)
        val asked = nexus.requests.size
        holder.change { it.copy(reach = FeedReach.FRIENDS) }
        holder.onAppear()
        advanceUntilIdle()
        assertEquals("nothing for the filter that is shown", asked, nexus.requests.size)
    }

    @Test
    fun resultsForAFilterTheReaderLeftDoNotOverwriteTheNewOnes() = test {
        val nexus = FakeHotNexus()
        nexus.holding = { "by_ids" !in it.url }
        val holder = hot(nexus)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals("tags, people and posts of the first filter are out", 3, nexus.heldCount)

        nexus.holding = { false }
        holder.change { today }
        advanceUntilIdle()
        fun assertTodays(why: String) {
            assertEquals(why, labels("friends-today"), holder.labels)
            assertEquals(why, listOf("friends-today"), holder.names)
            assertEquals(why, listOf("friends-null"), holder.postIds)
            assertEquals(why, LoadPhase.Loaded to LoadPhase.Loaded, holder.state.value.tags.phase to holder.state.value.users.phase)
        }
        assertTodays("the newest filter's answers do not wait for the older ones'")
        nexus.releaseAll()
        advanceUntilIdle()
        assertTodays("the older answers are dropped")
    }

    /** All time, today, and all time again: the answers come in another order than the requests went out. */
    @Test
    fun ofSeveralRequestsForOneFilterTheNewestAnswerStays() = test {
        val nexus = FakeHotNexus()
        val holder = hot(nexus)
        holder.onAppear()
        advanceUntilIdle()
        nexus.holding = { it.path == "/v1/tags/hot" }
        nexus.round = "-older"
        holder.refresh()
        advanceUntilIdle()
        nexus.round = "-newer"
        holder.refresh()
        advanceUntilIdle()
        assertEquals(2, nexus.heldCount)
        nexus.release(1)
        advanceUntilIdle()
        assertEquals(labels("all-this_month-newer"), holder.labels)
        nexus.release(0)
        advanceUntilIdle()
        assertEquals(labels("all-this_month-newer"), holder.labels)
    }

    @Test
    fun aLateFailureOfAFilterThatWasLeftIsNotTold() = test {
        val nexus = FakeHotNexus()
        nexus.fails = { true }
        nexus.holding = { true }
        val holder = hot(nexus)
        holder.onAppear()
        advanceUntilIdle()
        nexus.fails = { false }
        nexus.isEmpty = true
        nexus.holding = { false }
        holder.change { today }
        advanceUntilIdle()
        nexus.releaseAll()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loaded, holder.state.value.tags.phase)
        assertEquals(LoadPhase.Loaded, holder.state.value.users.phase)
        assertEquals(LoadPhase.Loaded, holder.posts.state.value.phase)
        assertTrue("nothing is hot there", holder.labels.isEmpty() && holder.names.isEmpty())
    }

    @Test
    fun aFailureWithNothingToShowCanBeTriedAgainAndOneUnderAListSaysNothing() = test {
        val nexus = FakeHotNexus()
        nexus.fails = { it.path == "/v1/tags/hot" }
        val holder = hot(nexus)
        holder.onAppear()
        advanceUntilIdle()
        val phase = holder.state.value.tags.phase
        assertTrue("$phase", phase is LoadPhase.Failed && phase.error is NexusException.Network)
        assertEquals("the others are not held up", listOf("all-this_month"), holder.names)

        nexus.fails = { false }
        holder.refresh()
        advanceUntilIdle()
        assertEquals(labels("all-this_month"), holder.labels)

        nexus.fails = { true }
        val refresh = holder.refresh()
        advanceUntilIdle()
        assertTrue("the pull ends", refresh.isCompleted)
        assertEquals(LoadPhase.Loaded, holder.state.value.tags.phase)
        assertEquals(labels("all-this_month"), holder.labels)
    }

    @Test
    fun aFreshCacheAsksForNothingAndAStaleOneShowsWhileItRefreshes() = test {
        hot(FakeHotNexus()).onAppear()
        advanceUntilIdle()

        now += NexusPolicy.HOT_TTL.inWholeMilliseconds / 2
        val fresh = FakeHotNexus()
        val holder = hot(fresh).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals(labels("all-this_month"), holder.labels)
        assertEquals(listOf("all-this_month"), holder.names)
        assertEquals("who the taggers are comes from the cache too", 2, holder.state.value.taggers.size)
        assertTrue("${fresh.requests.map { it.path }}", fresh.requests.isEmpty())

        now += NexusPolicy.HOT_TTL.inWholeMilliseconds
        val stale = FakeHotNexus().apply { round = "-new"; holding = { it.path == "/v1/tags/hot" } }
        val refreshing = hot(stale).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals(labels("all-this_month") to LoadPhase.Loaded, refreshing.labels to refreshing.state.value.tags.phase)
        stale.releaseAll()
        advanceUntilIdle()
        assertEquals(labels("all-this_month-new"), refreshing.labels)
    }

    @Test
    fun theLoginsEndDropsWhatIsStillOut() = test {
        for (failing in listOf(false, true)) {
            directory = folder.newFolder()
            val nexus = FakeHotNexus()
            nexus.fails = { failing }
            nexus.holding = { true }
            val reader = reader(nexus)
            val holder = HotViewModel(reader, SavedStateHandle())
            holder.onAppear()
            advanceUntilIdle()
            assertEquals(3, nexus.heldCount)
            reader.close()
            reader.repository.activate(Fixtures.AUTHOR_B)
            nexus.holding = { false }
            nexus.releaseAll()
            advanceUntilIdle()
            assertEquals(HotState(), holder.state.value)
            assertEquals(LoadPhase.Idle, holder.posts.state.value.phase)
            assertTrue("nothing is stored for whoever is next", reader.repository.cachedHotTags(HotFilter(), Fixtures.VIEWER).valueOrNull == null)
            // The posts' own fetch asks for their authors before the login is found to have ended.
            val asked = nexus.requests.size
            assertEquals(if (failing) emptyList() else listOf("/v1/stream/users/by_ids"), nexus.requests.drop(3).map { it.path })
            holder.change { today }
            advanceUntilIdle()
            assertEquals("nor is anything asked for", asked, nexus.requests.size)
        }
    }

    @Test
    fun savedStateHasTheTabAndTheFilterAndOnlyForTheirViewer() = test {
        val saved = SavedStateHandle()
        val holder = hot(FakeHotNexus(), saved)
        holder.select(HotSection.USERS)
        holder.change { today }
        advanceUntilIdle()
        fun copy() = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        assertFalse("no content", saved.keys().any { "friends-" in saved.get<Any?>(it).toString() })

        val nexus = FakeHotNexus()
        val restored = hot(nexus, copy())
        assertEquals(HotSection.USERS to today, restored.state.value.run { section to filter })
        assertEquals(today.postsFilter, restored.posts.filter)

        val other = copy().also { it["hot.viewer"] = Fixtures.AUTHOR_A }
        assertEquals(HotState(), hot(nexus, other).state.value)
    }

    @Test
    fun leavingTheScreenForGoodEndsTheRequestsForItsPostsToo() = test {
        val nexus = FakeHotNexus()
        nexus.holding = { true }
        val store = ViewModelStore()
        val holder = hot(nexus)
        store.put("hot", holder)
        holder.onAppear()
        advanceUntilIdle()
        store.clear()
        nexus.releaseAll()
        advanceUntilIdle()
        assertTrue(holder.postIds.isEmpty() && holder.labels.isEmpty())
    }

    /** As iOS's `AccountScopeTests`: what is hot is hot for one viewer. */
    @Test
    fun theCacheKeysNameTheFilterAndTheViewer() {
        assertEquals("hot:tags:all:this_month:v", Key.hotTags(HotFilter(), "v"))
        assertEquals("hot:users:friends:today:v", Key.hotUsers(today, "v"))
        assertEquals("network:this_week", HotFilter(FeedReach.NETWORK, HotTimeframe.THIS_WEEK).cacheKeyComponent)
        val url = NexusEndpoints(NexusConfiguration.PRODUCTION).hotTags(HotFilter(FeedReach.NETWORK, HotTimeframe.ALL_TIME), "v", 40, 3)
        assertEquals("https://nexus.pubky.app/v1/tags/hot?limit=40&taggers_limit=3&timeframe=all_time&reach=wot&user_id=v", url)
    }
}
