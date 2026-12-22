package app.pubky.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * R2's journey on the debug build's synthetic Nexus: what was read online is there after a relaunch without a network, and
 * once the network is back nothing changes until the reader asks. Debug-only, as `HomeFeedJourneyTest`.
 */
@RunWith(AndroidJUnit4::class)
class OfflineJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "offline-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 1, failOlderPages = emptySet()))

    /** A process of the app: a new one has the disk of the one before and nothing else. */
    private var process by mutableStateOf(0 to AppContainer(syntheticHomeFeed(File(root, "0"), nexus)))

    private val post = SyntheticNexus.compositeId(SyntheticNexus.ADA, 1)
    private val pictured = SyntheticNexus.compositeId(SyntheticNexus.ADA, 10)
    private val neverOpened = SyntheticNexus.compositeId(SyntheticNexus.BO, 9)

    @After
    fun deleteCaches() {
        root.deleteRecursively()
    }

    @Test
    fun whatWasReadOnlineIsThereAfterARelaunchOfflineAndAPullOnceBackOnlineBringsTheRest() {
        compose.setContent { PubkyTheme { key(process.first) { PubkyApp(container = process.second) } } }
        val ids = nexus.compositeIds
        readAll()

        nexus.isOffline = true
        relaunch()
        readAll()
        // A post Home lists is shown without having been opened, its replies are not.
        show(neverOpened)
        cardInHome(neverOpened).performClick()
        waitFor { exists(TestTags.POST_DETAIL_REPLIES_ERROR) && !exists(TestTags.SCREEN_HOME) }
        compose.onNodeWithTag(TestTags.postCard(neverOpened)).assertIsDisplayed()
        back(TestTags.POST_DETAIL_BACK)
        show(ids.first())
        refresh()
        waitFor { exists(TestTags.HOME_REFRESH_ERROR) }
        cardInHome(ids.first()).assertIsDisplayed()

        // Back online: nothing by itself, then the pull brings what was missed.
        val asked = nexus.requests.size
        nexus.isOffline = false
        compose.waitForIdle()
        assertEquals(asked, nexus.requests.size)
        assertEquals(ids, nexus.compositeIds)
        refresh()
        waitFor { nexus.compositeIds != ids && indexOf(nexus.compositeIds.first()) == 0 && !exists(TestTags.HOME_REFRESH_ERROR) }
        assertEquals("the new post, then those of before", 1, indexOf(ids.first()))
    }

    /** Home, its pictures, a post with its replies, and its author. */
    private fun readAll() {
        show(pictured)
        waitFor {
            compose.onAllNodes(hasTestTag(TestTags.PICTURE_LOADED) and hasAnyAncestor(hasTestTag(TestTags.postCard(pictured))), useUnmergedTree = true)
                .fetchSemanticsNodes().size == nexus.filesOf(pictured).size
        }
        show(post)
        cardInHome(post).performClick()
        val replies = nexus.replyIds(post)
        waitFor { !exists(TestTags.SCREEN_HOME) && replies.all { indexOf(it, TestTags.POST_DETAIL_LIST) >= 0 } }
        back(TestTags.POST_DETAIL_BACK)

        compose.onNode(
            hasTestTag(TestTags.POST_AUTHOR) and hasAnyAncestor(hasTestTag(TestTags.postCard(post))),
            useUnmergedTree = true,
        ).performClick()
        waitFor { exists(TestTags.PROFILE_NAME) && !exists(TestTags.SCREEN_HOME) }
        compose.onNodeWithTag(TestTags.PROFILE_NAME).assertTextEquals(SyntheticNexus.ADA.name)
        back(TestTags.PROFILE_BACK)
    }

    /** Over a copy of the disk, as the process before still has its files open. */
    private fun relaunch() {
        val next = process.first + 1
        // A picture that is just being stored may go away meanwhile; the ones the test looks at are there.
        File(root, "${process.first}").copyRecursively(File(root, "$next"), onError = { _, _ -> OnErrorAction.SKIP })
        compose.runOnIdle { process = next to AppContainer(syntheticHomeFeed(File(root, "$next"), nexus)) }
    }

    private fun show(id: String) {
        waitFor { indexOf(id) >= 0 }
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(id)
        compose.waitForIdle()
    }

    private fun cardInHome(id: String) = compose.onNode(hasTestTag(TestTags.postCard(id)) and hasAnyAncestor(hasTestTag(TestTags.HOME_LIST)))

    private fun back(tag: String) {
        compose.onNodeWithTag(tag).performClick()
        waitFor { exists(TestTags.SCREEN_HOME) && !exists(tag) }
        compose.waitForIdle()
    }

    /** What TalkBack offers in place of the pull. */
    private fun refresh() {
        val label = context.getString(R.string.home_refresh_action)
        val actions = compose.onNodeWithTag(TestTags.HOME_LIST).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnUiThread { actions.single { it.label == label }.action() }
    }

    private fun indexOf(key: Any, list: String = TestTags.HOME_LIST): Int =
        compose.onAllNodesWithTag(list).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
