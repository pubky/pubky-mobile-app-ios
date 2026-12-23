package app.pubky.compose

import app.pubky.home.ComposerActions
import app.pubky.nexus.TimelinePost
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which post the pills of a card and the reply bar of a screen open the composer for. */
@OptIn(ExperimentalCoroutinesApi::class)
class PostActionsTest {
    @get:Rule
    val disk = TemporaryFolder()

    private class Rig(private val test: TestScope, disk: TemporaryFolder) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val own = OwnPostsRig(disk.root.resolve("nexus"), io)
        private val holder = SessionHolder().also { it.install(FakeSession(VIEWER)) }
        private val composers = Composers(
            PostWriteService(holder, own.login, FakeSocialObjects()),
            own.reader,
            own.posts,
            ComposerDraftStore(disk.root.resolve("drafts"), io),
            test.backgroundScope,
        )
        val actions = ComposerActions(composers, own.posts, own.reader)

        /** What [tap] opens the composer for. */
        fun opened(tap: ComposerActions.() -> Unit): ComposeContext? {
            actions.tap()
            test.runCurrent()
            return composers.open?.context.also { composers.close() }
        }
    }

    private fun onRig(body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this, disk)) }

    private val original = nexusPost("O", FRIEND, content = "original", replies = 4, reposts = 2)
    private val plainRepost = nexusPost("R", content = "", original = original)

    @Test
    fun thePillsOfTheViewersOwnPlainRepostActOnTheOriginalAndTheReplyBarOnTheRepost() = onRig { rig ->
        assertEquals(original.id, (rig.opened { reply(plainRepost) } as ComposeContext.Reply).parent.id)
        assertEquals(original.id, (rig.opened { repost(plainRepost) } as ComposeContext.Repost).original.id)
        assertEquals(plainRepost.id, (rig.opened { replyTo(plainRepost) } as ComposeContext.Reply).parent.id)
    }

    @Test
    fun aRepostWhoseOriginalIsGoneHasNothingToAnswer() = onRig { rig ->
        val missing = nexusPost("R", content = "", original = original).copy(original = null)
        for (post in listOf(missing, plainRepost.copy(original = nexusPost("O", FRIEND, content = "", isDeleted = true).embedded()))) {
            assertNull(rig.opened { reply(post) })
            assertNull(rig.opened { repost(post) })
        }
    }

    /** The counts are Nexus's: those of the composer's record go on top of them once, not twice. */
    @Test
    fun theComposerTakesTheTextTheViewerGaveThePostAndTheCountsNexusGave() = onRig { rig ->
        val mine = nexusPost("M", content = "old", replies = 4)
        rig.own.edited.record(rig.own.prepared("M", content = "new"), mine)
        rig.own.published.record(rig.own.prepared("1", parent = mine.id), emptyList(), null, parentReplyCount = 4)
        assertEquals(5L, rig.own.posts.shown(mine).post.counts.replies)
        fun check(answered: TimelinePost) {
            assertEquals("new", answered.details.content)
            assertEquals(4L, answered.post.counts.replies)
        }
        check((rig.opened { reply(mine) } as ComposeContext.Reply).parent)
        check((rig.opened { replyTo(mine) } as ComposeContext.Reply).parent)
        check((rig.opened { repost(mine) } as ComposeContext.Repost).original)
    }
}
