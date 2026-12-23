package app.pubky.onboarding

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.account.FeedShell
import app.pubky.account.shown
import app.pubky.debug.AccountScript
import app.pubky.debug.DebugPubkyApplication
import app.pubky.debug.SyntheticNexus
import app.pubky.nexus.NexusUserDetails
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The narrowest screen at twice the text size, with the keyboard open: everything is reached by scrolling, and no title is cut off. */
@RunWith(AndroidJUnit4::class)
class OnboardingScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val application get() = compose.activity.application as DebugPubkyApplication

    @After
    fun leave() = compose.runOnUiThread { application.dropScriptedAccount() }

    @Test
    fun everyStepFitsANarrowScreenAtTwiceTheTextSizeWithTheKeyboardOpen() {
        val feed = compose.runOnUiThread {
            application.play(AccountScript.NO_PROFILE, fresh = true)
            checkNotNull(application.scriptedAccount?.feed)
        }
        compose.setContent { DeviceConfigurationOverride(small) { PubkyTheme { FeedShell(feed.shown()) { shell -> shell() } } } }

        waitFor(TestTags.EDIT_PROFILE_NAME)
        compose.onNodeWithTag(TestTags.EDIT_PROFILE_NAME).performScrollTo().performTextReplacement("A name that takes more than one line")
        assertFits(TestTags.EDIT_PROFILE_NAME, TestTags.EDIT_PROFILE_BIO, TestTags.EDIT_PROFILE_ADD_LINK, TestTags.ONBOARDING_BACK, TestTags.EDIT_PROFILE_SAVE)
        press(TestTags.EDIT_PROFILE_SAVE)

        val popular = TestTags.onboardingInterest("synthetic")
        waitFor(popular)
        press(popular)
        compose.onNodeWithTag(TestTags.ONBOARDING_INTEREST_FIELD).performScrollTo().performTextReplacement("an-interest-in-long")
        assertFits(popular, TestTags.ONBOARDING_INTEREST_FIELD, TestTags.ONBOARDING_BACK, TestTags.ONBOARDING_CONTINUE)
        press(TestTags.ONBOARDING_CONTINUE)

        val person = SyntheticNexus.BO.id
        waitFor(TestTags.userCard(person))
        assertFits(TestTags.ONBOARDING_FOLLOW_ALL, TestTags.followButton(person), TestTags.ONBOARDING_BACK, TestTags.ONBOARDING_FINISH)
    }

    @Test
    fun theWelcomeFitsToo() {
        var explored by mutableStateOf(false)
        val profile = NexusUserDetails(id = SyntheticNexus.VIEWER.id, name = "A name of fifty characters, which takes three rows", bio = "An invented bio. ".repeat(9), indexedAt = 0)
        compose.setContent { DeviceConfigurationOverride(small) { PubkyTheme { WelcomeContent(profile) { explored = true } } } }
        assertFits(TestTags.WELCOME_NAME, TestTags.WELCOME_EXPLORE, title = null)
        assertNotCutOff(TestTags.WELCOME_NAME)
        press(TestTags.WELCOME_EXPLORE)
        compose.runOnIdle { assertTrue(explored) }
    }

    private fun assertFits(vararg tags: String, title: String? = TestTags.SIGN_UP_TITLE) {
        for (tag in listOfNotNull(title, TestTags.SIGN_UP_SUBTITLE.takeIf { title != null })) {
            compose.onNodeWithTag(tag).performScrollTo()
            assertNotCutOff(tag)
        }
        val screen = compose.onNodeWithTag(SCREENS.first { exists(it) }).getUnclippedBoundsInRoot()
        for (tag in tags) {
            val bounds = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag is $bounds in $screen", bounds.left >= screen.left && bounds.right <= screen.right + 0.5.dp)
        }
    }

    private fun assertNotCutOff(tag: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        compose.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        val layout = layouts.single()
        assertFalse("$tag overflows", layout.hasVisualOverflow)
        assertTrue("$tag is ${node.size.height} px high", node.size.height >= layout.multiParagraph.height)
    }

    private fun press(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(tag: String) = compose.waitUntil(TIMEOUT) { exists(tag) }

    private companion object {
        const val TIMEOUT = 20_000L
        val SCREENS = listOf(TestTags.SCREEN_ONBOARDING_PROFILE, TestTags.SCREEN_ONBOARDING_INTERESTS, TestTags.SCREEN_ONBOARDING_SUGGESTIONS, TestTags.SCREEN_WELCOME)

        /** In the place of the device's keyboard, which an emulator may not show: a little less than half of the screen. */
        const val KEYBOARD_PART = 0.45f
        val SIZE = DpSize(320.dp, 568.dp)
    }

    private val small
        get() = DeviceConfigurationOverride.ForcedSize(SIZE) then DeviceConfigurationOverride.FontScale(2f) then
            DeviceConfigurationOverride.WindowInsets(
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, with(compose.density) { (SIZE.height * KEYBOARD_PART).roundToPx() }))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build(),
            )
}
