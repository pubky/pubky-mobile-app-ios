package app.pubky.notifications

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticNotifications
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.profile.ProfileTab
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** The badge and the viewer's Notifications tab, over the synthetic Nexus and the read mark on [ScriptedWrites]'s homeserver. */
@RunWith(AndroidJUnit4::class)
class NotificationsJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "notifications-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        origin = ORIGIN,
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failListPages = emptySet(), failNotificationPages = setOf(1)),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private var container = process("first")

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun theBadgeGoesWhenTheListIsShownWhileWhatWasNewKeepsItsDot() {
        show()
        val new = SyntheticNotifications.NEW
        waitFor { spoken(TestTags.TAB_PROFILE) == context.resources.getQuantityString(R.plurals.notifications_badge, new, new) }
        openTab()
        waitFor { spoken(TestTags.TAB_PROFILE) == null }
        assertEquals(List(new) { true } + List(2) { false }, items().take(new + 2).map { says(it).endsWith(NEW_ENDING) })
        // The rows above were scrolled to, which can take the heading off the screen.
        node(TestTags.NOTIFICATIONS.list).performScrollToIndex(0)
        node(TestTags.PROFILE_TAB_TITLE).assertTextEquals(
            context.getString(R.string.profile_heading_with_count, context.getString(R.string.notifications_title), SyntheticNotifications.FIRST_PAGE),
        )
        waitFor { writes.lastReadJson == """{"timestamp":$ORIGIN}""" }
    }

    @Test
    fun aFilterShowsOneTypeAndPagesOnUntilItFindsSome() {
        nexus.script.notificationPageRequests.set(1)
        show()
        openTab()
        choose("repost")
        val shown = items().filter { it.body.type == "repost" }
        waitFor { !exists(row(items().first())) && shown.all { exists(row(it)) } }

        // On the third page.
        choose(SyntheticNotifications.RARE_TYPE)
        waitFor { items().any { it.body.type == SyntheticNotifications.RARE_TYPE && exists(row(it)) } }

        compose.runOnUiThread { model().filter("none of these") }
        waitFor { exists(TestTags.NOTIFICATIONS.empty) }
        choose(null)
        waitFor { exists(row(items().first())) }
    }

    @Test
    fun aRowOpensItsPostOrProfileAndADeletedPostNothing() {
        show()
        openTab()
        tap("reply")
        waitFor { exists(TestTags.SCREEN_POST) }
        node(TestTags.TAB_PROFILE).assertIsSelected().performClick()
        waitFor { exists(TestTags.NOTIFICATIONS.list) && !exists(TestTags.SCREEN_POST) }
        tap("follow")
        waitFor { exists(TestTags.SCREEN_USER_PROFILE) && !exists(TestTags.SCREEN_PROFILE) }
        assertFalse("somebody else's profile", exists(TestTags.profileTab(ProfileTab.NOTIFICATIONS.rawValue)))
        node(TestTags.PROFILE_BACK).performClick()
        waitFor { exists(TestTags.NOTIFICATIONS.list) }
        find("post_deleted").assertIsNotEnabled()
        find("synthetic_type").assertIsNotEnabled()
        find("mention").assertIsEnabled()
    }

    @Test
    fun aFailedFirstLoadAndAFailedPageCanBeTriedAgain() {
        nexus.script.notificationsToFail.set(1)
        show()
        node(TestTags.TAB_PROFILE).performClick()
        waitFor { exists(TestTags.SCREEN_PROFILE) }
        node(TestTags.profileTab(ProfileTab.NOTIFICATIONS.rawValue)).performScrollTo().performClick()
        waitFor { exists(TestTags.NOTIFICATIONS.retry) }
        assertNull("nothing is known, so nothing is new", spoken(TestTags.TAB_PROFILE))
        node(TestTags.NOTIFICATIONS.retry).performClick()
        waitFor { items().isNotEmpty() && exists(row(items().first())) }

        // The end asks for the second page, which fails.
        node(TestTags.NOTIFICATIONS.list).performScrollToKey(items().last().id)
        waitFor { exists(TestTags.NOTIFICATIONS.pagingRetry) }
        node(TestTags.NOTIFICATIONS.pagingRetry).performScrollTo().performClick()
        waitFor { items().size > SyntheticNotifications.FIRST_PAGE && !exists(TestTags.NOTIFICATIONS.pagingRetry) }
    }

    @Test
    fun aFilteredListDoesNotReadOnOnceItsLastRowHasScrolledAway() {
        val asked = nexus.script.notificationPageRequests
        asked.set(1)
        // So low that the header alone fills it.
        compose.setContent { PubkyTheme { Box(Modifier.size(320.dp, 100.dp)) { NotificationsTab(model(), SyntheticNexus.VIEWER.id, {}, {}) } } }
        waitFor { items().isNotEmpty() }
        compose.runOnUiThread { model().filter("reply") }
        compose.waitForIdle()
        val last = items().last { it.body.type == "reply" }
        assertFalse(exists(row(last)))
        assertEquals("the end is not on screen", 1, asked.get())

        // Neither of the two older pages has a reply, so the row would go on to the end.
        val held = Job()
        nexus.script.holdNotificationPages = held
        node(TestTags.NOTIFICATIONS.list).performScrollToKey(last.id)
        waitFor { asked.get() == 2 }
        node(TestTags.NOTIFICATIONS.list).performScrollToIndex(0)
        waitFor { !exists(row(last)) }
        held.complete()
        waitFor { items().size > SyntheticNotifications.FIRST_PAGE }
        compose.waitForIdle()
        assertEquals(2, asked.get())

        node(TestTags.NOTIFICATIONS.list).performScrollToKey(last.id)
        waitFor { model().state.value.reachedEnd }
    }

    @Test
    fun theTabAndTheFilterSurviveARotationAndTheEndOfTheProcess() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Shell() }
        waitFor { exists(TestTags.HOME_LIST) }
        openTab()
        choose("reply")
        restoration.emulateSavedInstanceStateRestore()
        waitForReplies()

        container = process("second")
        restoration.emulateSavedInstanceStateRestore()
        waitForReplies()
    }

    @Test
    fun everythingCanBeReachedOnANarrowPhoneAtTheLargestText() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) { Shell() }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        openTab()
        choose("post_edited")
        waitFor { !exists(row(items().first())) }
        find("post_edited").assertIsDisplayed().performClick()
        waitFor { exists(TestTags.SCREEN_POST) }
    }

    /** A process of its own: what the one before knew is gone but for its saved state, its files and the homeserver. */
    private fun process(name: String) = AppContainer(
        syntheticHomeFeed(
            File(root, name),
            nexus,
            login = writes.login,
            notifications = writes.notifications(LastReadStore(File(root, "marks")), scope, readUntil = nexus.notifications.readUntil),
        ),
    )

    @Composable
    private fun Shell() = PubkyTheme { PubkyApp(container) }

    private fun show() {
        compose.setContent { Shell() }
        waitFor { exists(TestTags.HOME_LIST) }
    }

    private fun openTab() {
        node(TestTags.TAB_PROFILE).performClick()
        waitFor { exists(TestTags.SCREEN_PROFILE) }
        node(TestTags.profileTab(ProfileTab.NOTIFICATIONS.rawValue)).performScrollTo().performClick()
        waitFor { items().isNotEmpty() && exists(row(items().first())) }
        compose.waitForIdle()
    }

    private fun choose(type: String?) {
        node(TestTags.NOTIFICATIONS.list).performScrollToIndex(0)
        node(TestTags.NOTIFICATIONS_FILTER).performClick()
        waitFor { exists(TestTags.notificationsFilter(type)) }
        node(TestTags.notificationsFilter(type)).performScrollTo().performClick()
        waitFor { !exists(TestTags.notificationsFilter(type)) }
    }

    private fun waitForReplies() {
        waitFor { items().any { it.body.type == "reply" && exists(row(it)) } }
        assertFalse(items().any { it.body.type != "reply" && exists(row(it)) })
        node(TestTags.profileTab(ProfileTab.NOTIFICATIONS.rawValue)).assertIsSelected()
        node(TestTags.NOTIFICATIONS_FILTER).assertTextEquals(context.getString(R.string.notifications_filter_replies))
    }

    /** The first of [type], on screen. */
    private fun find(type: String) = items().first { it.body.type == type }.let {
        node(TestTags.NOTIFICATIONS.list).performScrollToKey(it.id)
        node(row(it))
    }

    /** What a listener hears of [item]'s row, once it is on screen. */
    private fun says(item: NexusNotification): String {
        node(TestTags.NOTIFICATIONS.list).performScrollToKey(item.id)
        return checkNotNull(spoken(row(item)))
    }

    private fun tap(type: String) {
        find(type).performClick()
    }

    private fun model() = checkNotNull(checkNotNull(container.feed(context)).notifications)

    private fun items() = model().state.value.items

    private fun row(item: NexusNotification) = TestTags.notification(item.id)

    private fun spoken(tag: String): String? =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.single()

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        /** The time of the newest one. */
        val ORIGIN = System.currentTimeMillis()

        /** How `notifications_a11y_new` ends. */
        const val NEW_ENDING = ", new"
    }
}
