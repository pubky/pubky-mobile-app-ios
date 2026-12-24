package app.pubky.collections

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertTextEquals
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
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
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
import app.pubky.post.ROW_REPLIES
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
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

/** Finding a collection, reading it and following it (iOS `BookmarksUITests` and the reading parts of `CollectionWritesUITests`), over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class CollectionsJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "collections-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))

    /** Ada's, which holds a post of hers and one of Bo's, in this order. */
    private val collection = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.COLLECTIONS_FROM + 1)
    private val members = listOf(SyntheticNexus.compositeId(SyntheticNexus.ADA, 1), SyntheticNexus.compositeId(SyntheticNexus.BO, 9))
    private val discovered = "${TestTags.COLLECTIONS_DISCOVER}:$collection"
    private val followed = "${TestTags.COLLECTIONS_FOLLOWED}:$collection"

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aCollectionIsFoundOpenedFollowedAndFoundAgain() {
        compose.setContent { PubkyTheme { PubkyApp(container, rememberNavController()) } }
        openCollections()
        assertFalse("not followed yet", hasRow(TestTags.COLLECTIONS_LIST, followed))
        open(discovered)
        for (id in members) assertTrue(id, hasRow(TestTags.POST_DETAIL_LIST, id))
        assertFalse("a collection takes no reply", exists(TestTags.POST_DETAIL_REPLY_BAR))

        writes.script = ScriptedWrites.Script.FAIL_ONCE
        press(R.string.bookmark_add_failed, then = R.string.collection_follow)
        press(R.string.collection_followed, then = R.string.collection_unfollow)
        node(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.COLLECTIONS_LIST) }
        waitFor { hasRow(TestTags.COLLECTIONS_LIST, followed) }

        open(followed)
        press(R.string.collection_unfollowed, then = R.string.collection_follow)
        node(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.COLLECTIONS_LIST) && !hasRow(TestTags.COLLECTIONS_LIST, followed) }
        assertEquals("the refused one and the next", 2, writes.sent.size)
        assertEquals(1, writes.deleted.size)
    }

    /** With a rotation on the way, as the app sees it: a new composition. */
    @Test
    fun atTheLargestTextOnTheNarrowestScreenThePageKeepsItsPlaceAndItsButtonIsLargeEnough() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { PubkyApp(container, rememberNavController()) }
            }
        }
        openCollections()
        open(discovered)
        val button = node(TestTags.COLLECTION_FOLLOW).performScrollTo()
        button.assertTextEquals(context.getString(R.string.collection_follow))
        val bounds = button.getUnclippedBoundsInRoot()
        assertTrue("$bounds", bounds.width >= 48.dp && bounds.height >= 32.dp && bounds.left >= 0.dp && bounds.right <= 320.dp)
        val touched = button.fetchSemanticsNode().touchBoundsInRoot
        assertTrue("$touched", with(compose.density) { touched.height.toDp() >= 48.dp })

        node(TestTags.POST_DETAIL_LIST).performScrollToKey(members.last())
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.postCard(members.last())) }
        node(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.COLLECTIONS_LIST) && exists(TestTags.postCard(collection)) }
    }

    private fun openCollections() {
        waitFor { exists(TestTags.HOME_LIST) }
        node(TestTags.TAB_COLLECTIONS).performClick()
        waitFor { exists(TestTags.COLLECTIONS_LIST) }
        waitFor { hasRow(TestTags.COLLECTIONS_LIST, discovered) }
    }

    /** Opens the collection from the destination's row [key], and waits for its posts. */
    private fun open(key: String) {
        node(TestTags.COLLECTIONS_LIST).performScrollToKey(key)
        // It can be in two sections on screen; both open the same page.
        compose.onAllNodesWithTag(TestTags.postCard(collection))[0].performClick()
        waitFor { exists(TestTags.POST_DETAIL_LIST) && hasRow(TestTags.POST_DETAIL_LIST, members.last()) }
        assertTrue(hasRow(TestTags.POST_DETAIL_LIST, ROW_REPLIES))
        node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
    }

    private fun press(outcome: Int, then: Int) {
        node(TestTags.COLLECTION_FOLLOW).performScrollTo().performClick()
        waitFor {
            compose.onAllNodes(hasText(context.getString(outcome)) and hasAnyAncestor(hasTestTag(TestTags.FOLLOW_NOTICE)), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        node(TestTags.COLLECTION_FOLLOW).assertTextEquals(context.getString(then))
        // It lies over the top bar until its time is up.
        waitFor { !exists(TestTags.FOLLOW_NOTICE) }
    }

    private fun hasRow(list: String, key: String) =
        compose.onAllNodesWithTag(list).fetchSemanticsNodes().singleOrNull()?.let { it.config[SemanticsProperties.IndexForKey](key) >= 0 } == true

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
