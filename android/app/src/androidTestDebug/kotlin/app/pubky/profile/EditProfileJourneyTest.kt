package app.pubky.profile

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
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
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Edit profile from the profile and back, over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class EditProfileJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "edit-profile-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    /** Acceptance S1: another client sets the status while the bio is edited here, and both survive. */
    @Test
    fun aBioSavedHereAndAStatusSetElsewhereBothSurvive() {
        show()
        openForm()
        writes.profileJson = """{"name":"Elsewhere","bio":null,"image":null,"links":null,"status":"sick","new_member":7}"""
        type(TestTags.EDIT_PROFILE_BIO, "Written here")
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        assertTrue(shows(string(R.string.publish_notice_profile)))
        val stored = Json.parseToJsonElement(checkNotNull(writes.profileJson)).jsonObject
        assertEquals(listOf("Elsewhere", "Written here", "sick", "7"), listOf("name", "bio", "status", "new_member").map { stored[it]?.jsonPrimitive?.contentOrNull })

        // Nexus has not caught up yet, also when it is asked again.
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("Elsewhere")
        val action = node(TestTags.PROFILE_OVERVIEW).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { action.action() }
        compose.waitForIdle()
        node(TestTags.PROFILE_NAME).assertTextEquals("Elsewhere")
        assertTrue(shows("Written here"))
        assertEquals("one write", 1, writes.sent.size)
    }

    @Test
    fun aRefusedSaveKeepsTheFormSaysSoAndThenWorks() {
        show()
        openForm()
        type(TestTags.EDIT_PROFILE_NAME, "ab")
        assertEquals(context.getString(R.string.edit_profile_name_short, 3), error(TestTags.EDIT_PROFILE_NAME))
        node(TestTags.EDIT_PROFILE_ERROR).performScrollTo().assertIsDisplayed()
        node(TestTags.EDIT_PROFILE_SAVE).assertIsNotEnabled()
        type(TestTags.EDIT_PROFILE_NAME, "New Name")
        assertEquals(null, error(TestTags.EDIT_PROFILE_NAME))
        for (script in listOf(ScriptedWrites.Script.FAIL_ONCE, ScriptedWrites.Script.LOSE_ONCE)) {
            writes.script = script
            press(TestTags.EDIT_PROFILE_SAVE)
            waitFor { shows(string(R.string.edit_profile_try_again)) }
            waitFor { exists(TestTags.WRITE_ERROR) && shows(string(R.string.edit_profile_failed)) }
            assertEquals("New Name", typed(TestTags.EDIT_PROFILE_NAME))
        }
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) }
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("New Name")
        assertFalse("it no longer holds", exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun aLinkIsAddedAndRemovedAndLeavingDropsWhatWasTyped() {
        show()
        openOwn()
        node(TestTags.PROFILE_OVERVIEW).performScrollToNode(hasTestTag(TestTags.PROFILE_ADD_LINK))
        node(TestTags.PROFILE_ADD_LINK).performClick()
        waitFor { exists(TestTags.EDIT_PROFILE_NAME) }
        type(TestTags.EDIT_PROFILE_NAME, "Never saved")
        press(TestTags.EDIT_PROFILE_CANCEL)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        assertTrue("without a question, as on iOS", writes.sent.isEmpty())

        openForm()
        assertEquals(SyntheticNexus.VIEWER.name, typed(TestTags.EDIT_PROFILE_NAME))
        press(TestTags.editProfileRemoveLink(0))
        waitFor { !exists(TestTags.editProfileLink(1)) }
        type(TestTags.editProfileLink(0), "@satoshi")
        press(TestTags.EDIT_PROFILE_ADD_LINK)
        waitFor { exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        node(TestTags.EDIT_PROFILE_SAVE_LINK).assertIsNotEnabled()
        type(TestTags.EDIT_PROFILE_NEW_LABEL, "Blog")
        type(TestTags.EDIT_PROFILE_NEW_URL, "https://blog.example/")
        press(TestTags.EDIT_PROFILE_SAVE_LINK)
        waitFor { exists(TestTags.editProfileLink(1)) && !exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) }
        node(TestTags.PROFILE_OVERVIEW).performScrollToNode(hasTestTag(TestTags.profileLink(1)))
        assertTrue(checkNotNull(writes.profileJson).contains("https://x.com/satoshi"))
        assertTrue(checkNotNull(writes.profileJson).contains("https://blog.example/"))
    }

    /** Rotation as the app sees it: a new composition. */
    @Test
    fun whatIsTypedAndASaveUnderWaySurviveARotation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container, rememberNavController()) } }
        waitFor { exists(TestTags.HOME_LIST) }
        openForm()
        type(TestTags.EDIT_PROFILE_NAME, "New Name")
        press(TestTags.EDIT_PROFILE_ADD_LINK)
        waitFor { exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        type(TestTags.EDIT_PROFILE_NEW_LABEL, "Blog")
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        assertEquals("Blog", typed(TestTags.EDIT_PROFILE_NEW_LABEL))
        type(TestTags.EDIT_PROFILE_NEW_URL, "https://blog.example/")
        press(TestTags.EDIT_PROFILE_SAVE_LINK)
        waitFor { !exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        assertEquals("New Name", typed(TestTags.EDIT_PROFILE_NAME))

        val answer = CompletableDeferred<Unit>()
        writes.held = answer
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { writes.sent.isNotEmpty() }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { shows(string(R.string.edit_profile_saving_profile)) }
        node(TestTags.EDIT_PROFILE_CANCEL).assertIsNotEnabled()
        node(TestTags.EDIT_PROFILE_SAVE).assertIsNotEnabled()
        answer.complete(Unit)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("New Name")
    }

    /** As on iOS, wherever the user is by then. */
    @Test
    fun aSaveGoesOnWhenItsScreenIsLeftAndThenShowsTheProfile() {
        show()
        openForm()
        type(TestTags.EDIT_PROFILE_NAME, "New Name")
        val answer = CompletableDeferred<Unit>()
        writes.held = answer
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { writes.sent.isNotEmpty() }
        node(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.HOME_LIST) }
        answer.complete(Unit)
        waitFor { exists(TestTags.SCREEN_PROFILE) && exists(TestTags.PROFILE_NAME) }
        assertFalse(exists(TestTags.SCREEN_EDIT_PROFILE))
        node(TestTags.TAB_PROFILE).assertIsSelected()
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("New Name")
    }

    @Test
    fun everythingCanBeReachedAndTouchedOnANarrowPhoneAtTheLargestText() {
        val feed = checkNotNull(container.feed(context))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { EditProfileRoute(checkNotNull(feed.composers).profile, SyntheticNexus.VIEWER.id, back = {}) }
            }
        }
        waitFor { exists(TestTags.EDIT_PROFILE_NAME) }
        type(TestTags.editProfileLink(0), "no address")
        assertEquals(string(R.string.edit_profile_link_invalid), error(TestTags.editProfileLink(0)))
        type(TestTags.editProfileLink(0), "")
        val controls = listOf(
            TestTags.EDIT_PROFILE_NAME, TestTags.EDIT_PROFILE_BIO, TestTags.editProfileLink(0), TestTags.editProfileRemoveLink(0),
            TestTags.EDIT_PROFILE_ADD_LINK, TestTags.EDIT_PROFILE_CANCEL, TestTags.EDIT_PROFILE_SAVE,
        )
        for (tag in controls) {
            val control = node(tag).performScrollTo().assertIsDisplayed().assertIsEnabled()
            assertTrue(tag, control.getUnclippedBoundsInRoot().height >= 48.dp)
        }
    }

    private fun show() {
        compose.setContent { PubkyTheme { PubkyApp(container, rememberNavController()) } }
        waitFor { exists(TestTags.HOME_LIST) }
    }

    private fun openOwn() {
        node(TestTags.TAB_PROFILE).performClick()
        waitFor { exists(TestTags.SCREEN_PROFILE) && exists(TestTags.PROFILE_NAME) }
        compose.waitForIdle()
    }

    private fun openForm() {
        openOwn()
        press(TestTags.PROFILE_EDIT)
        waitFor { exists(TestTags.EDIT_PROFILE_NAME) }
        compose.waitForIdle()
    }

    private fun press(tag: String) {
        node(tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun type(tag: String, text: String) {
        node(tag).performScrollTo().performTextReplacement(text)
        compose.waitForIdle()
    }

    private fun typed(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun error(tag: String) = node(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Error)

    private fun string(id: Int) = context.getString(id)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
