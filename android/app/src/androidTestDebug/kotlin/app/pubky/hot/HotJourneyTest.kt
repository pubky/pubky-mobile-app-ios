package app.pubky.hot

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticHot
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.FeedReach
import app.pubky.nexus.HotFilter
import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.NexusHotTag
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Hot on the debug build's synthetic Nexus: iOS's `HotView` as a reader uses it. Debug-only, as `HomeFeedJourneyTest`. */
@RunWith(AndroidJUnit4::class)
class HotJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "hot-journey-${UUID.randomUUID()}")

    private fun nexus(latencyMillis: Long = 0) = SyntheticNexus(
        latencyMillis = latencyMillis,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()),
        withProtected = true,
    )

    private fun container(nexus: SyntheticNexus) = AppContainer(syntheticHomeFeed(cacheRoot, nexus))

    @After
    fun cleanUp() {
        cacheRoot.deleteRecursively()
    }

    @Test
    fun everyTabFollowsTheFilterAndAFailureCanBeTriedAgain() {
        val nexus = nexus()
        val container = container(nexus)
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        nexus.script.hotToFail.set(2)
        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        waitFor { exists(TestTags.HOT_TAGS.retry) }
        compose.onNodeWithTag(TestTags.SCREEN_HOT).assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, context.getString(R.string.destination_hot)))
        compose.onNodeWithTag(TestTags.HOT_TAGS.retry).performClick()
        waitForTags(HotFilter())
        val all = SyntheticHot.tags(null, HotTimeframe.THIS_MONTH)
        compose.onNodeWithTag(TestTags.hotTagCard(1)).assertContentDescriptionEquals("1. ${all[0].label}, ${all[0].taggedCount} posts this month.")
        compose.onNodeWithTag(TestTags.HOT_TAGS.list).performScrollToNode(hasTestTag(TestTags.tagChip(all[39].label)))
        compose.onNodeWithTag(TestTags.tagChip(all[39].label)).performScrollTo().assertIsDisplayed()
        assertTrue("no more than Hot asks for", !exists(TestTags.tagChip(all[40].label)))

        choose("reach" to FeedReach.FOLLOWING.rawValue, "timeframe" to HotTimeframe.THIS_WEEK.wire)
        val following = HotFilter(FeedReach.FOLLOWING, HotTimeframe.THIS_WEEK)
        waitForTags(following)

        tab(HotSection.USERS)
        waitForPeople(following)
        tab(HotSection.POSTS)
        waitForPosts(following, nexus)

        // Nothing is hot among friends today, but their popular posts are of all time.
        choose("reach" to FeedReach.FRIENDS.rawValue, "timeframe" to HotTimeframe.TODAY.wire)
        waitForPosts(HotFilter(FeedReach.FRIENDS, HotTimeframe.TODAY), nexus)
        tab(HotSection.TAGS)
        waitFor { exists(TestTags.HOT_TAGS.empty) }
        tab(HotSection.USERS)
        waitFor { exists(TestTags.HOT_USERS.empty) }
    }

    /** What is hot of all time takes longer than today's, which is chosen after it. */
    @Test
    fun onlyTheNewestFiltersAnswerShows() {
        val nexus = nexus(latencyMillis = 200)
        val container = container(nexus)
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        waitForTags(HotFilter())
        choose("timeframe" to HotTimeframe.ALL_TIME.wire, "timeframe" to HotTimeframe.TODAY.wire)
        val today = HotFilter(timeframe = HotTimeframe.TODAY)
        waitForTags(today)
        // Past the moment the older answer was due.
        val due = System.currentTimeMillis() + 200L * SyntheticNexus.SLOW
        waitFor { System.currentTimeMillis() > due }
        waitForTags(today)
        tab(HotSection.USERS)
        waitForPeople(today)
    }

    @Test
    fun aPostAndPeopleOpenOnHotAndBackReturnsToThePlace() {
        val nexus = nexus()
        val container = container(nexus)
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        waitForTags(HotFilter())

        // One of the people on a tag's card, then a card of Users.
        compose.onNodeWithTag(TestTags.hotTagger("synthetic", SyntheticNexus.BO.id)).performClick()
        waitFor { exists(TestTags.SCREEN_USER_PROFILE) && !exists(TestTags.SCREEN_HOT) }
        compose.onNodeWithTag(TestTags.TAB_HOT).assertIsSelected()
        compose.onNodeWithTag(TestTags.PROFILE_BACK).performClick()
        waitForTags(HotFilter())
        tab(HotSection.USERS)
        val person = SyntheticHot.people(null, HotTimeframe.THIS_MONTH)[6].id
        compose.onNodeWithTag(TestTags.HOT_USERS.list).performScrollToKey(person)
        compose.waitForIdle()
        val top = compose.onNodeWithTag(TestTags.userCard(person)).getBoundsInRoot().top
        compose.onNodeWithTag(TestTags.userCard(person)).performClick()
        waitFor { exists(TestTags.SCREEN_USER_PROFILE) && !exists(TestTags.SCREEN_HOT) }
        compose.onNodeWithTag(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(TestTags.userCard(person)) && !exists(TestTags.SCREEN_USER_PROFILE) }
        compose.waitForIdle()
        assertEquals(top, compose.onNodeWithTag(TestTags.userCard(person)).getBoundsInRoot().top)

        // A post of the second page, whose text is one plain line.
        tab(HotSection.POSTS)
        val ids = nexus.listedIds(HotFilter().postsFilter).filterNot { it.startsWith(SyntheticNexus.MO.id) }
        val post = ids.withIndex().first { (index, id) -> index > 12 && id.substringAfter("SYNTHETIC").toInt() in 19..SyntheticNexus.POST_COUNT && nexus.filesOf(id).isEmpty() }.value
        for (id in ids) {
            waitFor { indexOf(TestTags.HOT_POSTS.list, id) >= 0 }
            compose.onNodeWithTag(TestTags.HOT_POSTS.list).performScrollToKey(id)
            if (id == post) break
        }
        compose.waitForIdle()
        val postTop = compose.onNodeWithTag(TestTags.postCard(post)).getBoundsInRoot().top
        compose.onNodeWithTag(TestTags.postCard(post)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOT) }

        // Home is as it was meanwhile, and Hot is found with the post open.
        compose.onNodeWithTag(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.HOME_LIST) }
        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        waitFor { exists(TestTags.SCREEN_POST) }
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.postCard(post)) && !exists(TestTags.SCREEN_POST) }
        compose.waitForIdle()
        assertEquals(postTop, compose.onNodeWithTag(TestTags.postCard(post)).getBoundsInRoot().top)
        compose.onNodeWithTag(TestTags.hotTab(HotSection.POSTS.rawValue)).assertIsSelected()
    }

    /** Rotation as the app sees it: a new composition from saved state, over the navigation entry that lives on. */
    @Test
    fun aRecreationKeepsTheTabTheFilterTheOpenDrawerAndThePlaceAndAsksForNothing() {
        val nexus = nexus()
        val container = container(nexus)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        waitForTags(HotFilter())
        tab(HotSection.USERS)
        choose("timeframe" to HotTimeframe.THIS_WEEK.wire, close = false)
        val filter = HotFilter(timeframe = HotTimeframe.THIS_WEEK)
        waitForPeople(filter)
        val person = SyntheticHot.people(null, HotTimeframe.THIS_WEEK)[5].id
        compose.onNodeWithTag(TestTags.HOT_USERS.list).performScrollToKey(person)
        compose.waitForIdle()
        val top = compose.onNodeWithTag(TestTags.userCard(person)).getBoundsInRoot().top
        val requests = nexus.requests.size

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.FILTER_DRAWER) && exists(TestTags.userCard(person)) }
        compose.onNodeWithTag(TestTags.filterOption("timeframe", HotTimeframe.THIS_WEEK.wire)).assertIsSelected()
        compose.onNodeWithTag(TestTags.filterOption("timeframe", HotTimeframe.THIS_MONTH.wire)).assertIsNotSelected()
        compose.onNodeWithTag(TestTags.FILTER_DRAWER).performSemanticsAction(SemanticsActions.Dismiss)
        waitFor { !exists(TestTags.FILTER_DRAWER) }
        assertEquals(top, compose.onNodeWithTag(TestTags.userCard(person)).getBoundsInRoot().top)
        assertEquals(requests, nexus.requests.size)
    }

    /** Process death as the screen sees it: a new holder over the saved state of the one before, and the screen's own saved state. */
    @Test
    fun aHolderRebuiltAfterProcessDeathReturnsToTheTabTheFilterAndThePlace() {
        val nexus = nexus()
        val reader = checkNotNull(container(nexus).homeReader)
        val saved = SavedStateHandle()
        var holder = compose.runOnUiThread { HotViewModel(reader, saved) }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { HotScreen(holder, reader.viewer, openPost = {}, openProfile = {}, openTag = null) } }
        waitForTags(HotFilter())
        tab(HotSection.USERS)
        choose("timeframe" to HotTimeframe.THIS_WEEK.wire)
        waitForPeople(HotFilter(timeframe = HotTimeframe.THIS_WEEK))
        val person = SyntheticHot.people(null, HotTimeframe.THIS_WEEK)[5].id
        compose.onNodeWithTag(TestTags.HOT_USERS.list).performScrollToKey(person)
        compose.waitForIdle()
        val top = compose.onNodeWithTag(TestTags.userCard(person)).getBoundsInRoot().top

        compose.runOnUiThread { holder = HotViewModel(reader, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })) }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.userCard(person)) }
        compose.waitForIdle()
        assertEquals(top, compose.onNodeWithTag(TestTags.userCard(person)).getBoundsInRoot().top)
        compose.onNodeWithTag(TestTags.hotTab(HotSection.USERS.rawValue)).assertIsSelected()
    }

    @Test
    fun aNarrowScreenWithLargeTextHoldsEverythingInTargetsLargeEnough() {
        val nexus = nexus()
        val container = container(nexus)
        val narrow = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)
        compose.setContent { DeviceConfigurationOverride(narrow) { PubkyTheme { PubkyApp(container = container) } } }
        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        // Not all three cards fit: the list holds the ones in sight.
        waitFor { exists(TestTags.hotTagCard(1)) }
        for (section in HotSection.entries) {
            val bounds = compose.onNodeWithTag(TestTags.hotTab(section.rawValue)).getBoundsInRoot()
            assertTrue("$section $bounds", bounds.height >= 48.dp && bounds.width >= 48.dp)
        }
        // Each card can be scrolled to, with its people within the screen.
        val featured = SyntheticHot.tags(null, HotTimeframe.THIS_MONTH).take(3)
        for ((index, pubky) in featured.flatMapIndexed { index, tag -> tag.taggersId.map { index to it } }) {
            val target = TestTags.hotTagger(featured[index].label, pubky)
            compose.onNodeWithTag(TestTags.HOT_TAGS.list).performScrollToNode(hasTestTag(TestTags.hotTagCard(index + 1)))
            compose.onNodeWithTag(target).performScrollTo()
            val bounds = compose.onNodeWithTag(target).getBoundsInRoot()
            assertTrue("$bounds", bounds.height >= 47.5.dp && bounds.width >= 47.5.dp && bounds.left >= 0.dp && bounds.right <= 320.dp)
            val config = compose.onNodeWithTag(target).fetchSemanticsNode().config
            assertEquals(Role.Button, config[SemanticsProperties.Role])
        }
        tab(HotSection.USERS)
        waitForPeople(HotFilter())
        tab(HotSection.POSTS)
        waitForPosts(HotFilter(), nexus)
    }

    // Helpers

    private fun tab(section: HotSection) {
        compose.onNodeWithTag(TestTags.hotTab(section.rawValue)).performClick()
        compose.waitForIdle()
    }

    private fun choose(vararg options: Pair<String, String>, close: Boolean = true) {
        compose.onNodeWithTag(TestTags.HOT_FILTERS_BUTTON).performClick()
        waitFor { exists(TestTags.FILTER_DRAWER) }
        for ((section, value) in options) {
            compose.onNodeWithTag(TestTags.filterOption(section, value)).performScrollTo().performClick()
            compose.waitForIdle()
        }
        if (!close) return
        compose.onNodeWithTag(TestTags.FILTER_DRAWER).performSemanticsAction(SemanticsActions.Dismiss)
        waitFor { !exists(TestTags.FILTER_DRAWER) }
    }

    /** Until the cards are those of [filter], which their counts tell from another timeframe's. */
    private fun waitForTags(filter: HotFilter) {
        val featured: List<NexusHotTag> = SyntheticHot.tags(reachOf(filter), filter.timeframe).take(3)
        waitFor {
            featured.withIndex().all { (index, tag) ->
                val said = compose.onAllNodesWithTag(TestTags.hotTagCard(index + 1)).fetchSemanticsNodes().singleOrNull()
                    ?.config?.get(SemanticsProperties.ContentDescription)?.first().orEmpty()
                said.startsWith("${index + 1}. ${tag.label}, ${tag.taggedCount} ")
            }
        }
    }

    private fun waitForPeople(filter: HotFilter) {
        val ids = SyntheticHot.people(reachOf(filter), filter.timeframe).take(10).map { it.id }
        waitFor { ids.indices.all { indexOf(TestTags.HOT_USERS.list, ids[it]) == it } }
    }

    private fun waitForPosts(filter: HotFilter, nexus: SyntheticNexus) {
        val ids = nexus.listedIds(filter.postsFilter).take(SyntheticNexus.PAGE).filterNot { it.startsWith(SyntheticNexus.MO.id) }
        waitFor { ids.indices.all { indexOf(TestTags.HOT_POSTS.list, ids[it]) == it } }
    }

    private fun reachOf(filter: HotFilter): String? = filter.reach.source.wire.takeIf { it != "all" }

    private fun indexOf(list: String, key: String): Int =
        compose.onAllNodesWithTag(list).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
