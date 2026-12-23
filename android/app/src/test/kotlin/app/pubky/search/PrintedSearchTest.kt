package app.pubky.search

import app.pubky.home.HomeTimelineState
import app.pubky.home.ScrollAnchor
import app.pubky.nexus.CacheEntry
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusFilesByIdsBody
import app.pubky.nexus.NexusPostsByIdsBody
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUsersByIdsBody
import app.pubky.nexus.PostStreamQuery
import app.pubky.nexus.StreamSource
import app.pubky.nexus.TimelinePage
import app.pubky.posttext.PostLink
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a search or a chosen tag goes through never prints the tag, nor who looks or who is found: a log or a crash report could hold it. */
class PrintedSearchTest {
    @Test
    fun nothingOnTheWayOfASearchPrintsWhatItIsForOrWhose() {
        val filter = FeedFilter(tags = listOf(TAG), author = PUBKY)
        val page = TimelinePage(emptyList(), returned = 3)
        val query = PostStreamQuery(StreamSource.ALL, observerId = PUBKY, viewerId = PUBKY, authorId = PUBKY, postId = "1", tags = listOf(TAG))
        val printed = mapOf(
            "FeedFilter" to filter,
            "PostStreamQuery" to query,
            "HomeTimelineState" to HomeTimelineState(filter),
            "ScrollAnchor" to ScrollAnchor("person-$PUBKY", 0),
            "NexusTag" to NexusTag(TAG, listOf(PUBKY), 1),
            "NexusPostsByIdsBody" to NexusPostsByIdsBody(listOf("$PUBKY:1"), PUBKY, false),
            "NexusUsersByIdsBody" to NexusUsersByIdsBody(listOf(PUBKY), PUBKY, 0),
            "NexusFilesByIdsBody" to NexusFilesByIdsBody(listOf("pubky://$PUBKY/pub/pubky.app/files/1")),
            "TimelinePage" to page,
            "Tag" to PostLink.Tag(TAG),
            "Profile" to PostLink.Profile(PUBKY),
            "Post" to PostLink.Post(PUBKY, "1"),
        )
        for ((name, value) in printed) assertEquals("$name(<redacted>)", value.toString())
        // The cache's wrappers print what they hold, which prints nothing.
        assertEquals("Fresh(value=TimelinePage(<redacted>))", LocalFirstRead.Fresh(page).toString())
        assertEquals("CacheEntry(value=TimelinePage(<redacted>), storedAt=0)", CacheEntry(page, 0).toString())
    }

    private companion object {
        const val TAG = "bitcoin"
        const val PUBKY = "somebody"
    }
}
