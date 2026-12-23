package app.pubky.compose

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.media.endlessPlayback
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.TopLevelDestination
import app.pubky.navigation.openProfile
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.profile.ProfileTab
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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

/** A new post from Home's "+" to its place in the feed, over the synthetic Nexus and a homeserver in this process ([ScriptedWrites]). */
@RunWith(AndroidJUnit4::class)
class ComposerJourneyTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "composer-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        // An hour old, so that what is published is newer than all of it.
        origin = System.currentTimeMillis() - 3_600_000,
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val drafts = ComposerDraftStore(File(root, "drafts"))
    private val scope = MainScope()
    private val restoration = StateRestorationTester(compose)
    private lateinit var navigation: NavHostController

    /** Not snapshot state: another one stands for another process, which the old screens never see. */
    private var container = newProcess()
    private val published get() = checkNotNull(container.feed(context)).ownPosts.published

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    private fun newProcess() = AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(drafts, scope)))

    @Test
    fun aNewPostIsOnTopOfHomeOnTheProfileAndBehindViewAndOnlyOnceWhenNexusListsIt() {
        show()
        write("My first post.")
        node(TestTags.COMPOSER_TAG_FIELD).performScrollTo().performTextInput("first")
        node(TestTags.COMPOSER_TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.composerTag("first")) }
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) && exists(TestTags.PUBLISH_NOTICE) }
        assertEquals("the post and its tag", 2, writes.sent.size)

        val post = newest()
        waitFor { indexOf(TestTags.HOME_LIST, post.id) == 0 }
        assertTrue("My first post." in spoken(post.id))
        node(TestTags.PUBLISH_NOTICE_VIEW).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) }
        assertFalse(exists(TestTags.PUBLISH_NOTICE))
        assertTrue("My first post." in spoken(post.id))
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(SyntheticNexus.VIEWER.id)) }
        waitFor { exists(TestTags.profileTab(ProfileTab.POSTS.rawValue)) }
        node(TestTags.profileTab(ProfileTab.POSTS.rawValue)).performScrollTo().performClick()
        val onProfile = TestTags.profileList(ProfileTab.POSTS.rawValue).list
        waitFor { exists(onProfile) && indexOf(onProfile, post.id) >= 0 }

        compose.runOnUiThread { navigation.popBackStack(TopLevelDestination.Home.startRoute, inclusive = false) }
        waitFor { exists(TestTags.HOME_LIST) }
        nexus.index(post.post)
        val refresh = node(TestTags.HOME_LIST).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { refresh.action() }
        waitFor { compose.runOnUiThread { published.post(post.id) } == null }
        assertEquals(0, indexOf(TestTags.HOME_LIST, post.id))
        assertEquals(1, compose.onAllNodesWithTag(TestTags.postCard(post.id)).fetchSemanticsNodes().size)
    }

    @Test
    fun aFailedPostIsTriedAgainAndIsOnePost() {
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        show()
        write("Again.")
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { exists(TestTags.COMPOSER_ERROR) }
        assertEquals("it was sent", 1, writes.sent.size)
        assertFalse(exists(TestTags.PUBLISH_NOTICE))
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) && exists(TestTags.PUBLISH_NOTICE) }
        assertEquals(2, writes.sent.size)
        assertEquals("the same address and the same words", 1, writes.sent.distinct().size)
        assertEquals(1, compose.runOnUiThread { published.onTop(FeedFilter(), emptyList()) }.size)
        waitFor { indexOf(TestTags.HOME_LIST, newest().id) == 0 }
    }

    @Test
    fun aPostWhoseTagsFailIsPublishedAndSaysSo() {
        writes.script = ScriptedWrites.Script.FAIL_TAGS
        show()
        write("A #tag that fails.")
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { exists(TestTags.PUBLISH_NOTICE) }
        assertTrue(compose.onNode(hasText(context.getString(R.string.publish_notice_tags_failed))).fetchSemanticsNode().size.height > 0)
        assertEquals(emptyList<String>(), newest().post.tags.map { it.label })
        waitFor { indexOf(TestTags.HOME_LIST, newest().id) == 0 }
    }

    @Test
    fun whatWasTypedIsThereAfterARecreationAndInTheNextProcessUntilItIsDiscarded() {
        show()
        write("Half a tho")
        leaveTheForeground()
        assertEquals("Half a tho", saved()?.text)

        // The activity is rebuilt, in the process that has the composer: what was typed since is not written over.
        node(TestTags.COMPOSER_TEXT).performTextInput("ught")
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        assertEquals("Half a thought", typed())
        assertEquals("one composer", 1, compose.onAllNodesWithTag(TestTags.SCREEN_COMPOSER).fetchSemanticsNodes().size)
        leaveTheForeground()

        // The process was killed, and the task kept.
        container = newProcess()
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        assertEquals("Half a thought", typed())
        assertEquals("one composer", 1, compose.onAllNodesWithTag(TestTags.SCREEN_COMPOSER).fetchSemanticsNodes().size)

        node(TestTags.COMPOSER_CANCEL).performClick()
        waitFor { exists(TestTags.COMPOSER_DISCARD) }
        node(TestTags.COMPOSER_DISCARD).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) }
        leaveTheForeground()
        assertNull(saved())
        container = newProcess()
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.HOME_LIST) }
        compose.waitForIdle()
        assertFalse(exists(TestTags.SCREEN_COMPOSER))
    }

    /** The other ways into the composer are `CardActionsJourneyTest`'s. */
    @Test
    fun aRestoredDraftPausesWhatPlays() {
        show()
        write("Half a tho")
        leaveTheForeground()
        container = newProcess()
        val coordinator = checkNotNull(container.pictures(context)).players.coordinator
        compose.runOnUiThread {
            endlessPlayback(coordinator).play()
            assertTrue(coordinator.isPlaying)
        }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.COMPOSER_TEXT) && compose.runOnUiThread { !coordinator.isPlaying } }
        assertEquals("Half a tho", typed())
    }

    @Test
    fun theButtonLiesOverNeitherTheBarNorTheEndOfTheLastCard() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f))
        waitFor { exists(TestTags.HOME_LIST) }
        for (id in nexus.compositeIds) {
            waitFor { indexOf(TestTags.HOME_LIST, id) >= 0 }
            node(TestTags.HOME_LIST).performScrollToKey(id)
        }
        val last = nexus.compositeIds.last()
        repeat(4) { node(TestTags.HOME_LIST).performTouchInput { swipeUp() } }
        compose.waitForIdle()
        val button = node(TestTags.HOME_COMPOSE).getBoundsInRoot()
        val card = node(TestTags.postCard(last)).getUnclippedBoundsInRoot()
        assertTrue("$card $button", card.bottom <= button.top)
        assertTrue(button.bottom <= node(TestTags.BOTTOM_BAR).getBoundsInRoot().top)
        assertEquals(80.dp.value, (button.bottom - button.top).value, 1f)
    }

    private fun show(size: DeviceConfigurationOverride? = null) {
        restoration.setContent {
            navigation = rememberNavController()
            val shell: @Composable () -> Unit = { PubkyTheme { PubkyApp(container, navigation) } }
            if (size == null) shell() else DeviceConfigurationOverride(size, shell)
        }
        waitFor { exists(TestTags.HOME_LIST) }
    }

    private fun write(text: String) {
        node(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        node(TestTags.COMPOSER_TEXT).performTextInput(text)
    }

    private fun leaveTheForeground() {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    /** Asked for after the save, so it is answered after it. */
    private fun saved(): ComposerDraft? = runBlocking { drafts.read(SyntheticNexus.VIEWER.id) }

    private fun newest(): TimelinePost = compose.runOnUiThread { published.onTop(FeedFilter(), emptyList()) }.first()

    private fun typed() = node(TestTags.COMPOSER_TEXT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun spoken(id: String) =
        node(TestTags.postCard(id)).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** Which row of [list] is keyed [key]; -1 when none is. */
    private fun indexOf(list: String, key: Any): Int =
        compose.onAllNodesWithTag(list).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    private fun node(tag: String): SemanticsNodeInteraction = compose.onNodeWithTag(tag)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
