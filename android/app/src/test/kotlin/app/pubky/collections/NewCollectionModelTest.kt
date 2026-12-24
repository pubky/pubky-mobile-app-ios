package app.pubky.collections

import androidx.compose.foundation.text.input.TextFieldState
import app.pubky.R
import app.pubky.attachments.DeclaredFile
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparationException.Reason
import app.pubky.compose.VIEWER
import app.pubky.home.link
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream

/** iOS `NewCollectionModelTests`, over the write service, a made-up homeserver and the attachments' own intake. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewCollectionModelTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun test(body: suspend TestScope.(CollectionsRig) -> Unit) = collectionsTest(disk.root) { rig ->
        rig.curation.load()
        body(rig)
    }

    private class Pick(private val stream: () -> InputStream) : PickedContent {
        override fun declared(): DeclaredFile? = null

        override fun open(): InputStream = stream()

        override fun cancel() = Unit
    }

    /** A picture with [place] in it, which is all there is to tell it by. */
    private fun photo(place: String) = Pick { ByteArrayInputStream(JPEG + place.encodeToByteArray()) }

    private val huge = Pick {
        SequenceInputStream(ByteArrayInputStream(JPEG), ByteArrayInputStream(ByteArray(20 * 1024 * 1024)))
    }

    private fun CollectionsRig.opened(): NewCollectionModel {
        curation.openForm()
        return checkNotNull(curation.form)
    }

    /** With a title, ready to save. */
    private fun CollectionsRig.filled() = opened().apply { typeName("Reading list") }

    private fun fileUrl(content: String) = "pubky://$VIEWER/pub/social/v1/files/$content.jpg"
    private val SentWrite.isFile get() = "/files/" in url
    private val refusesAll: suspend (SentWrite) -> Unit = { throw GrantException.Server(400) }

    @Test
    fun theIntroComesFirstOnlyWithoutCollectionsWhichHaveToBeKnown() = collectionsTest(disk.root) { rig ->
        rig.curation.openForm()
        assertNull("not before they were asked for", rig.curation.form)
        rig.curation.load()
        val first = rig.opened()
        assertTrue(first.showsIntro)
        first.continueToForm()
        assertFalse(first.showsIntro)
        first.typeName("One")
        first.save()
        assertFalse("somebody who has one goes straight to the form", rig.opened().showsIntro)
    }

    @Test
    fun aTitleIsNeededAndOneSaveRunsAtATime() = test { rig ->
        val form = rig.opened()
        assertFalse(form.canSave)
        form.typeName("   ")
        form.save()
        assertFalse(form.canSave || form.isSaving)

        form.typeName(" Books ")
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        form.save()
        form.save()
        assertTrue(form.isSaving && !form.canSave)
        rig.curation.closeForm()
        assertTrue("it cannot be closed meanwhile", rig.curation.form === form)
        gate.complete(Unit)
        runCurrent()
        assertNull(rig.curation.form)
        assertEquals(1, rig.session.writes.size)
        assertEquals(JsonPrimitive("Books"), rig.putContent["name"])
    }

    @Test
    fun aTitleThatWasTypedAndErasedIsAnError() = test { rig ->
        val form = rig.opened()
        form.typeName("")
        assertNull("nothing was typed", form.nameError)
        form.typeName("A")
        assertNull(form.nameError)
        for (blank in listOf("", "   ")) {
            form.typeName(blank)
            assertEquals(R.string.collection_form_title_required, form.nameError?.message)
        }
        form.typeName("B")
        assertNull(form.nameError)
    }

    @Test
    fun aFieldTakesAsManyCodePointsAsTheSpecs() {
        fun cut(text: String, limit: Int) = TextFieldState(text).run {
            edit { with(CodePointLimit(limit)) { transformInput() } }
            this.text.toString()
        }
        assertEquals("😀".repeat(100), cut("😀".repeat(120), 100))
        assertEquals("Short", cut("Short", 100))
    }

    @Test
    fun aCoverMustBeAnImageOfUpTo20Megabytes() = test { rig ->
        val form = rig.filled()
        form.pick(Pick { ByteArrayInputStream("not a picture".encodeToByteArray()) })
        assertEquals(R.string.collection_cover_invalid, form.coverError)
        assertFalse("the refusal holds up the save", form.canSave)
        assertEquals(emptyList<String>(), rig.coverFiles)

        form.pick(photo("Paris"))
        assertNull(form.coverError)
        assertTrue(form.canSave)
        assertEquals("the original is gone at once", listOf("cleanParis"), rig.coverFiles)

        val good = form.cover
        form.pick(huge)
        assertEquals(R.string.collection_cover_too_large, form.coverError)
        assertFalse(form.canSave)
        for ((reason, message) in listOf(
            Reason.UNREADABLE to R.string.collection_cover_invalid,
            Reason.GIF_TOO_LARGE to R.string.composer_failed_gif_size,
            Reason.CANNOT_COMPRESS to R.string.composer_failed_compress,
        )) {
            rig.preparationFailure = reason
            form.pick(photo("Rome"))
            assertEquals(message, form.coverError)
        }
        assertEquals("the one before stays", good, form.cover)
        assertEquals(listOf("cleanParis"), rig.coverFiles)

        form.removeCover()
        assertTrue(form.canSave && form.coverError == null && form.cover == null)
        assertEquals(emptyList<String>(), rig.coverFiles)

        form.pick(Pick { throw IOException() })
        assertTrue("nothing is said of one that did not load", form.canSave && form.cover == null && !form.isPreparingCover)
    }

    /** What the device takes for a broken GIF is `CoverPickerTest`'s. */
    @Test
    fun aBrokenGifIsRefusedAsNoImageWhateverItsSize() = test { rig ->
        val form = rig.filled()
        rig.isBroken = { it.decodeToString().startsWith("GIF89a") }
        rig.preparationFailure = Reason.GIF_TOO_LARGE
        form.pick(Pick { ByteArrayInputStream("GIF89a rubbish".encodeToByteArray()) })
        assertEquals(R.string.collection_cover_invalid, form.coverError)
        assertTrue(form.cover == null && !form.canSave)
        assertEquals(emptyList<String>(), rig.coverFiles)
    }

    @Test
    fun theCoverGoesFirstThenTheCollectionWithAllThatWasFilledIn() = test { rig ->
        val form = rig.filled()
        form.typeDescription(" Things to read ")
        form.choose(CollectionLayout.LIST)
        form.pick(photo("Paris"))
        form.save()

        assertEquals("sanitized", fileUrl("cleanParis"), rig.session.writes.first().url)
        assertEquals(2, rig.session.writes.size)
        assertEquals(setOf("name", "description", "items", "cover_image", "layout"), rig.putContent.keys)
        assertEquals(listOf("Reading list", "Things to read", fileUrl("cleanParis"), "list").map(::JsonPrimitive), listOf("name", "description", "cover_image", "layout").map { rig.putContent[it] })
        assertEquals(emptyList<String>(), rig.putItems)
        val made = rig.curation.collections.single()
        assertEquals("its page opens", made.link, rig.curation.opening)
        assertEquals(1, rig.createdNotices)
        assertNull(rig.curation.form)
        assertEquals("shown from the device", "cleanParis", rig.own.posts.localFile(fileUrl("cleanParis"))?.readText())
    }

    @Test
    fun aRefusedCoverSendsNoCollectionAndKeepsTheForm() = test { rig ->
        val form = rig.filled()
        form.typeDescription("About")
        form.pick(photo("Paris"))
        rig.session.beforeWrite = refusesAll
        form.save()
        assertEquals(R.string.collection_cover_failed, form.error)
        assertTrue(rig.session.writes.all { it.isFile })
        assertEquals(listOf("Reading list", "About"), listOf(form.name, form.description))
        assertEquals("for the next try", listOf("cleanParis"), rig.coverFiles)
        assertTrue(form.cover != null && form.canSave && rig.curation.form === form)

        form.removeCover()
        form.save()
        assertEquals("without a cover it is the collection", R.string.collection_create_failed, form.error)
        assertEquals(R.string.collection_session_expired, CollectionException.Cover(isSignedOut = true).createMessage)
    }

    @Test
    fun aCollectionRefusedAfterItsCoverWasStoredLeavesThatForTheNextTry() = test { rig ->
        val form = rig.filled()
        form.pick(photo("Paris"))
        rig.session.beforeWrite = { if (!it.isFile) throw GrantException.Server(400) }
        form.save()
        assertEquals(R.string.collection_create_failed, form.error)
        assertTrue("it is not rolled back", fileUrl("cleanParis") in rig.session.stored && rig.session.writes.none { it.text == null })
        assertEquals(emptyList<Any>(), rig.curation.collections)
        assertNull(rig.curation.opening)
        assertNotNull(form.cover)

        rig.session.beforeWrite = {}
        form.save()
        assertEquals(JsonPrimitive(fileUrl("cleanParis")), rig.putContent["cover_image"])
        assertEquals(1, rig.curation.collections.size)
        assertEquals(1, rig.createdNotices)
    }

    @Test
    fun whatTheRulesRefuseUploadsNothing() = test { rig ->
        val form = rig.opened()
        form.typeName("n".repeat(101))
        form.pick(photo("Paris"))
        form.save()
        assertEquals(R.string.collection_rule_name_long, form.error)
        assertEquals(emptyList<SentWrite>(), rig.session.writes)
    }

    @Test
    fun closingDeletesTheCover() = test { rig ->
        rig.filled().pick(photo("Paris"))
        rig.curation.closeForm()
        assertNull(rig.curation.form)
        assertEquals(emptyList<String>(), rig.coverFiles)
        assertEquals("another opening begins anew", "", rig.opened().name)
    }

    /** The second picture is still being prepared when [end] comes, and is finished after it all the same. */
    private fun assertDropsAPick(end: (CollectionsRig, NewCollectionModel) -> Unit) = test { rig ->
        val form = rig.filled()
        form.pick(photo("Paris"))
        val gate = CompletableDeferred<Unit>()
        rig.preparing = { gate.await() }
        form.pick(photo("Rome"))
        assertTrue(form.isPreparingCover && !form.canSave)
        form.save()
        assertFalse("a save waits for the picture", form.isSaving)
        rig.preparing = {}
        end(rig, form)
        gate.complete(Unit)
        runCurrent()
        assertFalse(form.isPreparingCover)
        assertFalse("nothing is left of it", rig.coverFiles.any { "Rome" in it })
    }

    @Test
    fun aNewerPickBeatsOneThatIsStillBeingPrepared() = assertDropsAPick { rig, form ->
        form.pick(photo("Oslo"))
        assertEquals("cleanOslo", form.cover?.file?.readText())
        assertTrue(form.canSave && "cleanParis" !in rig.coverFiles)
    }

    @Test
    fun removingTheCoverBeatsOneThatIsStillBeingPrepared() = assertDropsAPick { _, form ->
        form.removeCover()
        assertTrue(form.cover == null && form.canSave)
    }

    @Test
    fun closingTheFormBeatsAPictureThatIsStillBeingPrepared() = assertDropsAPick { rig, form ->
        rig.curation.closeForm()
        assertNull(form.cover)
    }

    @Test
    fun aSignOutDuringTheUploadSendsNoCollectionAndLeavesNoFile() = test { rig ->
        val form = rig.filled()
        form.pick(photo("Paris"))
        val gate = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { gate.await() }
        form.save()
        assertEquals(1, rig.session.writes.size)

        val next = FakeSession("another")
        rig.own.reader.close()
        rig.curation.end()
        rig.holder.install(next)
        gate.complete(Unit)
        runCurrent()

        assertTrue(rig.session.writes.all { it.isFile })
        assertEquals(emptyList<SentWrite>(), next.writes)
        assertNull(rig.curation.form)
        assertNull(rig.curation.opening)
        assertEquals(0, rig.createdNotices)
        assertEquals(emptyList<String>(), rig.coverFiles)
    }
}
