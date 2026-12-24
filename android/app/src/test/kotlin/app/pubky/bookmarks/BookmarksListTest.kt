package app.pubky.bookmarks

import androidx.lifecycle.SavedStateHandle
import app.pubky.compose.nexusPost
import app.pubky.home.AUTHOR
import app.pubky.home.Answer
import app.pubky.home.FakeNexus
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.LoadPhase
import app.pubky.nexus.FeedKind
import app.pubky.nexus.Fixtures
import app.pubky.nexus.path
import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The Bookmarks list: the viewer's private list, whose posts Nexus gives by id, in Home's holder. */
@OptIn(ExperimentalCoroutinesApi::class)
class BookmarksListTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val nexus = FakeNexus().apply { postsById = { ids -> Answer.Body(ids.joinToString(",", "[", "]", transform = ::post)) } }

    /** `P07` was indexed at 7. A collection starts with C, what Nexus answers malformed with X, and what it does not know with N. */
    private fun post(compositeId: String): String {
        val id = compositeId.substringAfter(':')
        val json = Fixtures.postJson(AUTHOR, id, indexedAt = id.drop(1).toLong())
        return when (id.first()) {
            'C' -> json.replace("\"kind\":\"short\"", "\"kind\":\"collection\"")
            'X' -> """{"details":{"id":"$id"}}"""
            'N' -> "null"
            else -> json
        }
    }

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun test(body: suspend TestScope.(BookmarksRig) -> Unit) = bookmarksTest(disk.root, nexus, body)

    private fun BookmarksRig.list(kind: FeedKind = FeedKind.ALL) =
        HomeTimelineViewModel(own.reader, SavedStateHandle(), Bookmarks.bookmarksFilter(kind), bookmarks::addresses)

    private fun BookmarksRig.storeAll(ids: List<String>) = ids.forEach { store("$AUTHOR:$it") }

    private val HomeTimelineViewModel.ids get() = state.value.posts.map { it.details.id }

    private fun ids(range: IntProgression) = range.map { "P%02d".format(it) }

    @Test
    fun theSavedPostsAreAskedForByIdAndShownNewestFirst() = test { rig ->
        rig.storeAll(listOf("P02", "C09", "P03", "P01"))
        val list = rig.list().apply { onAppear() }
        advanceUntilIdle()
        assertEquals(ids(3 downTo 1), list.ids)
        assertTrue(list.state.value.reachedEnd)
        assertTrue("and never as a list of Nexus's", nexus.requests.none { it.path == "/v1/stream/posts" })
        val collections = rig.list(FeedKind.COLLECTIONS).apply { onAppear() }
        advanceUntilIdle()
        assertEquals(listOf("C09"), collections.ids)
    }

    /** R1's rule: neither what Nexus answers malformed or does not know, nor what is there twice, makes a page look like the last. */
    @Test
    fun malformedUnknownAndRepeatedEntriesNeitherEndTheListNorHideTheOthers() = test { rig ->
        rig.storeAll(ids(1..25) + listOf("X30", "X31", "N32"))
        for (id in ids(20..25)) rig.session.stored["pubky://${rig.login.owner}/priv/social/v1/bookmarks/~$id.json"] =
            "target=pubky://$AUTHOR/pub/pubky.app/posts/$id"
        val list = rig.list().apply { onAppear() }
        advanceUntilIdle()
        assertEquals(ids(25 downTo 16), list.ids)
        list.loadMore()
        advanceUntilIdle()
        assertEquals(ids(25 downTo 6), list.ids)
        list.loadMore()
        advanceUntilIdle()
        assertEquals(ids(25 downTo 1), list.ids)
        assertTrue(list.state.value.reachedEnd)
    }

    /** What another client saved meanwhile moves every page: the overlap is left out, and paging goes on. */
    @Test
    fun aPageThatRepeatsPostsAddsOnlyTheNewOnes() = test { rig ->
        rig.storeAll(ids(1..25))
        val list = rig.list().apply { onAppear() }
        advanceUntilIdle()
        rig.storeAll(ids(26..29))
        list.loadMore()
        advanceUntilIdle()
        list.loadMore()
        advanceUntilIdle()
        assertEquals(ids(25 downTo 1), list.ids)
    }

    @Test
    fun aListThatCannotBeReadFailsLikeAnyOtherAndAnEmptyOneIsEmpty() = test { rig ->
        val listing = rig.session.listing
        rig.session.listing = { throw GrantException.Network() }
        val list = rig.list().apply { onAppear() }
        advanceUntilIdle()
        assertTrue(list.state.value.phase is LoadPhase.Failed)
        rig.session.listing = listing
        list.retry()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loaded, list.state.value.phase)
        assertTrue(list.ids.isEmpty() && list.state.value.reachedEnd && nexus.requests.isEmpty())
    }

    @Test
    fun aPostTheViewerPublishedIsNotAmongTheirBookmarks() = test { rig ->
        rig.own.published.record(rig.own.prepared("NEW"), emptyList(), author = null)
        assertEquals(emptyList<Any>(), rig.own.published.onTop(Bookmarks.bookmarksFilter(), listOf(nexusPost("OLD"))))
    }
}
