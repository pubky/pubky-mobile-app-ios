package app.pubky.feeds

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.FeedReach
import app.pubky.ui.TestTags
import app.pubky.ui.tapInPlace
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

/** Creating, editing and deleting a saved feed over the synthetic Nexus and [ScriptedWrites], with the real crate: iOS's `CustomFeedWritesUITests`. */
@RunWith(AndroidJUnit4::class)
class SavedFeedWritesJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "saved-feed-writes-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()))
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container = AppContainer(
        syntheticHomeFeed(
            root, nexus,
            login = writes.login,
            composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope),
            savedFeeds = writes.savedFeeds(scope),
        ),
    )
    private val saved get() = checkNotNull(checkNotNull(container.feed(context)).savedFeeds)
    private val feeds get() = saved.state.value.feeds
    private val bitcoin = ScriptedWrites.FEEDS.first().first
    private val pubky = ScriptedWrites.FEEDS.last().first

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aFeedIsCreatedAfterAFailureThenRenamedAndDeleted() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container) } }
        waitFor { exists(TestTags.homeFeedTab(pubky)) }
        node(TestTags.HOME_FEED_CREATE).performScrollTo().performClick()
        waitFor { exists(TestTags.FEED_FORM) }
        node(TestTags.FEED_SAVE).assertIsNotEnabled()
        node(TestTags.FEED_NAME).performScrollTo().performTextInput("Pubky news")
        node(TestTags.FEED_TAG_FIELD).performScrollTo().performTextInput("Pubky")
        node(TestTags.FEED_TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.feedTag("pubky")) }

        // Refused: the form stays with what is in it, also in a rebuilt activity.
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        node(TestTags.FEED_SAVE).assertIsEnabled()
        compose.tapInPlace(TestTags.FEED_SAVE, scrollTo = true)
        waitFor { exists(TestTags.FEED_ERROR) }
        node(TestTags.FEED_ERROR).assertTextEquals(context.getString(R.string.feed_create_failed))
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.FEED_FORM) }
        node(TestTags.FEED_NAME).assertTextEquals("Pubky news")
        assertEquals(listOf(bitcoin, pubky), feeds.map { it.id })

        compose.tapInPlace(TestTags.FEED_SAVE, scrollTo = true)
        waitForNotice(R.string.feed_created)
        val created = feeds.last()
        assertEquals(listOf("pubky"), created.config.tags)
        node(TestTags.homeFeedTab(created.id)).assertIsSelected().assertTextEquals("Pubky news")
        waitForList(created)

        node(TestTags.HOME_FEED_EDIT).performScrollTo().performClick()
        waitFor { exists(TestTags.FEED_FORM) }
        node(TestTags.FEED_NAME).performTextReplacement("News")
        compose.tapInPlace(TestTags.FEED_SAVE, scrollTo = true)
        waitForNotice(R.string.feed_updated)
        node(TestTags.homeFeedTab(created.id)).assertIsSelected().assertTextEquals("News")

        node(TestTags.HOME_FEED_EDIT).performScrollTo().performClick()
        waitFor { exists(TestTags.FEED_FORM) }
        compose.tapInPlace(TestTags.FEED_DELETE, scrollTo = true)
        waitForNotice(R.string.feed_deleted)
        waitFor { !exists(TestTags.homeFeedTab(created.id)) }
        node(TestTags.HOME_DRAWER_TAB).assertIsSelected()
        assertEquals(false, exists(TestTags.HOME_FEED_EDIT))
    }

    /** The form without its window, which would not take the test's size. */
    @Test
    fun onANarrowPhoneWithLargeTextEverythingCanBeReachedAndPressedAndSaysWhatItIs() {
        compose.runOnUiThread { saved.onAppear() }
        waitFor { feeds.size == 2 }
        val feed = feeds.first()
        compose.runOnUiThread { saved.edit(feed) }
        val form = checkNotNull(saved.form)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme {
                    Column {
                        FeedTabsBar(FeedReach.NETWORK, feeds, feed.id, edit = {}, select = {})
                        FeedFormContent(form, close = {})
                    }
                }
            }
        }
        node(TestTags.HOME_FEED_EDIT).assertContentDescriptionEquals(context.getString(R.string.feed_a11y_edit, feed.name))
        node(TestTags.HOME_FEED_CREATE).assertContentDescriptionEquals(context.getString(R.string.feed_a11y_create))
        node(TestTags.FEED_NAME).assertContentDescriptionEquals(context.getString(R.string.feed_name))
        val menus = listOf("reach", "sort", "layout", "content").map(TestTags::feedMenu)
        val controls = listOf(TestTags.HOME_FEED_EDIT, TestTags.HOME_FEED_CREATE, TestTags.FEED_NAME) + menus +
            listOf(TestTags.feedTag("bitcoin"), TestTags.FEED_TAG_FIELD, TestTags.FEED_DELETE, TestTags.FEED_SAVE)
        for (tag in controls) node(tag).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)

        node(TestTags.feedMenu("layout")).performScrollTo().assertContentDescriptionEquals(context.getString(R.string.feed_layout)).performClick()
        waitFor { exists(TestTags.feedOption("layout", "visual")) }
        node(TestTags.feedOption("layout", "columns")).assertIsSelected()
        node(TestTags.feedOption("layout", "visual")).performScrollTo().performClick()
        waitFor { !exists(TestTags.feedOption("layout", "visual")) }
        val state = node(TestTags.feedMenu("layout")).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertEquals(context.getString(R.string.feed_layout_visual), state)
        node(TestTags.feedTag("bitcoin")).performScrollTo().performClick()
        waitFor { !exists(TestTags.feedTag("bitcoin")) }
        node(TestTags.FEED_SAVE).assertIsNotEnabled()
    }

    private fun waitForNotice(message: Int) {
        val words = hasText(context.getString(message)) and hasAnyAncestor(hasTestTag(TestTags.PUBLISH_NOTICE))
        waitFor { !exists(TestTags.FEED_FORM) && compose.onAllNodes(words, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Until Home lists exactly the first page of [feed], in order. */
    private fun waitForList(feed: CustomFeed) {
        val ids = nexus.listedIds(feed.filter).take(SyntheticNexus.PAGE)
        check(ids.isNotEmpty())
        waitFor { ids.indices.all { indexOf(ids[it]) == it } }
    }

    private fun indexOf(id: String): Int =
        compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(id) ?: -1

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
