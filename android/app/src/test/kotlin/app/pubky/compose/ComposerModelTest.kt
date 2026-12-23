package app.pubky.compose

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import app.pubky.compose.ComposerModel.Phase
import app.pubky.compose.ComposerModel.TagProblem
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.ok
import app.pubky.nexus.path
import app.pubky.posttext.PostLink
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import app.pubky.social.TagTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** iOS `ComposerModelTests` for posts made of text, over the real write path and a homeserver that does as it is told. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerModelTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val fake = FakeSocialObjects()

    /** With the real addresses of the friend's posts, which are what a reply and a repost are recorded by. */
    private val objects = object : SocialObjects by fake {
        override fun postUrl(author: String, id: String) = if (author == FRIEND) uri("$author:$id") else fake.postUrl(author, id)
    }
    private val parent = nexusPost("P", FRIEND, replies = 2)

    /** People, and nobody's name when [nexus] is null. */
    private var nexus: (suspend (NexusHttpRequest) -> NexusHttpResponse)? = { request ->
        if (request.path.endsWith("/by_ids")) {
            ok(request.bodyStrings("user_ids").joinToString(",", "[", "]") { Fixtures.userJson(it, "Name") })
        } else {
            ok("[\"$FRIEND\"]")
        }
    }

    private inner class Rig(test: TestScope) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val scope = test.backgroundScope
        val session = FakeSession(VIEWER).apply {
            text = { stored[it] }
            listing = { directory -> stored.keys.filter { it.startsWith(directory) } }
        }
        val holder = SessionHolder()
        val login = holder.install(session)
        private val transport = object : NexusTransport {
            override suspend fun execute(request: NexusHttpRequest) = nexus?.invoke(request) ?: throw IOException("no route to host")
        }
        val reader = NexusReader(
            VIEWER,
            NexusRepository(NexusClient(transport, io), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, NexusCache(disk.root.resolve("nexus"), ioDispatcher = io)),
        )
        val posts = OwnPosts(reader, login)
        val store = ComposerDraftStore(disk.root.resolve("drafts"), io)
        val writes = PostWriteService(holder, login, objects)
        val published = mutableListOf<ComposerModel.Published>()

        fun composer(context: ComposeContext = ComposeContext.Post, draft: ComposerDraft? = null) =
            ComposerModel(context, writes, reader, posts, scope, ComposerDrafts(store, reader, scope), draft) { published += it }

        /** The addresses of the posts sent, in order: the same one twice is the same post sent again. */
        val sentPosts get() = session.writes.filter { "/tag/" !in it.url }
        val sentTags get() = session.writes.map { it.url }.filter { "/tag/" in it }
        val top get() = posts.published.onTop(FeedFilter(), emptyList())
    }

    private fun composing(body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this)) }

    /** Types it, as the keyboard does, with the caret where the typing ended. */
    private fun ComposerModel.type(text: String, caret: Int = text.length) {
        textField.edit {
            replace(0, length, text)
            selection = TextRange(caret)
        }
        textChanged()
    }

    private fun ComposerModel.tag(label: String) {
        tagDraft = label
        addTag()
    }

    private val ComposerModel.text get() = textField.text.toString()

    private fun a(count: Int) = "a".repeat(count)

    private fun draft(text: String) = ComposerDraft(ComposerDraft.Target.Post, text)

    private fun failure(model: ComposerModel) = (model.phase as? Phase.Failed)?.failure

    // The text and its limit

    @Test
    fun aPostNeedsSomethingToSayAndARepostDoesNot() = composing { rig ->
        val post = rig.composer()
        assertFalse(post.canPublish)
        post.type(" \n ")
        assertFalse(post.canPublish)
        assertFalse(post.hasContent)
        post.type("  hi  ")
        assertTrue(post.canPublish)
        assertEquals("spaces count", 6, post.length)
        assertFalse(rig.composer(ComposeContext.Reply(parent)).canPublish)
        val repost = rig.composer(ComposeContext.Repost(parent))
        assertTrue(repost.canPublish)
        assertFalse("and is closed without a question", repost.hasContent)
    }

    @Test
    fun whatIsTypedStopsAtTheLimit() = composing { rig ->
        val model = rig.composer()
        model.type(a(1_990) + "0123456789xyz")
        assertEquals(a(1_990) + "0123456789", model.text)
        assertEquals(0, model.remaining)
        assertTrue(model.canPublish)
        model.type(a(1_999))
        model.type(a(1_999) + "😀")
        assertEquals("no half of a character", a(1_999), model.text)
        model.type("b" + a(1_999))
        assertEquals("b" + a(1_999), model.text)
    }

    @Test
    fun aTextOverTheLimitOpensWholeAndOnlyGetsShorter() = composing { rig ->
        val model = rig.composer(draft = draft(a(2_003)))
        assertEquals(-3, model.remaining)
        assertTrue(model.isOverLimit)
        model.type(a(2_003) + "b")
        assertEquals(a(2_003), model.text)
        model.publish()
        assertEquals(Phase.Editing, model.phase)
        model.type(a(2_001))
        assertFalse(model.canPublish)
        model.type(a(2_000))
        assertTrue(model.canPublish)
    }

    /** Selected from [start] to [end], as a finger does. */
    private fun ComposerModel.select(start: Int, end: Int) = asUser { it.selection = TextRange(start, end) }

    /** Pasted from the menu over what is selected from [start] to [end]. */
    private fun ComposerModel.paste(text: String, start: Int, end: Int) {
        select(start, end)
        asUser { buffer ->
            buffer.replace(start, end, text)
            buffer.selection = TextRange(start + text.length)
        }
    }

    @Test
    fun whatIsPastedOverASelectionLandsInItsPlaceAsFarAsItFits() = composing { rig ->
        val model = rig.composer()
        model.type(a(1_999) + "b")
        model.paste("cb", 1_999, 2_000)
        assertEquals("the b it shares with what it replaces is not what was there", a(1_999) + "c", model.text)
        assertEquals(TextRange(2_000), model.textField.selection)
        for ((selected, pasted) in listOf("👩" to "👩‍👧", "👍" to "👍🏽", "👩" to "👩🏽‍💻")) {
            model.type(a(1_997) + selected)
            model.paste(pasted, 1_997, 1_999)
            assertEquals("whole or not at all: $pasted", a(1_997) + selected, model.text)
        }
    }

    @Test
    fun whatIsPastedOverEverythingIsCutAtItsEndAlsoWhenItHasTheOldTextInIt() = composing { rig ->
        val model = rig.composer()
        model.type(".")
        model.paste("x".repeat(2_000) + ".", 0, 1)
        assertEquals("x".repeat(2_000), model.text)
        val draft = "First.\n\nLast."
        val longer = "First.\n\n" + "x".repeat(2_000) + "\n\nLast."
        model.type(draft)
        model.paste(longer, 0, draft.length)
        assertEquals(longer.take(2_000), model.text)
    }

    @Test
    fun anUndoneCutIsMadeAgain() = composing { rig ->
        val model = rig.composer()
        model.type(a(1_999))
        model.paste("bc", 1_999, 1_999)
        assertEquals(a(1_999) + "b", model.text)
        // The field does not say what this replaces.
        model.textField.undoState.undo()
        assertEquals(a(1_999) + "bc", model.text)
        model.textChanged()
        assertEquals(a(1_999) + "b", model.text)
    }

    // Edits of the user and composition: TextFieldState has no public way to make them, so these do what the field and its input connection do.

    private fun ComposerModel.compose(text: String, from: Int = textField.composition?.min ?: textField.selection.min) = asKeyboard { buffer ->
        buffer.imeReplace(from, textField.composition?.max ?: textField.selection.max, text)
        COMPOSE.invoke(buffer, from, from + text.length, null)
        buffer.selection = TextRange(from + text.length)
    }

    private fun ComposerModel.finishComposing() = asKeyboard { END.invoke(it) }

    /** Compose's own replacement for the keyboard, which reports only what differs. */
    private fun TextFieldBuffer.imeReplace(start: Int, end: Int, text: String) {
        IME_REPLACE.invoke(null, this, start, end, text)
    }

    private fun ComposerModel.asKeyboard(change: (TextFieldBuffer) -> Unit) = asUser(restartsKeyboard = false, change)

    private fun ComposerModel.asUser(restartsKeyboard: Boolean = true, change: (TextFieldBuffer) -> Unit) {
        textField.asUser(inputTransformation, restartsKeyboard, change)
        textChanged()
    }

    private fun TextFieldState.asUser(transformation: InputTransformation, restartsKeyboard: Boolean, change: (TextFieldBuffer) -> Unit) {
        val buffer = MAIN_BUFFER.invoke(this) as TextFieldBuffer
        CLEAR_CHANGES.invoke(CHANGES.invoke(buffer))
        change(buffer)
        COMMIT.invoke(null, this, transformation, restartsKeyboard, COMMIT.parameterTypes[3].enumConstants!!.first { "$it" == "MergeIfPossible" })
    }

    @Test
    fun whatIsBeingComposedIsLeftAloneAndCutOnlyOnceItIsCommitted() = composing { rig ->
        val model = rig.composer()
        model.type(a(1_998))
        for (typed in listOf("に", "にほ", "にほん", "日本語")) {
            model.compose(typed)
            assertEquals(a(1_998) + typed, model.text)
            assertEquals("still being composed", TextRange(1_998, 1_998 + typed.length), model.textField.composition)
        }
        assertEquals("the counter follows", -1, model.remaining)
        assertFalse(model.canPublish)
        model.finishComposing()
        assertEquals("as much as fits", a(1_998) + "日本", model.text)
        assertTrue(model.canPublish)
    }

    @Test
    fun aWordTheKeyboardCorrectsFurtherUpIsCutThere() = composing { rig ->
        val model = rig.composer()
        model.type("helo " + a(1_994))
        model.asKeyboard { buffer ->
            buffer.imeReplace(0, 4, "hello!")
            buffer.selection = TextRange(buffer.length)
        }
        assertEquals("hello " + a(1_994), model.text)
    }

    @Test
    fun aPasteThatWouldJoinTheEmojiAfterItLeavesThatThere() = composing { rig ->
        val model = rig.composer()
        model.type(a(1_997) + "👧")
        model.paste("X👩\u200D", 1_997, 1_997)
        assertEquals(a(1_997) + "X👧", model.text)
    }

    @Test
    fun aCorrectionThatDoesNotFitLosesNothingOfWhatWasSelectedBefore() = composing { rig ->
        val model = rig.composer()
        val full = a(1_990) + "helo world"
        model.type(full)
        model.select(1_990, 2_000)
        model.asKeyboard { buffer ->
            buffer.selection = TextRange(2_000)
            buffer.imeReplace(1_990, 1_994, "hello")
            buffer.selection = TextRange(buffer.length)
        }
        assertEquals(full, model.text)
    }

    /** The known limit of [ComposerModel.inputTransformation]: the end they share counts as untouched, so what comes before it is cut. */
    @Test
    fun whatTheKeyboardPutsOverASelectionKeepsTheEndTheyShare() = composing { rig ->
        val composed = rig.composer()
        composed.type(a(1_999) + "b")
        composed.select(1_999, 2_000)
        composed.compose("b")
        composed.compose("cb")
        composed.finishComposing()
        assertEquals(a(1_999) + "b", composed.text)

        val committed = rig.composer()
        committed.type(".")
        committed.select(0, 1)
        committed.asKeyboard { it.imeReplace(0, 1, "x".repeat(2_000) + ".") }
        assertEquals("x".repeat(1_999) + ".", committed.text)
    }

    @Test
    fun theEditsOfOneCompositionAreTakenTogether() = composing { rig ->
        val further = rig.composer()
        further.type(a(1_999) + "b")
        further.select(1_999, 2_000)
        for (typed in listOf("c", "cb")) further.compose(typed)
        further.finishComposing()
        assertEquals("the last one only added a letter further on", a(1_999) + "c", further.text)

        val before = rig.composer()
        before.type(".")
        before.select(0, 1)
        for (typed in listOf("x", "x.", "y".repeat(2_000) + "x.")) before.compose(typed)
        before.finishComposing()
        assertEquals("the last one only put something in before", "y".repeat(2_000), before.text)
    }

    @Test
    fun aLetterPutInElsewhereDoesNotReplaceEverythingThatWasSelected() = composing { rig ->
        val model = rig.composer()
        val full = a(1_999) + "b"
        model.asKeyboard { it.imeReplace(0, 0, full) }
        model.select(0, 2_000)
        model.asKeyboard { buffer ->
            buffer.selection = TextRange(5)
            buffer.imeReplace(5, 5, "x")
            buffer.selection = TextRange(6)
        }
        assertEquals(full, model.text)
    }

    @Test
    fun postSendsWhatIsBeingComposed() = composing { rig ->
        val model = rig.composer()
        model.type("say ")
        model.compose("にほん")
        model.publish()
        assertNull(model.textField.composition)
        assertEquals("say にほん", model.text)
        runCurrent()
        assertTrue("にほん" in rig.sentPosts.single().text!!)
    }

    @Test
    fun aMentionIsWrittenOverWhatIsBeingComposed() = composing { rig ->
        val model = rig.composer()
        model.type("👍 @ there", caret = 4)
        model.compose("jo")
        advanceTimeBy(MentionRules.DEBOUNCE_MILLIS + 1)
        runCurrent()
        model.choose(model.mentions.suggestions.single())
        assertEquals("👍 pubky$FRIEND  there", model.text)
        assertEquals(TextRange("👍 pubky$FRIEND ".length), model.textField.selection)
        assertNull(model.textField.composition)
        assertEquals(emptyList<NexusUserDetails>(), model.mentions.suggestions)
    }

    // Mentions

    @Test
    fun aMentionOrAnAtThatWouldRunOverChangesNothing() = composing { rig ->
        val user = checkNotNull(rig.reader.read { nexus, _ -> nexus.fetchUserDetails(listOf(FRIEND), VIEWER)[FRIEND] })
        val grows = "pubky$FRIEND ".length - "@An".length
        val model = rig.composer()
        model.type(a(2_000 - 3 - grows) + "a@An")
        val before = model.text
        model.choose(user)
        assertEquals(before, model.text)
        assertEquals(TextRange(before.length), model.textField.selection)
        model.type(before.drop(1))
        model.choose(user)
        assertEquals(0, model.remaining)

        model.type(a(1_999))
        model.startMention()
        assertEquals(a(1_999), model.text)
    }

    @Test
    fun theAtButtonStartsAMentionApartFromTheWordBefore() = composing { rig ->
        val model = rig.composer()
        for ((text, caret, expected) in listOf(Triple("", 0, "@|"), Triple("hello", 5, "hello @|"), Triple("hello\n", 6, "hello\n@|"), Triple("ab", 1, "a @|b"), Triple("👍", 2, "👍 @|"))) {
            model.type(text, caret)
            model.startMention()
            assertEquals(expected, StringBuilder(model.text).insert(model.textField.selection.end, "|").toString())
        }
        model.type("hello world")
        model.textField.edit { selection = TextRange(6, 11) }
        model.startMention()
        assertEquals("hello @", model.text)
    }

    // Tags

    @Test
    fun aTagIsAddedAsItIsStored() = composing { rig ->
        val model = rig.composer()
        model.tagDraft = " Bit coin,:"
        assertEquals("bitcoin", model.tagDraft)
        model.addTag()
        model.tag("BITCOIN")
        assertEquals(listOf("bitcoin"), model.explicitTags)
        assertEquals("", model.tagDraft)
        model.tagDraft = "👍".repeat(25)
        assertEquals("👍".repeat(20), model.tagDraft)
        assertTrue(model.hasContent)
        model.removeTag("bitcoin")
        assertEquals(emptyList<String>(), model.explicitTags)
    }

    @Test
    fun theSixthTagIsRefusedWithAMessageThatGoesWithTheNextLetter() = composing { rig ->
        val model = rig.composer()
        for (label in listOf("a", "b", "c", "d", "e", "f")) model.tag(label)
        assertEquals(listOf("a", "b", "c", "d", "e"), model.explicitTags)
        assertEquals(TagProblem.TOO_MANY to "f", model.tagProblem to model.tagDraft)
        model.tagDraft = "fg"
        assertNull(model.tagProblem)
    }

    @Test
    fun theTagsOfHashtagsShownAreThoseWritten() = composing { rig ->
        val model = rig.composer()
        model.tag("art")
        model.type("Hello #pubky #Art `#code` #b #c #d #e")
        assertEquals(listOf("pubky", "b", "c", "d"), model.derivedTags)
        val shown = model.explicitTags + model.derivedTags
        model.publish()
        runCurrent()
        assertEquals(shown.map { fake.tagUrl(VIEWER, rig.sentPosts.single().url.substringBeforeLast('/'), it) }, rig.sentTags)
        assertEquals(shown, rig.top.single().post.tags.map { it.label })
    }

    // Publishing

    @Test
    fun aPostIsSentOnceThenTaggedThenShown() = composing { rig ->
        rig.store.write(VIEWER, draft("Hello"))
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        val model = rig.composer(draft = draft("Hello"))
        model.tag("a")
        model.publish()
        model.publish()
        runCurrent()
        model.publish()
        assertTrue(model.isPublishing)
        assertFalse(model.canPublish)
        model.type("changed")
        model.tag("b")
        model.removeTag("a")
        assertEquals("nothing changes meanwhile", "Hello" to listOf("a"), model.text to model.explicitTags)
        assertEquals(emptyList<ComposerModel.Published>(), rig.published)

        gate.complete(Unit)
        runCurrent()
        assertEquals(1, rig.sentPosts.size)
        assertEquals(1, rig.sentTags.size)
        assertEquals(Phase.Published, model.phase)
        val shown = rig.top.single()
        assertEquals("Hello", shown.details.content)
        assertEquals("Name", shown.author?.name)
        assertEquals(shown.details.id, rig.published.single().post.id)
        assertFalse(rig.published.single().someTagsFailed)
        assertNull(rig.store.read(VIEWER))
        model.saveDraft()
        runCurrent()
        assertNull("nor is it saved again", rig.store.read(VIEWER))
    }

    /** The repost has nothing of its own to tag; a tag the homeserver refused is not shown. */
    @Test
    fun theWrittenTagsOfAPlainRepostShowOnTheOriginalAtOnce() = composing { rig ->
        rig.session.beforeWrite = { if ("/tag/b/" in it.url) throw GrantException.Network() }
        val model = rig.composer(ComposeContext.Repost(parent))
        model.tag("a")
        model.tag("b")
        model.publish()
        runCurrent()
        assertEquals(Phase.Published, model.phase)
        assertTrue(rig.published.single().someTagsFailed)
        assertEquals(listOf("a"), rig.posts.tags.shown(TagTarget.of(parent), parent.post.tags).map { it.label })
        assertEquals("nothing is sent again", 2, rig.sentTags.size)

        val quote = rig.composer(ComposeContext.Repost(parent))
        quote.type("Mine")
        quote.tag("c")
        quote.publish()
        runCurrent()
        assertEquals("those of a quote are its own", listOf("a"), rig.posts.tags.shown(TagTarget.of(parent), parent.post.tags).map { it.label })
    }

    @Test
    fun tryingAgainSendsTheSamePost() = composing { rig ->
        rig.session.afterWrite = { throw GrantException.Network() }
        val model = rig.composer()
        model.type("Hello")
        model.publish()
        runCurrent()
        assertEquals(ComposeFailure.POST, failure(model))
        assertEquals("Hello", model.text)
        rig.session.afterWrite = {}
        model.publish()
        runCurrent()
        assertEquals(Phase.Published, model.phase)
        assertEquals("the same address and the same words", rig.sentPosts[0], rig.sentPosts[1])
        assertEquals(1, rig.session.stored.size)
    }

    @Test
    fun aChangeOfTheTextOrTheTagsMakesAnotherPost() = composing { rig ->
        rig.session.beforeWrite = { throw GrantException.Network() }
        val model = rig.composer()
        model.type("Hello")
        val changes = listOf<() -> Unit>({ model.type("Hello!") }, { model.type("Hello") }, { model.tag("a") }, { model.removeTag("a") })
        model.publish()
        runCurrent()
        for (change in changes) {
            change()
            assertEquals("the failure is gone with it", Phase.Editing, model.phase)
            model.publish()
            runCurrent()
        }
        assertEquals(5, rig.sentPosts.map { it.url }.distinct().size)
        // Neither the caret nor a tag not added yet is part of it.
        model.type("Hello", caret = 1)
        model.tagDraft = "b"
        model.publish()
        runCurrent()
        assertEquals(rig.sentPosts[4], rig.sentPosts[5])
    }

    @Test
    fun postSendsWhatWasTypedInTheSameMomentAndNotWhatFailedBefore() = composing { rig ->
        rig.session.beforeWrite = { throw GrantException.Network() }
        val model = rig.composer()
        model.type("Hello")
        model.publish()
        runCurrent()
        // The screen has not said so yet.
        model.textField.edit { append("!") }
        model.publish()
        runCurrent()
        assertTrue("Hello!" in rig.sentPosts[1].text!!)
        assertNotEquals(rig.sentPosts[0].url, rig.sentPosts[1].url)
    }

    @Test
    fun postSendsTheTextOfTheTapAndTheFieldKeepsIt() = composing { rig ->
        val model = rig.composer()
        model.type("Hello")
        model.publish()
        // Before the field is read-only, and past the limit too.
        model.textField.edit { append(a(2_000)) }
        runCurrent()
        assertEquals("Hello", rig.top.single().details.content)
        model.textChanged()
        assertEquals("Hello", model.text)
    }

    @Test
    fun whatWasPublishedIsNotPrinted() =
        assertEquals("Published(<redacted>)", ComposerModel.Published(PostLink.Post(VIEWER, "P"), someTagsFailed = false).toString())

    @Test
    fun aTagThatFailsDoesNotUndoThePost() = composing { rig ->
        rig.session.beforeWrite = { if (it.url.contains("/tag/a/")) throw GrantException.Network() }
        val model = rig.composer()
        model.type("Hello")
        model.tag("a")
        model.tag("b")
        model.publish()
        runCurrent()
        assertTrue(rig.published.single().someTagsFailed)
        assertEquals(listOf("b"), rig.top.single().post.tags.map { it.label })
    }

    @Test
    fun aReplyAndARepostAreRecordedWithWhatTheyAnswer() = composing { rig ->
        val reply = rig.composer(ComposeContext.Reply(parent))
        reply.type("Yes")
        reply.publish()
        runCurrent()
        assertEquals(1, rig.posts.published.replies(parent.id, emptyList()).size)
        assertEquals(3L, rig.posts.shown(parent).post.counts.replies)

        val repost = rig.composer(ComposeContext.Repost(parent))
        repost.publish()
        runCurrent()
        assertEquals(parent.embedded(), rig.top.single().original)
    }

    @Test
    fun anEditSendsTheNextVersionWithoutTagsAndLeavesTheDraftAlone() = composing { rig ->
        val first = rig.composer()
        first.type("Helo")
        first.publish()
        runCurrent()
        rig.store.write(VIEWER, draft("another"))
        val post = rig.top.single()
        val edit = rig.composer(ComposeContext.Edit(post))
        assertEquals("Helo", edit.text)
        edit.type("Hello #world")
        assertEquals(emptyList<String>(), edit.derivedTags)
        edit.saveDraft()
        edit.publish()
        runCurrent()
        assertEquals(2, rig.sentPosts.size)
        assertEquals(emptyList<String>(), rig.sentTags)
        assertEquals("Hello #world", rig.posts.shown(post).details.content)
        assertEquals("another", rig.store.read(VIEWER)?.text)
        rig.composer(ComposeContext.Edit(post)).discard()
        runCurrent()
        assertEquals("another", rig.store.read(VIEWER)?.text)
    }

    @Test
    fun aFailureIsToldInTheAppsOwnWords() = composing { rig ->
        fun told(error: WriteException) = listOf(ComposeContext.Post, ComposeContext.Reply(parent), ComposeContext.Repost(parent), ComposeContext.Edit(parent))
            .map { ComposeFailure.of(error, it) }
        assertEquals(listOf(ComposeFailure.POST, ComposeFailure.REPLY, ComposeFailure.REPOST, ComposeFailure.EDIT), told(WriteException.TryAgain()))
        assertEquals(List(3) { ComposeFailure.STORAGE_FULL } + ComposeFailure.EDIT, told(WriteException.StorageFull()))
        assertEquals(List(4) { ComposeFailure.SESSION_EXPIRED }, told(WriteException.NotSignedIn()))

        rig.holder.drop()
        val model = rig.composer()
        model.type("Hello")
        model.publish()
        runCurrent()
        assertEquals(ComposeFailure.SESSION_EXPIRED, failure(model))
        assertEquals(0, rig.session.writes.size)
    }

    @Test
    fun publishingDoesNotWaitForTheViewersName() = composing { rig ->
        nexus = null
        val model = rig.composer()
        model.type("Hello")
        model.publish()
        runCurrent()
        assertNull(rig.top.single().author)
    }

    // The end of the login

    @Test
    fun onceTheLoginHasEndedNoStepStartsAndNoAnswerCounts() = composing { rig ->
        val gate = CompletableDeferred<Unit>()
        rig.session.afterWrite = { gate.await() }
        rig.store.write(VIEWER, draft("Hello"))
        val model = rig.composer(draft = draft("Hello"))
        model.tag("a")
        model.publish()
        runCurrent()
        assertEquals(1, rig.sentPosts.size)
        rig.reader.close()
        gate.complete(Unit)
        runCurrent()
        assertEquals(emptyList<String>(), rig.sentTags)
        assertEquals(emptyList<ComposerModel.Published>(), rig.published)
        assertNotEquals(Phase.Published, model.phase)
        assertEquals("what was saved is the store's to keep or remove", "Hello", rig.store.read(VIEWER)?.text)
    }

    @Test
    fun aComposerThatWasEndedSendsAndSavesNothing() = composing { rig ->
        val model = rig.composer()
        model.type("Hello")
        model.end()
        model.publish()
        model.saveDraft()
        runCurrent()
        assertEquals(0, rig.session.writes.size)
        assertNull(rig.store.read(VIEWER))
    }

    // Drafts

    @Test
    fun aDraftOpensAsItWasLeftAndAnEmptyOneIsForgotten() = composing { rig ->
        val left = rig.composer(ComposeContext.Reply(parent))
        left.type("Half a tho")
        left.tag("a")
        left.tagDraft = "b"
        left.saveDraft()
        runCurrent()
        val saved = checkNotNull(rig.store.read(VIEWER))
        val again = rig.composer(ComposeContext.of(saved.target), saved)
        assertEquals(ComposeContext.Reply(parent), again.context)
        assertEquals(Triple("Half a tho", listOf("a"), "b"), Triple(again.text, again.explicitTags, again.tagDraft))
        assertEquals("the caret is at the end", TextRange(10), again.textField.selection)

        again.type("")
        again.removeTag("a")
        again.tagDraft = ""
        again.saveDraft()
        runCurrent()
        assertNull(rig.store.read(VIEWER))
    }

    @Test
    fun discardingForgetsTheDraft() = composing { rig ->
        rig.store.write(VIEWER, draft("Hello"))
        val model = rig.composer(draft = draft("Hello"))
        model.discard()
        model.saveDraft()
        runCurrent()
        assertNull(rig.store.read(VIEWER))
    }

    @Test
    fun aWordComposedInAnArticlesTitleIsCutToWhatFitsAndAPasteIsRefusedWhole() = composing { rig ->
        val model = rig.composer()
        model.startArticle()
        val title = checkNotNull(model.article).title
        fun type(text: String, isComposed: Boolean) {
            title.field.asUser(title.inputTransformation, restartsKeyboard = false) { buffer ->
                val from = buffer.length
                buffer.replace(from, from, text)
                if (isComposed) COMPOSE.invoke(buffer, from, from + text.length, null)
                buffer.selection = TextRange(from + text.length)
            }
            model.titleChanged()
        }
        type(a(98), isComposed = false)
        type("abc", isComposed = false)
        assertEquals(a(98), title.field.text.toString())
        type("日本語", isComposed = true)
        assertEquals("left alone meanwhile", a(98) + "日本語", title.field.text.toString())
        assertFalse(model.canPublish)
        // Another part takes the field away.
        model.show(ArticleSection.CONTENT)
        assertEquals(a(98) + "日本", title.field.text.toString())
        assertNull(title.field.composition)
    }

    private companion object {
        const val INTERNAL = "\$androidx_compose_foundation_foundation"
        val MAIN_BUFFER = method<TextFieldState>("getMainBuffer$INTERNAL")
        val CHANGES = method<TextFieldBuffer>("getChangeTracker$INTERNAL")
        val CLEAR_CHANGES = method(CHANGES.returnType, "clearChanges")
        val COMMIT = method<TextFieldState>("access\$commitEditAsUser")
        val IME_REPLACE = method(Class.forName("androidx.compose.foundation.text.input.internal.ImeEditCommand_androidKt"), "imeReplace")
        val COMPOSE = method<TextFieldBuffer>("setComposition$INTERNAL")
        val END = method<TextFieldBuffer>("commitComposition$INTERNAL")

        private inline fun <reified T> method(name: String) = method(T::class.java, name)
        private fun method(type: Class<*>, name: String) = type.methods.single { it.name == name }
    }
}
