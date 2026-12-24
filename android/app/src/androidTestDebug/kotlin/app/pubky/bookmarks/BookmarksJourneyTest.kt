package app.pubky.bookmarks

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Saving a post and finding it again (iOS `BookmarksUITests`), over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class BookmarksJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "bookmarks-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private val post = SyntheticNexus.compositeId(SyntheticNexus.ADA, 1)

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    /** The card and its sheet stay until the sheet closes, whatever became of the post. */
    @Test
    fun aPostRefusedOnceIsSavedFromItsCardAndRemovedInBookmarks() {
        compose.setContent { PubkyTheme { PubkyApp(container, rememberNavController()) } }
        waitFor { exists(TestTags.HOME_LIST) }
        openSheet(TestTags.HOME_LIST)
        node(TestTags.SAVE_BOOKMARKS).assertIsOff()
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        press(R.string.bookmark_add_failed)
        node(TestTags.SAVE_BOOKMARKS).assertIsOff()
        press(R.string.bookmark_added)
        node(TestTags.SAVE_BOOKMARKS).assertIsOn()
        closeSheet()
        assertTrue("the card says so", context.getString(R.string.post_a11y_saved) in spoken())

        openBookmarks()
        waitFor { exists(TestTags.postCard(post)) }
        openSheet(TestTags.BOOKMARKS.list)
        node(TestTags.SAVE_BOOKMARKS).assertIsOn()
        press(R.string.bookmark_removed)
        node(TestTags.SAVE_BOOKMARKS).assertIsOff()
        assertTrue("the card stays under the open sheet", exists(TestTags.postCard(post)))
        closeSheet()
        waitFor { exists(TestTags.BOOKMARKS.empty) && !exists(TestTags.postCard(post)) }
        assertEquals("the refused one and the next", 2, writes.sent.size)
        assertEquals(1, writes.deleted.size)
    }

    /** With a rotation on the way, as the app sees it: a new composition. */
    @Test
    fun atTheLargestTextOnTheNarrowestScreenEverythingIsNamedAndLargeEnough() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { PubkyApp(container, rememberNavController()) }
            }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        openSheet(TestTags.HOME_LIST)
        node(TestTags.SAVE_CLOSE).assertContentDescriptionEquals(context.getString(R.string.save_close))
        val row = node(TestTags.SAVE_BOOKMARKS)
        assertEquals(context.getString(R.string.bookmarks_title), row.fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text })
        for (tag in listOf(TestTags.SAVE_CLOSE, TestTags.SAVE_BOOKMARKS)) assertLargeEnough(tag)
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.SAVE_BOOKMARKS) }
        press(R.string.bookmark_added)
        closeSheet()

        node(TestTags.TAB_COLLECTIONS).performClick()
        waitFor { exists(TestTags.BOOKMARKS_CARD) }
        val card = node(TestTags.BOOKMARKS_CARD).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertTrue("$card", card.first() == context.getString(R.string.bookmarks_title))
        assertLargeEnough(TestTags.BOOKMARKS_CARD, within = 320f)
        node(TestTags.BOOKMARKS_CARD).performClick()
        waitFor { exists(TestTags.postCard(post)) }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.SCREEN_BOOKMARKS) && exists(TestTags.postCard(post)) }
        assertLargeEnough(TestTags.BOOKMARKS_BACK, within = 320f)
        node(TestTags.BOOKMARKS_BACK).performClick()
        waitFor { exists(TestTags.BOOKMARKS_CARD) }
    }

    private fun openBookmarks() {
        node(TestTags.TAB_COLLECTIONS).performClick()
        waitFor { exists(TestTags.BOOKMARKS_CARD) }
        node(TestTags.BOOKMARKS_CARD).performClick()
        waitFor { exists(TestTags.SCREEN_BOOKMARKS) }
    }

    private fun openSheet(list: String) {
        node(list).performScrollToKey(post)
        compose.onNode(hasTestTag(TestTags.POST_SAVE) and hasAnyAncestor(hasTestTag(TestTags.postCard(post))), useUnmergedTree = true)
            .performScrollTo().performClick()
        waitFor { exists(TestTags.SAVE_BOOKMARKS) }
        compose.waitForIdle()
    }

    /** Presses the sheet's Bookmarks row, once the sheet has said how the last press ended, and waits for it to say [outcome]. */
    private fun press(outcome: Int) {
        val before = isOn()
        node(TestTags.SAVE_BOOKMARKS).performClick()
        waitFor {
            compose.onAllNodes(hasText(context.getString(outcome)) and hasAnyAncestor(hasTestTag(TestTags.SAVE_NOTICE)), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        if (outcome == R.string.bookmark_add_failed) assertEquals("as before", before, isOn())
    }

    private fun isOn() = node(TestTags.SAVE_BOOKMARKS).fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == ToggleableState.On

    private fun closeSheet() {
        node(TestTags.SAVE_CLOSE).performClick()
        waitFor { !exists(TestTags.SAVE_SHEET) }
    }

    private fun spoken(): List<String> =
        node(TestTags.postCard(post)).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** In 48 dp to touch: Material draws its icon buttons in 40 and takes touches around them. */
    private fun assertLargeEnough(tag: String, within: Float? = null) {
        val control = node(tag).fetchSemanticsNode()
        val least = with(control.layoutInfo.density) { 48.dp.toPx() } - 1f
        val touched = control.touchBoundsInRoot
        assertTrue("$tag $touched, at least $least", touched.width >= least && touched.height >= least)
        val bounds = node(tag).getUnclippedBoundsInRoot()
        if (within != null) assertTrue("$tag $bounds", bounds.left >= 0.dp && bounds.right <= within.dp)
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
