package app.pubky.collections

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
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
import app.pubky.post.ROW_POST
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

/** A collection of the viewer's from the "Save post" sheet to its deletion (iOS `CollectionWritesUITests`), over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class OwnCollectionJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "own-collection-journey-${UUID.randomUUID()}")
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

    /** At the largest text on the narrowest screen, with a rotation on the way: a new composition, as the app sees it. */
    @Test
    fun aCollectionIsMadeWithAPostWhichIsTakenOutAndPutBackAndThenDeleted() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { PubkyApp(container, rememberNavController()) }
            }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        node(TestTags.HOME_LIST).performScrollToKey(post)
        compose.onNode(hasTestTag(TestTags.POST_SAVE) and hasAnyAncestor(hasTestTag(TestTags.postCard(post))), useUnmergedTree = true)
            .performScrollTo().performClick()
        waitFor { exists(TestTags.SAVE_NEW_NAME) }
        node(TestTags.SAVE_NEW_CREATE).performScrollTo().assertIsNotEnabled()
        assertEquals(listOf(context.getString(R.string.collection_new_create)), described(TestTags.SAVE_NEW_CREATE))
        assertEquals(listOf(context.getString(R.string.collection_new_name)), described(TestTags.SAVE_NEW_NAME))
        assertLargeEnough(TestTags.SAVE_NEW_CREATE)
        node(TestTags.SAVE_NEW_NAME).performTextInput(NAME)
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.SAVE_NEW_NAME) }
        assertEquals("what was typed is still there", NAME, typed())

        writes.script = ScriptedWrites.Script.FAIL_ONCE
        press(TestTags.SAVE_NEW_CREATE, R.string.collection_create_failed)
        assertEquals(NAME, typed())
        press(TestTags.SAVE_NEW_CREATE, R.string.collection_created_saved)
        assertEquals("", typed())
        val id = writes.sent.last().first.substringAfter("/posts/").substringBefore('/')
        val row = TestTags.saveCollection(id)
        node(row).performScrollTo().assertIsOn()
        assertLargeEnough(row)
        press(row, R.string.collection_post_removed)
        node(row).assertIsOff()
        press(row, R.string.collection_post_added)
        node(row).assertIsOn()
        node(TestTags.SAVE_CLOSE).performClick()
        waitFor { !exists(TestTags.SAVE_SHEET) }
        val card = node(TestTags.postCard(post)).fetchSemanticsNode().config
        assertTrue("the card says so", context.getString(R.string.post_a11y_saved) in card.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text })
        assertTrue("and how many hold it", context.getString(R.string.post_a11y_save_count, 1) in card[SemanticsActions.CustomActions].map { it.label })

        val collection = "${SyntheticNexus.VIEWER.id}:$id"
        node(TestTags.TAB_COLLECTIONS).performClick()
        waitFor { hasRow(TestTags.COLLECTIONS_LIST, "${TestTags.COLLECTIONS_MINE}:$collection") }
        node(TestTags.COLLECTIONS_LIST).performScrollToKey("${TestTags.COLLECTIONS_MINE}:$collection")
        // Its upper edge, over the name: in large letters a tap in the middle can go to the owner's picture, which opens their profile.
        node(TestTags.postCard(collection)).performTouchInput { click(Offset(centerX, 12.dp.toPx())) }
        waitFor { exists(TestTags.POST_DETAIL_LIST) }
        waitFor { hasRow(TestTags.POST_DETAIL_LIST, post) }
        node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
        assertLargeEnough(TestTags.COLLECTION_DELETE)
        node(TestTags.COLLECTION_DELETE).performScrollTo().performClick()
        waitFor { exists(TestTags.COLLECTION_DELETE_CONFIRM) }
        assertTrue(compose.onAllNodes(hasText(context.getString(R.string.collection_delete_message, NAME))).fetchSemanticsNodes().isNotEmpty())
        node(TestTags.COLLECTION_DELETE_CONFIRM).performClick()
        waitFor { exists(TestTags.COLLECTIONS_LIST) && !hasRow(TestTags.COLLECTIONS_LIST, "${TestTags.COLLECTIONS_MINE}:$collection") }
        val versions = writes.sent.map { it.first }.filter { "/posts/$id/" in it }
        assertEquals("made, taken out of and put back into", 3, versions.size)
        waitFor { writes.deleted.size > versions.size }
        assertEquals(
            "its old address, whether or not anything is there, then every version from the oldest, and nothing else",
            listOf("pubky://${SyntheticNexus.VIEWER.id}/pub/pubky.app/posts/$id") + versions,
            writes.deleted.toList(),
        )
    }

    /** Presses what [tag] names in the sheet, and waits for the sheet to say [outcome]. */
    private fun press(tag: String, outcome: Int) {
        node(tag).performScrollTo().performClick()
        waitFor {
            compose.onAllNodes(hasText(context.getString(outcome)) and hasAnyAncestor(hasTestTag(TestTags.SAVE_NOTICE)), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun typed() = node(TestTags.SAVE_NEW_NAME).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun described(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.ContentDescription]

    /** In 48 dp to touch, and inside the screen. */
    private fun assertLargeEnough(tag: String) {
        val control = node(tag).performScrollTo().fetchSemanticsNode()
        val least = with(control.layoutInfo.density) { 48.dp.toPx() } - 1f
        val touched = control.touchBoundsInRoot
        assertTrue("$tag $touched, at least $least", touched.width >= least && touched.height >= least)
        val bounds = node(tag).getUnclippedBoundsInRoot()
        assertTrue("$tag $bounds", bounds.left >= 0.dp)
    }

    private fun hasRow(list: String, key: String) =
        compose.onAllNodesWithTag(list).fetchSemanticsNodes().singleOrNull()?.let { it.config[SemanticsProperties.IndexForKey](key) >= 0 } == true

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        const val NAME = "My own list"
    }
}
