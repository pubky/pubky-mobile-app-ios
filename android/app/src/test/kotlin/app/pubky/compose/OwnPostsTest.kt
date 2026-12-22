package app.pubky.compose

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUser
import app.pubky.nexus.TimelinePost
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The three overlays together, as a list, a card and a profile ask them. */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnPostsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun test(body: suspend TestScope.(OwnPostsRig) -> Unit) = runTest {
        body(OwnPostsRig(folder.newFolder(), StandardTestDispatcher(testScheduler)))
    }

    private fun user(id: String, posts: Long, replies: Long): NexusUser =
        NexusClient.json.decodeFromString(NexusUser.serializer(), Fixtures.userJson(id, "Someone"))
            .let { it.copy(counts = it.counts.copy(posts = posts, replies = replies)) }

    @Test
    fun withNothingThatAppliesEverythingIsTheVeryObjectNexusGave() = test { rig ->
        val post = nexusPost("P1", author = FRIEND, original = nexusPost("P2", author = FRIEND, replies = 2))
        val loaded = listOf(post)
        val viewer = user(VIEWER, 3, 4)
        fun check() {
            assertSame(post, rig.posts.shown(post))
            assertSame(post.original, rig.posts.shown(checkNotNull(post.original)))
        }
        check()
        assertSame(loaded, rig.posts.replies(post.id, loaded))
        assertSame(loaded, rig.posts.listed(FEED, loaded))
        assertSame(viewer, rig.posts.shown(viewer))

        // Nor does what was done to other posts touch it.
        rig.published.record(rig.prepared("N1"), emptyList(), author = null)
        rig.edited.record(rig.prepared("E1", "new"), nexusPost("E1"))
        rig.deleted.delete(nexusPost("D1")) {}
        check()
        val friend = user(FRIEND, 3, 4)
        assertSame(friend, rig.posts.shown(friend))
    }

    @Test
    fun aPostAndTheOneItRepostsShowTheirNewTextAndCounts() = test { rig ->
        val original = nexusPost("O1", content = "old words", replies = 1, reposts = 5)
        val quote = nexusPost("Q1", author = FRIEND, original = original)
        rig.edited.record(rig.prepared("O1", "new words"), original)
        rig.published.record(rig.prepared("R1", parent = original.id), emptyList(), author = null, parentReplyCount = 1)
        rig.published.record(rig.prepared("S1", content = "", reposted = original.id), emptyList(), author = null, original = original.embedded())

        for (shown in listOf(rig.posts.shown(original), checkNotNull(rig.posts.shown(quote).original).asTimelinePost())) {
            assertEquals("new words", shown.details.content)
            assertEquals(2L, shown.post.counts.replies)
            assertEquals(6L, shown.post.counts.reposts)
        }
    }

    /** What decides that a post is covered is untouched by an edit. */
    @Test
    fun anEditedPostKeepsItsTagsAndAttachments() = test { rig ->
        val tag = NexusTag("flagged", listOf(FRIEND), taggersCount = 1)
        val plain = nexusPost("P1", tags = listOf(tag))
        val post = plain.copy(post = plain.post.copy(details = plain.details.copy(attachments = listOf("pubky://file"))))
        rig.edited.record(rig.prepared("P1", "new"), post)

        val shown = rig.posts.shown(post)
        assertEquals("new", shown.details.content)
        assertEquals(listOf(tag), shown.post.tags)
        assertEquals(post.details.attachments, shown.details.attachments)
    }

    @Test
    fun aDeletedPostIsATombstoneWithoutItsTextAlsoWhereItIsRepostedAndEdited() = test { rig ->
        val kept = nexusPost("K1", content = "secret", replies = 1)
        rig.edited.record(rig.prepared("K1", "newer secret"), kept)
        assertTrue(rig.deleted.delete(kept) {})

        val quote = nexusPost("Q1", author = FRIEND, original = kept)
        val shown = listOf(rig.posts.shown(kept).post, checkNotNull(rig.posts.shown(quote).original).post, rig.posts.shown(kept.embedded()).post)
        for (post in shown) {
            assertTrue(post.details.isTombstone)
            assertEquals("", post.details.content)
        }
        assertEquals("it keeps its row", listOf(kept), rig.posts.listed(FEED, listOf(kept)))
    }

    @Test
    fun aListHasNewPostsOnTopNewRepliesAtTheEndAndNoDeletedOnes() = test { rig ->
        val loaded: List<TimelinePost> = listOf(nexusPost("A1"), nexusPost("B1", author = FRIEND))
        rig.published.record(rig.prepared("N1"), emptyList(), author = null)
        rig.published.record(rig.prepared("R1", parent = "$FRIEND:B1"), emptyList(), author = null, parentReplyCount = 0)
        rig.deleted.delete(loaded.first()) {}

        assertEquals(listOf("N1", "B1"), rig.posts.listed(FEED, loaded).ids())
        val replies = listOf(nexusPost("R0", author = FRIEND, parent = "$FRIEND:B1"))
        assertEquals(listOf("R0", "R1"), rig.posts.replies("$FRIEND:B1", replies).ids())

        rig.posts.reconcile(listOf(nexusPost("N1"), nexusPost("R1")))
        assertEquals("what Nexus lists is no longer added", listOf("B1"), rig.posts.listed(FEED, loaded).ids())
    }

    @Test
    fun theViewersProfileCountsWhatTheyPublishedAndDeleted() = test { rig ->
        rig.cacheProfile(posts = 3, replies = 4)
        rig.published.record(rig.prepared("N1"), emptyList(), author = null)
        rig.published.record(rig.prepared("N2"), emptyList(), author = null)
        rig.published.record(rig.prepared("R1", parent = "$FRIEND:B1"), emptyList(), author = null, parentReplyCount = 0)
        rig.deleted.delete(nexusPost("A1")) {}

        val counts = rig.posts.shown(user(VIEWER, 3, 4)).counts
        assertEquals(4L, counts.posts)
        assertEquals(5L, counts.replies)
    }

    private companion object {
        val FEED = FeedFilter()
    }
}
