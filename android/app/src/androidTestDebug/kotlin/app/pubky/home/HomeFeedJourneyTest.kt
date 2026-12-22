package app.pubky.home

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.then
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Home's feed on the debug build's synthetic Nexus (no network), driven as a reader would: R1's journey (overlapping
 * pages, a failed page and its retry, the end), refresh, a tab switch, the first-load error and a large font. Each test
 * has its own source and its own empty cache directory. Process death is covered by the holder's JVM tests. Debug-only (`src/androidTestDebug/`): the minified test APK
 * has no synthetic feed to drive.
 */
@RunWith(AndroidJUnit4::class)
class HomeFeedJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "home-journey-${UUID.randomUUID()}")

    @After
    fun deleteCache() {
        cacheRoot.deleteRecursively()
    }

    @Test
    fun overlappingPagesAFailedPageAndItsRetryEndWithEveryPostOnceInOrder() {
        // Pages overlap by two posts; the third older page fails once.
        val nexus = show(SyntheticNexus.Script(failOlderPages = setOf(3), newPostsPerRefresh = 0))
        val ids = nexus.compositeIds
        var pageFailed = false

        ids.forEach { id ->
            waitFor { hasKey(id) || exists(TestTags.HOME_PAGING_RETRY) }
            if (!hasKey(id)) {
                pageFailed = true
                list().performScrollToNode(hasTestTag(TestTags.HOME_PAGING_RETRY))
                compose.onNodeWithTag(TestTags.HOME_PAGING_RETRY).performClick()
                waitFor { hasKey(id) }
            }
            // Showing the last post loaded asks for the next page.
            list().performScrollToKey(id)
        }
        // Three pages, the failure, its retry and two more, the last one short: the end.
        waitFor { nexus.script.olderPageRequests.get() == 6 && !exists(TestTags.HOME_PAGING_SPINNER) }

        assertTrue("the third page should have failed and been retried", pageFailed)
        // Every post once, in the feed's order, and nothing after them: no spinner, no error.
        ids.forEachIndexed { index, id -> assertEquals(id, index, indexOf(id)) }
        assertFalse(exists(TestTags.HOME_PAGING_ERROR))

        // The end is final: showing the last post again asks for nothing.
        list().performScrollToKey(ids.first())
        list().performScrollToKey(ids.last())
        compose.waitForIdle()
        assertEquals(6, nexus.script.olderPageRequests.get())
    }

    @Test
    fun aRefreshKeepsThePostBeingReadInPlaceAndEveryRowOnce() {
        val nexus = show(SyntheticNexus.Script(newPostsPerRefresh = 2))
        val ids = nexus.compositeIds
        waitFor { exists(TestTags.postCard(ids[0])) }
        list().performScrollToKey(ids[2])
        compose.waitForIdle()
        val top = card(ids[2]).getBoundsInRoot().top

        refreshByAction()
        val arrived = nexus.compositeIds.take(2)
        waitFor { hasKey(arrived[0]) }
        compose.waitForIdle()

        // Two posts arrived above; the one being read has not moved.
        assertEquals(top, card(ids[2]).getBoundsInRoot().top)
        assertEquals(0, indexOf(arrived[0]))
        assertEquals(1, indexOf(arrived[1]))
        (0 until 8).forEach { assertEquals(ids[it], it + 2, indexOf(ids[it])) }
    }

    @Test
    fun aRefreshAtTheVeryTopShowsWhatItBrought() {
        val nexus = show(SyntheticNexus.Script(newPostsPerRefresh = 1))
        waitFor { exists(TestTags.postCard(nexus.compositeIds[0])) }

        refreshByAction()
        waitFor { nexus.compositeIds[0].let { hasKey(it) && exists(TestTags.postCard(it)) } }
        card(nexus.compositeIds[0]).assertIsDisplayed()
    }

    @Test
    fun aFailedRefreshKeepsThePostsAndSaysWhy() {
        val nexus = show(SyntheticNexus.Script(newPostsPerRefresh = 0))
        val ids = nexus.compositeIds
        waitFor { exists(TestTags.postCard(ids[0])) }

        nexus.script.firstPagesToFail.set(1)
        refreshByAction()
        waitFor { exists(TestTags.HOME_REFRESH_ERROR) }

        compose.onNodeWithTag(TestTags.HOME_REFRESH_ERROR).assertIsDisplayed()
        card(ids[0]).assertIsDisplayed()
    }

    @Test
    fun switchingDestinationsAndBackKeepsThePositionAndAsksForNothing() {
        val nexus = show(SyntheticNexus.Script(newPostsPerRefresh = 0))
        val ids = nexus.compositeIds
        waitFor { exists(TestTags.postCard(ids[0])) }
        list().performScrollToKey(ids[3])
        compose.waitForIdle()
        val top = card(ids[3]).getBoundsInRoot().top
        val requests = nexus.requests.size

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.postCard(ids[3])) }

        assertEquals(top, card(ids[3]).getBoundsInRoot().top)
        assertEquals(requests, nexus.requests.size)
    }

    /**
     * What an activity recreation (rotation, any configuration change) does to Home: its saved state is restored into a
     * new composition while the navigation entry, and so the holder, live on. Uses this test's own source and cache, so
     * nothing changes the list while the state is restored.
     */
    @Test
    fun aRecreationKeepsThePostBeingReadAndAsksForNothing() {
        val restoration = StateRestorationTester(compose)
        val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 0))
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        val ids = nexus.compositeIds
        waitFor { exists(TestTags.postCard(ids[0])) }
        list().performScrollToKey(ids[3])
        compose.waitForIdle()
        val top = card(ids[3]).getBoundsInRoot().top
        val requests = nexus.requests.size

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.postCard(ids[3])) }

        assertEquals(top, card(ids[3]).getBoundsInRoot().top)
        assertEquals(requests, nexus.requests.size)
    }

    @Test
    fun aFailedFirstLoadAndItsRetryStayUsableAtTwiceTheFontSizeOnANarrowScreen() {
        val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(failFirstPages = 1, newPostsPerRefresh = 0))
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        compose.setContent {
            val narrowAndLarge = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then
                DeviceConfigurationOverride.FontScale(2f)
            DeviceConfigurationOverride(narrowAndLarge) {
                PubkyTheme { PubkyApp(container = container) }
            }
        }
        val first = nexus.compositeIds[0]

        waitFor { exists(TestTags.HOME_RETRY) }
        compose.onNodeWithTag(TestTags.HOME_RETRY).assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitFor { exists(TestTags.postCard(first)) }

        // Authors' names wrap instead of being cut at this size.
        val authors = compose.onAllNodes(hasTestTag(TestTags.POST_AUTHOR), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(authors.isNotEmpty())
        authors.forEach { node ->
            val layout = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layout)
            assertFalse(layout.single().hasVisualOverflow)
        }
    }

    // Helpers

    private fun show(script: SyntheticNexus.Script): SyntheticNexus {
        val nexus = SyntheticNexus(latencyMillis = 0, script = script)
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        return nexus
    }

    private fun list() = compose.onNodeWithTag(TestTags.HOME_LIST)

    private fun card(id: String) = compose.onNodeWithTag(TestTags.postCard(id))

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** The row index of the post [id] in Home's list, composed or not; -1 when the list does not hold it. */
    private fun indexOf(id: String): Int {
        val lists = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes()
        if (lists.isEmpty()) return -1
        return lists.single().config[SemanticsProperties.IndexForKey](id)
    }

    private fun hasKey(id: String): Boolean = indexOf(id) >= 0

    /** What TalkBack offers in place of the pull: the list's Refresh action. */
    private fun refreshByAction() {
        val label = context.getString(R.string.home_refresh_action)
        val action = list().fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
        compose.runOnUiThread { action.action() }
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = TIMEOUT_MILLIS, condition = condition)

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L
    }
}
