package app.pubky.compose

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusPostDetails.Companion.TOMBSTONE_CONTENT
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTag
import app.pubky.session.SessionLogin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `EditedPostsModelTests`. */
@OptIn(ExperimentalCoroutinesApi::class)
class EditedPostsTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val old = nexusPost("1", content = "old")

    private fun onRig(body: suspend TestScope.(OwnPostsRig) -> Unit) = runTest {
        body(OwnPostsRig(disk.root, UnconfinedTestDispatcher(testScheduler)))
    }

    private suspend fun OwnPostsRig.edit(content: String = "new") = edited.record(prepared("1", content), old)

    private fun OwnPostsRig.shownAt(indexedAt: Long) = edited.shown(nexusPost("1", content = "old", indexedAt = indexedAt)).details.content

    @Test
    fun copiesIndexedUpToTheEditShowItAndLaterOnesAreNexussAnswer() = onRig { rig ->
        rig.edit()
        assertEquals(listOf("new", "new", "old"), listOf(rig.time - MINUTE, rig.time, rig.time + 1).map { rig.shownAt(it) })
    }

    @Test
    fun onlyTheTextIsAnother() = onRig { rig ->
        val post = nexusPost("1", content = "old", kind = "image", replies = 3, parent = "$FRIEND:P").let {
            it.copy(post = it.post.copy(details = it.details.copy(attachments = listOf("pubky://file"), lock = "pubky://lock")))
        }
        rig.edited.record(rig.prepared("1", "new", kind = PostKind.IMAGE), post)
        assertEquals(post.copy(post = post.post.copy(details = post.details.copy(content = "new"))), rig.edited.shown(post))
    }

    @Test
    fun aSecondEditIsNotUndoneByNexusIndexingTheFirst() = onRig { rig ->
        rig.edit("first")
        val first = rig.time + 1
        rig.time += MINUTE
        rig.edit("second")
        assertEquals("second", rig.shownAt(first))
    }

    @Test
    fun aTombstoneWins() = onRig { rig ->
        rig.edit()
        for (gone in listOf(nexusPost("1", content = TOMBSTONE_CONTENT), nexusPost("1", content = "", isDeleted = true))) {
            assertSame(gone, rig.edited.shown(gone))
            assertTrue(checkNotNull(rig.edited.shown(nexusPost("2", FRIEND, original = gone)).original).isTombstone)
        }
    }

    @Test
    fun aRepostShowsItsEditedOriginal() = onRig { rig ->
        val quote = nexusPost("2", FRIEND, "look", original = old)
        rig.edit()
        val shown = rig.edited.shown(quote)
        assertEquals("look" to "new", shown.details.content to shown.original?.post?.details?.content)
    }

    @Test
    fun everyOtherPostIsReturnedAsItIs() = onRig { rig ->
        assertSame(old, rig.edited.shown(old))
        rig.edit()
        for (post in listOf(nexusPost("2"), nexusPost("1", FRIEND), nexusPost("3", original = nexusPost("2")))) {
            assertSame(post, rig.edited.shown(post))
        }
    }

    @Test
    fun itEndsAfterFifteenMinutes() = onRig { rig ->
        rig.edit()
        rig.time += 15 * MINUTE - 1
        assertEquals("new", rig.edited.shown(old).details.content)
        rig.time += 1
        assertSame(old, rig.edited.shown(old))
    }

    @Test
    fun theCachedCopiesAreDroppedPopularityIncluded() = onRig { rig ->
        val dropped = listOf(FeedFilter(), FeedFilter(sort = FeedSort.POPULARITY), FeedFilter(tags = listOf("a")), FeedFilter(author = VIEWER))
            .map { Key.timeline(it, VIEWER) } + Key.post("$VIEWER:1", VIEWER)
        val kept = listOf(Key.timeline(FeedFilter(kind = FeedKind.IMAGES), VIEWER), Key.post("$VIEWER:2", VIEWER))
        rig.fill(dropped + kept)
        rig.edited.record(rig.prepared("1", "new"), nexusPost("1", tags = listOf(NexusTag("a", listOf(FRIEND), 1))))
        assertEquals(kept.toSet(), rig.left(dropped + kept))
    }

    @Test
    fun itBelongsToItsLogin() = onRig { rig ->
        rig.edited.record(rig.prepared("1", "new", login = SessionLogin(VIEWER, 2)), old)
        assertSame("made in another", old, rig.edited.shown(old))
        rig.edit()
        rig.reader.close()
        assertSame("over", old, rig.edited.shown(old))
        rig.edit("late")
        assertSame(old, rig.edited.shown(old))
    }
}
