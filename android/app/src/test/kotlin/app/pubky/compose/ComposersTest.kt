package app.pubky.compose

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.compose.PublishNotice.Kind
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.posttext.PostLink
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Which composer is open and what is told after it, without a screen. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposersTest {
    @get:Rule
    val disk = TemporaryFolder()

    private inner class Rig(private val test: TestScope) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val session = FakeSession(VIEWER)
        private val holder = SessionHolder()
        private val login = holder.install(session)
        private val transport = object : NexusTransport {
            override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse = throw IOException("no route to host")
        }
        private val repository = NexusRepository(
            NexusClient(transport, io),
            NexusEndpoints(NexusConfiguration.PRODUCTION),
            CrateRulesV1MediaNames,
            NexusCache(disk.root.resolve("nexus"), ioDispatcher = io),
        )
        val store = ComposerDraftStore(disk.root.resolve("drafts"), io)
        lateinit var reader: NexusReader

        /** Those of a process that starts, with what the one before saved. */
        fun process(): Composers {
            reader = NexusReader(VIEWER, repository)
            return Composers(PostWriteService(holder, login, FakeSocialObjects()), reader, OwnPosts(reader, login), store, test.backgroundScope)
        }
    }

    private fun composing(body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this)) }

    private fun ComposerModel.type(text: String) {
        textField.setTextAndPlaceCursorAtEnd(text)
        textChanged()
    }

    private val Composers.text get() = open?.textField?.text?.toString()

    @Test
    fun whatWasTypedOpensAgainInTheNextProcessAndOnlyOnce() = composing { rig ->
        val first = rig.process()
        first.start(ComposeContext.Post)
        runCurrent()
        checkNotNull(first.open).type("Half a tho")
        first.saveDraft()
        runCurrent()

        val second = rig.process()
        second.restore()
        assertNull(second.open)
        runCurrent()
        assertEquals("Half a tho", second.text)
        // A rebuilt activity asks again: the composer is the one it was, with what was typed since, and not the saved one over it.
        val open = checkNotNull(second.open)
        open.type("Half a thought")
        second.restore()
        second.start(ComposeContext.Post)
        runCurrent()
        assertSame(open, second.open)
        assertEquals("Half a thought", second.text)

        open.discard()
        second.close()
        second.restore()
        runCurrent()
        assertNull("closed stays closed", second.open)
        assertNull(rig.store.read(VIEWER))
    }

    @Test
    fun aTapWhileTheDraftIsStillReadOpensTheDraft() = composing { rig ->
        rig.store.write(VIEWER, ComposerDraft(ComposerDraft.Target.Post, "saved"))
        val composers = rig.process()
        composers.restore()
        composers.start(ComposeContext.Post)
        assertNull(composers.open)
        runCurrent()
        assertEquals("saved", composers.text)
    }

    @Test
    fun aPublishClosesTheComposerAndTellsWhatWasPublished() = composing { rig ->
        val composers = rig.process()
        composers.start(ComposeContext.Post)
        runCurrent()
        checkNotNull(composers.open).type("Hello")
        composers.saveDraft()
        checkNotNull(composers.open).publish()
        runCurrent()
        assertNull(composers.open)
        val notice = checkNotNull(composers.notice)
        assertEquals(Kind.POST, notice.kind)
        assertEquals(VIEWER, notice.target?.author)
        composers.saveDraft()
        runCurrent()
        assertNull(rig.store.read(VIEWER))

        composers.dismiss(notice.copy(id = "an earlier one"))
        assertNotNull(composers.notice)
        composers.dismiss(notice)
        assertNull(composers.notice)
    }

    @Test
    fun theEndOfTheLoginClosesTheComposerAndNothingIsToldAfterIt() = composing { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.afterWrite = { answer.await() }
        val composers = rig.process()
        composers.start(ComposeContext.Post)
        runCurrent()
        val open = checkNotNull(composers.open)
        open.type("Hello")
        open.publish()
        runCurrent()
        assertEquals(1, rig.session.writes.size)

        rig.reader.close()
        composers.end()
        answer.complete(Unit)
        composers.start(ComposeContext.Post)
        open.saveDraft()
        runCurrent()
        assertNull(composers.open)
        assertNull(composers.notice)
        assertNull(rig.store.read(VIEWER))
        assertEquals(1, rig.session.writes.size)
    }

    @Test
    fun aNoticeIsNotPrinted() =
        assertEquals("PublishNotice(<redacted>)", PublishNotice(Kind.POST, someTagsFailed = false, target = PostLink.Post(VIEWER, "P")).toString())

    @Test
    fun aNoticeOffersWhatIsNotThereAlready() {
        val answered = nexusPost("P", FRIEND)
        val new = PostLink.Post(VIEWER, "N")
        val old = PostLink.Post(FRIEND, "P")
        fun notice(context: ComposeContext, isPlain: Boolean = false, tagsFailed: Boolean = false) =
            PublishNotice.of(ComposerModel.Published(new, tagsFailed, isPlain), context)
        assertEquals(Kind.POST to new, notice(ComposeContext.Post).let { it.kind to it.target })
        assertEquals(Kind.REPLY to old, notice(ComposeContext.Reply(answered)).let { it.kind to it.target })
        assertEquals(Kind.REPOST to new, notice(ComposeContext.Repost(answered)).let { it.kind to it.target })
        assertEquals(Kind.REPOST to old, notice(ComposeContext.Repost(answered), isPlain = true).let { it.kind to it.target })
        assertEquals(Kind.EDIT to null, notice(ComposeContext.Edit(answered)).let { it.kind to it.target })

        val reply = notice(ComposeContext.Reply(answered))
        assertEquals(reply, reply.shown(top = null))
        assertNull("the reader is in the thread it joined", reply.shown(top = old))
        val untagged = notice(ComposeContext.Reply(answered), tagsFailed = true).shown(top = old)
        assertTrue(untagged != null && untagged.target == null)
        assertNull(notice(ComposeContext.Post).shown(top = new)?.target)
    }
}
