package app.pubky.collections

import androidx.lifecycle.SavedStateHandle
import app.pubky.bookmarks.bookmarksTest
import app.pubky.home.AUTHOR
import app.pubky.home.HomeTimelineState
import app.pubky.home.LoadPhase
import app.pubky.home.ScrollAnchor
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.compose.nexusPost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the Collections destination lists (iOS `CollectionsView`). */
class CollectionsDestinationTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val post = nexusPost("C1", author = AUTHOR, kind = "collection")

    private fun state(phase: LoadPhase = LoadPhase.Loaded, count: Int = 1, reachedEnd: Boolean = true, isLoadingMore: Boolean = false) =
        HomeTimelineState(posts = List(count) { post }, phase = phase, reachedEnd = reachedEnd, isLoadingMore = isLoadingMore)

    private fun keys(mine: HomeTimelineState, followed: HomeTimelineState, discover: HomeTimelineState) =
        collectionsRows(CollectionsSection.entries.zip(listOf(mine, followed, discover)).toMap()) { it.posts }.map { it.key }

    @Test
    fun mineAndDiscoverAreAskedForAsOnIos() {
        val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)
        val viewer = Fixtures.VIEWER
        fun query(section: CollectionsSection) = endpoints.postStream(section.filter(viewer).query(viewer)).substringAfter('?')
        assertEquals("source=author&viewer_id=$viewer&author_id=$viewer&sorting=timeline&kind=collection&limit=10", query(CollectionsSection.MINE))
        assertEquals("source=all&viewer_id=$viewer&sorting=total_engagement&kind=collection&limit=10", query(CollectionsSection.DISCOVER))
        assertTrue("the viewer's private list", CollectionsSection.FOLLOWED.filter(viewer).bookmarks)
    }

    @Test
    fun aCollectionCanBeInEverySectionAndEachPagesByItself() {
        val keys = keys(state(), state(reachedEnd = false), state(reachedEnd = false, isLoadingMore = true))
        assertEquals(keys, keys.distinct())
        assertEquals(
            listOf(
                "collections.mine.title", "bookmarks", "collections.mine:${post.id}",
                "collections.followed.title", "collections.followed:${post.id}", "collections.followed.more",
                "collections.discover.title", "collections.discover:${post.id}", "collections.discover.more",
            ),
            keys,
        )
    }

    @Test
    fun aSectionLoadsAndFailsAloneAndOnlyDiscoverSaysThatItIsEmpty() {
        val empty = state(count = 0)
        val titles = listOf("collections.mine.title", "bookmarks", "collections.followed.title", "collections.discover.title")
        assertEquals(titles + "collections.discover.empty", keys(empty, empty, empty))
        assertEquals(
            listOf(titles[0], titles[1], "collections.mine.status", titles[2], "collections.followed.status", titles[3], "collections.discover:${post.id}"),
            keys(state(LoadPhase.Loading, 0), state(LoadPhase.Failed(NexusException.Network()), 0), state()),
        )
    }

    @Test
    fun newCollectionIsUnderTheViewersOwnWhateverCameOfThem() {
        for (mine in listOf(state(reachedEnd = false), state(LoadPhase.Loading, 0), state(LoadPhase.Failed(NexusException.Network()), 0))) {
            val keys = collectionsRows(CollectionsSection.entries.associateWith { if (it == CollectionsSection.MINE) mine else state() }, canCreate = true) { it.posts }.map { it.key }
            assertEquals(keys.indexOf("collections.followed.title") - 1, keys.indexOf("new"))
        }
    }

    @Test
    fun nothingOfAFollowedCollectionIsInAText() {
        val states = mapOf(CollectionsSection.FOLLOWED to state(reachedEnd = false))
        val rows = collectionsRows(states) { it.posts }
        val card = rows.filterIsInstance<CollectionsRow.Card>().single()
        assertTrue(AUTHOR in card.key && "C1" in card.key)
        for (text in listOf(rows, states, ScrollAnchor(card.key, 0)).map { it.toString() }) {
            assertFalse(text, AUTHOR in text || "C1" in text)
        }
    }

    /** After process death: the place is the viewer's who left it, and what is drawn before the return is not recorded over it. */
    @Test
    fun theSavedPlaceIsReturnedToOnceAndOnlyByItsViewer() = bookmarksTest(disk.root) { rig ->
        val saved = SavedStateHandle()
        val place = ScrollAnchor("collections.discover:${post.id}", 12)
        CollectionsViewModel(rig.own.reader, saved).onScrolled(place)
        val rebuilt = CollectionsViewModel(rig.own.reader, saved)
        rebuilt.onScrolled(ScrollAnchor("bookmarks", 0))
        assertEquals(place, rebuilt.restoredAnchor)
        rebuilt.consumeRestoredAnchor()
        rebuilt.onScrolled(ScrollAnchor("bookmarks", 0))
        assertEquals("bookmarks", CollectionsViewModel(rig.own.reader, saved).restoredAnchor?.postId)
        assertNull(CollectionsViewModel(NexusReader(AUTHOR, rig.own.repository), saved).restoredAnchor)
    }
}
