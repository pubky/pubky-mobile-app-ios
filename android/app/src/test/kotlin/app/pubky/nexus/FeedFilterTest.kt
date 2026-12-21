package app.pubky.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `FeedFilter.query(viewer:)`: which source, observer and author each drawer choice sends. */
class FeedFilterTest {
    private val viewer = Fixtures.VIEWER

    @Test
    fun theDefaultIsTheViewersNetworkNewestFirst() {
        assertEquals(
            PostStreamQuery(StreamSource.WOT, observerId = viewer, viewerId = viewer, sorting = StreamSorting.TIMELINE),
            FeedFilter().query(viewer),
        )
    }

    @Test
    fun eachReachPicksItsSourceAndObserver() {
        assertEquals(PostStreamQuery(StreamSource.FOLLOWING, observerId = viewer, viewerId = viewer), FeedFilter(reach = FeedReach.FOLLOWING).query(viewer))
        assertEquals(PostStreamQuery(StreamSource.FRIENDS, observerId = viewer, viewerId = viewer), FeedFilter(reach = FeedReach.FRIENDS).query(viewer))
        assertEquals(PostStreamQuery(StreamSource.AUTHOR, authorId = viewer, viewerId = viewer), FeedFilter(reach = FeedReach.ME).query(viewer))
        assertEquals(PostStreamQuery(StreamSource.ALL, viewerId = viewer), FeedFilter(reach = FeedReach.ALL).query(viewer))
    }

    @Test
    fun anAuthorFeedIgnoresReach() {
        assertEquals(PostStreamQuery(StreamSource.AUTHOR, authorId = "a", viewerId = viewer), FeedFilter(reach = FeedReach.FOLLOWING, author = "a").query(viewer))
        assertEquals(
            PostStreamQuery(StreamSource.AUTHOR_REPLIES, authorId = "a", viewerId = viewer),
            FeedFilter(author = "a", authorReplies = true).query(viewer),
        )
    }

    @Test
    fun sortKindAndTagsPassThrough() {
        val query = FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY, kind = FeedKind.POSTS, tags = listOf("a", "b")).query(viewer)
        assertEquals(StreamSorting.ENGAGEMENT, query.sorting)
        assertEquals("note", query.kind)
        assertEquals(listOf("a", "b"), query.tags)
        assertTrue(FeedFilter(sort = FeedSort.POPULARITY).pagesByOffset)
        assertFalse(FeedFilter().pagesByOffset)
        assertEquals(listOf(null, "note", "collection", "article", "image", "video", "link", "file"), FeedKind.entries.map { it.kind })
    }
}
