package app.pubky.search

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.Dp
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
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
import app.pubky.nexus.HotTimeframe
import app.pubky.profile.ProfileTab
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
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

/** Search on the debug build's synthetic Nexus: iOS's `SearchView` as a reader uses it. Debug-only, as `HomeFeedJourneyTest`. */
@RunWith(AndroidJUnit4::class)
class SearchJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "search-journey-${UUID.randomUUID()}")

    private fun nexus(latencyMillis: Long = 0) =
        SyntheticNexus(latencyMillis = latencyMillis, script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()))

    private fun container(nexus: SyntheticNexus) = AppContainer(syntheticHomeFeed(root, nexus, recentSearches = RecentSearchStore(root.resolve("searches"))))

    private fun show(nexus: SyntheticNexus) {
        val container = container(nexus)
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
    }

    private fun openSearch() {
        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        waitFor { exists(TestTags.SEARCH_FIELD) }
    }

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun aTagTappedInHotOpensSearchThereAndBackReturns() {
        val nexus = nexus()
        show(nexus)
        compose.onNodeWithTag(TestTags.TAB_HOT).performClick()
        waitFor { exists(TestTags.hotTagCard(1)) }
        val label = SyntheticHot.tags(null, HotTimeframe.THIS_MONTH)[0].label
        compose.onNodeWithTag(TestTags.hotTagCard(1)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.searchTag(label)) && !exists(TestTags.SCREEN_HOT) }
        compose.onNodeWithTag(TestTags.TAB_HOT).assertIsSelected()
        waitForTagged(nexus, label)
        assertTrue(exists(TestTags.searchPerson(SyntheticNexus.ADA.id)))

        // The person's own tags open Search with one of them, on top of all that.
        compose.onNodeWithTag(TestTags.searchPerson(SyntheticNexus.ADA.id)).performClick()
        waitFor { exists(TestTags.profileTab(ProfileTab.TAGGED.rawValue)) }
        compose.onNodeWithTag(TestTags.profileTab(ProfileTab.TAGGED.rawValue)).performScrollTo().performClick()
        waitFor { exists(TestTags.profileSearchTag("trait-01")) }
        compose.onNodeWithTag(TestTags.profileSearchTag("trait-01")).performClick()
        waitFor { exists(TestTags.searchTag("trait-01")) && !exists(TestTags.SCREEN_USER_PROFILE) }
        waitFor { exists(TestTags.searchPerson(SyntheticNexus.ADA.id)) }
        compose.onNodeWithTag(TestTags.SEARCH_BACK).performClick()
        waitFor { exists(TestTags.profileSearchTag("trait-01")) }
        compose.onNodeWithTag(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(TestTags.searchTag(label)) && !exists(TestTags.SCREEN_USER_PROFILE) }
        compose.onNodeWithTag(TestTags.SEARCH_BACK).performClick()
        waitFor { exists(TestTags.hotTagCard(1)) && !exists(TestTags.SEARCH_FIELD) }

        // The bottom bar's own Search is another, and a tag that was tapped is no search to remember.
        openSearch()
        waitFor { exists(TestTags.searchFoundTag(SyntheticHot.tags(null, HotTimeframe.ALL_TIME)[0].label)) }
        assertFalse(exists(TestTags.searchTag(label)) || exists(TestTags.searchRecent("#$label")))
    }

    @Test
    fun aTextFindsPostsOneOpensAndBackReturnsToThePlaceAndTheSearchIsRememberedUntilCleared() {
        val nexus = nexus()
        show(nexus)
        openSearch()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, context.getString(R.string.destination_search)))
        val text = "synthetic post"
        val ids = nexus.foundIds(text).take(10)
        type(text)
        waitFor { indexOf("post:" + ids[0]) >= 0 }
        assertTrue("in the order they were found", ids.map { indexOf("post:$it") }.zipWithNext().all { (one, next) -> next == one + 1 })
        compose.onNodeWithTag(TestTags.SEARCH_FIELD).performImeAction()
        waitFor { !exists(TestTags.SEARCH_SPINNER) && indexOf("post:" + ids[0]) >= 0 }

        val post = ids[4]
        scrollTo("post:$post")
        val top = topOf(TestTags.postCard(post))
        compose.onNodeWithTag(TestTags.postCard(post)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_SEARCH) }
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsSelected()
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.postCard(post)) && !exists(TestTags.SCREEN_POST) }
        compose.waitForIdle()
        assertEquals(top, topOf(TestTags.postCard(post)))
        assertEquals(text, typed())

        compose.onNodeWithTag(TestTags.SEARCH_CLEAR).performClick()
        waitFor { exists(TestTags.searchRecent(text)) }
        assertEquals("", typed())
        compose.onNodeWithTag(TestTags.searchRecent(text)).performClick()
        waitFor { indexOf("post:" + ids[0]) >= 0 }
        assertEquals(text, typed())
        compose.onNodeWithTag(TestTags.SEARCH_CLEAR).performClick()
        waitFor { exists(TestTags.SEARCH_CLEAR_RECENT) }
        compose.onNodeWithTag(TestTags.SEARCH_CLEAR_RECENT).performClick()
        waitFor { !exists(TestTags.searchRecent(text)) && !exists(TestTags.SEARCH_CLEAR_RECENT) }
    }

    @Test
    fun aTextBecomesATagAnotherIsSuggestedAndThePostsHaveBoth() {
        val nexus = nexus()
        show(nexus)
        openSearch()
        type("#Synthetic")
        compose.onNodeWithTag(TestTags.SEARCH_FIELD).performImeAction()
        waitForTagged(nexus, "synthetic")
        type("pub")
        waitFor { exists(TestTags.searchFoundTag("pubky")) }
        compose.onNodeWithTag(TestTags.searchFoundTag("pubky")).performClick()
        waitForTagged(nexus, "synthetic", "pubky")
        assertEquals("", typed())
        compose.onNodeWithTag(TestTags.searchRemoveTag("synthetic")).performScrollTo().performClick()
        waitForTagged(nexus, "pubky")
        compose.onNodeWithTag(TestTags.SEARCH_CLEAR).performClick()
        waitFor { exists(TestTags.searchRecent("#pubky")) && exists(TestTags.searchRecent("#synthetic")) }
        assertFalse(exists(TestTags.searchTag("pubky")))
    }

    /** The first search takes longer than the one typed after it. */
    @Test
    fun onlyTheNewestSearchesAnswerShows() {
        val latency = 200L
        val nexus = nexus(latency)
        show(nexus)
        openSearch()
        type(SyntheticNexus.SLOW_SEARCH)
        waitFor { nexus.requests.toList().any { "/v1/search/posts/" in it.url } }
        assertTrue(exists(TestTags.SEARCH_SPINNER))
        type("sample")
        waitFor { exists(TestTags.searchPerson(SyntheticNexus.BO.id)) }
        // Past the moment the older answer was due.
        val due = System.currentTimeMillis() + latency * SyntheticNexus.SLOW * 2
        waitFor { System.currentTimeMillis() > due }
        compose.waitForIdle()
        assertTrue(exists(TestTags.searchPerson(SyntheticNexus.BO.id)))
        assertFalse(exists(TestTags.searchPerson(SyntheticNexus.ADA.id)))
        // Left alone it finds someone, so the test would have seen them.
        type(SyntheticNexus.SLOW_SEARCH)
        waitFor { exists(TestTags.searchPerson(SyntheticNexus.ADA.id)) }
    }

    @Test
    fun aFailedSearchCanBeTriedAgainAndNothingFoundSaysSo() {
        val nexus = nexus()
        show(nexus)
        openSearch()
        nexus.script.searchesToFail.set(3)
        type("sample")
        waitFor { exists(TestTags.SEARCH.retry) }
        compose.onNodeWithTag(TestTags.SEARCH.retry).performClick()
        waitFor { exists(TestTags.searchPerson(SyntheticNexus.BO.id)) && !exists(TestTags.SEARCH.error) }
        type("nothing has this")
        waitFor { exists(TestTags.SEARCH.empty) }
    }

    /** Rotation as the app sees it: a new composition from saved state, over the navigation entry that lives on. */
    @Test
    fun aRecreationKeepsTheTagsTheTextAndThePlaceAndAsksForNothing() {
        val nexus = nexus()
        val container = container(nexus)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        openSearch()
        type("#$TOPIC")
        compose.onNodeWithTag(TestTags.SEARCH_FIELD).performImeAction()
        waitForTagged(nexus, TOPIC)
        type("pub")
        waitFor { exists(TestTags.searchFoundTag("pubky")) }
        val post = scrollToSecondPage(nexus)
        val top = topOf(TestTags.postCard(post))
        val requests = nexus.requests.size

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.postCard(post)) }
        compose.waitForIdle()
        assertEquals(top, topOf(TestTags.postCard(post)))
        assertTrue(exists(TestTags.searchTag(TOPIC)))
        assertEquals("pub", typed())
        assertEquals(requests, nexus.requests.size)
    }

    /** Process death as the screen sees it: a new holder over the saved state of the one before, and the screen's own saved state. */
    @Test
    fun aHolderRebuiltAfterProcessDeathReturnsToTheTextAndThePlace() {
        val nexus = nexus()
        val reader = checkNotNull(container(nexus).homeReader)
        val saved = SavedStateHandle()
        var holder = compose.runOnUiThread { SearchViewModel(reader, saved, RecentSearches()) }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { SearchScreen(holder, reader.viewer, openPost = {}, openProfile = {}) } }
        type("synthetic post")
        val ids = nexus.foundIds("synthetic post").take(10)
        waitFor { indexOf("post:" + ids[4]) >= 0 }
        scrollTo("post:" + ids[4])
        val top = topOf(TestTags.postCard(ids[4]))

        compose.runOnUiThread {
            holder = SearchViewModel(reader, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }), RecentSearches())
        }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.postCard(ids[4])) }
        compose.waitForIdle()
        assertEquals(top, topOf(TestTags.postCard(ids[4])))
        assertEquals("synthetic post", typed())
    }

    @Test
    fun aNarrowScreenWithLargeTextHoldsEverythingInTargetsLargeEnough() {
        val nexus = nexus()
        val container = container(nexus)
        val narrow = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)
        compose.setContent { DeviceConfigurationOverride(narrow) { WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container = container) } } } }
        openSearch()
        val offered = TestTags.searchFoundTag(SyntheticHot.tags(null, HotTimeframe.ALL_TIME)[0].label)
        waitFor { exists(offered) }
        assertIsATarget(offered)
        type("sample")
        waitFor { exists(TestTags.searchPerson(SyntheticNexus.BO.id)) }
        assertIsATarget(TestTags.SEARCH_FIELD)
        assertIsATarget(TestTags.SEARCH_CLEAR)
        compose.onNodeWithTag(TestTags.searchPerson(SyntheticNexus.BO.id)).performScrollTo()
        assertIsATarget(TestTags.searchPerson(SyntheticNexus.BO.id))
        compose.onNodeWithTag(TestTags.SEARCH_CLEAR).performClick()
        type("#synthetic")
        compose.onNodeWithTag(TestTags.SEARCH_FIELD).performImeAction()
        waitForTagged(nexus, "synthetic")
        compose.onNodeWithTag(TestTags.searchRemoveTag("synthetic")).performScrollTo()
        assertIsATarget(TestTags.searchRemoveTag("synthetic"))
        assertIsATarget(TestTags.SEARCH_CLEAR)
    }

    // Helpers

    private fun type(text: String) = compose.onNodeWithTag(TestTags.SEARCH_FIELD).performTextReplacement(text)

    private fun typed(): String? = compose.onNodeWithTag(TestTags.SEARCH_FIELD).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    private fun tagged(nexus: SyntheticNexus, vararg labels: String) = nexus.listedIds(FeedFilter(reach = FeedReach.ALL, tags = labels.toList()))

    /** Until the chips are [labels] and the first posts those with all of them. */
    private fun waitForTagged(nexus: SyntheticNexus, vararg labels: String) {
        val ids = tagged(nexus, *labels).take(3)
        assertTrue("there are some", ids.isNotEmpty())
        waitFor {
            val first = indexOf("post:" + ids[0])
            labels.all { exists(TestTags.searchTag(it)) } && first >= 0 && ids.indices.all { indexOf("post:" + ids[it]) == first + it }
        }
    }

    /** Page by page, as a reader scrolls. */
    private fun scrollToSecondPage(nexus: SyntheticNexus): String {
        val ids = tagged(nexus, TOPIC)
        for (id in ids.take(SyntheticNexus.PAGE + 3)) {
            waitFor { indexOf("post:$id") >= 0 }
            scrollTo("post:$id")
        }
        return ids[SyntheticNexus.PAGE + 2]
    }

    private fun scrollTo(key: String) {
        compose.onNodeWithTag(TestTags.SEARCH.list).performScrollToKey(key)
        compose.waitForIdle()
    }

    private fun topOf(tag: String): Dp = compose.onNodeWithTag(tag).getBoundsInRoot().top

    private fun assertIsATarget(tag: String) {
        val bounds = compose.onNodeWithTag(tag).getBoundsInRoot()
        assertTrue("$tag $bounds", bounds.height >= 47.5.dp && bounds.width >= 47.5.dp && bounds.left >= 0.dp && bounds.right <= 320.5.dp)
    }

    private fun indexOf(key: String): Int =
        compose.onAllNodesWithTag(TestTags.SEARCH.list).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        /** One that every post carries, so that there is a second page. */
        const val TOPIC = "topic-08"
    }
}
