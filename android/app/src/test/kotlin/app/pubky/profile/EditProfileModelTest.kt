package app.pubky.profile

import app.pubky.R
import app.pubky.attachments.AttachmentIntake
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PreparationException
import app.pubky.compose.VIEWER
import app.pubky.home.LoadPhase
import app.pubky.nexus.NexusUserLink
import app.pubky.profile.EditProfileModel.Avatar
import app.pubky.profile.EditProfileModel.SubmitText
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.ProfileLinkValue
import app.pubky.session.FakeSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `EditProfileModelTests` for the `.edit` mode, over the write service and a made-up homeserver. */
@OptIn(ExperimentalCoroutinesApi::class)
class EditProfileModelTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val area = CropArea(50f, 0f, 300f)
    private val invalid = FieldError(R.string.edit_profile_link_invalid)

    private fun onRig(published: String? = PUBLISHED, body: suspend TestScope.(ProfileRig) -> Unit) = runTest {
        val rig = ProfileRig(this, disk.newFolder(), published)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private fun EditProfileModel.typeRow(index: Int, url: String) = typeLink(links[index].id, url)

    private fun EditProfileModel.add(label: String, url: String): Boolean {
        newLink.typeLabel(label)
        newLink.typeUrl(url)
        return addLink()
    }

    private fun EditProfileModel.pickAndCrop() {
        pick(FakePick())
        crop(area)
    }

    private val EditProfileModel.urls get() = links.map { it.link.url }

    // What the form is filled in with.

    @Test
    fun aFreshCachedProfileFillsTheFormWithoutARequest() = onRig { rig ->
        val form = rig.form()
        assertEquals(LoadPhase.Loaded, form.phase)
        assertEquals(listOf("Satoshi", "A bio"), listOf(form.name, form.bio))
        assertEquals(listOf(ProfileLinkValue("WEBSITE", "https://example.com/")), form.links.map { it.link })
        assertTrue(form.hasPicture && form.canSubmit)
        assertEquals(0, rig.fetches)
    }

    @Test
    fun aStaleProfileIsAskedForAgainAndIsTheFallback() = onRig { rig ->
        rig.cache(rig.indexed("Old"))
        rig.own.time += 11 * 60_000
        assertEquals("Old", rig.profile.edit().apply { load() }.name)
        rig.served = { rig.answer(rig.indexed("New")) }
        assertEquals("New", rig.profile.edit().apply { load() }.name)
        assertEquals(2, rig.fetches)
    }

    @Test
    fun aFormIsFilledInOnceAlsoAfterItWasLeftOpen() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.served = { answer.await().let { rig.answer(rig.indexed()) } }
        val form = rig.profile.edit()
        form.load()
        form.load()
        assertEquals(LoadPhase.Loading, form.phase)
        answer.complete(Unit)
        runCurrent()
        form.typeName("Typed")
        form.load()
        assertEquals("Typed" to 1, form.name to rig.fetches)
    }

    @Test
    fun withoutAProfileThereIsNothingToSaveUntilARetryWorks() = onRig { rig ->
        val form = rig.profile.edit()
        form.load()
        assertTrue(form.phase is LoadPhase.Failed)
        form.typeName("Typed over nothing")
        form.load()
        assertEquals("only a retry asks again", 1, rig.fetches)
        assertFalse(form.canSubmit || form.save())
        rig.served = { rig.answer(rig.indexed()) }
        form.retry()
        assertEquals(LoadPhase.Loaded to "Satoshi", form.phase to form.name)
        assertTrue(rig.session.writes.isEmpty())
    }

    /** Nexus may still have the profile before it. */
    @Test
    fun aNewFormStartsFromWhatThisLoginSaved() = onRig { rig ->
        rig.form().apply { typeName("Renamed") }.save()
        assertEquals("Renamed", rig.form(rig.indexed("Satoshi")).name)
    }

    // The fields.

    @Test
    fun eachFieldIsCheckedAsItIsTyped() = onRig { rig ->
        val form = rig.form()
        form.typeName("  ab  ")
        assertEquals(FieldError(R.string.edit_profile_name_short, 3), form.nameError)
        assertFalse(form.canSubmit)
        form.typeName("abc")
        form.typeBio("b".repeat(161))
        assertEquals(null to FieldError(R.string.edit_profile_bio_long, 160), form.nameError to form.bioError)
        assertFalse(form.canSubmit)
        form.typeBio("")
        form.typeRow(0, "ftp://files.example")
        assertEquals(mapOf(form.links[0].id to invalid), form.linkErrors)
        assertFalse(form.canSubmit)
        form.typeRow(0, "https://files.example")
        assertTrue(form.canSubmit)
    }

    @Test
    fun removingARowLeavesTheOthersTheirsAndTakesEveryLinkErrorAway() = onRig { rig ->
        val form = rig.form(rig.indexed(links = listOf("a", "b", "c").map { NexusUserLink(it, "https://$it.example") }))
        val (_, second, third) = form.links
        form.typeLink(third.id, "ftp://c")
        form.removeLink(form.links[0].id)
        assertEquals(listOf(second.id, third.id), form.links.map { it.id })
        assertTrue(form.linkErrors.isEmpty())
        form.typeLink(third.id, "https://new.example")
        assertEquals(listOf("https://b.example", "https://new.example"), form.urls)
    }

    @Test
    fun aNewLinkIsAddedTrimmedUntilThereAreFive() = onRig { rig ->
        val form = rig.form()
        form.newLink.typeLabel("My Site")
        assertEquals(FieldError(R.string.edit_profile_label_invalid), form.newLink.labelError)
        assertFalse(form.addLink())
        assertTrue(form.add(" Blog ", " https://blog.example "))
        assertEquals(ProfileLinkValue("Blog", "https://blog.example"), form.links.last().link)
        assertEquals("the next starts empty, with nothing wrong", listOf("", "", null), listOf(form.newLink.label, form.newLink.url, form.newLink.labelError))
        for (index in 1..3) assertTrue(form.add("Link$index", "https://example.com/$index"))
        assertFalse(form.canAddLink || form.add("Sixth", "https://example.com/6"))
        assertEquals(5, form.links.size)
    }

    /** What was stored elsewhere may not pass the form's rules, which it says when it is to be saved. */
    @Test
    fun aSaveChecksEverythingAndPutsEachErrorWhereItBelongs() = onRig { rig ->
        val form = rig.form(rig.indexed("ab", listOf(NexusUserLink("site", "https://a.example"), NexusUserLink("files", "ftp://files.example"))))
        assertNull(form.nameError)
        form.typeName("abc")
        form.typeRow(0, "")
        assertTrue(form.linkErrors.isEmpty())
        assertFalse(form.save())
        assertEquals(mapOf(form.links[1].id to invalid), form.linkErrors)
        assertEquals(SubmitText.SAVE to false, form.submitText to form.isSaving)
        assertTrue(rig.session.reads.isEmpty())
    }

    // What a save writes.

    /** Acceptance S1: a status changed on a second client while the bio is edited here. */
    @Test
    fun aStatusSetElsewhereSurvivesASaveOfTheBio() = onRig { rig ->
        val form = rig.form()
        rig.session.stored[PROFILE_URL] = PUBLISHED.replace("working", "sick")
        form.typeBio(" Only the bio ")
        assertTrue(form.save())
        assertEquals(json(PUBLISHED) + mapOf("status" to JsonPrimitive("sick"), "bio" to JsonPrimitive("Only the bio")), rig.stored)
        assertEquals("one read, one write", 1 to 1, rig.session.reads.size to rig.session.writes.size)
        assertTrue(form.isSaved && rig.profile.showsSaved)
        assertEquals(1, rig.savedForms)
    }

    @Test
    fun whatTheFormLeftAloneStaysAsItIsPublished() = onRig { rig ->
        val form = rig.form()
        val elsewhere = """{"name":"Elsewhere","bio":"There","image":"pubky://a/other","links":[{"title":"blog","url":"https://blog.example/"}],"status":null,"custom_ext":[42]}"""
        rig.session.stored[PROFILE_URL] = elsewhere
        // Typed and taken back, or written the way it is saved anyway.
        form.typeRow(0, "https://another.example")
        form.typeRow(0, " https://example.com/ ")
        form.typeBio(" A bio")
        assertTrue(form.save())
        assertEquals(json(elsewhere), rig.stored)
        assertEquals("Elsewhere", rig.own.posts.profile.shown(rig.indexed().details).name)

        val next = rig.form()
        next.typeName("  New Name ")
        assertTrue(next.save())
        assertEquals(json(elsewhere) + ("name" to JsonPrimitive("New Name")), rig.stored)
    }

    @Test
    fun theLinksAreWrittenAsTheRowsSay() = onRig { rig ->
        val form = rig.form()
        form.add("Twitter", "https://x.com/someone")
        form.typeRow(1, "@satoshi")
        form.save()
        fun links(vararg links: Pair<String, String>) =
            json("""{"links":[${links.joinToString(",") { """{"title":"${it.first}","url":"${it.second}"}""" }}]}""")["links"]
        assertEquals(links("WEBSITE" to "https://example.com/", "Twitter" to "https://x.com/satoshi"), rig.stored["links"])
        val next = rig.form()
        next.typeRow(0, "")
        next.removeLink(next.links[1].id)
        next.save()
        assertEquals("none is an empty list", links(), rig.stored["links"])
    }

    /** Not rewritten behind the viewer's back while another field is edited. */
    @Test
    fun aStoredHandleIsWrittenAsAnAddressOnlyOnceItsRowIsEdited() = onRig(PUBLISHED.replace("WEBSITE", "twitter").replace("https://example.com/", "@satoshi")) { rig ->
        val form = rig.form(rig.indexed(links = listOf(NexusUserLink("twitter", "@satoshi"))))
        form.typeBio("Only the bio")
        form.save()
        assertEquals(json(PUBLISHED.replace("WEBSITE", "twitter").replace("https://example.com/", "@satoshi"))["links"], rig.stored["links"])
        val next = rig.form()
        next.typeRow(0, "satoshi")
        next.save()
        assertTrue(rig.stored["links"].toString().contains(""""title":"TWITTER","url":"https://x.com/satoshi""""))
    }

    // How a save goes.

    @Test
    fun aRefusedSaveSaysWhyAndCanBeTriedAgain() {
        fun assertFails(message: Int, published: String? = PUBLISHED, isSent: Boolean = false, refuse: ProfileRig.() -> Unit = {}) = onRig(published) { rig ->
            val form = rig.form()
            form.typeName("New Name")
            rig.refuse()
            assertTrue(form.save())
            assertEquals(message, rig.profile.lastError?.message)
            assertEquals(listOf(SubmitText.TRY_AGAIN, false, false, true), listOf(form.submitText, form.isSaving, form.isSaved, form.canSubmit))
            assertEquals(isSent, rig.session.writes.isNotEmpty())
            assertFalse(rig.profile.showsSaved)
            assertTrue("nothing is shown as saved", rig.own.posts.profile.isEmpty)
        }
        for ((status, message) in listOf(507 to R.string.edit_profile_failed, 503 to R.string.edit_profile_failed, 403 to R.string.edit_profile_failed_forbidden)) {
            assertFails(message, isSent = true) { session.beforeWrite = { throw GrantException.Server(status) } }
        }
        assertFails(R.string.edit_profile_failed) { session.text = { throw GrantException.Network() } }
        assertFails(R.string.edit_profile_failed, published = """{"bio":"no name"}""")
        assertFails(R.string.edit_profile_failed, published = null)
    }

    @Test
    fun aRefusedSaveThenWorksAndTakesTheErrorAway() = onRig { rig ->
        val form = rig.form()
        form.typeName("New Name")
        rig.session.beforeWrite = { throw GrantException.Server(503) }
        form.save()
        rig.session.beforeWrite = {}
        assertTrue(form.save())
        assertEquals("New Name", rig.stored.text("name"))
        assertNull(rig.profile.lastError)
    }

    /** It was stored; the app cannot know, and saving again stores the same. */
    @Test
    fun aLostAnswerIsAFailureAndTheNextTryStoresTheSame() = onRig { rig ->
        val form = rig.form()
        form.typeName("New Name")
        rig.session.afterWrite = { throw GrantException.Network() }
        form.save()
        assertEquals(R.string.edit_profile_failed, rig.profile.lastError?.message)
        val stored = rig.stored
        rig.session.afterWrite = {}
        assertTrue(form.save() && form.isSaved)
        assertEquals(stored, rig.stored)
    }

    /** Else the second would write the profile without the first. */
    @Test
    fun aStatusAndASecondFormWaitForTheSaveBeforeThem() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        val first = rig.form().apply { typeName("First Name") }
        first.save()
        first.leave()
        rig.status.set("sick", indexedAt = 100)
        rig.form().apply { typeBio("Second bio") }.save()
        assertEquals("nothing else is read yet", 1, rig.session.reads.size)
        answer.complete(Unit)
        runCurrent()
        assertEquals(json(PUBLISHED) + mapOf("name" to "First Name", "bio" to "Second bio", "status" to "sick").mapValues { JsonPrimitive(it.value) }, rig.stored)
        assertEquals("the one that was left is told too", 2, rig.savedForms)
    }

    @Test
    fun theFormCanBeEditedWhileItSavesWhatItHeld() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        val form = rig.form()
        form.typeName("New Name")
        form.save()
        assertEquals(SubmitText.SAVING_PROFILE to false, form.submitText to form.canSubmit)
        assertFalse("not twice", form.save())
        form.typeRow(0, "https://later.example")
        answer.complete(Unit)
        runCurrent()
        assertEquals(json(PUBLISHED) + ("name" to JsonPrimitive("New Name")), rig.stored)
    }

    /** Between the read and the write; the same account may have signed in again. */
    @Test
    fun nothingIsWrittenShownOrToldOnceTheLoginHasEnded() = onRig { rig ->
        val form = rig.form()
        form.pickAndCrop()
        val read = CompletableDeferred<Unit>()
        rig.session.text = { url -> read.await().let { rig.session.stored[url] } }
        form.typeName("Too late")
        form.save()
        assertEquals(1, rig.session.reads.size)
        rig.holder.drop()
        rig.own.reader.close()
        val next = FakeSession(VIEWER).also(rig.holder::install)
        form.leave()
        read.complete(Unit)
        runCurrent()
        assertTrue(rig.session.writes.isEmpty() && next.writes.isEmpty() && next.reads.isEmpty())
        assertFalse(rig.profile.showsSaved || form.isSaved)
        assertNull(rig.profile.lastError)
        assertEquals(0, rig.savedForms)
        assertTrue(rig.own.posts.profile.isEmpty)
        assertEquals("the picture is deleted", rig.avatars.cut, rig.avatars.removed)
    }

    /** The homeserver has taken it; the feed it would be shown in is closed. */
    @Test
    fun aSaveAnsweredAsTheLoginEndsIsNotShownOrTold() = onRig { rig ->
        val form = rig.form()
        rig.session.afterWrite = { rig.own.reader.close() }
        form.typeName("New Name")
        form.save()
        assertEquals("New Name", rig.stored.text("name"))
        assertFalse(rig.profile.showsSaved)
        assertEquals(0, rig.savedForms)
        assertTrue(rig.own.posts.profile.isEmpty)
    }

    // The avatar.

    @Test
    fun aNewAvatarIsUploadedAndThenWritten() = onRig { rig ->
        val upload = CompletableDeferred<Unit>()
        rig.avatars.uploads = { upload.await().let { "pubky://a/new" } }
        val form = rig.form(rig.indexed(image = null))
        assertFalse(form.hasPicture)
        form.pick(FakePick())
        val source = form.pendingCrop as FakeAvatarTools.Source
        assertFalse("waits for the crop", form.canSubmit)
        form.crop(area)
        assertTrue(source.isReleased && form.pendingCrop == null && form.hasPicture)
        form.save()
        assertEquals(SubmitText.UPLOADING_AVATAR, form.submitText)
        assertTrue(rig.session.reads.isEmpty())
        upload.complete(Unit)
        runCurrent()
        assertEquals(json(PUBLISHED) + ("image" to JsonPrimitive("pubky://a/new")), rig.stored)
        assertEquals(SavedProfile.Picture.Replaced(rig.avatars.uploaded.single().file), rig.own.posts.profile.picture(VIEWER))
        form.leave()
        assertTrue("its file is what is shown now", rig.avatars.removed.isEmpty())
    }

    @Test
    fun aRemovedAvatarWritesNoneAndOneLeftAloneStaysThePublishedOne() = onRig { rig ->
        val form = rig.form(rig.indexed(image = "pubky://old"))
        form.typeName("New Name")
        form.save()
        assertEquals("pubky://a/picture", rig.stored.text("image"))
        val next = rig.form()
        next.removeAvatar()
        assertFalse(next.hasPicture)
        next.save()
        assertNull(rig.stored.text("image"))
        assertEquals(SavedProfile.Picture.Removed, rig.own.posts.profile.picture(VIEWER))
    }

    @Test
    fun aRefusedProfileKeepsTheAvatarForTheNextTryAndARefusedAvatarWritesNoProfile() = onRig { rig ->
        val form = rig.form()
        form.pickAndCrop()
        rig.avatars.uploads = { throw PreparationException(PreparationException.Reason.UNREADABLE) }
        form.save()
        assertEquals(R.string.edit_profile_failed, rig.profile.lastError?.message)
        assertTrue(rig.session.reads.isEmpty() && rig.session.writes.isEmpty())
        rig.avatars.uploads = { "pubky://a/new" }
        rig.session.beforeWrite = { throw GrantException.Server(503) }
        form.save()
        rig.session.beforeWrite = {}
        assertTrue(form.save())
        assertEquals(List(3) { rig.avatars.cut.single() }, rig.avatars.uploaded)
        assertEquals("pubky://a/new", rig.stored.text("image"))
    }

    @Test
    fun aPickThatIsNoPictureSaysSoUntilTheNextOneOrARemoval() = onRig { rig ->
        val form = rig.form()
        for ((pick, message) in listOf(AvatarPick.NotAPicture to R.string.edit_profile_avatar_invalid, AvatarPick.TooLarge to R.string.edit_profile_avatar_too_large)) {
            rig.avatars.opens = { pick }
            form.pick(FakePick())
            assertEquals(message to false, form.avatarError to form.canSubmit)
            assertNull(form.pendingCrop)
            rig.avatars.opens = { AvatarPick.NotLoaded }
            form.pick(FakePick())
            assertEquals("nothing is said of one that did not load", null to true, form.avatarError to form.canSubmit)
        }
        rig.avatars.opens = { AvatarPick.NotAPicture }
        form.pick(FakePick())
        form.removeAvatar()
        assertTrue(form.avatarError == null && form.canSubmit)
    }

    @Test
    fun aCancelledCropKeepsThePickBeforeItAndANewOneReplacesIt() = onRig { rig ->
        val form = rig.form()
        form.pickAndCrop()
        val first = form.avatar
        form.pick(FakePick())
        form.cancelCrop()
        assertEquals(first, form.avatar)
        assertTrue(rig.avatars.removed.isEmpty())
        form.pickAndCrop()
        assertEquals(rig.avatars.cut.take(1), rig.avatars.removed)
        form.removeAvatar()
        assertEquals(Avatar.Removed, form.avatar)
        assertEquals(rig.avatars.cut, rig.avatars.removed)
    }

    @Test
    fun theLastPickCountsAndASaveWaitsForIt() = onRig { rig ->
        val slow = CompletableDeferred<AvatarPick>()
        val form = rig.form()
        // One that is too far to be cancelled.
        rig.avatars.opens = { withContext(NonCancellable) { slow.await() } }
        form.pick(FakePick())
        assertFalse(form.canSubmit || form.save())
        rig.avatars.opens = { AvatarPick.Opened(FakeAvatarTools.Source()) }
        form.pick(FakePick())
        val shown = form.pendingCrop
        val late = FakeAvatarTools.Source()
        slow.complete(AvatarPick.Opened(late))
        runCurrent()
        assertTrue(late.isReleased && shown != null && form.pendingCrop === shown)
    }

    /** What a provider that hangs has given by then is the original, with the place in it. [end] is what nobody waits for it after. */
    private fun assertEndsAStalledPick(end: (ProfileRig, EditProfileModel) -> Unit) = onRig { rig ->
        val directory = disk.newFolder()
        val intake = AttachmentIntake(AttachmentScratch(directory))
        rig.avatars.opens = { intake.accept(it, PickOrigin.PHOTO_LIBRARY).let { AvatarPick.NotLoaded } }
        val form = rig.form()
        StalledPick().use { stalled ->
            form.pick(stalled)
            stalled.awaitStall(directory)
            assertTrue(form.isPreparingAvatar && !form.canSubmit && !stalled.isCancelled)
            end(rig, form)
            runCurrent()
            assertTrue("the provider is told", stalled.isCancelled)
            assertEquals("while it still hangs", emptyList<String>(), directory.list().orEmpty().toList())
            assertFalse(form.isPreparingAvatar)
        }
    }

    @Test
    fun leavingEndsAPickThatHangs() = assertEndsAStalledPick { _, form -> form.leave() }

    @Test
    fun theLoginsEndEndsAPickThatHangs() = assertEndsAStalledPick { rig, _ ->
        rig.own.reader.close()
        rig.profile.end()
    }

    @Test
    fun aSecondPickEndsOneThatHangsAndCanBeSaved() = assertEndsAStalledPick { rig, form ->
        rig.avatars.opens = { AvatarPick.Opened(FakeAvatarTools.Source()) }
        form.pickAndCrop()
        assertTrue(form.avatar is Avatar.Picked && form.canSubmit)
    }

    @Test
    fun aRemovalEndsAPickThatHangsAndCanBeSaved() = assertEndsAStalledPick { _, form ->
        form.removeAvatar()
        assertTrue(form.avatar == Avatar.Removed && form.canSubmit)
    }

    @Test
    fun aRemovedPictureIsNotBroughtBackByWhatWasStillBeingOpenedOrCropped() = onRig { rig ->
        val slow = CompletableDeferred<AvatarPick>()
        val form = rig.form()
        rig.avatars.opens = { withContext(NonCancellable) { slow.await() } }
        form.pick(FakePick())
        form.removeAvatar()
        val late = FakeAvatarTools.Source()
        slow.complete(AvatarPick.Opened(late))
        runCurrent()
        assertTrue(late.isReleased && form.pendingCrop == null)

        val cutting = CompletableDeferred<Unit>()
        rig.avatars.cutting = { cutting.await() }
        form.pickAndCrop()
        form.removeAvatar()
        assertFalse("a save waits for the crop", form.canSubmit)
        cutting.complete(Unit)
        runCurrent()
        assertTrue(form.avatar == Avatar.Removed && form.canSubmit)
        assertEquals(1, rig.avatars.cut.size)
        assertEquals(rig.avatars.cut, rig.avatars.removed)
    }

    /** It is not cancelled, so that it can delete what it wrote. */
    @Test
    fun aCropBeingWrittenAsTheFormIsLeftOrTheLoginEndsIsFinishedAndDeleted() {
        for (end in listOf<(ProfileRig, EditProfileModel) -> Unit>({ _, form -> form.leave() }, { rig, _ -> rig.own.reader.close().also { rig.profile.end() } })) onRig { rig ->
            val cutting = CompletableDeferred<Unit>()
            rig.avatars.cutting = { cutting.await() }
            val form = rig.form()
            form.pickAndCrop()
            end(rig, form)
            cutting.complete(Unit)
            runCurrent()
            assertEquals(1, rig.avatars.cut.size)
            assertEquals(rig.avatars.cut, rig.avatars.removed)
        }
    }

    @Test
    fun leavingDeletesWhatNoSaveNeeds() = onRig { rig ->
        val form = rig.form()
        form.pickAndCrop()
        form.pick(FakePick())
        val pending = form.pendingCrop as FakeAvatarTools.Source
        form.leave()
        assertTrue(pending.isReleased)
        assertEquals(rig.avatars.cut, rig.avatars.removed)

        // One under way keeps its picture until it has failed.
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await().let { throw GrantException.Server(503) } }
        val saving = rig.form().apply { pickAndCrop() }
        saving.save()
        saving.leave()
        assertEquals(1, rig.avatars.removed.size)
        answer.complete(Unit)
        runCurrent()
        assertEquals(2, rig.avatars.removed.size)
        assertNotNull(rig.profile.lastError)
    }
}
