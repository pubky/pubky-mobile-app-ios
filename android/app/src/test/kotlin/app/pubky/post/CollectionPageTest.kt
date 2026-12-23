package app.pubky.post

import androidx.lifecycle.SavedStateHandle
import app.pubky.home.AUTHOR
import app.pubky.home.Answer
import app.pubky.home.FakeNexus
import app.pubky.home.LoadPhase
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.ok
import app.pubky.nexus.path
import app.pubky.posttext.PostLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A collection's own page: the posts it names, in the place of the replies (iOS `PostDetailModel.loadItems`). */
@OptIn(ExperimentalCoroutinesApi::class)
class CollectionPageTest {
    @get:Rule
    val disk = TemporaryFolder()

    private var now = 1_800_000_000_000L

    /** What the collection names now; null once it is deleted. */
    private var named: List<String>? = listOf("B", "A")
    private val known = mutableSetOf("A", "B", "C")
    private var isDown = false

    private val lists = FakeNexus().apply {
        // In an order of its own, as Nexus answers.
        postsById = { ids ->
            val found = ids.map { it.substringAfter(':') }.filter { it in known }.sorted()
            if (isDown) Answer.Failure else Answer.Body(found.joinToString(",", "[", "]") { Fixtures.postJson(AUTHOR, it, 1) })
        }
        stream = { Answer.Body("[${Fixtures.postJson(AUTHOR, "REPLY", 1)}]") }
    }
    private val nexus = object : NexusTransport {
        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            if (!request.path.startsWith("/v1/post/")) return lists.execute(request)
            lists.requests += request
            val post = Fixtures.postJson(AUTHOR, "PAGE", 1, "TEXT")
            val items = named?.joinToString(",") { "\\\"${if (':' in it) it else "pubky://$AUTHOR/pub/social/v1/posts/$it"}\\\"" }
            return ok(
                if (items == null) post.replace("TEXT", "[DELETED]")
                else post.replace("TEXT", "{\\\"name\\\":\\\"Good ones\\\",\\\"items\\\":[$items]}").replace("\"kind\":\"short\"", "\"kind\":\"collection\""),
            )
        }
    }

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.opened(): PostDetailViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = NexusCache(disk.root, now = { now }, ioDispatcher = dispatcher)
        val repository = NexusRepository(NexusClient(nexus, dispatcher), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache)
        return PostDetailViewModel(NexusReader(Fixtures.VIEWER, repository), PostLink.Post(AUTHOR, "PAGE"), SavedStateHandle(), reading = dispatcher).also {
            it.onAppear()
            advanceUntilIdle()
        }
    }

    private val PostDetailViewModel.items get() = state.value.items.map { it.details.id }
    private val PostDetailViewModel.phase get() = state.value.itemsPhase

    @Test
    fun itsPostsKeepItsOrderWithoutWhatIsNoPostRepeatedOrUnknown() = runTest {
        named = listOf("C", "https://example.org/x", "A", "GONE", "pubky://$AUTHOR/pub/pubky.app/posts/C", "B")
        val page = opened()
        assertEquals(listOf("C", "A", "B"), page.items)
        assertEquals(LoadPhase.Loaded, page.phase)
        val shown = page.state.value.listingItems(page.state.value.items)
        assertEquals("the reply is not among them", listOf("C", "A", "B"), shown.replies.map { it.details.id })
        assertTrue("and no page is asked for after them", shown.reachedEnd)
    }

    @Test
    fun openedAgainItIsShownWithoutARequestAndAsksForNoRepliesOnceItIsStale() = runTest {
        opened()
        lists.requests.clear()
        assertEquals(listOf("B", "A"), opened().items)
        assertEquals(emptyList<String>(), lists.requests.map { it.path })

        now += 6 * 60_000
        named = listOf("A", "C")
        assertEquals("what it names now", listOf("A", "C"), opened().items)
        assertTrue(lists.requests.none { it.path == "/v1/stream/posts" })
    }

    @Test
    fun aFailureIsToldOnlyWhereNothingIsShownAndAPullAsksAgain() = runTest {
        isDown = true
        val page = opened()
        assertTrue("${page.phase}", page.phase is LoadPhase.Failed)
        isDown = false
        page.refresh()
        advanceUntilIdle()
        assertEquals(listOf("B", "A"), page.items)
        isDown = true
        page.refresh()
        advanceUntilIdle()
        assertEquals(listOf("B", "A") to LoadPhase.Loaded, page.items to page.phase)
    }

    @Test
    fun aCollectionDeletedSinceItWasReadShowsItsRepliesAsAnyTombstoneDoes() = runTest {
        opened()
        now += 6 * 60_000
        named = null
        val page = opened()
        assertTrue(checkNotNull(page.state.value.post).isTombstone)
        assertEquals(listOf("REPLY"), page.state.value.replies.map { it.details.id })
    }
}
