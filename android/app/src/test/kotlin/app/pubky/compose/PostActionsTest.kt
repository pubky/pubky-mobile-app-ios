package app.pubky.compose

import app.pubky.home.ComposerActions
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.profile.ProfileWriteService
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import app.pubky.signup.HomegateRequest
import app.pubky.signup.HomegateTransport
import app.pubky.social.SocialWriteService
import app.pubky.support.SupportService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which post the pills of a card and the reply bar of a screen open the composer for. */
@OptIn(ExperimentalCoroutinesApi::class)
class PostActionsTest {
    @get:Rule
    val disk = TemporaryFolder()

    private class Rig(private val test: TestScope, disk: TemporaryFolder, support: SupportService? = null) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val own = OwnPostsRig(disk.root.resolve("nexus"), io)
        private val holder = SessionHolder().also { it.install(FakeSession(VIEWER)) }
        val composers = Composers(
            PostWriteService(holder, own.login, FakeSocialObjects()),
            own.reader,
            own.posts,
            ComposerDraftStore(disk.root.resolve("drafts"), io),
            test.backgroundScope,
            SocialWriteService(holder, own.login, FakeSocialObjects()),
            ProfileWriteService(holder, own.login, FakeSocialObjects()),
            support = support,
        )
        val left = mutableListOf<PostLink.Post>()
        val actions = ComposerActions(composers, own.posts, own.reader, left::add)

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

    /** What the pills act on is the original; what the menu does is done to the card's own post, so deleting a repost undoes it. */
    @Test
    fun theMenuActsOnTheCardsOwnPostAndLeavesTheScreenOfWhatItDeletes() = onRig { rig ->
        assertEquals("https://pubky.app/post/$VIEWER/R", rig.actions.menu(plainRepost).link)
        assertEquals(plainRepost.id, (rig.opened { edit(plainRepost) } as ComposeContext.Edit).post.id)
        rig.actions.delete(original)
        assertEquals("someone else's", emptyList<PostLink.Post>(), rig.left)
        rig.actions.delete(plainRepost)
        assertEquals(listOf(PostLink.Post(VIEWER, "R")), rig.left)
        assertTrue(rig.own.deleted.isDeleted(plainRepost))
        assertFalse(rig.actions.menu(plainRepost).let { it.canEdit || it.canDelete })
    }

    @Test
    fun theMenuCopiesAndEditsTheTextTheViewerGaveThePostAndOffersNoEditOfADeletedOne() = onRig { rig ->
        val mine = nexusPost("M", content = "old")
        rig.own.edited.record(rig.own.prepared("M", content = "new"), mine)
        assertEquals("new", rig.actions.menu(mine).text)
        assertEquals("new", (rig.opened { edit(mine) } as ComposeContext.Edit).post.details.content)

        rig.own.deleted.delete(mine) {}
        rig.own.time += 15 * MINUTE
        assertFalse(rig.own.deleted.isDeleted(mine))
        val menu = rig.actions.menu(mine)
        assertTrue("Nexus never followed: it can be deleted again, and not edited", menu.canDelete && !menu.canEdit)
    }

    @Test
    fun somebodyElsesPostIsReportedOnlyWhereThereIsADeskForIt() = runTest {
        val nobody = object : HomegateTransport {
            override suspend fun execute(request: HomegateRequest) = error("nothing is sent by opening the form")
        }
        val without = Rig(this, disk)
        assertFalse(without.actions.menu(original).canReport)
        without.actions.report(original)
        assertNull(without.composers.support)

        val rig = Rig(this, disk, SupportService(nobody))
        assertTrue(rig.actions.menu(original).canReport)
        rig.actions.report(plainRepost)
        assertNull("the viewer's own", rig.composers.support?.report)
        rig.actions.report(original)
        assertNotNull(rig.composers.support?.report)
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
