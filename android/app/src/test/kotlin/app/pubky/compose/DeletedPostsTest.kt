package app.pubky.compose

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusPostDetails.Companion.TOMBSTONE_CONTENT
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTag
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import app.pubky.social.TagTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `DeletedPostsTests`; what is sent, and in which order, is [PostWriteServiceTest]'s. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeletedPostsTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val post = nexusPost("1")
    private val parent = "$FRIEND:P"
    private val accepts: suspend (String) -> Unit = {}
    private val refuses: suspend (String) -> Unit = { throw WriteException.TryAgain(503) }

    private fun onRig(body: suspend TestScope.(OwnPostsRig) -> Unit) = runTest {
        body(OwnPostsRig(disk.root, UnconfinedTestDispatcher(testScheduler)))
    }

    /** The second was published when the first had been counted already; iOS then keeps the first in the count. */
    @Test
    fun theEarlierOfTwoRepostsDeletedLeavesNothingInTheCountUntilItIsRefused() = onRig { rig ->
        val original = "$FRIEND:P"
        fun count(reported: Long = 2) = rig.published.repostCount(nexusPost("P", FRIEND, reposts = reported))
        rig.published.record(rig.prepared("1", "", reposted = original), emptyList(), null, original = nexusPost("P", FRIEND, reposts = 2).embedded())
        val repost = rig.published.onTop(FeedFilter(), emptyList()).single()
        rig.published.record(rig.prepared("2", "Look", reposted = original), emptyList(), null, original = nexusPost("P", FRIEND, reposts = 3).embedded())
        assertEquals(4L, count())

        rig.deleted.delete(repost) {
            assertEquals("gone before the answer", 3L, count())
            throw WriteException.TryAgain(500)
        }
        assertEquals("back", 4L, count())
        rig.deleted.delete(repost) {}
        assertEquals(3L, count())
        assertEquals("Nexus has counted the quote", 3L, count(reported = 3))

        rig.deleted.delete(rig.published.onTop(FeedFilter(), emptyList()).single()) {}
        assertEquals("with none left, what Nexus says", 2L, count())
    }

    @Test
    fun aPostNothingPointsAtLeavesTheListsAndAnyOtherStaysAsATombstone() = onRig { rig ->
        val linked = listOf(nexusPost("2", replies = 1), nexusPost("3", reposts = 1), nexusPost("4", tags = listOf(NexusTag("a", listOf(FRIEND), 1))))
        for (shown in linked + post) assertTrue(rig.deleted.delete(shown, accepts))
        val someoneElses = nexusPost("1", FRIEND)
        assertEquals(linked + someoneElses, rig.deleted.visible(linked + post + someoneElses))
        assertTrue((linked + post).all(rig.deleted::isDeleted))
        assertFalse(rig.deleted.isDeleted(someoneElses))
    }

    @Test
    fun aReplyOrRepostNexusLacksKeepsThePostToo() = onRig { rig ->
        rig.published.record(rig.prepared("8", parent = "$VIEWER:1"), emptyList(), null, parentReplyCount = 0)
        rig.published.record(rig.prepared("9", "", reposted = "$VIEWER:2"), emptyList(), null, original = nexusPost("2").embedded())
        for (shown in listOf(post, nexusPost("2"))) {
            rig.deleted.delete(shown, accepts)
            assertTrue(rig.deleted.isDeleted(shown) && !rig.deleted.hides(shown))
        }
    }

    /** iOS asks its `TagModel` the same: also what the viewer took back since, and never someone else's target. */
    @Test
    fun aTagOfTheViewersNexusLacksKeepsThePostToo() = onRig { rig ->
        rig.posts.tags.showWritten(listOf("mine"), TagTarget(VIEWER, "1"))
        rig.deleted.delete(post, accepts)
        assertTrue(rig.deleted.isDeleted(post) && !rig.deleted.hides(post))
        rig.deleted.delete(nexusPost("2"), accepts)
        assertTrue("another post", rig.deleted.hides(nexusPost("2")))
    }

    /** The count of replies can read one low after one was deleted; the last reply must not be missed for it. */
    @Test
    fun anotherReplyKeepsThePostAfterOneWasDeleted() = onRig { rig ->
        rig.deleted.delete(nexusPost("7", parent = "$VIEWER:1"), accepts)
        rig.deleted.delete(nexusPost("8", parent = "$VIEWER:2"), accepts)
        val answered = nexusPost("1", replies = 1)
        rig.deleted.delete(answered, accepts)
        assertFalse("someone else's", rig.deleted.hides(answered))

        rig.published.record(rig.prepared("9", parent = "$VIEWER:2"), emptyList(), null, parentReplyCount = 0)
        rig.deleted.delete(nexusPost("2"), accepts)
        assertFalse("the viewer's next one", rig.deleted.hides(nexusPost("2")))
    }

    @Test
    fun itIsGoneBeforeTheAnswerAndBackWhenRefused() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        val deleting = async { rig.deleted.delete(post) { answer.await() } }
        runCurrent()
        assertTrue(rig.deleted.hides(post) && rig.deleted.isPending(post.id))
        assertFalse(rig.deleted.canDelete(post))

        answer.completeExceptionally(WriteException.TryAgain(503))
        assertFalse(deleting.await())
        assertEquals(listOf(post), rig.deleted.visible(listOf(post)))
        assertFalse(rig.deleted.isDeleted(post) || rig.deleted.isPending(post.id))
        assertEquals(503, (rig.deleted.lastError as WriteException.TryAgain).status)

        assertTrue("it can be tried again", rig.deleted.delete(post, accepts))
        assertNull(rig.deleted.lastError)
        assertTrue(rig.deleted.hides(post))
    }

    @Test
    fun aRefusedTombstoneIsBackAsItWasAndTheNoticeCanBeDismissed() = onRig { rig ->
        val answered = nexusPost("1", replies = 1, parent = parent)
        assertFalse(rig.deleted.delete(answered, refuses))
        assertFalse(rig.deleted.isDeleted(answered))
        rig.deleted.delete(nexusPost("2", parent = parent), refuses)
        assertEquals("nor is the parent's count another", 3, rig.deleted.replyCount(3, parent))
        rig.deleted.dismissError()
        assertNull(rig.deleted.lastError)
    }

    @Test
    fun aCancelledDeletionIsBackWithoutAnError() = onRig { rig ->
        val deleting = launch { rig.deleted.delete(post) { CompletableDeferred<Unit>().await() } }
        runCurrent()
        deleting.cancelAndJoin()
        assertFalse(rig.deleted.isDeleted(post) || rig.deleted.isPending(post.id))
        assertNull(rig.deleted.lastError)
    }

    @Test
    fun twoDeletionsOfAPostSendOneThroughTheWriteService() = onRig { rig ->
        val session = FakeSession(VIEWER)
        val holder = SessionHolder()
        val service = PostWriteService(holder, holder.install(session), FakeSocialObjects())
        val answer = CompletableDeferred<Unit>()
        session.beforeWrite = { answer.await() }
        val first = async { rig.deleted.delete(post, service::delete) }
        runCurrent()
        assertFalse(rig.deleted.delete(post, service::delete))
        answer.complete(Unit)
        assertTrue(first.await())
        assertFalse("nor once it is deleted", rig.deleted.delete(post, service::delete))
        assertEquals(listOf(SentWrite("fake://$VIEWER/old/1", null)), session.writes)

        session.beforeWrite = { throw GrantException.Server(502) }
        assertFalse(rig.deleted.delete(nexusPost("2"), service::delete))
        assertEquals(502, (rig.deleted.lastError as WriteException.TryAgain).status)
    }

    @Test
    fun onlyTheViewersOwnLivePostsCanBeDeleted() = onRig { rig ->
        val sent = mutableListOf<String>()
        val not = listOf(nexusPost("1", FRIEND), nexusPost("1", kind = "collection"), nexusPost("1", content = TOMBSTONE_CONTENT), nexusPost("1", content = "", isDeleted = true))
        for (other in not) assertFalse(rig.deleted.delete(other) { sent += it })
        assertEquals(emptyList<String>(), sent)
        for (kind in listOf("long", "image", "short")) assertTrue(kind, rig.deleted.canDelete(nexusPost("1", kind = kind)))
    }

    // Counts

    @Test
    fun aRemovedReplyIsTakenOffTheCountsAndATombstoneIsNot() = onRig { rig ->
        rig.deleted.delete(nexusPost("1", parent = parent), accepts)
        rig.deleted.delete(nexusPost("2", parent = parent, replies = 1), accepts)
        rig.deleted.delete(nexusPost("3"), accepts)
        assertEquals(2, rig.deleted.replyCount(3, parent))
        assertEquals("never below none", 0, rig.deleted.replyCount(0, parent))
        assertEquals(3, rig.deleted.replyCount(3, "$FRIEND:other"))
        assertEquals(9L to 19L, rig.deleted.ownPostCount(10) to rig.deleted.ownReplyCount(20))
        rig.time += 15 * MINUTE
        assertEquals(3, rig.deleted.replyCount(3, parent))
        assertEquals(10L to 20L, rig.deleted.ownPostCount(10) to rig.deleted.ownReplyCount(20))
    }

    @Test
    fun aPublishedReplyDeletedAgainLeavesEveryCountWhereItWas() = onRig { rig ->
        rig.cacheProfile(posts = 5, replies = 7)
        rig.published.record(rig.prepared("1", parent = parent), emptyList(), null, parentReplyCount = 2)
        val reply = rig.published.replies(parent, emptyList()).single()
        rig.deleted.delete(reply, accepts)
        assertEquals(emptyList<String>(), rig.published.replies(parent, emptyList()).ids())
        for (reported in 2L..3L) {
            val shown = rig.published.replyCount(nexusPost("P", FRIEND, replies = reported))
            assertEquals("$reported reported", 2, rig.deleted.replyCount(shown, parent))
        }
        for (reported in 7L..8L) assertEquals("$reported reported", 7, rig.deleted.ownReplyCount(rig.published.ownReplyCount(reported)))
    }

    @Test
    fun aPublishedPostLeavesWithItsDeletionAndIsBackWhenRefused() = onRig { rig ->
        rig.published.record(rig.prepared("1"), emptyList(), null)
        val local = checkNotNull(rig.published.post("$VIEWER:1"))
        fun listed() = rig.published.onTop(FeedFilter(), emptyList())
        rig.deleted.delete(local, refuses)
        assertEquals(listOf(local), listed())
        assertEquals(local, rig.published.post(local.id))
        rig.deleted.delete(local, accepts)
        assertEquals(emptyList<String>(), listed().ids())
        assertNull(rig.published.post(local.id))
    }

    // Nexus's answer

    @Test
    fun aTombstoneFromNexusEndsTheEntryAndTheLivePostDoesNot() = onRig { rig ->
        for (gone in listOf(nexusPost("1", content = TOMBSTONE_CONTENT), nexusPost("1", content = "", isDeleted = true))) {
            rig.deleted.delete(post, accepts)
            rig.deleted.reconcile(listOf(post))
            assertTrue(rig.deleted.hides(post))
            rig.deleted.reconcile(listOf(gone))
            assertTrue("it is listed, against what was foreseen", rig.deleted.isDeleted(gone) && !rig.deleted.hides(gone))
        }
    }

    @Test
    fun itEndsAfterFifteenMinutes() = onRig { rig ->
        rig.deleted.delete(post, accepts)
        rig.time += 15 * MINUTE - 1
        assertTrue(rig.deleted.hides(post))
        rig.time += 1
        assertFalse(rig.deleted.isDeleted(post))
    }

    // Caches

    @Test
    fun anAcceptedDeletionDropsWhatWouldStillShowThePostAndARefusedOneNothing() = onRig { rig ->
        val reply = nexusPost("1", parent = parent)
        val replyKeys = listOf(Key.post(post.id, VIEWER), Key.replies(post.id, VIEWER), Key.post(parent, VIEWER), Key.replies(parent, VIEWER))
        rig.fill(replyKeys)
        rig.deleted.delete(reply, refuses)
        assertEquals(replyKeys.toSet(), rig.left(replyKeys))
        rig.deleted.delete(reply, accepts)
        assertEquals(emptySet<String>(), rig.left(replyKeys))

        val feeds = listOf(FeedFilter(), FeedFilter(sort = FeedSort.POPULARITY), FeedFilter(author = VIEWER)).map { Key.timeline(it, VIEWER) }
        rig.fill(feeds)
        rig.deleted.delete(nexusPost("2"), accepts)
        assertEquals(emptySet<String>(), rig.left(feeds))
    }

    // The login

    @Test
    fun aLateAnswerOfAnEndedLoginChangesNothing() = onRig { rig ->
        val home = Key.timeline(FeedFilter(), VIEWER)
        val other = nexusPost("2")
        val accepted = CompletableDeferred<Unit>()
        val refused = CompletableDeferred<Unit>()
        val first = async { rig.deleted.delete(post) { accepted.await() } }
        val second = async { rig.deleted.delete(other) { refused.await() } }
        runCurrent()
        rig.fill(listOf(home))
        rig.reader.close()
        assertFalse("nothing of it is shown", rig.deleted.isDeleted(post) || rig.deleted.isDeleted(other))

        accepted.complete(Unit)
        refused.completeExceptionally(WriteException.NotSignedIn())
        first.await()
        second.await()
        assertNull(rig.deleted.lastError)
        assertEquals("the next login's", setOf(home), rig.left(listOf(home)))
        assertFalse(rig.deleted.delete(nexusPost("3")) { throw AssertionError("sent") })
    }
}
