package app.pubky.home

import app.pubky.home.VisibleFeed.Body
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.Fixtures.AUTHOR_A
import app.pubky.nexus.Fixtures.AUTHOR_B
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPost
import app.pubky.nexus.TimelinePost
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** What a list shows without the posts of muted authors, and when it pages on by itself (iOS `PostListView`). */
class VisibleFeedTest {
    private val muted = setOf(AUTHOR_B)

    private fun post(author: String, id: String): TimelinePost =
        TimelinePost(NexusClient.json.decodeFromString(NexusPost.serializer(), Fixtures.postJson(author, id, 1)), attachments = emptyList())

    private val shown = post(AUTHOR_A, "A1")
    private val hidden = post(AUTHOR_B, "B1")

    private fun state(vararg posts: TimelinePost, reachedEnd: Boolean = false, error: NexusException? = null) =
        HomeTimelineState(phase = LoadPhase.Loaded, posts = posts.toList(), reachedEnd = reachedEnd, pagingError = error)

    @Test
    fun postsByMutedAuthorsAreLeftOutAndSomeoneElsesRepostOfOneStays() {
        val repost = post(AUTHOR_A, "A2").copy(original = EmbeddedPost(hidden.post, attachments = emptyList()))
        assertEquals(listOf(shown, repost), VisibleFeed(state(shown, hidden, repost), muted).posts)
        assertEquals(listOf(shown, hidden), VisibleFeed(state(shown, hidden), emptySet()).posts)
    }

    @Test
    fun itPagesOnFromAHiddenLastPostUntilTheEnd() {
        assertTrue(VisibleFeed(state(shown, hidden), muted).endsHidden)
        assertTrue("a page that is all muted", VisibleFeed(state(hidden), muted).endsHidden)
        assertFalse("the last row asks", VisibleFeed(state(hidden, shown), muted).endsHidden)
        assertFalse(VisibleFeed(state(shown, hidden, reachedEnd = true), muted).endsHidden)
        assertFalse(VisibleFeed(state(shown, hidden), emptySet()).endsHidden)
        assertFalse(VisibleFeed(state(hidden).copy(phase = LoadPhase.Loading), muted).endsHidden)
    }

    @Test
    fun withNothingToShowItSaysWhy() {
        val failed = NexusException.Network(IOException("no route to host"))
        assertEquals(Body.Posts, VisibleFeed(state(hidden, shown), muted).body)
        assertEquals(Body.Empty, VisibleFeed(state(reachedEnd = true), muted).body)
        assertEquals(Body.AllMuted, VisibleFeed(state(hidden, reachedEnd = true), muted).body)
        assertEquals(Body.Paging, VisibleFeed(state(hidden), muted).body)
        assertEquals(failed, (VisibleFeed(state(hidden, error = failed), muted).body as Body.PagingFailed).error)
    }

    @Test
    fun theViewersNewPostsComeFirstAndTheirDeletedOnesAreLeftOutWithoutMovingTheEnd() {
        val own = post(AUTHOR_A, "OWN")
        val state = state(shown, post(AUTHOR_A, "A2"))
        val visible = VisibleFeed(state, muted, onTop = listOf(own), removed = setOf(shown.id))
        assertEquals(listOf(own.id, "$AUTHOR_A:A2"), visible.posts.map { it.id })
        assertFalse(visible.endsHidden)

        // The last loaded post is what paging goes by, whatever is above it.
        assertTrue(VisibleFeed(state(shown), emptySet(), onTop = listOf(own), removed = setOf(shown.id)).endsHidden)
        assertFalse(VisibleFeed(state(shown), emptySet(), onTop = listOf(own)).endsHidden)
    }

    @Test
    fun aMutedAuthorsPostStaysHiddenInWhatIsPutOnTopToo() {
        assertEquals(listOf(shown), VisibleFeed(state(shown), muted, onTop = listOf(hidden)).posts)
    }

    @Test
    fun aListWhoseEveryPostWasDeletedIsEmptyAndNotMuted() {
        assertEquals(Body.Empty, VisibleFeed(state(shown, reachedEnd = true), muted, removed = setOf(shown.id)).body)
        assertEquals(Body.Posts, VisibleFeed(state(reachedEnd = true), muted, onTop = listOf(shown)).body)
    }
}
