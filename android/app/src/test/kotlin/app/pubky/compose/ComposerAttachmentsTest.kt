package app.pubky.compose

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.attachments.AttachmentIntake
import app.pubky.attachments.AttachmentPublisher
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.AttachmentUploadService
import app.pubky.attachments.DeclaredFile
import app.pubky.attachments.FakeMediaFiles
import app.pubky.attachments.OriginalPicture
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparedAttachment
import app.pubky.attachments.TestMp4
import app.pubky.attachments.TestMp4.Companion.MARKER
import app.pubky.attachments.TestMp4.Companion.box
import app.pubky.attachments.TestMp4.Companion.contains
import app.pubky.attachments.TestMp4.Companion.text
import app.pubky.attachments.VideoCleaner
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
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream

/** iOS `ComposerAttachmentTests` and `ComposerPhotoPublishTests`: the real checks, uploads and files, and a homeserver that does as it is told. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerAttachmentsTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val fake = FakeSocialObjects()
    private val objects = object : SocialObjects by fake {
        override fun postUrl(author: String, id: String) = if (author == FRIEND) uri("$author:$id") else fake.postUrl(author, id)
    }

    /** What a picker gave. It is there once [gate] is open. */
    private class Pick(private val name: String, private val bytes: ByteArray, val gate: CompletableDeferred<Unit>? = null) : PickedContent {
        override fun declared() = DeclaredFile(name, bytes.size.toLong())

        override fun open(): InputStream = bytes.inputStream()

        override fun cancel() = Unit
    }

    private val jpeg = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte())
    private fun photo(gate: CompletableDeferred<Unit>? = null) = Pick("photo.jpg", jpeg, gate)

    /** Of the photo library, with its place in it. */
    private val clip = TestMp4().apply { movieBoxes = listOf(box("udta", box("\u00a9xyz", text(MARKER)))) }.build()
    private fun video(gate: CompletableDeferred<Unit>? = null) = Pick("PXL_20261223_153000.mp4", clip, gate)
    private fun document(name: String = "notes.pdf") = Pick(name, byteArrayOf(1, 2, 3))

    private inner class Rig(test: TestScope, context: ComposeContext) {
        private val io = StandardTestDispatcher(test.testScheduler)
        val session = FakeSession(VIEWER)
        private val holder = SessionHolder()
        private val login = holder.install(session)
        val reader = NexusReader(
            VIEWER,
            NexusRepository(NexusClient(FakeNexus(), io), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, NexusCache(disk.root.resolve("nexus"), ioDispatcher = io)),
        )
        val posts = OwnPosts(reader, login)
        val directory = File(disk.root, "attachments")
        private val scratch = AttachmentScratch(directory)
        /** Holds up the cleaning of videos. */
        var cleaning: CompletableDeferred<Unit>? = null
        private val cleaner = VideoCleaner(scratch, io)
        private val intake = AttachmentIntake(scratch, io, io, cleanVideo = { cleaning?.await(); cleaner.clean(it) })
        var preparationFailure: PreparationException.Reason? = null
        private val writes = PostWriteService(holder, login, objects)
        private val publisher = AttachmentPublisher(writes, AttachmentUploadService(holder, login, FakeMediaFiles())) { original ->
            preparationFailure?.let { throw PreparationException(it) }
            val (clean, output) = scratch.create(scratch.generation, "jpg")
            output.use { it.write(jpeg) }
            scratch.remove(original.file)
            PreparedAttachment(clean, "random.jpg", "image/jpeg", jpeg.size.toLong())
        }
        private val tools = AttachmentTools(publisher, { content, origin, onVideo ->
            // A provider that does not hear of the cancellation: its file comes late.
            withContext(NonCancellable) {
                (content as Pick).gate?.await()
                intake.accept(content, origin, onVideo)
            }
        }, scratch)
        val published = mutableListOf<ComposerModel.Published>()
        val model = ComposerModel(context, writes, reader, posts, test.backgroundScope, tools = tools) { published += it }

        /** What is on the disk of all that was picked. */
        val files: Set<File> get() = directory.listFiles().orEmpty().toSet()
        val top get() = posts.published.onTop(FeedFilter(), emptyList())
    }

    private fun composing(context: ComposeContext = ComposeContext.Post, body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this, context)) }

    private val SentWrite.isPost get() = "/post/" in url && "/tag/" !in url && text != null
    private val SentWrite.isUpload get() = "/file/" in url && text != null
    private val Rig.sentPosts get() = session.writes.filter { it.isPost }
    private val Rig.uploads get() = session.writes.filter { it.isUpload }
    private val Rig.failure get() = (model.phase as? Phase.Failed)?.failure
    private val Rig.refused get() = model.attachments.refused.map { it.reason to it.count }
    private fun Rig.attachment(index: Int = 0) = checkNotNull(model.attachments.items[index].attachment)

    private fun TestScope.attach(rig: Rig, vararg picks: Pick, origin: PickOrigin = PickOrigin.PHOTO_LIBRARY) {
        rig.model.attach(picks.toList(), origin)
        runCurrent()
    }

    private fun TestScope.publish(rig: Rig) {
        rig.model.publish()
        runCurrent()
    }

    private fun Rig.type(text: String) {
        model.textField.setTextAndPlaceCursorAtEnd(text)
        model.textChanged()
    }

    private fun Rig.answerPostsWith(error: GrantException?) {
        session.beforeWrite = { if (it.isPost && error != null) throw error }
    }

    // Picking

    @Test
    fun aPickedPhotoHoldsItsPlaceAndPostWaitsUntilItIsThere() = composing { rig ->
        val gate = CompletableDeferred<Unit>()
        attach(rig, photo(gate))
        assertTrue(rig.model.attachments.isLoading)
        assertEquals(DraftAttachment.Kind.IMAGE, rig.model.attachments.items.single().kind)
        assertTrue("something to lose", rig.model.hasContent)
        rig.type("With a photo")
        assertFalse(rig.model.canPublish)
        publish(rig)
        assertTrue(rig.session.writes.isEmpty())

        gate.complete(Unit)
        runCurrent()
        assertTrue(rig.attachment() is OriginalPicture)
        rig.type("")
        assertTrue("a photo alone is a post", rig.model.canPublish)
    }

    @Test
    fun whatIsBeyondTheLimitIsNotAttachedAndSaidOnce() = composing { rig ->
        attach(rig, *Array(12) { photo() })
        assertEquals(10, rig.model.attachments.items.size)
        assertEquals(listOf(AttachmentRefusal.TOO_MANY to 1), rig.refused)
        assertFalse(rig.model.canAttach)
        attach(rig, photo())
        assertEquals(listOf(AttachmentRefusal.NO_ROOM to 1), rig.refused)
        assertEquals("nothing else was copied", 10, rig.files.size)
    }

    @Test
    fun refusalsAreCountedByReasonUntilTheNextPickARemovalOrAPublish() = composing { rig ->
        fun refuse() = attach(rig, document("a.svg"), document(), Pick("empty.txt", ByteArray(0)), document("b.exe"), origin = PickOrigin.DOCUMENTS)
        refuse()
        assertEquals(listOf(AttachmentRefusal.UNSUPPORTED_TYPE to 2, AttachmentRefusal.EMPTY to 1), rig.refused)
        assertEquals(listOf("notes.pdf"), rig.model.attachments.items.map { it.name })
        assertEquals("a refused file is deleted", 1, rig.files.size)

        attach(rig, photo())
        assertTrue("the next pick", rig.refused.isEmpty())
        refuse()
        rig.model.removeAttachment(rig.model.attachments.items.first().id)
        assertTrue("a removal", rig.refused.isEmpty())
        refuse()
        rig.model.publish()
        assertTrue("a publish", rig.refused.isEmpty())
    }

    @Test
    fun aClosedPickerChangesNothing() = composing { rig ->
        attach(rig, document("a.svg"), origin = PickOrigin.DOCUMENTS)
        attach(rig)
        assertEquals("not even what is said", 1, rig.refused.size)
    }

    @Test
    fun anEditAttachesNothing() = composing(ComposeContext.Edit(nexusPost("OWN"))) { rig ->
        assertFalse(rig.model.attachesFiles || rig.model.canAttach)
        attach(rig, photo())
        assertTrue(rig.model.attachments.items.isEmpty() && rig.files.isEmpty())
    }

    // Files

    @Test
    fun aDroppedAttachmentsFileIsDeletedAndNoOther() = composing { rig ->
        attach(rig, photo(), photo())
        val (dropped, kept) = List(2) { rig.attachment(it).file }
        rig.model.removeAttachment(rig.model.attachments.items.first().id)
        assertEquals(setOf(kept), rig.files)
        assertFalse(dropped.exists())
    }

    @Test
    fun oneThatStillLoadsCanBeDroppedAndItsLateFileIsDeleted() = composing { rig ->
        val gate = CompletableDeferred<Unit>()
        attach(rig, photo(gate))
        rig.model.removeAttachment(rig.model.attachments.items.single().id)
        assertFalse(rig.model.attachments.isLoading || rig.model.hasContent)
        gate.complete(Unit)
        runCurrent()
        assertTrue(rig.files.isEmpty() && rig.model.attachments.items.isEmpty() && rig.refused.isEmpty())
    }

    @Test
    fun aDiscardedDraftLeavesNoFileAlsoNotALateOne() = composing { rig ->
        val gate = CompletableDeferred<Unit>()
        attach(rig, photo(), document("song.mp3"), photo(gate), origin = PickOrigin.DOCUMENTS)
        assertEquals(2, rig.files.size)
        rig.model.discard()
        assertTrue(rig.files.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertTrue(rig.files.isEmpty())
    }

    // Videos of the photo library

    /** From the picker's answer to the bytes that are uploaded. */
    @Test
    fun aVideoOfTheLibraryIsUploadedWithoutItsPlaceAndShownFromTheDevice() = composing { rig ->
        assertTrue(MARKER in clip)
        val sent = mutableListOf<ByteArray>()
        rig.session.beforeWrite = { if (it.isUpload) sent += File(checkNotNull(it.text)).readBytes() }
        attach(rig, video(), origin = PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS)
        publish(rig)
        assertEquals(Phase.Published, rig.model.phase)
        assertFalse(MARKER in sent.single())
        val body = checkNotNull(rig.sentPosts.single().text)
        assertFalse("nor does its name say when", "PXL" in body)
        assertEquals("video/mp4", rig.top.single().attachments.single().contentType)
        val local = checkNotNull(rig.posts.localFile(rig.uploads.single().url))
        assertEquals("the uploaded copy is all there is", setOf(local), rig.files)
        assertTrue(sent.single().contentEquals(local.readBytes()))
    }

    @Test
    fun aPictureIsThereWhileTheVideoPickedWithItIsStillCleaned() = composing { rig ->
        val cleaning = CompletableDeferred<Unit>()
        rig.cleaning = cleaning
        attach(rig, video(), photo(), origin = PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS)
        val items = { rig.model.attachments.items.map { it.kind to it.isLoading } }
        assertEquals(listOf(DraftAttachment.Kind.VIDEO to true, DraftAttachment.Kind.IMAGE to false), items())
        assertFalse("Post waits", rig.model.canPublish)
        cleaning.complete(Unit)
        runCurrent()
        assertEquals(listOf(DraftAttachment.Kind.VIDEO to false, DraftAttachment.Kind.IMAGE to false), items())
        assertNull("its random name is nothing to say", rig.model.attachments.items.first().name)
        assertTrue(rig.model.canPublish)
    }

    @Test
    fun aVideoThatCannotBeCleanedLeavesTheRowAndIsSaid() = composing { rig ->
        attach(rig, Pick("clip.mov", TestMp4().apply { brands = listOf("qt  ") }.build()), photo(), origin = PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS)
        assertEquals(listOf(AttachmentRefusal.FILE_LOAD_FAILED to 1), rig.refused)
        assertEquals(listOf(DraftAttachment.Kind.IMAGE), rig.model.attachments.items.map { it.kind })
        assertEquals(1, rig.files.size)
    }

    @Test
    fun aVideoGivenUpWhileItIsCleanedLeavesNothing() {
        val ends = listOf<(Rig) -> Unit>(
            { it.model.removeAttachment(it.model.attachments.items.single().id) },
            { it.model.discard() },
            { it.reader.close(); it.model.end() },
            { it.model.startArticle() },
        )
        for (end in ends) composing { rig ->
            val cleaning = CompletableDeferred<Unit>()
            rig.cleaning = cleaning
            attach(rig, video(), origin = PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS)
            assertEquals(1, rig.files.size)
            end(rig)
            cleaning.complete(Unit)
            runCurrent()
            assertTrue(rig.files.isEmpty() && rig.model.attachments.items.isEmpty())
        }
    }

    // Publishing

    @Test
    fun aPhotoIsUploadedThenThePostAndTheUploadedFileIsShownFromTheDevice() = composing { rig ->
        rig.type("Look #here")
        attach(rig, photo())
        val original = rig.attachment().file
        publish(rig)

        assertEquals(Phase.Published, rig.model.phase)
        assertEquals(listOf(true, false, false), rig.session.writes.map { it.isUpload })
        val upload = rig.uploads.single()
        val post = rig.top.single()
        assertEquals("image", post.details.kind)
        assertEquals(listOf(upload.url), post.details.attachments)
        assertEquals(listOf(upload.url), post.attachments.map { it.uri })
        val local = checkNotNull(rig.posts.localFile(upload.url))
        assertEquals("the file that was uploaded", upload.text, local.path)
        assertFalse("the original, which can hold a place, is gone", original.exists())
        rig.model.end()
        assertTrue("it is no draft's any more", local.exists())
    }

    @Test
    fun repliesAndQuotesCarryFilesInTheirOrderAndUnderTheirNames() {
        for (context in listOf(ComposeContext.Reply(nexusPost("P", FRIEND)), ComposeContext.Repost(nexusPost("P", FRIEND)))) composing(context) { rig ->
            attach(rig, document("b.pdf"), document("a.mp3"), origin = PickOrigin.DOCUMENTS)
            publish(rig)
            val sent = checkNotNull(rig.sentPosts.single().text)
            assertTrue(sent.indexOf("b.pdf") in 0 until sent.indexOf("a.mp3"))
            assertTrue(uri("$FRIEND:P") in sent)
            assertFalse("a repost with a file is a quote", rig.published.single().isPlainRepost)
        }
    }

    @Test
    fun nothingIsAttachedOrDroppedWhilePublishing() = composing { rig ->
        val answer = CompletableDeferred<Unit>()
        attach(rig, photo())
        rig.session.beforeWrite = { answer.await() }
        publish(rig)
        assertFalse(rig.model.canAttach)
        attach(rig, photo())
        rig.model.removeAttachment(rig.model.attachments.items.single().id)
        assertEquals(1, rig.model.attachments.items.size)
        answer.complete(Unit)
        runCurrent()
        assertEquals(1, rig.published.size)
    }

    @Test
    fun aRefusedPostKeepsTheDraftAndIsMadeAndUploadedAgain() = composing { rig ->
        rig.type("Look")
        attach(rig, photo())
        rig.answerPostsWith(GrantException.Server(400))
        publish(rig)
        assertEquals(ComposeFailure.POST, rig.failure)
        assertEquals("rolled back", rig.uploads.map { it.url }, rig.session.writes.filter { it.text == null }.map { it.url })
        val sanitized = rig.attachment() as PreparedAttachment
        assertEquals("the preview has its file", setOf(sanitized.file), rig.files)

        rig.answerPostsWith(null)
        publish(rig)
        assertEquals(Phase.Published, rig.model.phase)
        assertNotEquals("a new post", rig.sentPosts[0].url, rig.sentPosts[1].url)
        assertEquals("of the same sanitized file", List(2) { sanitized.file.path }, rig.uploads.map { it.text })
    }

    @Test
    fun aRefusedUploadSendsNoPostAndIsTriedAgain() = composing { rig ->
        attach(rig, photo())
        rig.session.beforeWrite = { throw GrantException.Server(507) }
        publish(rig)
        assertEquals(ComposeFailure.STORAGE_FULL, rig.failure)
        assertTrue(rig.sentPosts.isEmpty())
        rig.session.beforeWrite = {}
        publish(rig)
        assertEquals(2, rig.uploads.size)
        assertEquals(1, rig.top.size)
    }

    @Test
    fun aPostWhoseAnswerWasLostIsSentAgainAsItIsAndNothingIsUploadedAgain() = composing { rig ->
        rig.type("Look")
        attach(rig, photo())
        rig.answerPostsWith(GrantException.Network())
        publish(rig)
        assertEquals(ComposeFailure.POST, rig.failure)
        // Neither does looking for another one that cannot be attached make it another post.
        attach(rig, document("a.svg"), origin = PickOrigin.DOCUMENTS)
        assertNull("what was refused is said instead", rig.failure)
        rig.answerPostsWith(null)
        publish(rig)
        assertEquals(2, rig.sentPosts.size)
        assertEquals("the same post", 1, rig.sentPosts.distinct().size)
        assertEquals(1, rig.uploads.size)
        assertNotNull(rig.posts.localFile(rig.uploads.single().url))
    }

    @Test
    fun anotherAttachmentMakesItAnotherPost() = composing { rig ->
        attach(rig, photo(), photo())
        rig.answerPostsWith(GrantException.Network())
        publish(rig)
        rig.model.removeAttachment(rig.model.attachments.items.last().id)
        assertEquals("the failure was the other's", Phase.Editing, rig.model.phase)
        publish(rig)
        attach(rig, photo())
        rig.answerPostsWith(null)
        publish(rig)
        assertEquals(3, rig.sentPosts.distinctBy { it.url }.size)
        assertEquals(2, rig.top.single().attachments.size)
    }

    @Test
    fun aPictureThatCannotBePreparedSaysWhyAndStays() = composing { rig ->
        attach(rig, photo())
        val told = PreparationException.Reason.entries.map {
            rig.preparationFailure = it
            publish(rig)
            rig.failure
        }
        val expected = listOf(
            ComposeFailure.UNSUPPORTED_TYPE,
            ComposeFailure.PICTURE_TOO_LARGE,
            ComposeFailure.GIF_TOO_LARGE,
            ComposeFailure.CANNOT_COMPRESS,
            ComposeFailure.POST,
        )
        assertEquals(expected, told)
        assertTrue(rig.session.writes.isEmpty() && rig.attachment().file.exists())
    }

    // The end of the login

    @Test
    fun theLoginsEndDuringAnUploadSendsNothingMoreAndDeletesTheFilesOnceItHasStopped() = composing { rig ->
        val answer = CompletableDeferred<Unit>()
        attach(rig, photo(), document(), origin = PickOrigin.DOCUMENTS)
        rig.session.beforeWrite = { withContext(NonCancellable) { answer.await() } }
        publish(rig)
        val sent = rig.session.writes.size
        assertTrue(rig.uploads.isNotEmpty())
        rig.reader.close()
        rig.model.end()
        runCurrent()
        assertEquals("still in use", 2, rig.files.size)

        answer.complete(Unit)
        runCurrent()
        assertEquals(sent, rig.session.writes.size)
        assertTrue(rig.files.isEmpty() && rig.published.isEmpty())
    }
}
