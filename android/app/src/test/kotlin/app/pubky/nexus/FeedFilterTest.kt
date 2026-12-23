package app.pubky.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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

    /** What iOS's `FeedFilter.query` and `NexusEndpoints` give, written out: every choice the drawer offers. */
    @Test
    fun everyChoiceOfTheDrawerMakesIosRequest() {
        val reaches = mapOf(
            FeedReach.NETWORK to "source=wot&observer_id=$viewer&viewer_id=$viewer",
            FeedReach.FOLLOWING to "source=following&observer_id=$viewer&viewer_id=$viewer",
            FeedReach.FRIENDS to "source=friends&observer_id=$viewer&viewer_id=$viewer",
            FeedReach.ME to "source=author&viewer_id=$viewer&author_id=$viewer",
            FeedReach.ALL to "source=all&viewer_id=$viewer",
        )
        val sorts = mapOf(FeedSort.RECENT to "&sorting=timeline", FeedSort.POPULARITY to "&sorting=total_engagement")
        val kinds = mapOf(
            FeedKind.ALL to "", FeedKind.POSTS to "&kind=note", FeedKind.COLLECTIONS to "&kind=collection",
            FeedKind.ARTICLES to "&kind=article", FeedKind.IMAGES to "&kind=image", FeedKind.VIDEOS to "&kind=video",
            FeedKind.LINKS to "&kind=link", FeedKind.FILES to "&kind=file",
        )
        val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)
        for (reach in FeedReach.entries) for (sort in FeedSort.entries) for (kind in FeedKind.entries) {
            assertEquals(
                "https://nexus.pubky.app/v1/stream/posts?" + reaches[reach] + sorts[sort] + kinds[kind] + "&limit=10",
                endpoints.postStream(FeedFilter(reach, sort, kind).query(viewer)),
            )
        }
    }

    /** What a saved feed asks for: its tags beside everything its reach sends, joined by a comma. */
    @Test
    fun theTagsOfASavedFeedGoWithEveryReach() {
        val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)
        for (reach in FeedReach.entries) {
            fun parameters(tags: List<String>) = endpoints.postStream(FeedFilter(reach, tags = tags).query(viewer)).substringAfter('?').split('&')
            assertEquals("$reach", listOf("tags=mining,bitcoin"), parameters(listOf("mining", "bitcoin")) - parameters(emptyList()).toSet())
            assertEquals("$reach", emptyList<String>(), parameters(emptyList()) - parameters(listOf("mining", "bitcoin")).toSet())
        }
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

    /** What is saved is private: there is no request to ask Nexus for it with. */
    @Test
    fun bookmarksAreAListOfTheirOwnThatIsNeverAsked() {
        val bookmarks = FeedFilter(reach = FeedReach.ALL, bookmarks = true)
        assertThrows(IllegalStateException::class.java) { bookmarks.query(viewer) }
        assertTrue(bookmarks.pagesByOffset)
        val keys = listOf(bookmarks, bookmarks.copy(kind = FeedKind.COLLECTIONS), bookmarks.copy(bookmarks = false)).map { NexusRepository.Key.timeline(it, viewer) }
        assertEquals(keys, keys.distinct())
    }
}
