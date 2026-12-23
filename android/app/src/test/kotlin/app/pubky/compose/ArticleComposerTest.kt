package app.pubky.compose

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import app.pubky.attachments.AttachmentIntake
import app.pubky.attachments.AttachmentPublisher
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.AttachmentUploadService
import app.pubky.attachments.DeclaredFile
import app.pubky.attachments.FakeMediaFiles
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparedAttachment
import app.pubky.attachments.TestMp4
import app.pubky.compose.ComposerModel.Phase
import app.pubky.home.FakeNexus
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.ArticleContent
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream

/** iOS `ArticleComposerTests`, and the articles of `ComposerDraftTests` and `PostEditTests`: over the real write path, and a homeserver that does as it is told. */
@OptIn(ExperimentalCoroutinesApi::class)
class ArticleComposerTest {
    @get:Rule
    val disk = TemporaryFolder()

    private class Pick(private val bytes: ByteArray, private val gate: CompletableDeferred<Unit>? = null) : PickedContent {
        override fun declared() = DeclaredFile("notes.pdf", bytes.size.toLong())
        override fun open(): InputStream = bytes.inputStream()
        override fun cancel() = Unit
        suspend fun arrive() = gate?.await()
    }

    private val jpeg = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte())
    private fun photo(gate: CompletableDeferred<Unit>? = null) = Pick(jpeg, gate)

    private inner class Rig(test: TestScope) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val nexus = FakeNexus()
        private val scope = test.backgroundScope
        val objects = FakeSocialObjects()
        val session = FakeSession(VIEWER).apply {
            text = { stored[it] }
            listing = { directory -> stored.keys.filter { it.startsWith(directory) } }
        }
        private val holder = SessionHolder()
        private val login = holder.install(session)
        val reader = NexusReader(
            VIEWER,
            NexusRepository(NexusClient(nexus, io), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, NexusCache(disk.root.resolve("nexus"), ioDispatcher = io)),
        )
        val posts = OwnPosts(reader, login)
        val store = ComposerDraftStore(disk.root.resolve("drafts"), io)
        private val directory = File(disk.root, "attachments")
        private val scratch = AttachmentScratch(directory)
        private val intake = AttachmentIntake(scratch, io, io)
        private val writes = PostWriteService(holder, login, objects, CrateRulesV1MediaNames, reading = io)
        private val publisher = AttachmentPublisher(writes, AttachmentUploadService(holder, login, FakeMediaFiles())) { original ->
            val (clean, output) = scratch.create(scratch.generation, "jpg")
            output.use { it.write(jpeg) }
            scratch.remove(original.file)
            PreparedAttachment(clean, "random.jpg", "image/jpeg", jpeg.size.toLong())
        }
        private val tools = AttachmentTools(publisher, { content, origin, onVideo ->
            (content as Pick).arrive()
            intake.accept(content, origin, onVideo)
        }, scratch)
        val published = mutableListOf<ComposerModel.Published>()

        fun composer(context: ComposeContext = ComposeContext.Post, draft: ComposerDraft? = null) =
            ComposerModel(context, writes, reader, posts, scope, ComposerDrafts(store, reader, scope), draft, tools, reading = io) { published += it }

        fun article(title: String = "", body: String = "") = composer().apply {
            startArticle()
            titled(title)
            type(body)
        }

        val files: Set<File> get() = directory.listFiles().orEmpty().toSet()
        val top get() = posts.published.onTop(FeedFilter(), emptyList())
        val sentPosts get() = session.writes.filter { it.isPost }
        val uploads get() = session.writes.filter { "/file/" in it.url && it.text != null }
        val sentTags get() = session.writes.map { it.url }.filter { "/tag/" in it }
    }

    private val SentWrite.isPost get() = "/post/" in url && "/tag/" !in url && text != null

    private fun composing(body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this)) }

    private fun ComposerModel.type(text: String) {
        textField.setTextAndPlaceCursorAtEnd(text)
        textChanged()
    }

    private fun ComposerModel.titled(text: String) {
        checkNotNull(article).title.field.setTextAndPlaceCursorAtEnd(text)
        titleChanged()
    }

    private val ComposerModel.body get() = textField.text.toString()
    private val ComposerModel.title get() = article?.title?.field?.text?.toString()
    private val ComposerModel.refused get() = attachments.refused.map { it.reason }
    private val ComposerModel.failure get() = (phase as? Phase.Failed)?.failure

    private fun TestScope.attach(model: ComposerModel, vararg picks: Pick, origin: PickOrigin = PickOrigin.PHOTO_LIBRARY) {
        model.attach(picks.toList(), origin)
        runCurrent()
    }

    private fun TestScope.publish(model: ComposerModel) {
        model.publish()
        runCurrent()
    }

    private fun b(count: Int) = "b".repeat(count)

    private fun envelope(title: String, body: String, more: String = "") = """{"title":${JsonPrimitive(title)},"body":${JsonPrimitive(body)}$more}"""

    private fun own(content: String, kind: String = "article", attachments: List<String>? = null): TimelinePost = nexusPost("P", kind = kind)
        .let { it.copy(post = it.post.copy(details = it.post.details.copy(content = content, attachments = attachments))) }

    // Starting one

    @Test
    fun onlyANewPostBecomesAnArticleAndOnlyOnce() = composing { rig ->
        val post = rig.composer()
        assertTrue(post.offersArticle)
        post.startArticle()
        assertTrue(post.isArticle)
        assertFalse(post.offersArticle)
        for (context in listOf(ComposeContext.Reply(nexusPost("P", FRIEND)), ComposeContext.Repost(nexusPost("P", FRIEND)), ComposeContext.Edit(nexusPost("P")))) {
            val other = rig.composer(context)
            assertFalse(other.offersArticle)
            other.startArticle()
            assertFalse(other.isArticle)
        }
    }

    @Test
    fun aPostOnItsWayBecomesNoArticle() = composing { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        val model = rig.composer()
        model.type("Text")
        publish(model)
        model.startArticle()
        assertFalse(model.isArticle)
        answer.complete(Unit)
    }

    @Test
    fun whatWasTypedBecomesTheBodyAndThePhotosGo() = composing { rig ->
        val model = rig.composer()
        model.type("Some thoughts #swift")
        attach(model, photo())
        // And one that is still on its way.
        attach(model, photo(CompletableDeferred()))
        assertEquals(1, rig.files.size)
        model.startArticle()
        assertEquals("Some thoughts #swift", model.body)
        assertEquals(listOf("swift"), model.derivedTags)
        assertTrue(model.attachments.items.isEmpty() && rig.files.isEmpty())
        assertEquals(listOf(AttachmentRefusal.ARTICLE), model.refused)

        val clean = rig.composer()
        clean.startArticle()
        assertTrue("nothing went, nothing is said", clean.refused.isEmpty())
    }

    @Test
    fun aPostOverItsOwnLimitFitsIntoAnArticle() = composing { rig ->
        val model = rig.composer(draft = ComposerDraft(ComposerDraft.Target.Post, b(2_001)))
        assertTrue(model.isOverLimit)
        model.startArticle()
        assertFalse(model.isOverLimit)
        model.type(b(3_000))
        assertEquals(b(3_000), model.body)
    }

    // The title and the body

    @Test
    fun theTitleRefusesWhatGoesPastItsLimit() = composing { rig ->
        val model = rig.article()
        val hundred = "t".repeat(100)
        model.titled(hundred)
        for (longer in listOf(hundred + "x", "🎉".repeat(51))) {
            model.titled(longer)
            assertEquals(hundred, model.title)
            assertEquals(TextRange(100), checkNotNull(model.article).title.field.selection)
        }
        for (fits in listOf("🎉".repeat(50), "short")) {
            model.titled(fits)
            assertEquals(fits, model.title)
        }
    }

    @Test
    fun aTitleAnotherClientMadeLongerCanOnlyGetShorter() = composing { rig ->
        val model = rig.composer(ComposeContext.Edit(own(envelope("t".repeat(120), "Body"), kind = "long")))
        assertEquals("opened as it was written", "t".repeat(120), model.title)
        assertFalse(model.canPublish)
        model.titled("u".repeat(119))
        assertEquals("u".repeat(119), model.title)
        model.titled("u".repeat(120))
        assertEquals("u".repeat(119), model.title)
        model.titled("u".repeat(100))
        assertTrue(model.canPublish)
    }

    @Test
    fun aPublishNeedsATitleAndABody() = composing { rig ->
        val model = rig.article()
        assertFalse(model.canPublish)
        model.type("Body")
        assertFalse(model.canPublish)
        model.titled("  ")
        assertFalse(model.canPublish)
        model.titled("Title")
        assertTrue(model.canPublish)
        model.type("  \n ")
        assertFalse(model.canPublish)
        // A cover makes up for neither.
        attach(model, photo())
        assertFalse(model.canPublish)
        publish(model)
        assertTrue(rig.session.writes.isEmpty())
    }

    @Test
    fun theBodyStopsAtItsLimitAndOneOverItOnlyGetsShorter() = composing { rig ->
        val model = rig.article("Title", b(50_001))
        assertEquals(b(50_000), model.body)
        assertTrue(model.canPublish)

        val over = rig.composer(draft = ComposerDraft(ComposerDraft.Target.Post, b(50_003), articleTitle = "Title"))
        assertEquals(b(50_003), over.body)
        assertFalse(over.canPublish)
        assertEquals("what TalkBack says is over", -3, over.remaining)
        over.type(b(50_004))
        assertEquals(b(50_003), over.body)
        over.type(b(50_000))
        assertTrue(over.canPublish)
    }

    @Test
    fun theTitleIsSomethingToLose() = composing { rig ->
        val model = rig.article()
        assertFalse(model.hasContent)
        model.titled("   ")
        assertFalse(model.hasContent)
        model.titled("Just a title")
        assertTrue(model.hasContent)
    }

    @Test
    fun anArticleHasNoMentions() = composing { rig ->
        val model = rig.composer()
        // Its search is waiting for the next letter.
        model.type("hi @An")
        model.startArticle()
        model.type("hi @And")
        advanceTimeBy(MentionRules.DEBOUNCE_MILLIS + 1)
        runCurrent()
        assertEquals("nobody was looked for", emptyList<String>(), rig.nexus.requests.map { it.url }.filter { "search" in it })
    }

    @Test
    fun theTagsOfTheBodyAreReadOnceItRestsAndTheAddedOnesShowAtOnce() = composing { rig ->
        val model = rig.article("Not #this", "Hello #one")
        assertEquals(emptyList<String>(), model.derivedTags)
        advanceTimeBy(301)
        runCurrent()
        assertEquals(listOf("one"), model.derivedTags)
        model.tagDraft = "one"
        model.addTag()
        assertEquals(listOf("one") to emptyList<String>(), model.explicitTags to model.derivedTags)
        model.removeTag("one")
        assertEquals(listOf("one"), model.derivedTags)
        model.type("Hello")
        assertEquals(emptyList<String>(), model.derivedTags)
    }

    // The cover

    @Test
    fun theCoverIsOnePicture() = composing { rig ->
        val model = rig.article("Title", "Body")
        attach(model, Pick(byteArrayOf(1, 2, 3)), origin = PickOrigin.DOCUMENTS)
        assertEquals("not even from another picker", listOf(AttachmentRefusal.UNSUPPORTED_TYPE), model.refused)
        assertTrue(model.attachments.items.isEmpty())
        attach(model, photo())
        assertFalse(model.canAttach)
        attach(model, photo())
        assertEquals(listOf(AttachmentRefusal.NO_ROOM), model.refused)
        assertEquals(1, model.attachments.items.size)
        model.removeAttachment(model.attachments.items.single().id)
        assertTrue(model.canAttach && rig.files.isEmpty())
    }

    @Test
    fun aVideoIsNoCoverWhateverItWasPickedWith() = composing { rig ->
        val model = rig.article("Title", "Body")
        for (origin in PickOrigin.entries) {
            attach(model, Pick(TestMp4().build()), origin = origin)
            assertEquals("$origin", listOf(AttachmentRefusal.UNSUPPORTED_TYPE), model.refused)
            assertTrue("$origin", model.attachments.items.isEmpty() && rig.files.isEmpty())
        }
    }

    // Publishing

    @Test
    fun anArticleIsPublishedThenTaggedThenShown() = composing { rig ->
        val model = rig.article("A title #notatag", "Hello #Swift world")
        model.tagDraft = "explicit"
        model.addTag()
        publish(model)
        assertEquals(Phase.Published, model.phase)
        val sent = rig.sentPosts.single()
        assertEquals(rig.session.writes.first(), sent)
        assertEquals(listOf("explicit", "swift").map { rig.objects.tagUrl(VIEWER, sent.url.substringBeforeLast('/'), it) }, rig.sentTags)
        val shown = rig.top.single()
        assertEquals("article", shown.details.kind)
        assertEquals("A title #notatag" to "Hello #Swift world", ArticleContent.parse(shown.details.content)?.let { it.title to it.body })
    }

    @Test
    fun anArticlesCoverIsUploadedFirstAndShownFromTheDevice() = composing { rig ->
        val model = rig.article("With a cover", "Body")
        attach(model, photo())
        publish(model)
        val upload = rig.uploads.single()
        assertEquals(listOf(upload.url, rig.sentPosts.single().url), rig.session.writes.map { it.url })
        val shown = rig.top.single()
        assertEquals(upload.url, ArticleContent.parse(shown.details.content)?.coverImage)
        assertTrue("it is none of its files", shown.attachments.isEmpty())
        assertEquals(upload.text, rig.posts.localFile(upload.url)?.path)
    }

    @Test
    fun aBlockedBodyIsNotSentAndSaysWhyUntilTheNextEdit() = composing { rig ->
        val model = rig.article("T")
        attach(model, photo())
        val bodies = mapOf(
            "![x](attachment:0)" to ArticleRules.Blocker.ATTACHMENT_REFERENCE,
            "![x](blob:https://pubky.app/abc)" to ArticleRules.Blocker.BLOB_URL,
            "![x](pubky://$VIEWER/pub/pubky.app/files/0035Q4D3H1SF0)" to ArticleRules.Blocker.FOREIGN_FILE,
        )
        for ((body, blocker) in bodies) {
            model.type(body)
            assertNull("an edit clears it", model.articleBlocker)
            assertTrue(model.canPublish)
            publish(model)
            assertEquals(blocker to Phase.Editing, model.articleBlocker to model.phase)
        }
        assertTrue("nothing is written", rig.session.writes.isEmpty())
        model.titled("Title")
        assertNull(model.articleBlocker)
        model.type("Fixed")
        publish(model)
        assertEquals(Phase.Published, model.phase)
    }

    @Test
    fun aFailedArticleKeepsEverythingAndIsSentAgainAsItIs() = composing { rig ->
        val model = rig.article("Old", "Body")
        model.tagDraft = "keepme"
        model.addTag()
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = {
            answer.await()
            throw GrantException.Network()
        }
        publish(model)
        assertTrue(model.isPublishing)
        model.titled("New")
        assertEquals("nothing changes meanwhile", "Old", model.title)
        answer.complete(Unit)
        runCurrent()
        assertEquals(ComposeFailure.POST, model.failure)
        assertEquals(Triple("Old", "Body", listOf("keepme")), Triple(model.title, model.body, model.explicitTags))
        rig.session.beforeWrite = {}
        publish(model)
        assertEquals(2, rig.sentPosts.size)
        assertEquals("the same article", 1, rig.sentPosts.distinct().size)
        assertEquals(1, rig.top.size)
    }

    @Test
    fun anotherTitleMakesItAnotherArticle() = composing { rig ->
        val model = rig.article("One", "Body")
        rig.session.beforeWrite = { throw GrantException.Network() }
        publish(model)
        model.titled("Two")
        assertEquals("the failure was the other's", Phase.Editing, model.phase)
        rig.session.beforeWrite = {}
        publish(model)
        assertNotEquals(rig.sentPosts[0].url, rig.sentPosts[1].url)
    }

    @Test
    fun aRefusedArticleTakesItsCoverBackAndKeepsIt() = composing { rig ->
        val model = rig.article("Title", "Body")
        attach(model, photo())
        rig.session.beforeWrite = { if (it.isPost) throw GrantException.Server(400) }
        publish(model)
        assertEquals(ComposeFailure.POST, model.failure)
        assertEquals("rolled back", rig.uploads.map { it.url }, rig.session.writes.filter { it.text == null }.map { it.url })
        assertEquals(1, model.attachments.items.size)
        rig.session.beforeWrite = {}
        publish(model)
        assertEquals(Phase.Published, model.phase)
        assertEquals(2, rig.uploads.size)
        assertEquals(1, rig.top.size)
    }

    @Test
    fun aLostAnswerIsAskedForAgainWithoutTheCover() = composing { rig ->
        val model = rig.article("Title", "Body")
        attach(model, photo())
        rig.session.afterWrite = { if (it.isPost) throw GrantException.Network() }
        publish(model)
        assertEquals(ComposeFailure.POST, model.failure)
        rig.session.afterWrite = {}
        publish(model)
        assertEquals(1, rig.uploads.size)
        assertEquals(1, rig.sentPosts.distinct().size)
        assertEquals(1, rig.top.size)
        assertEquals("one article is stored", 1, rig.session.stored.keys.count { "/post/" in it })
    }

    @Test
    fun theLoginsEndDuringTheCoversUploadSendsNoArticle() = composing { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        val model = rig.article("Title", "Body")
        attach(model, photo())
        publish(model)
        assertEquals(1, rig.uploads.size)
        rig.reader.close()
        model.end()
        answer.complete(Unit)
        runCurrent()
        assertTrue(rig.sentPosts.isEmpty() && rig.published.isEmpty() && rig.files.isEmpty())
    }

    // Drafts

    @Test
    fun anArticleComesBackAsOneWithoutItsCover() = composing { rig ->
        val left = rig.article("A title", "Body #swift")
        attach(left, photo())
        left.tagDraft = "a"
        left.addTag()
        left.tagDraft = "half"
        left.saveDraft()
        runCurrent()
        val saved = checkNotNull(rig.store.read(VIEWER))
        val again = rig.composer(ComposeContext.of(saved.target), saved)
        assertEquals("A title" to "Body #swift", again.title to again.body)
        assertEquals(listOf("a") to "half", again.explicitTags to again.tagDraft)
        assertTrue(again.attachments.items.isEmpty() && again.canPublish)
        advanceTimeBy(301)
        runCurrent()
        assertEquals(listOf("swift"), again.derivedTags)
    }

    @Test
    fun aReplyIsNeverAnArticleWhateverItsDraftSays() = composing { rig ->
        val odd = ComposerDraft(ComposerDraft.Target.Reply(nexusPost("P", FRIEND)), "Body", articleTitle = "Title")
        val reply = rig.composer(ComposeContext.of(odd.target), odd)
        assertFalse(reply.isArticle)
        assertEquals("Body", reply.body)
    }

    // Editing

    @Test
    fun anEditOpensOnTheTitleAndTheBodyWithoutHeaderAndTags() = composing { rig ->
        for (kind in listOf("article", "long")) {
            val model = rig.composer(ComposeContext.Edit(own(envelope("The title", "The body #tag.\n\nMore."), kind)))
            assertEquals("The title" to "The body #tag.\n\nMore.", model.title to model.body)
            assertEquals(TextRange(model.body.length), model.textField.selection)
            assertEquals(ArticleSection.entries - ArticleSection.HEADER, model.article?.sections)
            assertTrue(model.canPublish)
            advanceTimeBy(301)
            runCurrent()
            assertEquals(emptyList<String>(), model.derivedTags)
            assertFalse(model.attachesFiles || model.canAttach)
        }
    }

    @Test
    fun aMalformedArticleIsEditedAsText() = composing { rig ->
        for (content in listOf("no envelope", """{"title":"T"}""")) {
            val model = rig.composer(ComposeContext.Edit(own(content, kind = "long")))
            assertFalse(model.isArticle)
            assertEquals(content, model.body)
        }
    }

    @Test
    fun anEditedArticleKeepsItsCoverAndIsShownAtOnce() = composing { rig ->
        val first = rig.article("Title", "Body")
        attach(first, photo())
        publish(first)
        val cover = rig.uploads.single().url
        val post = rig.top.single()
        val edit = rig.composer(ComposeContext.Edit(post))
        edit.titled("New title")
        edit.type("New #body")
        val tagsBefore = rig.sentTags.size
        publish(edit)
        assertEquals(Phase.Published, edit.phase)
        val shown = checkNotNull(ArticleContent.parse(rig.posts.shown(post).details.content))
        assertEquals(Triple("New title", "New #body", cover), Triple(shown.title, shown.body, shown.coverImage))
        assertEquals("nothing is uploaded or tagged", 1 to tagsBefore, rig.uploads.size to rig.sentTags.size)
    }

    @Test
    fun anEditsBodyMayShowTheFilesThePostHasAndNoOther() = composing { rig ->
        val post = own(envelope("Title", "![one](attachment:0)"), attachments = listOf("file"))
        rig.session.stored["${rig.objects.postUrl(VIEWER, "P")}/1"] =
            """{"content":${JsonPrimitive(post.details.content)},"kind":"article","attachments":[{"uri":"file"}]}"""
        val model = rig.composer(ComposeContext.Edit(post))
        model.type("![two](attachment:1)")
        publish(model)
        assertEquals(ArticleRules.Blocker.ATTACHMENT_REFERENCE, model.articleBlocker)
        assertTrue(rig.session.writes.isEmpty())
        model.type("Edited ![one](attachment:0)")
        publish(model)
        assertEquals(Phase.Published, model.phase)
        assertTrue("the file stays", """{"uri":"file"}""" in checkNotNull(rig.sentPosts.single().text))
    }

    @Test
    fun aFailedEditSaysSoAndIsSentAgainAsItIs() = composing { rig ->
        publish(rig.article("Title", "Body"))
        val edit = rig.composer(ComposeContext.Edit(rig.top.single()))
        edit.type("New")
        rig.session.afterWrite = { throw GrantException.Network() }
        publish(edit)
        assertEquals(ComposeFailure.EDIT, edit.failure)
        rig.session.afterWrite = {}
        publish(edit)
        assertEquals(rig.sentPosts[1], rig.sentPosts[2])
    }

    @Test
    fun thePartShownIsTheComposersAndTakesNoFieldWithIt() = composing { rig ->
        val model = rig.article("Title", "Body")
        // Typed in the moment before the tap.
        checkNotNull(model.article).title.field.edit { append("!") }
        model.show(ArticleSection.PREVIEW)
        assertEquals(ArticleSection.PREVIEW, model.article?.section)
        assertEquals("Title!", model.title)
        assertEquals("ArticleDraft(<redacted>) LimitedText(<redacted>)", "${model.article} ${model.article?.title}")
    }
}
