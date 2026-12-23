package app.pubky.home

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Home's feed on the debug build's synthetic Nexus (no network), driven as a reader would: R1's journey (overlapping
 * pages, a failed page and its retry, the end), refresh, a tab switch, a recreation, a holder rebuilt after process
 * death, the first-load error and a large font. Each test has its own source and its own empty cache directory.
 * Debug-only (`src/androidTestDebug/`): the minified test APK has no synthetic feed to drive.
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
            waitFor { hasKey(id) || hasKey(RowKey.PagingError) }
            if (!hasKey(id)) {
                pageFailed = true
                list().performScrollToKey(RowKey.PagingError)
                compose.onNodeWithTag(TestTags.HOME_PAGING_RETRY).performClick()
                waitFor { hasKey(id) }
            }
            // Showing the last post loaded asks for the next page.
            list().performScrollToKey(id)
        }
        // Three pages, the failure, its retry and two more, the last one short: the end.
        waitFor { nexus.script.olderPageRequests.get() == 6 && !hasKey(RowKey.Paging) }

        assertTrue("the third page should have failed and been retried", pageFailed)
        // Every post once, in the feed's order, and nothing after them: no spinner, no error.
        ids.forEachIndexed { index, id -> assertEquals(id, index, indexOf(id)) }
        assertFalse(hasKey(RowKey.PagingError))

        // The end is final: showing the last post again asks for nothing.
        list().performScrollToKey(ids.first())
        list().performScrollToKey(ids.last())
        compose.waitForIdle()
        assertEquals(6, nexus.script.olderPageRequests.get())
    }

    @Test
    fun aRefreshKeepsThePostBeingReadInPlaceWhenTheNewFirstPageHoldsIt() {
        val nexus = show(SyntheticNexus.Script(newPostsPerRefresh = 2))
        val ids = nexus.compositeIds
        waitFor { exists(TestTags.postCard(ids[0])) }
        list().performScrollToKey(ids[2])
        compose.waitForIdle()
        val top = card(ids[2]).getBoundsInRoot().top

        val now = refreshAndWaitForNewPosts(nexus)
        compose.waitForIdle()

        // The list is the new first page: two posts arrived above, then the first eight of before, each once. The post
        // being read is on that page, and has not moved.
        assertEquals(ids.take(8), now.subList(2, 10))
        now.take(10).forEachIndexed { index, id -> assertEquals(id, index, indexOf(id)) }
        assertEquals(top, card(ids[2]).getBoundsInRoot().top)
    }

    @Test
    fun aRefreshAtTheVeryTopShowsWhatItBrought() {
        val nexus = show(SyntheticNexus.Script(newPostsPerRefresh = 1))
        waitFor { exists(TestTags.postCard(nexus.compositeIds[0])) }

        val now = refreshAndWaitForNewPosts(nexus)
        waitFor { exists(TestTags.postCard(now[0])) }
        card(now[0]).assertIsDisplayed()
    }

    /**
     * A refresh replaces the list with the new first page, as iOS's `replaceList` does: pages loaded before are not kept,
     * so a post further down is no longer listed, and the pages after the first are asked for again as the reader goes
     * on, with no post twice and none skipped.
     */
    @Test
    fun aRefreshAfterSeveralPagesStartsAgainFromTheNewFirstPageAndPagesOnWithoutAGap() {
        val nexus = show(SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 2))
        val ids = nexus.compositeIds
        // Three pages: ten posts, then eight new ones a page (pages overlap by two).
        pageDownTo(ids, ids[20])
        compose.waitForIdle()
        val pagesBefore = nexus.script.olderPageRequests.get()
        assertTrue(pagesBefore >= 2)

        val now = refreshAndWaitForNewPosts(nexus)
        // The post being read, on the third page, came back only by paging again, from the new first page's end.
        pageDownTo(now, ids[20])
        compose.waitForIdle()

        assertTrue(nexus.script.olderPageRequests.get() >= pagesBefore + 2)
        val reading = indexOf(ids[20])
        assertEquals(now.indexOf(ids[20]), reading)
        now.take(reading + 1).forEachIndexed { index, id -> assertEquals(id, index, indexOf(id)) }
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
        // Search asks for the tags it offers.
        fun asked() = nexus.requests.count { "/v1/tags/hot" !in it.url }
        val requests = asked()

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.postCard(ids[3])) }

        assertEquals(top, card(ids[3]).getBoundsInRoot().top)
        assertEquals(requests, asked())
    }

    /** As iOS's list does when its end comes back into view: the failed page is asked for again, once. */
    @Test
    fun comingBackWithAFailedPageAndTheLastPostOnScreenAsksForThatPageAgain() {
        val nexus = show(SyntheticNexus.Script(failOlderPages = setOf(1), newPostsPerRefresh = 0))
        val ids = nexus.compositeIds
        waitFor { exists(TestTags.postCard(ids[0])) }
        list().performScrollToKey(ids[9])
        // The error row is added under the last post, below the screen, where the lazy list does not compose it: wait for
        // its key, then show it. By key, because a search for the node starts from the top of the list, and the end
        // leaving the screen and coming back would itself ask for the page again.
        waitFor { hasKey(RowKey.PagingError) }
        list().performScrollToKey(RowKey.PagingError)
        compose.onNodeWithTag(TestTags.HOME_PAGING_RETRY).assertIsDisplayed()
        card(ids[9]).assertIsDisplayed()
        assertEquals(1, nexus.script.olderPageRequests.get())

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        assertEquals(1, nexus.script.olderPageRequests.get())
        compose.onNodeWithTag(TestTags.TAB_HOME).performClick()

        waitFor { hasKey(ids[10]) }
        assertEquals(2, nexus.script.olderPageRequests.get())
        assertFalse(hasKey(RowKey.PagingError))
    }

    /**
     * Process death, as the screen sees it: a new holder over the saved state of the one before, whose first load fails.
     * The failed load and the retry's loading do not replace the saved position; the list returns to it, and records
     * the reader's position again from there.
     */
    @Test
    fun aHolderRebuiltAfterProcessDeathKeepsTheSavedPostThroughAFailedFirstLoadAndReturnsToIt() {
        val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(failFirstPages = 1, newPostsPerRefresh = 0))
        val reader = checkNotNull(AppContainer(syntheticHomeFeed(cacheRoot, nexus)).homeReader)
        val ids = nexus.compositeIds
        // What the holder before process death saved: the second post at the top. Saved state is read and written on
        // the main thread, as the screen does.
        val saved = SavedStateHandle()
        compose.runOnUiThread { HomeTimelineViewModel(reader, saved).onScrolled(ScrollAnchor(ids[1], 0)) }
        // Where a holder rebuilt from what is saved now would return to.
        val savedAnchor = { compose.runOnUiThread { HomeTimelineViewModel(reader, copyOf(saved)).restoredAnchor } }
        // The rebuilt holder starts from those values, and saves into the same place.
        val holder = compose.runOnUiThread { HomeTimelineViewModel(reader, saved) }
        compose.setContent { PubkyTheme { HomeTimelineHost(holder, reader.viewer, openPost = {}, openProfile = {}) } }

        waitFor { exists(TestTags.HOME_RETRY) }
        assertEquals(ScrollAnchor(ids[1], 0), savedAnchor())

        compose.onNodeWithTag(TestTags.HOME_RETRY).performClick()
        waitFor { exists(TestTags.postCard(ids[1])) }
        compose.waitForIdle()
        assertTrue(isFirstShown(ids[1]))
        assertEquals(ScrollAnchor(ids[1], 0), savedAnchor())

        // From there on, where the reader goes is saved.
        list().performScrollToKey(ids[3])
        waitFor { savedAnchor()?.postId == ids[3] }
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

    /**
     * The retry is Figma's 40 dp capsule (its semantics bounds) inside Material's 48 dp touch target: a tap just outside
     * the capsule, above it and then below it, still retries. The first retry fails again, so both edges are tried.
     */
    @Test
    fun aFailedFirstLoadAndItsRetryStayUsableAtTwiceTheFontSizeOnANarrowScreen() {
        val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(failFirstPages = 2, newPostsPerRefresh = 0))
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        compose.setContent {
            val narrowAndLarge = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then
                DeviceConfigurationOverride.FontScale(2f)
            DeviceConfigurationOverride(narrowAndLarge) {
                PubkyTheme { PubkyApp(container = container) }
            }
        }
        val first = nexus.compositeIds[0]

        val outside = 3.5.dp
        waitFor { exists(TestTags.HOME_RETRY) }
        compose.onNodeWithTag(TestTags.HOME_RETRY).assertIsDisplayed().performTouchInput {
            click(Offset(centerX, -outside.toPx()))
        }
        // The retry was asked, and failed: the error and its button are back.
        waitFor { nexus.script.firstPagesToFail.get() == 0 }
        compose.waitForIdle()
        waitFor { exists(TestTags.HOME_RETRY) }
        compose.onNodeWithTag(TestTags.HOME_RETRY).assertIsDisplayed().performTouchInput {
            click(Offset(centerX, height + outside.toPx()))
        }
        waitFor { exists(TestTags.postCard(first)) }

        // Authors' names wrap instead of being cut at this size.
        val authors = compose.onAllNodes(hasTestTag(TestTags.POST_AUTHOR), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(authors.isNotEmpty())
        authors.forEach { node ->
            val layout = mutableListOf<TextLayoutResult>()
            assertTrue(node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layout) == true)
            assertShownWhole(layout.single())
        }
    }

    // Helpers

    /**
     * All of the text is drawn: no line is ellipsized or wider than the text's own box, the last line ends with the
     * text, and every line fits the box's height. Not `hasVisualOverflow`: a `Text`'s semantics lay it out again at the
     * full width it was offered but report the size it took, so a text narrower than its row counts as overflowing.
     */
    private fun assertShownWhole(layout: TextLayoutResult) {
        val text = layout.layoutInput.text
        assertFalse("$text: more lines than allowed, or cut in height", layout.didOverflowHeight)
        for (line in 0 until layout.lineCount) {
            assertFalse("$text: line $line ellipsized", layout.isLineEllipsized(line))
            // The box is a whole number of pixels.
            assertTrue("$text: line $line cut", layout.getLineRight(line) - layout.getLineLeft(line) <= layout.size.width + 1f)
        }
        assertEquals("$text: its end is not shown", text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
    }

    private fun show(script: SyntheticNexus.Script): SyntheticNexus {
        val nexus = SyntheticNexus(latencyMillis = 0, script = script)
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        return nexus
    }

    private fun list() = compose.onNodeWithTag(TestTags.HOME_LIST)

    private fun card(id: String) = compose.onNodeWithTag(TestTags.postCard(id))

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** The index in Home's list of the row [key] (a post's id or a [RowKey]), composed or not; -1 when there is none. */
    private fun indexOf(key: Any): Int {
        val lists = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes()
        if (lists.isEmpty()) return -1
        return lists.single().config[SemanticsProperties.IndexForKey](key)
    }

    private fun hasKey(key: Any): Boolean = indexOf(key) >= 0

    /** What TalkBack offers in place of the pull: the list's Refresh action. Returns at once; the refresh runs on. */
    private fun refreshByAction() {
        val label = context.getString(R.string.home_refresh_action)
        val action = list().fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
        compose.runOnUiThread { action.action() }
    }

    /**
     * Refreshes by the action and waits until it has been answered and shown: until the source holds new posts (it adds
     * them when the refresh asks), then until the list starts with the newest of them. Returns the source's ids then.
     */
    private fun refreshAndWaitForNewPosts(nexus: SyntheticNexus): List<String> {
        val before = nexus.compositeIds
        refreshByAction()
        waitFor { nexus.compositeIds != before }
        val after = nexus.compositeIds
        assertNotEquals(before.first(), after.first())
        waitFor { indexOf(after.first()) == 0 }
        return after
    }

    /** Shows each post of [ids] in turn, as a reader scrolling down would, which pages on, until [target] is listed. */
    private fun pageDownTo(ids: List<String>, target: String) {
        for (id in ids) {
            waitFor { hasKey(id) }
            list().performScrollToKey(id)
            if (id == target) return
        }
        error("$target is not in the feed")
    }

    /** Whether the post [id] is the first row, at the top of the list (under the list's top padding). */
    private fun isFirstShown(id: String): Boolean {
        val top = list().getBoundsInRoot().top + LIST_TOP_PADDING
        return kotlin.math.abs((card(id).getBoundsInRoot().top - top).value) < 0.5f
    }

    private fun copyOf(handle: SavedStateHandle) = SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) })

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = TIMEOUT_MILLIS, condition = condition)

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L

        /** `PostList`'s vertical content padding. */
        val LIST_TOP_PADDING = 6.dp
    }
}
