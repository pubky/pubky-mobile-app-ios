package app.pubky.home

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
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
import kotlin.math.abs

/** The app's name in Home's top bar scrolls the feed to its top, as the logo does on iOS (`HomeTimelineView.navbar`). */
@RunWith(AndroidJUnit4::class)
class HomeTitleJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "home-title-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 1, failOlderPages = emptySet()))
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container = AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, savedFeeds = writes.savedFeeds(scope)))

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun theTitleScrollsFromFarDownToTheTopWithoutARefreshOrAnotherPage() {
        compose.setContent { Shell() }
        val ids = nexus.compositeIds
        waitFor { isFirstShown(ids.first()) }
        pageDownTo(ids, ids.last())
        val pages = nexus.script.olderPageRequests.get()

        compose.mainClock.autoAdvance = false
        title().performClick()
        // The first frames of the scroll, which is animated; then well under the time that all these posts would take.
        compose.mainClock.advanceTimeBy(64)
        assertTrue("it moves at once, and is not there at once", !isFirstShown(ids.first()) && !exists(TestTags.postCard(ids.last())))
        compose.mainClock.advanceTimeBy(2_000)
        assertTrue(isFirstShown(ids.first()))
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("no page was asked for", pages, nexus.script.olderPageRequests.get())
        assertEquals("nor new posts", ids, nexus.compositeIds)

        // From a little further down, and at the top, where nothing is left to do.
        list().performScrollToKey(ids[2])
        title().performClick()
        waitFor { isFirstShown(ids.first()) }
        title().performClick()
        compose.waitForIdle()
        assertTrue(isFirstShown(ids.first()))
    }

    /** The reader's finger stops the scroll, and the title still works after it. */
    @Test
    fun aTouchStopsTheScrollAndTheNextTapStartsItAgain() {
        compose.setContent { Shell() }
        val ids = nexus.compositeIds
        waitFor { isFirstShown(ids.first()) }
        pageDownTo(ids, ids[20])
        compose.mainClock.autoAdvance = false
        title().performClick()
        compose.mainClock.advanceTimeBy(64)
        list().performTouchInput {
            down(center)
            moveBy(Offset(0f, -viewConfiguration.touchSlop * 3))
        }
        compose.mainClock.advanceTimeBy(2_000)
        assertTrue("stopped", !isFirstShown(ids.first()))
        list().performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        title().performClick()
        waitFor { isFirstShown(ids.first()) }
    }

    @Test
    fun itScrollsTheSavedFeedThatIsShown() {
        // Its one post is taller than what this screen has for the list.
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 440.dp)) then DeviceConfigurationOverride.FontScale(2f)) { Shell() }
        }
        val saved = TestTags.homeFeedTab(ScriptedWrites.FEEDS.first().first)
        waitFor { exists(saved) }
        compose.onNodeWithTag(saved).performClick()
        val ids = nexus.listedIds(FeedFilter(FeedReach.ALL, tags = listOf("bitcoin")))
        waitFor { indexOf(ids.first()) == 0 }
        waitFor { isFirstShown(ids.first()) }
        list().performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertTrue("the feed is longer than the screen", !isFirstShown(ids.first()))
        title().performClick()
        waitFor { isFirstShown(ids.first()) }
    }

    @Test
    fun itIsAHeadingAndAButtonOfFullSizeAndHotsIsAHeadingAlone() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) { Shell() }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        val home = title().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).fetchSemanticsNode().config
        assertTrue(SemanticsProperties.Heading in home)
        assertEquals(listOf(context.getString(R.string.app_name)), home[SemanticsProperties.Text].map { it.text })
        assertEquals(Role.Button, home[SemanticsProperties.Role])
        assertEquals(context.getString(R.string.home_title_scroll_to_top), home[SemanticsActions.OnClick].label)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnUiThread { home[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        assertShownWhole(layouts.single())

        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        waitFor { exists(TestTags.SCREEN_HOT) && !exists(TestTags.SCREEN_HOME) }
        val hot = title().fetchSemanticsNode().config
        assertTrue(SemanticsProperties.Heading in hot)
        assertEquals(null, hot.getOrNull(SemanticsProperties.Role))
        assertEquals(null, hot.getOrNull(SemanticsActions.OnClick))
    }

    @Composable
    private fun Shell() = PubkyTheme { PubkyApp(container) }

    private fun title() = compose.onNodeWithTag(TestTags.TOP_BAR_TITLE)

    private fun list() = compose.onNodeWithTag(TestTags.HOME_LIST)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun indexOf(key: Any): Int =
        compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    /** As a reader scrolling down, which pages on. */
    private fun pageDownTo(ids: List<String>, target: String) {
        for (id in ids) {
            waitFor { indexOf(id) >= 0 }
            list().performScrollToKey(id)
            if (id == target) break
        }
        compose.waitForIdle()
    }

    /** At the very top, under the list's own padding. */
    private fun isFirstShown(id: String): Boolean {
        if (!exists(TestTags.postCard(id))) return false
        val top = list().getBoundsInRoot().top + 6.dp
        return abs((compose.onNodeWithTag(TestTags.postCard(id)).getBoundsInRoot().top - top).value) < 0.5f
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
