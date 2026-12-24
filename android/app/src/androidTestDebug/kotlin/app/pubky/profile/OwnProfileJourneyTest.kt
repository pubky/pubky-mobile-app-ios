package app.pubky.profile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.percentOffset
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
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
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.theme.PubkyTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The viewer's own profile and their status, over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class OwnProfileJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "own-profile-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private lateinit var navigation: NavHostController
    private val viewer = SyntheticNexus.VIEWER

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun theProfileDestinationIsTheViewersOwnAndKeepsWhatIsOpenedFromIt() {
        show()
        openOwn()
        compose.onNodeWithText(string(R.string.profile_own_title)).assertIsDisplayed()
        assertFalse("the first screen of its destination", exists(TestTags.PROFILE_BACK))
        assertFalse(exists(TestTags.followButton(viewer.id)))
        assertFalse("nobody is signed in", exists(TestTags.PROFILE_SIGN_OUT))

        // A link to oneself is the screen shown already; anyone else opens on this destination.
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(viewer.id), viewer.id) }
        compose.waitForIdle()
        assertFalse(exists(TestTags.PROFILE_BACK))
        node(TestTags.profileTab(ProfileTab.FOLLOWING.rawValue)).performScrollTo().performClick()
        val following = TestTags.profileList(ProfileTab.FOLLOWING.rawValue).list
        waitFor { exists(following) }
        node(following).performScrollToKey(SyntheticNexus.ADA.id)
        // On the name: the middle of the card is Ada's tags, which open Search.
        node(TestTags.userCard(SyntheticNexus.ADA.id)).performTouchInput { click(percentOffset(0.3f, 0.2f)) }
        waitFor { exists(TestTags.SCREEN_USER_PROFILE) && !exists(TestTags.SCREEN_PROFILE) }
        node(TestTags.TAB_PROFILE).assertIsSelected()
        node(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(following) && exists(TestTags.SCREEN_PROFILE) }
    }

    @Test
    fun aChosenStatusShowsAtOnceAndUntilNexusHasANewerProfile() {
        show()
        openOwn()
        status().assertContentDescriptionEquals(string(R.string.profile_status_none))
        assertEquals(string(R.string.profile_status_hint), status().fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        openPicker()
        node(TestTags.statusOption("noStatus")).assertIsNotSelected()
        node(TestTags.statusOption("away")).performScrollTo().performClick()
        waitFor { !exists(TestTags.STATUS_PICKER) && says(R.string.profile_status_away) }
        assertTrue(checkNotNull(writes.profileJson).contains(""""status":"away""""))
        assertEquals(1, writes.sent.size)

        // Nexus still has the profile from before.
        refresh()
        assertTrue(says(R.string.profile_status_away))
        openPicker()
        node(TestTags.statusOption("away")).assertIsSelected()
        node(TestTags.statusOption("sick")).performScrollTo().performClick()
        waitFor { !exists(TestTags.STATUS_PICKER) && says(R.string.profile_status_sick) }

        // Another client has set one since, and Nexus knows.
        nexus.indexProfile(viewer.with(status = "working"))
        refresh()
        waitFor { says(R.string.profile_status_working) }
    }

    @Test
    fun aRefusedStatusIsTakenBackSaysSoAndSucceedsWhenRepeated() {
        show()
        openOwn()
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        choose("away")
        waitFor { exists(TestTags.WRITE_ERROR) }
        compose.onNodeWithText(string(R.string.profile_status_failed)).assertIsDisplayed()
        assertTrue(says(R.string.profile_status_none))
        choose("away")
        waitFor { says(R.string.profile_status_away) }

        // Deleted meanwhile by another client: it is not made again.
        writes.profileJson = null
        choose("sick")
        waitFor { compose.onAllNodesWithText(string(R.string.profile_status_failed_gone)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(says(R.string.profile_status_away))
        assertEquals("the refused one and the stored one", 2, writes.sent.size)
    }

    /** Rotation as the app sees it: a new composition. */
    @Test
    fun aStatusInOnesOwnWordsSurvivesARotationWhileItIsTyped() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) } }
        waitForHome()
        openOwn()
        openPicker()
        node(TestTags.STATUS_CUSTOM).performScrollTo().performTextInput("🎉 Launch " + "a".repeat(60))
        assertEquals("cut at the limit", 50, typed().length)
        node(TestTags.STATUS_CUSTOM).performTextReplacement("🎉 Launch day")
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.STATUS_CUSTOM) }
        assertEquals("🎉 Launch day", typed())
        node(TestTags.STATUS_CUSTOM).performScrollTo().performImeAction()
        waitFor { !exists(TestTags.STATUS_PICKER) && spoken() == "Launch day" }
        assertTrue(checkNotNull(writes.profileJson).contains("🎉 Launch day"))
        openPicker()
        assertEquals("it starts with what is stored", "🎉 Launch day", typed())
    }

    @Test
    fun signOutIsOnTheViewersOwnProfileOnlyAlsoWhenThatCannotBeLoaded() {
        var signOuts = 0
        nexus.script.profilesToFail.set(1)
        compose.setContent {
            PubkyTheme { PubkyApp(container.feed(context), rememberNavController().also { navigation = it }, signOut = { signOuts++ }) }
        }
        waitForHome()
        node(TestTags.TAB_PROFILE).performClick()
        waitFor { exists(TestTags.PROFILE_ERROR) }
        node(TestTags.PROFILE_SIGN_OUT).performClick()
        assertEquals(1, signOuts)
        node(TestTags.PROFILE_RETRY).performClick()
        waitFor { exists(TestTags.PROFILE_NAME) }
        node(TestTags.PROFILE_SIGN_OUT).performScrollTo().performClick()
        assertEquals("at once, with no question, as on iOS", 2, signOuts)
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(SyntheticNexus.ADA.id)) }
        waitFor { exists(TestTags.followButton(SyntheticNexus.ADA.id)) }
        assertFalse(exists(TestTags.PROFILE_SIGN_OUT) || exists(TestTags.PROFILE_STATUS))
    }

    @Test
    fun withoutAWayToWriteTheStatusIsOnlyRead() {
        nexus.indexProfile(viewer.with(status = "working"))
        compose.setContent { PubkyTheme { PubkyApp(container.feed(context), rememberNavController().also { navigation = it }, composers = null) } }
        waitForHome()
        openOwn()
        compose.onNodeWithText(string(R.string.profile_status_working), substring = true).performScrollTo().assertIsDisplayed()
        assertFalse(exists(TestTags.PROFILE_STATUS))
    }

    @Test
    fun everyStatusCanBeReachedAndTouchedOnANarrowPhoneAtTheLargestText() {
        val chosen = mutableListOf<String>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { StatusChoices(current = "sick", typed = rememberTextFieldState(), maxLength = 50, choose = chosen::add) }
            }
        }
        for (option in ProfileStatus.OPTIONS) {
            node(TestTags.statusOption(option.value)).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        }
        assertEquals(ProfileStatus.OPTIONS.map { it.value }, chosen)
        val field = node(TestTags.STATUS_CUSTOM).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        field.performImeAction()
        assertEquals("nothing is typed", ProfileStatus.OPTIONS.size, chosen.size)
    }

    /** One without an emoji too; and a keyboard that opens leaves the field its frame. */
    @Test
    fun theWordsOfEveryStatusBeginInOneLineAndTheWholeFieldStaysOverTheKeyboard() {
        val keyboard = mutableStateOf(0.dp)
        compose.setContent {
            // In the place of the device's, which may show none. While that one moves, Compose holds back any other insets.
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, with(LocalDensity.current) { keyboard.value.roundToPx() }))
                .build()
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(insets)) {
                WithoutDeviceKeyboard {
                    PubkyTheme {
                        Box(Modifier.height(640.dp)) { StatusChoices(current = "", typed = rememberTextFieldState(), maxLength = 50, choose = {}) }
                    }
                }
            }
        }
        val words = listOf(R.string.profile_status_available, R.string.profile_status_sick, R.string.profile_status_none)
            .map { compose.onNodeWithText(string(it), useUnmergedTree = true).getBoundsInRoot().left }
        assertEquals("$words", 1, words.distinct().size)
        val field = node(TestTags.STATUS_CUSTOM).performScrollTo().performClick().assertIsFocused()
        keyboard.value = 400.dp
        compose.waitUntil("the field is over the keyboard", 10_000L) { field.getUnclippedBoundsInRoot().bottom <= 240.dp }
        compose.waitForIdle()
        val bounds = field.getUnclippedBoundsInRoot()
        assertEquals("all of it is seen", bounds, field.getBoundsInRoot())
        assertTrue("$bounds", bounds.top >= 0.dp && bounds.bottom <= 240.dp)
    }

    private fun SyntheticNexus.Author.with(status: String?) = SyntheticNexus.Author(id, name, bio, links, status, avatar)

    private fun show() {
        compose.setContent { PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) } }
        waitForHome()
    }

    private fun waitForHome() = waitFor { exists(TestTags.HOME_LIST) }

    private fun openOwn() {
        node(TestTags.TAB_PROFILE).performClick()
        waitFor { exists(TestTags.SCREEN_PROFILE) && exists(TestTags.PROFILE_NAME) }
        compose.waitForIdle()
    }

    private fun openPicker() {
        status().performClick()
        waitFor { exists(TestTags.STATUS_PICKER) }
        compose.waitForIdle()
    }

    private fun choose(status: String) {
        openPicker()
        node(TestTags.statusOption(status)).performScrollTo().performClick()
        waitFor { !exists(TestTags.STATUS_PICKER) }
    }

    /** Pull to refresh, by the action it has for accessibility services. */
    private fun refresh() {
        val action = node(TestTags.PROFILE_OVERVIEW).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { action.action() }
        compose.waitForIdle()
    }

    private fun status() = node(TestTags.PROFILE_STATUS).performScrollTo()

    private fun spoken(): String? =
        compose.onAllNodesWithTag(TestTags.PROFILE_STATUS).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.single()

    private fun says(status: Int) = spoken() == string(status)

    private fun typed() = node(TestTags.STATUS_CUSTOM).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun string(id: Int) = context.getString(id)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
