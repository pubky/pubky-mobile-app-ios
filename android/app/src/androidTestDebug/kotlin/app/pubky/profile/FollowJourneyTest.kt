package app.pubky.profile

import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.openProfile
import app.pubky.posttext.PostLink
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Following people from their profile and from lists of people, over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class FollowJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "follow-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private lateinit var navigation: NavHostController
    private lateinit var view: View

    private val ada = SyntheticNexus.ADA
    private val bo = SyntheticNexus.BO
    private val cy = SyntheticNexus.CY
    private val followers = TestTags.profileList(ProfileTab.FOLLOWERS.rawValue).list

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    /** The viewer follows Bo and not Cy, who both follow Ada. */
    @Test
    fun aFollowFromAListAndFromAProfileAreOne() {
        show()
        openFollowersOfAda()
        circle(bo.id).assertIsSelected().assertContentDescriptionEquals(context.getString(R.string.following))
        circle(cy.id).assertIsNotSelected().assertContentDescriptionEquals(context.getString(R.string.follow)).performClick()
        waitFor { isFollowing(cy.id) && isEnabled(cy.id) }
        assertTrue("a button of its own: the card did not open", exists(followers))
        assertEquals(1, writes.sent.size)

        node(TestTags.userCard(cy.id)).performClick()
        waitForProfile(cy.name)
        button(cy.id).assertIsSelected().assertTextEquals(context.getString(R.string.following)).performClick()
        waitFor { !isFollowing(cy.id) && isEnabled(cy.id) }
        button(cy.id).assertTextEquals(context.getString(R.string.follow))
        assertEquals("the old file and the new one", 2, writes.deleted.size)
        node(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(followers) }
        circle(cy.id).assertIsNotSelected()
        assertFalse(exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun aRefusedFollowIsTakenBackSaysSoAndSucceedsWhenRepeated() {
        show()
        openProfile(cy.id, cy.name)
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        button(cy.id).performClick()
        waitFor { exists(TestTags.WRITE_ERROR) }
        button(cy.id).assertIsNotSelected().assertIsEnabled()
        button(cy.id).performClick()
        waitFor { isFollowing(cy.id) && isEnabled(cy.id) && !exists(TestTags.WRITE_ERROR) }

        // The end of a follow, from a list.
        node(TestTags.PROFILE_BACK).performClick()
        openFollowersOfAda()
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        circle(bo.id).performClick()
        waitFor { exists(TestTags.WRITE_ERROR) }
        circle(bo.id).assertIsSelected().performClick()
        waitFor { !isFollowing(bo.id) && isEnabled(bo.id) && !exists(TestTags.WRITE_ERROR) }
    }

    /** Rotation as the app sees it: a new composition. The write belongs to the login. */
    @Test
    fun aRotationWhileTheWriteIsOutLeavesItOnItsWayAndTheButtonDisabled() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) } }
        waitForHome()
        openProfile(cy.id, cy.name)
        val held = Job()
        writes.held = held
        button(cy.id).performClick()
        waitFor { isFollowing(cy.id) }
        button(cy.id).assertIsNotEnabled()
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.followButton(cy.id)) }
        button(cy.id).assertIsSelected().assertIsNotEnabled()
        held.complete()
        waitFor { isEnabled(cy.id) }
        button(cy.id).assertIsSelected()
        assertEquals(1, writes.sent.size)
    }

    @Test
    fun theViewerHasNoFollowButton() {
        show()
        openFollowersOfAda()
        node(followers).performScrollToKey(SyntheticNexus.VIEWER.id)
        assertFalse(exists(TestTags.followButton(SyntheticNexus.VIEWER.id)))
        openProfile(SyntheticNexus.VIEWER.id, SyntheticNexus.VIEWER.name)
        assertFalse(exists(TestTags.followButton(SyntheticNexus.VIEWER.id)))
    }

    @Test
    fun withoutAWayToWriteThereIsNoFollowButton() {
        compose.setContent { PubkyTheme { PubkyApp(container.feed(context), rememberNavController().also { navigation = it }, composers = null) } }
        waitForHome()
        openProfile(cy.id, cy.name)
        assertFalse(exists(TestTags.followButton(cy.id)))
    }

    /** TalkBack finds it beside the card, says whether it is on, and what a double tap does. */
    @Test
    fun aCardsFollowButtonIsAnItemOfItsOwnAndLargeEnoughAtTheLargestText() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f))
        openFollowersOfAda()
        for ((person, hint) in listOf(bo to R.string.follow_a11y_unfollow, cy to R.string.follow_a11y_follow)) {
            val button = circle(person.id)
            assertEquals(context.getString(hint), button.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
            val bounds = button.getUnclippedBoundsInRoot()
            assertTrue("$bounds", bounds.width >= 48.dp && bounds.height >= 48.dp)
            val described = compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(button.fetchSemanticsNode().id) }
            // Compose tells what is selected and no tab as checked.
            assertTrue(checkNotNull(described).isClickable)
            assertEquals(person == bo, described.isChecked)
        }
        openProfile(cy.id, cy.name)
        val pill = button(cy.id)
        assertEquals(context.getString(R.string.follow_a11y_follow), pill.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        assertTrue(pill.getUnclippedBoundsInRoot().height >= 32.dp)
    }

    private fun show(size: DeviceConfigurationOverride? = null) {
        compose.setContent {
            navigation = rememberNavController()
            view = LocalView.current
            if (size == null) {
                PubkyTheme { PubkyApp(container, navigation) }
            } else {
                DeviceConfigurationOverride(size) { PubkyTheme { PubkyApp(container, navigation) } }
            }
        }
        waitForHome()
    }

    private fun waitForHome() = waitFor { exists(TestTags.HOME_LIST) }

    private fun openProfile(pubky: String, name: String) {
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(pubky)) }
        waitForProfile(name)
    }

    private fun waitForProfile(name: String) {
        waitFor {
            compose.onAllNodesWithTag(TestTags.PROFILE_NAME).fetchSemanticsNodes().singleOrNull()
                ?.config?.getOrNull(SemanticsProperties.Text)?.single()?.text == name
        }
        compose.waitForIdle()
    }

    private fun openFollowersOfAda() {
        openProfile(ada.id, ada.name)
        node(TestTags.profileTab(ProfileTab.FOLLOWERS.rawValue)).performScrollTo().performClick()
        waitFor { exists(followers) }
    }

    private fun circle(pubky: String): SemanticsNodeInteraction {
        node(followers).performScrollToKey(pubky)
        return node(TestTags.followButton(pubky))
    }

    /** The pill of the open profile. */
    private fun button(pubky: String): SemanticsNodeInteraction = node(TestTags.followButton(pubky)).performScrollTo()

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun isFollowing(pubky: String) = node(TestTags.followButton(pubky)).fetchSemanticsNode().config[SemanticsProperties.Selected]

    private fun isEnabled(pubky: String) = SemanticsProperties.Disabled !in node(TestTags.followButton(pubky)).fetchSemanticsNode().config

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
