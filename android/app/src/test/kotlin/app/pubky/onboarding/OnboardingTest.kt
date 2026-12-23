package app.pubky.onboarding

import app.pubky.R
import app.pubky.compose.VIEWER
import app.pubky.home.LoadPhase
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
import app.pubky.nexus.path
import app.pubky.onboarding.Onboarding.Step
import app.pubky.onboarding.OnboardingNotice.Text
import app.pubky.onboarding.OnboardingRig.Companion.isFollowOf
import app.pubky.onboarding.SuggestionsModel.Summary
import app.pubky.profile.EditProfileModel
import app.pubky.profile.PROFILE_URL
import app.pubky.profile.PUBLISHED
import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** How the steps connect, not what each does: iOS's `OnboardingModelTests`, and what goes on after a process death. */
@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(body: suspend TestScope.(OnboardingRig, Onboarding) -> Unit) = runTest {
        val rig = OnboardingRig(this, disk.root)
        try {
            body(rig, rig.onboarding())
        } finally {
            rig.scope.cancel()
        }
    }

    private val updated = Text.Words(R.string.publish_notice_profile)

    private fun Onboarding.create(name: String = "Satoshi") {
        profile.typeName(name)
        continueFromProfile()
        assertEquals(Step.INTERESTS, step)
    }

    private fun Onboarding.openSuggestions() {
        create()
        continueFromInterests()
        suggestions.load(interests.selected)
    }

    // The profile.

    @Test
    fun theFirstSaveGoesOnQuietlyAndAsksNexusToIndex() = onRig { rig, onboarding ->
        assertEquals(Step.PROFILE, onboarding.step)
        onboarding.backFromProfile()
        assertTrue("there is no way back yet", onboarding.step == Step.PROFILE && !onboarding.canLeaveProfile)
        assertTrue(rig.nexus.requests.isEmpty())
        val answer = CompletableDeferred<Unit>()
        rig.nexus.before = { answer.await() }
        onboarding.create()
        assertEquals("without waiting for it", listOf("PUT /v1/ingest/$VIEWER"), rig.nexus.requests.map { "${it.method} ${it.path}" })
        assertNull(onboarding.notice)
        assertTrue(onboarding.hasCreatedProfile)
    }

    @Test
    fun oneContinueIsOneWriteHoweverOftenItIsTapped() = onRig { rig, onboarding ->
        val write = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { write.await() }
        repeat(3) { onboarding.continueFromProfile() }
        write.complete(Unit)
        // The button is still there for the tap that comes as the step changes.
        onboarding.continueFromProfile()
        assertEquals(1, rig.profileWrites)
        assertEquals(Step.INTERESTS, onboarding.step)
    }

    @Test
    fun aRevisitSavesOnlyWhatWasChangedAndSaysSo() = onRig { rig, onboarding ->
        onboarding.create()
        onboarding.backFromInterests()
        assertEquals(Step.PROFILE to "Satoshi", onboarding.step to onboarding.profile.name)
        onboarding.backFromProfile()
        onboarding.backFromInterests()
        onboarding.continueFromProfile()
        assertTrue(onboarding.step == Step.INTERESTS && onboarding.notice == null && rig.profileWrites == 1)

        onboarding.backFromInterests()
        onboarding.profile.typeBio("Edited")
        onboarding.continueFromProfile()
        assertEquals(Step.INTERESTS to 2, onboarding.step to rig.profileWrites)
        assertEquals(updated to false, onboarding.notice?.run { text to isError })
        onboarding.backFromInterests()
        onboarding.continueFromProfile()
        assertEquals("compared with the last save", 2, rig.profileWrites)
    }

    @Test
    fun aRevisitCannotBeLeftWhileItIsSaved() = onRig { rig, onboarding ->
        onboarding.create()
        onboarding.backFromInterests()
        onboarding.profile.typeBio("Edited")
        val write = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { write.await() }
        onboarding.continueFromProfile()
        onboarding.backFromProfile()
        assertEquals(Step.PROFILE, onboarding.step)
        write.complete(Unit)
        assertEquals(Step.INTERESTS, onboarding.step)
    }

    @Test
    fun aFailedSaveStaysAndEachFailureIsToldAnew() = onRig { rig, onboarding ->
        rig.session.beforeWrite = { throw GrantException.Server(503) }
        onboarding.continueFromProfile()
        val first = checkNotNull(onboarding.notice)
        onboarding.continueFromProfile()
        val second = checkNotNull(onboarding.notice)
        assertEquals(Text.Words(R.string.onboarding_profile_failed) to true, second.text to second.isError)
        assertTrue(onboarding.step == Step.PROFILE && !onboarding.hasCreatedProfile && rig.nexus.requests.isEmpty())
        onboarding.dismiss(first)
        assertSame("the older one's time is up, not this one's", second, onboarding.notice)
        onboarding.dismiss(second)
        assertNull(onboarding.notice)
        rig.session.beforeWrite = {}
        onboarding.continueFromProfile()
        assertEquals(Step.INTERESTS, onboarding.step)
    }

    @Test
    fun aProfileFromElsewhereIsShownBeforeTheUserGoesOnWithIt() = onRig { rig, onboarding ->
        onboarding.profile.typeName("Mine")
        rig.session.stored[PROFILE_URL] = PUBLISHED
        onboarding.continueFromProfile()
        assertEquals(Text.Words(R.string.onboarding_profile_exists), onboarding.notice?.text)
        assertEquals(Step.PROFILE to "Satoshi", onboarding.step to onboarding.profile.name)
        onboarding.continueFromProfile()
        assertEquals(Step.INTERESTS to 0, onboarding.step to rig.profileWrites)
    }

    // The suggestions.

    /** Take [app.pubky.social.Follows.isAnyPending] out of [Onboarding.isLocked], and this fails. */
    @Test
    fun finishAndBackWaitForAFollowThatIsStillOut() = onRig { rig, onboarding ->
        onboarding.create()
        onboarding.continueFromInterests()
        assertTrue("nothing is loaded", onboarding.isLocked)
        onboarding.suggestions.load(emptyList())
        assertFalse(onboarding.isLocked)
        val answer = rig.holdFollows()
        onboarding.follows.toggle(ANA, nexus = false)
        assertTrue(onboarding.isLocked)
        onboarding.backFromSuggestions()
        onboarding.finish()
        assertEquals(Step.SUGGESTIONS to 0, onboarding.step to rig.finished)
        assertNull("nor does Home know a filter yet", rig.arrival.homeFilter)
        answer.completeExceptionally(GrantException.Server(503))
        assertFalse(onboarding.isLocked)
        onboarding.finish()
        assertEquals("the follow was refused, so there is none", FeedFilter(reach = FeedReach.ALL), rig.arrival.homeFilter)
        assertNull("and its error is not Home's", rig.follows.lastError)
    }

    @Test
    fun followAllLocksTheStepAndSaysOnceHowItWent() = onRig { rig, onboarding ->
        onboarding.openSuggestions()
        rig.session.beforeWrite = { if (it.isFollowOf()) throw GrantException.Server(503) }
        onboarding.followAll()
        assertEquals(Text.Followed(Summary(0, 2)) to true, onboarding.notice?.run { text to isError })
        rig.session.beforeWrite = { if (it.isFollowOf(BEN)) throw GrantException.Server(503) }
        onboarding.followAll()
        assertEquals("a part is no error", Text.Followed(Summary(1, 1)) to false, onboarding.notice?.run { text to isError })
        val answer = rig.holdFollows()
        onboarding.followAll()
        onboarding.finish()
        assertTrue(onboarding.isLocked && rig.finished == 0)
        answer.complete(Unit)
        assertEquals(Text.Followed(Summary(1, 0)), onboarding.notice?.text)
    }

    @Test
    fun finishHandsOverOnceTheProfileTheFollowsAndTheWelcome() = onRig { rig, onboarding ->
        onboarding.openSuggestions()
        onboarding.follows.toggle(ANA, nexus = false)
        repeat(2) { onboarding.finish() }
        assertEquals(1, rig.finished)
        assertTrue(onboarding.isFinishing && rig.arrival.showsWelcome)
        assertNull("Home's own, My network", rig.arrival.homeFilter)
        assertEquals("Satoshi", rig.own.posts.profile.shown(mapOf(VIEWER to "Nexus's"))[VIEWER])
        assertTrue(rig.follows.isFollowing(ANA, nexus = false))
        rig.arrival.dismissWelcome()
        assertFalse(rig.arrival.showsWelcome)
    }

    @Test
    fun withoutAFollowOrWithOneTakenBackHomeOpensOnAll() {
        for (presses in listOf(0, 2)) onRig { rig, onboarding ->
            onboarding.openSuggestions()
            repeat(presses) { onboarding.follows.toggle(ANA, nexus = false) }
            onboarding.finish()
            assertEquals("$presses", FeedFilter(reach = FeedReach.ALL), rig.arrival.homeFilter)
        }
    }

    // Back and forth, and after a process death.

    @Test
    fun everyStepIsAsItWasLeft() = onRig { rig, onboarding ->
        onboarding.create()
        onboarding.interests.toggle("music")
        onboarding.interests.toggle("bitcoin")
        onboarding.interests.draft = "ar"
        onboarding.continueFromInterests()
        onboarding.suggestions.load(onboarding.interests.selected)
        onboarding.backFromSuggestions()
        onboarding.backFromInterests()
        onboarding.continueFromProfile()
        assertEquals(listOf("music", "bitcoin") to "ar", onboarding.interests.run { selected to draft })
        onboarding.continueFromInterests()
        onboarding.suggestions.load(onboarding.interests.selected)
        assertEquals("the people are still there", 1, rig.nexus.requestsTo("/v1/stream/users/ids").size)
    }

    @Test
    fun aSnapshotBringsBackTheStepAndWhatWasTypedAndPicked() = onRig { rig, before ->
        before.openSuggestions()
        before.follows.toggle(ANA, nexus = false)
        before.backFromSuggestions()
        before.interests.toggle("music")
        before.interests.draft = "ar"
        before.backFromInterests()
        before.profile.typeBio("Not saved")
        for (goOn in listOf<Onboarding.() -> Unit>({}, { backFromProfile() }, { continueFromInterests() })) {
            before.goOn()
            val saved = checkNotNull(OnboardingSnapshot.decoded(before.snapshot(process = "one").encoded()))
            val next = OnboardingRig(this, disk.newFolder())
            next.session.stored += rig.session.stored
            val after = next.onboarding(saved, hasProfile = true)
            assertEquals(before.step, after.step)
            assertEquals(listOf("music") to "ar", after.interests.run { selected to draft })
            assertEquals("Satoshi" to "Not saved", after.profile.name to after.profile.bio)
            assertTrue("Home still knows of it", next.follows.isFollowing(ANA, nexus = false))
            assertTrue("nothing is written", next.session.writes.isEmpty())
            assertTrue("it may not have been asked", next.nexus.requestsTo("/v1/ingest/$VIEWER").size == 1)
            next.scope.cancel()
        }
    }

    @Test
    fun aFirstProfileThatWasNotSavedYetIsStillToBeCreated() = onRig { _, before ->
        before.profile.typeName("Sato")
        val next = OnboardingRig(this, disk.newFolder())
        val after = next.onboarding(before.snapshot(process = "one"), hasProfile = false)
        assertEquals(Step.PROFILE to "Sato", after.step to after.profile.name)
        assertFalse(after.hasCreatedProfile)
        after.continueFromProfile()
        assertEquals(Step.INTERESTS to 1, after.step to next.profileWrites)
        next.scope.cancel()
    }

    /** What another client deleted is created again before anything else. */
    @Test
    fun withoutItsProfileALaterStepIsNotGoneOnWith() = onRig { _, before ->
        before.create()
        val next = OnboardingRig(this, disk.newFolder())
        val after = next.onboarding(before.snapshot(process = "one"), hasProfile = true)
        assertEquals(Step.PROFILE, after.step)
        assertTrue(after.profile.isCreating)
        next.scope.cancel()
    }

    /** Killed before the first save, and again while the profile that is there by now cannot be read. */
    @Test
    fun aSecondDeathDoesNotForgetWhoseTheProfileMayBe() {
        for (failsAtOnce in listOf(true, false)) onRig { _, before ->
            before.profile.typeName("Mine")
            val second = OnboardingRig(this, disk.newFolder())
            second.session.text = { if (failsAtOnce) throw GrantException.Network() else awaitCancellation() }
            val saved = second.onboarding(before.snapshot(process = "one"), hasProfile = true).snapshot(process = "one")
            second.scope.cancel()

            val third = OnboardingRig(this, disk.newFolder())
            third.session.stored[PROFILE_URL] = PUBLISHED
            val after = third.onboarding(saved, hasProfile = true)
            assertEquals(Text.Words(R.string.onboarding_profile_exists), after.notice?.text)
            assertEquals(Triple(Step.PROFILE, "Satoshi", false), Triple(after.step, after.profile.name, after.profile.isDirty))
            assertTrue(third.session.writes.isEmpty())
            third.scope.cancel()
        }
    }

    @Test
    fun aLaterStepWaitsForTheProfileToBeRead() = onRig { rig, before ->
        before.openSuggestions()
        before.follows.toggle(ANA, nexus = false)
        val next = OnboardingRig(this, disk.newFolder())
        next.session.stored += rig.session.stored
        val late = CompletableDeferred<Unit>()
        next.session.text = { late.await().let { throw GrantException.Network() } }
        val after = next.onboarding(before.snapshot(process = "one"), hasProfile = true)

        fun assertHeld() {
            after.suggestions.load(emptyList())
            after.continueFromProfile()
            after.backFromProfile()
            after.finish()
            assertEquals(Step.PROFILE, after.step)
            assertFalse(after.canLeaveProfile || after.isFinishing || next.arrival.showsWelcome)
            assertEquals("a second death loses nothing", before.snapshot(process = "one"), after.snapshot(process = "one"))
        }
        assertHeld()
        late.complete(Unit)
        assertTrue(after.profile.phase is LoadPhase.Failed)
        assertHeld()

        next.session.text = { next.session.stored[it] }
        after.profile.retry()
        assertEquals(Step.SUGGESTIONS, after.step)
        after.finish()
        assertEquals(1, next.finished)
        assertEquals("Satoshi", next.own.posts.profile.shown(mapOf(VIEWER to "Nexus's"))[VIEWER])
        next.scope.cancel()
    }

    /** Killed at the suggestions, then another client deletes the profile and creates its own while the form is open here. */
    @Test
    fun aProfileFromElsewhereIsShownAlsoWhenALaterStepWasReached() = onRig { _, before ->
        before.openSuggestions()
        val next = OnboardingRig(this, disk.newFolder())
        val after = next.onboarding(before.snapshot(process = "one"), hasProfile = true)
        assertTrue(after.step == Step.PROFILE && after.profile.isCreating)
        next.session.stored[PROFILE_URL] = PUBLISHED.replace("Satoshi", "Hal")
        after.continueFromProfile()
        assertEquals(Text.Words(R.string.onboarding_profile_exists), after.notice?.text)
        assertEquals(Step.PROFILE to "Hal", after.step to after.profile.name)
        after.continueFromProfile()
        assertEquals(Step.INTERESTS to 0, after.step to next.profileWrites)
        next.scope.cancel()
    }

    /** Android ends an app whose saved state is too large. */
    @Test
    fun aSnapshotStaysSmallWhateverWasPasted() = onRig { _, onboarding ->
        onboarding.interests.toggle("music")
        val pastes = listOf<EditProfileModel.(String) -> Unit>({ typeName(it) }, { typeBio(it) }, { typeLink(links.first().id, it) })
        for (paste in pastes) {
            onboarding.profile.paste("x".repeat(9_000))
            assertTrue("x".repeat(9_000) in onboarding.snapshot(process = "one").encoded())
            onboarding.profile.paste("x".repeat(1_000_000))
            val saved = onboarding.snapshot(process = "one")
            assertTrue(saved.encoded().length < 1_000)
            assertEquals("the rest is kept", listOf("music"), saved.interests)
            onboarding.profile.paste("")
        }
    }

    @Test
    fun aSnapshotThatCannotBeReadIsNoneAndNonePrintsWhatItHolds() = onRig { _, onboarding ->
        assertNull(OnboardingSnapshot.decoded("{}"))
        assertNull(OnboardingSnapshot.decoded("nonsense"))
        onboarding.profile.typeName("SECRET")
        assertNotNull(OnboardingSnapshot.decoded(onboarding.snapshot(process = "one").encoded()))
        assertFalse("SECRET" in onboarding.snapshot(process = "one").toString())
        assertEquals(EditProfileModel.Typed().toString(), onboarding.snapshot(process = "one").typed.toString())
    }

    // The login's end.

    @Test
    fun aSaveTheLoginDidNotOutliveMovesNothing() = onRig { rig, onboarding ->
        val write = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { write.await() }
        onboarding.continueFromProfile()
        rig.holder.drop()
        rig.own.reader.close()
        onboarding.end()
        write.complete(Unit)
        runCurrent()
        assertTrue(onboarding.step == Step.PROFILE && onboarding.notice == null && rig.nexus.requests.isEmpty())
        assertTrue(rig.own.posts.profile.isEmpty)
    }
}
