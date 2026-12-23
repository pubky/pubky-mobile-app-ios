package app.pubky.feeds

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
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
import app.pubky.nexus.FeedSort
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Home's tabs over the synthetic Nexus and the two saved feeds of [ScriptedWrites]: iOS's `HomeFeedTabsUITests`. */
@RunWith(AndroidJUnit4::class)
class SavedFeedsJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "saved-feeds-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()))
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container = AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, savedFeeds = writes.savedFeeds(scope)))

    private val bitcoin = ScriptedWrites.FEEDS.first().first
    private val pubky = ScriptedWrites.FEEDS.last().first
    private val bitcoinFilter = FeedFilter(FeedReach.ALL, tags = listOf("bitcoin"))

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aSavedFeedListsItsPostsAndLeavesTheDrawersFilterForItsOwnTab() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Shell() }
        waitFor { exists(TestTags.homeFeedTab(pubky)) }
        waitForList(FeedFilter())
        drawerTab().assertIsSelected().assertTextEquals(context.getString(R.string.filter_reach_network))

        tab(bitcoin).performClick()
        waitForList(bitcoinFilter)
        tab(bitcoin).assertIsSelected().assertTextEquals("Bitcoin")
        drawerTab().assertIsNotSelected()
        // Rotation, as the app sees it.
        restoration.emulateSavedInstanceStateRestore()
        waitForList(bitcoinFilter)
        tab(bitcoin).assertIsSelected()

        node(TestTags.HOME_FILTERS_BUTTON).performClick()
        waitFor { exists(TestTags.FILTER_DRAWER) }
        node(TestTags.filterOption("reach", FeedReach.NETWORK.rawValue)).assertIsSelected()
        node(TestTags.filterOption("reach", FeedReach.FOLLOWING.rawValue)).performClick()
        waitForList(FeedFilter(FeedReach.FOLLOWING))
        drawerTab().assertIsSelected().assertTextEquals(context.getString(R.string.filter_reach_following))
        tab(bitcoin).assertIsNotSelected()
    }

    @Test
    fun onANarrowPhoneWithLargeTextTheTabsScrollWholeAndBigEnoughToPress() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) { Shell() }
        }
        waitFor { exists(TestTags.homeFeedTab(pubky)) }
        for (tag in listOf(TestTags.HOME_DRAWER_TAB, TestTags.homeFeedTab(bitcoin), TestTags.homeFeedTab(pubky))) {
            node(tag).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            assertEquals(Role.Tab, node(tag).fetchSemanticsNode().config[SemanticsProperties.Role])
        }
        tab(pubky).performScrollTo().performClick()
        waitForList(FeedFilter(FeedReach.FOLLOWING, FeedSort.POPULARITY, tags = listOf("pubky")))
        tab(pubky).assertIsSelected().assertIsDisplayed()
        // The strip brings the chosen tab back into view.
        drawerTab().performScrollTo().performClick()
        waitForList(FeedFilter())
        drawerTab().assertIsSelected().assertIsDisplayed()
    }

    @Composable
    private fun Shell() = PubkyTheme { PubkyApp(container) }

    private fun tab(id: String) = node(TestTags.homeFeedTab(id))

    private fun drawerTab() = node(TestTags.HOME_DRAWER_TAB)

    /** Until Home lists exactly [filter]'s first page, in order. */
    private fun waitForList(filter: FeedFilter) {
        val ids = nexus.listedIds(filter).take(SyntheticNexus.PAGE)
        check(ids.isNotEmpty())
        waitFor { ids.indices.all { indexOf(ids[it]) == it } }
    }

    private fun indexOf(id: String): Int =
        compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(id) ?: -1

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
