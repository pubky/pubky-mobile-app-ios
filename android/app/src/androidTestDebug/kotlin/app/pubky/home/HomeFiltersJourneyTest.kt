package app.pubky.home

import android.view.KeyEvent
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertLeftPositionInRootIsEqualTo
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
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

/** Home's filter drawer on the debug build's synthetic Nexus: iOS's `FilterDrawerView` as a reader uses it. */
@RunWith(AndroidJUnit4::class)
class HomeFiltersJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val cacheRoot = File(context.cacheDir, "home-filters-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()),
    )
    private val container by lazy { AppContainer(syntheticHomeFeed(cacheRoot, nexus)) }

    @After
    fun cleanUp() {
        instrumentation.setInTouchMode(true)
        cacheRoot.deleteRecursively()
    }

    @Test
    fun choosingReachSortAndContentListsEachAndAPostOpenedFromItReturnsToTheSamePlace() {
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        waitForList(FeedFilter())

        // Each choice applies at once, under the open drawer.
        openDrawer()
        choose("reach", FeedReach.FOLLOWING.rawValue)
        waitForList(FeedFilter(reach = FeedReach.FOLLOWING))
        choose("content", FeedKind.IMAGES.rawValue)
        waitForList(FeedFilter(reach = FeedReach.FOLLOWING, kind = FeedKind.IMAGES))
        choose("reach", FeedReach.ME.rawValue)
        waitFor { exists(TestTags.HOME_EMPTY) }

        // The next one fails once.
        nexus.script.filtersToFail.set(1)
        choose("reach", FeedReach.ALL.rawValue)
        waitFor { exists(TestTags.HOME_RETRY) }
        // A tap beside the drawer closes it.
        compose.onNodeWithTag(TestTags.FILTER_SCRIM).performTouchInput { click(Offset(right - 8.dp.toPx(), centerY)) }
        waitFor { !exists(TestTags.FILTER_DRAWER) }
        compose.onNodeWithTag(TestTags.HOME_RETRY).performClick()
        waitForList(FeedFilter(reach = FeedReach.ALL, kind = FeedKind.IMAGES))

        openDrawer()
        choose("content", FeedKind.ALL.rawValue)
        choose("sort", FeedSort.POPULARITY.rawValue)
        val popular = FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY)
        waitForList(popular)
        pressBack()
        waitFor { !exists(TestTags.FILTER_DRAWER) }
        compose.onNodeWithTag(TestTags.SCREEN_HOME).assertIsDisplayed()

        // Down to the second page, to a post whose text is plain and that has no media: a tap in the middle of a card can land
        // on a link, or on a picture, which opens the viewer.
        val ids = nexus.listedIds(popular)
        val target = ids.withIndex().first { (index, id) -> index > 10 && id.substringAfter("SYNTHETIC").toInt() in PLAIN && nexus.filesOf(id).isEmpty() }.value
        for (id in ids) {
            waitFor { indexOf(id) >= 0 }
            compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(id)
            if (id == target) break
        }
        compose.waitForIdle()
        val top = card(target).getBoundsInRoot().top
        card(target).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) }
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.postCard(target)) && !exists(TestTags.SCREEN_POST) }
        compose.waitForIdle()
        assertEquals(top, card(target).getBoundsInRoot().top)
    }

    /** Two taps can land before the drawer is drawn again: the second must not undo the first. */
    @Test
    fun twoChoicesBeforeTheDrawerIsDrawnAgainBothApply() {
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        waitForList(FeedFilter())
        openDrawer()
        val taps = listOf(option("reach", FeedReach.FOLLOWING.rawValue), option("sort", FeedSort.POPULARITY.rawValue))
            .map { checkNotNull(it.fetchSemanticsNode().config[SemanticsActions.OnClick].action) }
        // In one go on the main thread, so nothing is recomposed in between.
        compose.runOnUiThread { taps.forEach { it() } }

        waitForList(FeedFilter(reach = FeedReach.FOLLOWING, sort = FeedSort.POPULARITY))
        option("reach", FeedReach.FOLLOWING.rawValue).assertIsSelected()
        option("sort", FeedSort.POPULARITY.rawValue).assertIsSelected()
    }

    @Test
    fun anotherFilterStartsFromItsTopAndSoDoesOneAlreadyCached() {
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        val recent = FeedFilter()
        val popular = FeedFilter(sort = FeedSort.POPULARITY)
        waitForList(recent)
        openDrawer()

        scrollWellDown(recent)
        choose("sort", FeedSort.POPULARITY.rawValue)
        waitForList(popular)
        assertAtTheTop(popular)

        scrollWellDown(popular)
        val firstPages = firstPageRequests()
        choose("sort", FeedSort.RECENT.rawValue)
        waitForList(recent)
        assertAtTheTop(recent)
        assertEquals("shown from the cache", firstPages, firstPageRequests())
    }

    @Test
    fun aSwipeClosesTheDrawerOnlyPastAThirdOfItsWidth() = swipesAcrossAThird(fontScale = 1f, width = 256.dp)

    @Test
    fun aSwipeClosesTheWiderDrawerOfLargeFontsOnlyPastAThirdOfItsWidth() = swipesAcrossAThird(fontScale = 2f, width = 360.dp)

    private fun swipesAcrossAThird(fontScale: Float, width: Dp) {
        var closed = 0
        val open = MutableTransitionState(true)
        compose.setContent {
            val sized = DeviceConfigurationOverride.ForcedSize(DpSize(640.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(fontScale)
            DeviceConfigurationOverride(sized) {
                PubkyTheme { DrawerContent(open, FeedFilter(), change = {}, close = { closed += 1 }) }
            }
        }
        val drawer = compose.onNodeWithTag(TestTags.FILTER_DRAWER).assertWidthIsEqualTo(width)
        // The drag starts once the finger has gone the touch slop.
        fun swipe(distance: Dp) {
            drawer.performTouchInput {
                down(center)
                moveBy(Offset(-viewConfiguration.touchSlop - distance.toPx(), 0f))
                up()
            }
            compose.waitForIdle()
        }

        swipe(width / 3 - 4.dp)
        assertEquals("just short of a third", 0, compose.runOnIdle { closed })
        drawer.assertLeftPositionInRootIsEqualTo(0.dp)
        swipe(width / 3 + 4.dp)
        assertEquals("just past it", 1, compose.runOnIdle { closed })
    }

    /** Rotation as the app sees it: a new composition from saved state, over the navigation entry that lives on. */
    @Test
    fun aRecreationKeepsTheFilterTheOpenDrawerAndThePlaceAndAsksForNothing() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        waitForList(FeedFilter())
        openDrawer()
        choose("sort", FeedSort.POPULARITY.rawValue)
        val popular = FeedFilter(sort = FeedSort.POPULARITY)
        waitForList(popular)
        val reading = nexus.listedIds(popular)[3]
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(reading)
        compose.waitForIdle()
        val top = card(reading).getBoundsInRoot().top
        val requests = nexus.requests.size

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.FILTER_DRAWER) && exists(TestTags.postCard(reading)) }
        option("sort", FeedSort.POPULARITY.rawValue).assertIsSelected()
        compose.onNodeWithTag(TestTags.FILTER_DRAWER).performSemanticsAction(SemanticsActions.Dismiss)
        waitFor { !exists(TestTags.FILTER_DRAWER) }
        assertEquals(top, card(reading).getBoundsInRoot().top)
        assertEquals(requests, nexus.requests.size)
    }

    @Test
    fun theButtonAndEveryOptionSayWhatTheyAreAndTheFocusGoesInAndBack() {
        // A button takes the focus only where a keyboard is in use, so not in touch mode.
        lateinit var input: InputModeManager
        instrumentation.setInTouchMode(false)
        compose.setContent {
            input = LocalInputModeManager.current
            PubkyTheme { PubkyApp(container = container) }
        }
        waitForList(FeedFilter())
        waitFor { compose.runOnIdle { input.inputMode } == InputMode.Keyboard }
        val button = compose.onNodeWithTag(TestTags.HOME_FILTERS_BUTTON)
        button.assertContentDescriptionEquals(context.getString(R.string.home_filters))
            .assertTouchHeightIsEqualTo(48.dp).assertTouchWidthIsEqualTo(48.dp)
        val config = button.fetchSemanticsNode().config
        assertEquals(Role.Button, config[SemanticsProperties.Role])
        assertEquals(context.getString(R.string.home_filters_open), config[SemanticsActions.OnClick].label)

        button.performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.FILTER_DRAWER) }
        compose.waitForIdle()
        compose.onNodeWithTag(TestTags.filterSection("reach")).assertIsFocused()
        val chosen = setOf(FeedReach.NETWORK, FeedSort.RECENT, FeedKind.ALL)
        val sections = mapOf(
            "reach" to FeedReach.entries.associateWith { it.rawValue },
            "sort" to FeedSort.entries.associateWith { it.rawValue },
            "content" to FeedKind.entries.associateWith { it.rawValue },
        )
        for ((section, options) in sections) {
            val title = compose.onNodeWithTag(TestTags.filterSection(section)).fetchSemanticsNode().config
            assertTrue(section, SemanticsProperties.Heading in title)
            for ((value, rawValue) in options) {
                val option = option(section, rawValue).assertHeightIsAtLeast(48.dp)
                if (value in chosen) option.assertIsSelected() else option.assertIsNotSelected()
                assertEquals(rawValue, Role.RadioButton, option.fetchSemanticsNode().config[SemanticsProperties.Role])
            }
        }

        compose.onNodeWithTag(TestTags.FILTER_DRAWER).performSemanticsAction(SemanticsActions.Dismiss)
        waitFor { !exists(TestTags.FILTER_DRAWER) }
        compose.waitForIdle()
        button.assertIsFocused()
    }

    @Test
    fun theLastOptionCanBeReachedInLandscapeAtTwiceTheFontSize() {
        var chosen = FeedFilter()
        val open = MutableTransitionState(true)
        compose.setContent {
            val shortAndLarge = DeviceConfigurationOverride.ForcedSize(DpSize(640.dp, 320.dp)) then DeviceConfigurationOverride.FontScale(2f)
            DeviceConfigurationOverride(shortAndLarge) {
                PubkyTheme { DrawerContent(open, FeedFilter(), change = { chosen = it(chosen) }, close = {}) }
            }
        }
        choose("content", FeedKind.FILES.rawValue)
        assertEquals(FeedFilter(kind = FeedKind.FILES), compose.runOnIdle { chosen })
    }

    @Test
    fun whatScrollsInTheDrawerStaysBelowTheStatusBar() {
        val statusBar = 60
        val open = MutableTransitionState(true)
        val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusBar, 0, 0)).build()
        compose.setContent {
            val short = DeviceConfigurationOverride.ForcedSize(DpSize(640.dp, 320.dp)) then DeviceConfigurationOverride.WindowInsets(insets)
            DeviceConfigurationOverride(short) {
                PubkyTheme { DrawerContent(open, FeedFilter(), change = {}, close = {}) }
            }
        }
        val drawer = compose.onNodeWithTag(TestTags.FILTER_DRAWER).fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithTag(TestTags.filterSection("reach")).fetchSemanticsNode().boundsInRoot
        assertTrue("the test's status bar is there: $title", title.top >= drawer.top + statusBar)

        // To the end, where the options before it go on up past the top of the drawer.
        option("content", FeedKind.FILES.rawValue).performScrollTo().assertIsDisplayed()
        val shown = FeedKind.entries.map { option("content", it.rawValue).fetchSemanticsNode().boundsInRoot }.filter { it.height > 0f }
        assertTrue("the first ones are out of sight: $shown", shown.size < FeedKind.entries.size)
        assertTrue("$shown", shown.all { it.top >= drawer.top + statusBar - 0.5f })
    }

    // Helpers

    private fun openDrawer() {
        compose.onNodeWithTag(TestTags.HOME_FILTERS_BUTTON).performClick()
        waitFor { exists(TestTags.FILTER_DRAWER) }
        compose.waitForIdle()
    }

    private fun option(section: String, rawValue: String): SemanticsNodeInteraction =
        compose.onNodeWithTag(TestTags.filterOption(section, rawValue))

    private fun choose(section: String, rawValue: String) {
        option(section, rawValue).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
    }

    /** Until Home lists exactly [filter]'s first page, in order, from its top. */
    private fun waitForList(filter: FeedFilter) {
        val ids = nexus.listedIds(filter).take(SyntheticNexus.PAGE)
        waitFor { ids.indices.all { indexOf(ids[it]) == it } && exists(TestTags.postCard(ids.first())) }
    }

    private fun scrollWellDown(filter: FeedFilter) {
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(nexus.listedIds(filter)[8])
        compose.waitForIdle()
    }

    /** The first card is whole, right under the list's top padding. */
    private fun assertAtTheTop(filter: FeedFilter) {
        compose.waitForIdle()
        val list = compose.onNodeWithTag(TestTags.HOME_LIST).getBoundsInRoot().top
        val first = card(nexus.listedIds(filter).first()).getBoundsInRoot().top
        assertEquals("$filter", (list + LIST_TOP_PADDING).value, first.value, 0.5f)
    }

    /** Under the list's own lock: requests are added from other threads. */
    private fun firstPageRequests(): Int = synchronized(nexus.requests) {
        nexus.requests.count { "v1/stream/posts?" in it.url && "&start=" !in it.url && "&skip=" !in it.url }
    }

    /** The window that has the focus gets it, as when the reader presses it. */
    private fun pressBack() = instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun card(id: String) = compose.onNodeWithTag(TestTags.postCard(id))

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** The index in Home's list of the post [id], composed or not; -1 when there is none. */
    private fun indexOf(id: String): Int =
        compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(id) ?: -1

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        /** The feed's posts whose text is one plain line. */
        val PLAIN = 19..SyntheticNexus.POST_COUNT

        /** `PostList`'s vertical content padding. */
        val LIST_TOP_PADDING = 6.dp
    }
}
