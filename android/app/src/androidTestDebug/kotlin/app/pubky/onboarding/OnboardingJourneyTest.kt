package app.pubky.onboarding

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.R
import app.pubky.debug.AccountScript
import app.pubky.debug.DebugPubkyApplication
import app.pubky.debug.ScriptedAccount
import app.pubky.debug.SyntheticNexus
import app.pubky.ui.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The onboarding through the app itself over a scripted account: the real steps, engine, writes, crate, records and Keystore, with made-up
 * answers in place of the homeserver and Nexus.
 */
@RunWith(AndroidJUnit4::class)
class OnboardingJourneyTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val application =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DebugPubkyApplication
    private var scenario: ActivityScenario<MainActivity>? = null
    private val askedBefore = mutableListOf<String>()
    private val account: ScriptedAccount get() = application.scriptedAccount!!

    @After
    fun leave() {
        scenario?.close()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { application.dropScriptedAccount() }
    }

    @Test
    fun aNewAccountCreatesItsProfileFollowsPeopleAndIsWelcomedAtHome() {
        launch(AccountScript.NO_PROFILE)
        compose.onNodeWithTag(TestTags.ONBOARDING_BACK).assertIsNotEnabled()
        // A name is suggested, so the user can go on at once, but not without one.
        val suggested = compose.onNodeWithTag(TestTags.EDIT_PROFILE_NAME).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertTrue(suggested.isNotEmpty())
        compose.onNodeWithTag(TestTags.EDIT_PROFILE_SAVE).assertIsEnabled()
        type(TestTags.EDIT_PROFILE_NAME, "")
        compose.onNodeWithTag(TestTags.EDIT_PROFILE_SAVE).assertIsNotEnabled()
        createProfile()

        press(TestTags.onboardingInterest(POPULAR))
        type(TestTags.ONBOARDING_INTEREST_FIELD, OWN)
        compose.onNodeWithTag(TestTags.ONBOARDING_INTEREST_FIELD).performImeAction()
        waitFor(TestTags.onboardingInterest(OWN))
        press(TestTags.ONBOARDING_CONTINUE)

        val people = listOf(SyntheticNexus.ADA, SyntheticNexus.BO, SyntheticNexus.CY).map { it.id }
        for (person in people) waitFor(TestTags.userCard(person))
        press(TestTags.followButton(people.first()))
        waitUntilFollowed(people.first())
        press(TestTags.ONBOARDING_FOLLOW_ALL)
        waitFor(TestTags.ONBOARDING_NOTICE)
        for (person in people) waitUntilFollowed(person)
        assertAbsent(TestTags.ONBOARDING_FOLLOW_ALL)
        press(TestTags.ONBOARDING_FINISH)

        waitFor(TestTags.SCREEN_WELCOME)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, application.getString(R.string.welcome_title))).assertExists()
        compose.onNodeWithTag(TestTags.WELCOME_NAME).assertTextEquals(NAME)
        press(TestTags.WELCOME_EXPLORE)
        waitForNo(TestTags.SCREEN_WELCOME)
        waitFor(TestTags.HOME_LIST)
        val written = account.homeserver.asked.toList()
        assertEquals("$written", listOf(1, 3), listOf("/profile.json", "/follows/").map { kind -> written.count { kind in it } })
    }

    @Test
    fun aProfileThatIsNotStoredIsSavedByTheSecondTry() {
        launch(AccountScript.NO_PROFILE_WRITE_FAILS)
        type(TestTags.EDIT_PROFILE_NAME, NAME)
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor(TestTags.ONBOARDING_NOTICE)
        waitForText(TestTags.EDIT_PROFILE_SAVE, application.getString(R.string.edit_profile_try_again))
        assertTyped(TestTags.EDIT_PROFILE_NAME, NAME)
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor(TestTags.SCREEN_ONBOARDING_INTERESTS)
    }

    @Test
    fun interestsThatCannotBeHadAreAskedForAgainOnTheWayBack() {
        launch(AccountScript.NO_PROFILE_INTERESTS_FAIL)
        createProfile()
        waitFor(TestTags.ONBOARDING_INTERESTS_UNAVAILABLE)
        press(TestTags.ONBOARDING_BACK)
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor(TestTags.onboardingInterest(POPULAR))
    }

    @Test
    fun suggestionsThatCannotBeHadAreAskedForAgainOnTheWayBack() {
        launch(AccountScript.NO_PROFILE_SUGGESTIONS_FAIL)
        createProfile()
        press(TestTags.onboardingInterest(POPULAR))
        press(TestTags.ONBOARDING_CONTINUE)
        waitForText(TestTags.ONBOARDING_SUGGESTIONS_EMPTY, application.getString(R.string.onboarding_suggestions_unavailable))
        press(TestTags.ONBOARDING_BACK)
        press(TestTags.ONBOARDING_CONTINUE)
        waitFor(TestTags.userCard(SyntheticNexus.BO.id))
    }

    @Test
    fun aFollowThatIsNotStoredIsSaidAndWorksWhenPressedAgain() {
        launch(AccountScript.NO_PROFILE_FOLLOW_FAILS)
        createProfile()
        press(TestTags.onboardingInterest(POPULAR))
        press(TestTags.ONBOARDING_CONTINUE)
        press(TestTags.followButton(SyntheticNexus.BO.id))
        waitFor(TestTags.WRITE_ERROR)
        assertFalse(isFollowed(SyntheticNexus.BO.id))
        press(TestTags.followButton(SyntheticNexus.BO.id))
        waitUntilFollowed(SyntheticNexus.BO.id)
        press(TestTags.ONBOARDING_FINISH)
        waitFor(TestTags.SCREEN_WELCOME)
    }

    /** Both keep what was typed, picked and followed; a process death leaves only what the system saved of the activity, and the account's records. */
    @Test
    fun everyStepIsAsItWasAfterARotationAndAfterAProcessDeath() {
        launch(AccountScript.NO_PROFILE)
        type(TestTags.EDIT_PROFILE_NAME, NAME)
        rebuilt(TestTags.SCREEN_ONBOARDING_PROFILE) { assertTyped(TestTags.EDIT_PROFILE_NAME, NAME) }
        press(TestTags.EDIT_PROFILE_SAVE)

        waitFor(TestTags.SCREEN_ONBOARDING_INTERESTS)
        press(TestTags.onboardingInterest(POPULAR))
        type(TestTags.ONBOARDING_INTEREST_FIELD, OWN)
        rebuilt(TestTags.SCREEN_ONBOARDING_INTERESTS) {
            waitFor(TestTags.onboardingInterest(POPULAR))
            compose.onNodeWithTag(TestTags.onboardingInterest(POPULAR)).assertIsSelected()
            assertTyped(TestTags.ONBOARDING_INTEREST_FIELD, OWN)
        }
        press(TestTags.ONBOARDING_CONTINUE)

        press(TestTags.followButton(SyntheticNexus.BO.id))
        waitUntilFollowed(SyntheticNexus.BO.id)
        rebuilt(TestTags.SCREEN_ONBOARDING_SUGGESTIONS) { waitUntilFollowed(SyntheticNexus.BO.id) }

        // System back is each step's Back.
        waitUntilEnabled(TestTags.ONBOARDING_BACK)
        back()
        waitFor(TestTags.SCREEN_ONBOARDING_INTERESTS)
        back()
        waitFor(TestTags.SCREEN_ONBOARDING_PROFILE)
        waitFor(TestTags.EDIT_PROFILE_NAME)
        assertTyped(TestTags.EDIT_PROFILE_NAME, NAME)
        press(TestTags.EDIT_PROFILE_SAVE)
        press(TestTags.ONBOARDING_CONTINUE)
        press(TestTags.ONBOARDING_FINISH)
        waitFor(TestTags.SCREEN_WELCOME)
        scenario!!.recreate()
        waitFor(TestTags.SCREEN_WELCOME)
        val written = askedBefore + account.homeserver.asked
        assertEquals("$written", 1, written.count { "/profile.json" in it })
    }

    private fun rebuilt(screen: String, check: () -> Unit) {
        scenario!!.recreate()
        waitFor(screen)
        check()
        dieAndReturn()
        // Again, before the session is restored: what was left is still there.
        dieAndReturn()
        waitFor(screen)
        check()
    }

    private fun createProfile() {
        type(TestTags.EDIT_PROFILE_NAME, NAME)
        type(TestTags.EDIT_PROFILE_BIO, "An invented account.")
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor(TestTags.SCREEN_ONBOARDING_INTERESTS)
    }

    private fun launch(script: AccountScript) {
        scenario = ActivityScenario.launch(Intent(application, MainActivity::class.java).putExtra(AccountScript.EXTRA, script.value))
        waitFor(TestTags.EDIT_PROFILE_NAME)
    }

    /** The account goes between the activity's saving its state and the next one's reading it, as with a process that is killed. */
    private fun dieAndReturn() {
        val before = account
        // Each process counts its own.
        askedBefore += before.homeserver.asked
        val death = OnceDestroyed { application.dropScriptedAccount() }
        application.registerActivityLifecycleCallbacks(death)
        scenario!!.recreate()
        application.unregisterActivityLifecycleCallbacks(death)
        assertNotSame(before, account)
    }

    private class OnceDestroyed(private val act: () -> Unit) : Application.ActivityLifecycleCallbacks {
        override fun onActivityDestroyed(activity: Activity) = act()
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    private fun back() {
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun count(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).size

    private fun waitFor(tag: String) = compose.waitUntil(TIMEOUT) { count(tag) > 0 }

    private fun waitForNo(tag: String) = compose.waitUntil(TIMEOUT) { count(tag) == 0 }

    private fun waitForText(tag: String, text: String) =
        compose.waitUntil(TIMEOUT) { runCatching { compose.onNodeWithTag(tag).assertTextEquals(text) }.isSuccess }

    private fun waitUntilEnabled(tag: String) = compose.waitUntil(TIMEOUT) { runCatching { compose.onNodeWithTag(tag).assertIsEnabled() }.isSuccess }

    /** Stored, too: only then can it be pressed again. */
    private fun waitUntilFollowed(pubky: String) {
        waitFor(TestTags.followButton(pubky))
        waitUntilEnabled(TestTags.followButton(pubky))
        compose.waitUntil(TIMEOUT) { isFollowed(pubky) }
    }

    private fun isFollowed(pubky: String) =
        compose.onAllNodes(hasTestTag(TestTags.followButton(pubky)) and isSelected()).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun assertAbsent(tag: String) = compose.onNodeWithTag(tag).assertDoesNotExist()

    private fun assertTyped(tag: String, text: String) {
        compose.onNodeWithTag(tag).assertTextEquals(text)
    }

    private fun type(tag: String, text: String) {
        waitFor(tag)
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(text)
        compose.waitForIdle()
    }

    /** By its action: the device's keyboard may still be coming up, and move what is pressed between the scroll and a touch. */
    private fun press(tag: String) {
        waitFor(tag)
        waitUntilEnabled(tag)
        compose.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private companion object {
        const val TIMEOUT = 20_000L
        const val NAME = "New Name"

        /** A popular tag, which finds three people, and one that is not, which Bo carries. */
        const val POPULAR = "synthetic"
        const val OWN = "sample"
    }
}
