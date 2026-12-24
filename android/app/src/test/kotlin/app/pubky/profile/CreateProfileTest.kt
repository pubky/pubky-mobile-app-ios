package app.pubky.profile

import app.pubky.R
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.VIEWER
import app.pubky.compose.WriteException
import app.pubky.home.LoadPhase
import app.pubky.profile.EditProfileModel.Avatar
import app.pubky.profile.EditProfileModel.Save
import app.pubky.profile.EditProfileModel.Start
import app.pubky.profile.EditProfileModel.SubmitText
import app.pubky.profile.EditProfileModel.Typed
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.ProfileLinkValue
import app.pubky.rustadapter.ProfileValue
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The form and the write of an account's first profile: the create cases of iOS's `EditProfileModelTests`, and that one which is there is never replaced. */
@OptIn(ExperimentalCoroutinesApi::class)
class CreateProfileTest {
    @get:Rule
    val disk = TemporaryFolder()

    /** What the form told the onboarding, in order: how a save went, or the words of a failure. */
    private val told = mutableListOf<Any>()

    private fun ProfileRig.onboard(start: Start = Start.Create()): EditProfileModel =
        profile.onboard(start, onSaved = { told += it }, onFailure = { told += it.message }).also { it.load() }

    private fun onRig(published: String? = null, body: suspend TestScope.(ProfileRig) -> Unit) = runTest {
        told.clear()
        val rig = ProfileRig(this, disk.root, published)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private fun EditProfileModel.pickAndCrop() {
        pick(FakePick())
        crop(CropArea(0f, 0f, 100f))
    }

    private val EditProfileModel.rows get() = links.map { it.link }

    /** An account whose profile the form has just created. */
    private fun ProfileRig.created(name: String = "Satoshi"): EditProfileModel = onboard().also {
        it.typeName(name)
        assertTrue(it.save())
        assertEquals(listOf(Save.CREATED), told)
    }

    // What it starts with.

    @Test
    fun aNewFormHasARandomNameAndTheTwoRowsAndAsksNobody() = onRig { rig ->
        val form = rig.onboard()
        assertEquals(LoadPhase.Loaded, form.phase)
        assertTrue(form.name.substringBefore('-') in ProfileFormRules.NAME_ADJECTIVES)
        assertEquals("" to ProfileFormRules.DEFAULT_LINKS, form.bio to form.rows)
        assertTrue(form.canSubmit && !form.hasPicture && !form.isDirty && form.isCreating)
        assertEquals(SubmitText.CONTINUE, form.submitText)
        assertEquals(0, rig.fetches)
        assertTrue(rig.session.reads.isEmpty())
    }

    // The save.

    @Test
    fun itWritesTheWholeProfileOnceAfterLookingThatThereIsNone() = onRig { rig ->
        val form = rig.onboard()
        form.typeName("  Satoshi  ")
        form.typeLink(form.links[0].id, "https://bitcoin.org")
        form.save()
        assertEquals(listOf(Save.CREATED), told)
        assertEquals(listOf(PROFILE_URL), rig.session.reads)
        assertEquals(1, rig.session.writes.size)
        assertEquals(json("""{"name":"Satoshi","bio":"","image":null,"links":[{"title":"WEBSITE","url":"https://bitcoin.org"}],"status":null}"""), rig.stored)
        assertEquals("Satoshi", rig.own.posts.profile.shown(rig.details(status = null, indexedAt = 1)).name)
        assertFalse("Home has nothing to tell of it", rig.profile.showsSaved)
    }

    @Test
    fun anInvalidFormWritesNothing() = onRig { rig ->
        val form = rig.onboard()
        form.typeName("ab")
        assertFalse(form.canSubmit || form.save())
        form.typeName("Satoshi")
        form.typeLink(form.links[0].id, "example.com")
        assertFalse(form.save())
        assertTrue(rig.session.reads.isEmpty() && rig.session.writes.isEmpty() && told.isEmpty())
    }

    @Test
    fun theAvatarGoesUpFirstAndTheButtonSaysHowFarItIs() = onRig { rig ->
        val upload = CompletableDeferred<Unit>()
        val write = CompletableDeferred<Unit>()
        rig.avatars.uploads = { upload.await().let { "pubky://a/new" } }
        rig.session.beforeWrite = { write.await() }
        val form = rig.onboard()
        form.pickAndCrop()
        form.save()
        assertEquals(SubmitText.UPLOADING_AVATAR, form.submitText)
        assertTrue(rig.session.reads.isEmpty())
        upload.complete(Unit)
        runCurrent()
        assertEquals(SubmitText.SAVING_PROFILE, form.submitText)
        assertFalse("a second tap", form.save())
        write.complete(Unit)
        runCurrent()
        assertEquals("one write", listOf("pubky://a/new"), rig.sent("image"))
        assertEquals(SubmitText.CONTINUE to false, form.submitText to form.isSaving)
        assertEquals(SavedProfile.Picture.Replaced(rig.avatars.uploaded.single().file), rig.own.posts.profile.picture(VIEWER))
        assertTrue("the form shows the saved picture", form.avatar == Avatar.Unchanged && form.hasPicture && !form.isDirty)
        form.leave()
        assertTrue("whose file stays", rig.avatars.removed.isEmpty())
    }

    @Test
    fun aRefusedAvatarWritesNoProfileAndKeepsTheForm() = onRig { rig ->
        val form = rig.onboard()
        form.typeName("Satoshi")
        form.pickAndCrop()
        rig.avatars.uploads = { throw WriteException.TryAgain(503) }
        form.save()
        assertEquals(listOf<Any>(R.string.onboarding_profile_failed), told)
        assertTrue(rig.session.reads.isEmpty() && rig.session.writes.isEmpty())
        assertTrue(form.name == "Satoshi" && form.avatar is Avatar.Picked && form.isCreating)
        rig.avatars.uploads = { "pubky://a/new" }
        form.save()
        assertEquals(Save.CREATED, told.last())
        assertEquals("pubky://a/new", rig.stored.text("image"))
    }

    @Test
    fun aFailedSaveKeepsTheFormAndTryAgainCreates() {
        val failures = mapOf(
            GrantException.Server(503) to R.string.onboarding_profile_failed,
            GrantException.Forbidden() to R.string.edit_profile_failed_forbidden,
        )
        for ((failure, words) in failures) onRig { rig ->
            val form = rig.onboard()
            form.typeName("Satoshi")
            form.typeBio("A bio")
            rig.session.beforeWrite = { throw failure }
            form.save()
            assertEquals(listOf<Any>(words), told)
            assertEquals(SubmitText.TRY_AGAIN, form.submitText)
            assertEquals("Satoshi" to "A bio", form.name to form.bio)
            assertTrue(form.canSubmit && form.isCreating && rig.own.posts.profile.isEmpty)
            rig.session.beforeWrite = {}
            form.save()
            assertEquals(Save.CREATED, told.last())
            assertEquals("Satoshi" to "A bio", rig.stored.text("name") to rig.stored.text("bio"))
        }
    }

    // A profile that is there.

    /** Take the look before the write out of [ProfileWriteService.create], and this fails. */
    @Test
    fun aProfileFromAnotherClientIsNeverReplacedAndIsWhatTheFormShows() = onRig { rig ->
        val form = rig.onboard()
        form.typeName("Mine")
        form.pickAndCrop()
        val filled = form.fillings
        rig.session.stored[PROFILE_URL] = PUBLISHED
        form.save()
        assertEquals(listOf(Save.EXISTED), told)
        assertTrue("no byte of it is written", rig.session.writes.isEmpty())
        assertEquals(json(PUBLISHED), rig.stored)
        assertEquals("Satoshi" to "A bio", form.name to form.bio)
        assertEquals("fields that keep their own text are to start anew", filled + 1, form.fillings)
        assertTrue(!form.isCreating && !form.isDirty && form.hasPicture && form.canSubmit)
        assertEquals("the picture of the dropped one", rig.avatars.cut, rig.avatars.removed)

        form.typeBio("Mine after all")
        form.save()
        assertEquals("an edit, which keeps the rest", json(PUBLISHED) + json("""{"bio":"Mine after all"}"""), rig.stored)
    }

    @Test
    fun aProfileThatCannotBeLookedForOrReadIsLeftAlone() = onRig { rig ->
        val form = rig.onboard()
        rig.session.text = { throw GrantException.Network() }
        form.save()
        rig.session.text = { "not a profile" }
        form.save()
        assertEquals(List<Any>(2) { R.string.onboarding_profile_failed }, told)
        assertTrue(rig.session.writes.isEmpty() && form.isCreating)
    }

    /** The write landed and its answer was lost: what is there is the form's own, also when that was changed before the next try. */
    @Test
    fun aLostAnswerIsNoOtherClientsProfile() {
        for (next in listOf("Satoshi", "Hal")) onRig { rig ->
            val form = rig.onboard()
            form.typeName("Satoshi")
            rig.session.afterWrite = { throw GrantException.Network() }
            form.save()
            assertEquals(listOf<Any>(R.string.onboarding_profile_failed), told)
            rig.session.afterWrite = {}
            form.typeName(next)
            form.save()
            assertEquals(next, Save.CREATED, told.last())
            assertEquals(next, rig.stored.text("name"))
            assertEquals("sent again only where it differs", if (next == "Satoshi") 1 else 2, rig.session.writes.size)
        }
    }

    /** The same words from another client, after ours were refused, are that client's; an earlier try of ours may still have landed. */
    @Test
    fun aRefusedProfileIsNotTakenForStored() {
        for ((failures, outcome) in listOf(listOf(403) to Save.EXISTED, listOf(503) to Save.CREATED, listOf(503, 403) to Save.CREATED)) onRig { rig ->
            val form = rig.onboard()
            form.typeName("Satoshi")
            for (status in failures) {
                rig.session.beforeWrite = { throw if (status == 403) GrantException.Forbidden() else GrantException.Server(status) }
                form.save()
            }
            rig.session.stored[PROFILE_URL] = checkNotNull(rig.session.writes.last().text)
            form.save()
            assertEquals("$failures", outcome, told.last())
            assertEquals("and it is not sent again", failures.size, rig.session.writes.size)
        }
    }

    @Test
    fun aCreateWaitsForItsTurnAndEndsWithItsLogin() = runTest {
        val holder = SessionHolder()
        val session = FakeSession(VIEWER)
        val service = ProfileWriteService(holder, holder.install(session), FakeSocialObjects())
        val look = CompletableDeferred<Unit>()
        session.text = { url -> look.await().let { session.stored[url] } }
        val value = ProfileValue("Satoshi", "", null, emptyList(), null)
        val first = async { runCatching { service.create(value) } }
        val second = async { runCatching { service.create(value.copy(name = "Hal")) } }
        runCurrent()
        assertEquals("one at a time", 1, session.reads.size)
        holder.drop()
        val next = FakeSession(VIEWER).also(holder::install)
        look.complete(Unit)
        for (create in listOf(first, second)) assertTrue(create.await().exceptionOrNull() is WriteException.NotSignedIn)
        assertTrue(session.writes.isEmpty() && next.reads.isEmpty() && next.writes.isEmpty())
    }

    // The revisit.

    @Test
    fun afterTheCreateTheFormIsAnEditOfWhatWasSent() = onRig { rig ->
        val form = rig.created()
        assertTrue(!form.isCreating && !form.isDirty && form.canSubmit)
        assertEquals("Satoshi" to ProfileFormRules.DEFAULT_LINKS, form.name to form.rows)
        rig.session.stored[PROFILE_URL] = """{"name":"Satoshi","bio":"","custom_ext":[42]}"""
        form.typeBio("Edited")
        assertTrue(form.isDirty)
        form.save()
        assertEquals(Save.UPDATED, told.last())
        assertEquals("over what another client has made of it", "[42]", rig.stored["custom_ext"].toString())
        assertEquals("Satoshi" to "Edited", rig.stored.text("name") to rig.stored.text("bio"))
        assertTrue(!form.isDirty && !form.isSaving && form.submitText == SubmitText.CONTINUE)
    }

    @Test
    fun eachRevisitComparesWithTheLastSave() = onRig { rig ->
        val form = rig.created("Alpha Name")
        for (name in listOf("Beta Name", "Alpha Name")) {
            form.typeName(name)
            assertTrue(name, form.isDirty)
            form.save()
            assertEquals(name, rig.stored.text("name"))
        }
        form.pickAndCrop()
        assertTrue(form.isDirty)
        form.save()
        assertTrue(form.hasPicture && !form.isDirty)
        form.removeAvatar()
        assertTrue(form.isDirty)
        form.save()
        assertNull(rig.stored.text("image"))
        assertTrue(!form.hasPicture && !form.isDirty && form.avatar == Avatar.Unchanged)
        form.typeLink(form.links[1].id, "@satoshi")
        assertTrue(form.isDirty)
    }

    @Test
    fun aFailedRevisitSaysThatOfAnEdit() = onRig { rig ->
        val form = rig.created()
        form.typeName("Hal Finney")
        rig.session.beforeWrite = { throw GrantException.Server(503) }
        form.save()
        assertEquals(R.string.edit_profile_failed, told.last())
        assertEquals("Hal Finney" to SubmitText.TRY_AGAIN, form.name to form.submitText)
    }

    // After the app was killed.

    @Test
    fun whatWasTypedForTheFirstProfileComesBack() = onRig { rig ->
        val form = rig.onboard()
        form.typeName("Sato")
        form.typeBio("Half a b")
        form.removeLink(form.links[1].id)
        form.typeLink(form.links[0].id, "https://bit")
        val next = rig.onboard(Start.Create(form.typed))
        assertEquals(listOf("Sato", "Half a b"), listOf(next.name, next.bio))
        assertEquals(listOf(ProfileLinkValue("WEBSITE", "https://bit")), next.rows)
        assertTrue(next.isCreating && rig.session.reads.isEmpty())
    }

    @Test
    fun aRevisitKeepsWhatWasTypedAndWhatAnotherClientChanged() = onRig { rig ->
        val form = rig.created()
        form.typeBio("Not saved yet")
        val typed = form.typed
        assertEquals(Typed(bio = "Not saved yet"), typed)
        rig.session.stored[PROFILE_URL] = """{"name":"Renamed","bio":""}"""
        val next = rig.onboard(Start.Resume(typed, wasCreated = true))
        assertEquals("Renamed" to "Not saved yet", next.name to next.bio)
        assertEquals("until Nexus has it", "Renamed", rig.own.posts.profile.shown(rig.details(status = null, indexedAt = 1)).name)
        next.save()
        assertEquals("Renamed" to "Not saved yet", rig.stored.text("name") to rig.stored.text("bio"))
    }

    /** Killed during the first save, nobody knows whether that landed. */
    @Test
    fun aProfileFoundAfterAnInterruptedSaveIsTheUsersOwnOnlyWhenItIsWhatTheyTyped() {
        val typed = Typed("Satoshi ", "", listOf("WEBSITE" to "", "X (TWITTER)" to "@satoshi"))
        val own = """{"name":"Satoshi","bio":"","links":[{"title":"X (TWITTER)","url":"https://x.com/satoshi"}]}"""
        for ((published, outcome) in listOf(own to emptyList(), PUBLISHED to listOf<Any>(Save.EXISTED))) onRig(published) { rig ->
            val form = rig.onboard(Start.Resume(typed, wasCreated = false))
            assertEquals(outcome, told)
            assertEquals("Satoshi", form.name)
            assertTrue(!form.isCreating && !form.isDirty)
            assertTrue(rig.session.writes.isEmpty())
        }
    }

    @Test
    fun aProfileThatCannotBeReadAfterARestartIsAskedForAgainWithNothingLost() = onRig(PUBLISHED) { rig ->
        val typed = Typed(name = "Typed")
        rig.session.text = { throw GrantException.Network() }
        val form = rig.onboard(Start.Resume(typed, wasCreated = true))
        assertTrue(form.phase is LoadPhase.Failed && !form.canSubmit)
        assertEquals("killed once more", typed, form.typed)
        rig.session.text = { rig.session.stored[it] }
        form.retry()
        assertEquals("Typed" to "A bio", form.name to form.bio)

        rig.session.stored.clear()
        val gone = rig.onboard(Start.Resume(typed, wasCreated = true))
        assertTrue("deleted elsewhere: to be created", gone.isCreating && gone.name == "Typed")
    }

    @Test
    fun nothingIsToldOfASaveTheLoginDidNotOutlive() = onRig { rig ->
        val look = CompletableDeferred<Unit>()
        rig.session.text = { url -> look.await().let { rig.session.stored[url] } }
        val form = rig.onboard()
        form.pickAndCrop()
        form.save()
        rig.holder.drop()
        rig.own.reader.close()
        form.leave()
        look.complete(Unit)
        runCurrent()
        assertTrue(rig.session.writes.isEmpty() && told.isEmpty() && rig.own.posts.profile.isEmpty)
        assertEquals("the picture is deleted", rig.avatars.cut, rig.avatars.removed)
    }

    @Test
    fun nothingPrintsWhatWasTyped() {
        val typed = Typed("SECRET", "SECRET", listOf("SECRET" to "SECRET"))
        val value = ProfileValue("SECRET", "SECRET", null, null, null)
        for (each in listOf(typed, Start.Create(typed), Start.Resume(typed, true), ProfileCreation.Created(value), ProfileCreation.Existed(value))) {
            if ("SECRET" in each.toString()) fail(each.javaClass.simpleName)
        }
    }
}
