package app.pubky.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.openPost
import app.pubky.navigation.openProfile
import app.pubky.post.PostDetailHost
import app.pubky.post.PostDetailViewModel
import app.pubky.posttext.PostLink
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

/**
 * What TalkBack says when a screen or a sheet comes: the title it shows. In their own tests are those of Hot, Search, the licence notices, the sheets
 * Delete Account and Welcome (`OnboardingJourneyTest`), sign-in and the session that cannot be used (`AccountRootTest`) and the migration.
 */
@RunWith(AndroidJUnit4::class)
class PaneTitleJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "pane-titles-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private lateinit var navigation: NavHostController

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun everyDestinationAndSheetIsNamedByItsTitle() {
        show()
        val home = string(R.string.destination_home)
        val post = SyntheticNexus.compositeId(SyntheticNexus.ADA, 1)
        node(TestTags.HOME_LIST).performScrollToKey(post)
        compose.onNode(hasTestTag(TestTags.POST_SAVE) and hasAnyAncestor(hasTestTag(TestTags.postCard(post))), useUnmergedTree = true)
            .performScrollTo().performClick()
        waitForPanes(home, string(R.string.save_title))
        node(TestTags.SAVE_CLOSE).performClick()
        waitForPanes(home)

        node(TestTags.TAB_COLLECTIONS).performClick()
        val collections = string(R.string.destination_collections)
        waitForPanes(collections)
        waitFor { exists(TestTags.COLLECTIONS_NEW_BUTTON) && isEnabled(TestTags.COLLECTIONS_NEW_BUTTON) }
        node(TestTags.COLLECTIONS_NEW_BUTTON).performClick()
        waitForPanes(collections, string(R.string.collection_intro_title))
        press(TestTags.COLLECTIONS_INTRO_CONTINUE)
        waitForPanes(collections, string(R.string.collection_new))
        press(TestTags.COLLECTION_FORM_CANCEL)
        waitForPanes(collections)
        node(TestTags.BOOKMARKS_CARD).performClick()
        waitForPanes(string(R.string.bookmarks_title))

        node(TestTags.TAB_PROFILE).performClick()
        val own = string(R.string.profile_own_title)
        waitForPanes(own)
        waitFor { exists(TestTags.PROFILE_NAME) }
        press(TestTags.PROFILE_STATUS)
        waitForPanes(own, string(R.string.profile_status_title))
        press(TestTags.statusOption("away"))
        waitForPanes(own)
        press(TestTags.PROFILE_EDIT)
        waitForPanes(string(R.string.edit_profile_title))
        waitFor { exists(TestTags.EDIT_PROFILE_NAME) }
        press(TestTags.EDIT_PROFILE_ADD_LINK)
        waitForPanes(string(R.string.edit_profile_title), string(R.string.edit_profile_add_link))

        // A tap beside the sheet would only close it.
        compose.runOnUiThread { navigation.popBackStack() }
        waitForPanes(own)
        node(TestTags.TAB_SETTINGS).performClick()
        waitForPanes(string(R.string.destination_settings))
    }

    @Test
    fun aPostACollectionAndAProfileAreNamedOnceTheyAreKnown() {
        show()
        val ada = SyntheticNexus.ADA
        open(PostLink.Post(ada.id, SyntheticNexus.compositeId(ada, 1).substringAfter(':')))
        waitForPanes(string(R.string.post_detail_title))
        open(PostLink.Post(ada.id, SyntheticNexus.compositeId(ada, SyntheticNexus.COLLECTIONS_FROM + 1).substringAfter(':')))
        waitForPanes(string(R.string.collection_title))

        open(PostLink.Profile(ada.id))
        waitForPanes(ada.name)
        open(PostLink.Profile(SyntheticNexus.NAMELESS.id))
        waitForPanes(string(R.string.post_unnamed))

        // One that could not be read is said to be a profile, and not said again when its name comes.
        nexus.script.profilesToFail.set(1)
        open(PostLink.Profile(SyntheticNexus.BO.id))
        waitFor { exists(TestTags.PROFILE_ERROR) }
        waitForPanes(string(R.string.profile_title))
        node(TestTags.PROFILE_RETRY).performClick()
        waitFor { exists(TestTags.PROFILE_NAME) }
        node(TestTags.PROFILE_NAME).assertTextEquals(SyntheticNexus.BO.name)
        assertEquals(listOf(string(R.string.profile_title)), panes())
    }

    /** By itself, as Home may have it in its cache. */
    @Test
    fun aPageThatCouldNotBeLoadedIsAPostUntilItTurnsOutToBeACollection() {
        val reader = checkNotNull(container.homeReader)
        val ada = SyntheticNexus.ADA
        fun holderOf(number: Int) = compose.runOnUiThread {
            PostDetailViewModel(reader, PostLink.Post(ada.id, SyntheticNexus.compositeId(ada, number).substringAfter(':')), SavedStateHandle())
        }
        var holder by mutableStateOf(holderOf(SyntheticNexus.COLLECTIONS_FROM + 1))
        nexus.script.postsToFail.set(1)
        compose.setContent {
            PubkyTheme { key(holder) { PostDetailHost(holder, reader.viewer, openPost = {}, openProfile = {}, back = {}) } }
        }
        val post = string(R.string.post_detail_title)
        waitFor { exists(TestTags.POST_DETAIL_ERROR) }
        assertEquals(listOf(post), panes())
        compose.runOnUiThread { holder.refresh() }
        waitFor { !exists(TestTags.POST_DETAIL_ERROR) && holder.state.value.post != null }
        waitForPanes(string(R.string.collection_title))

        val other = holderOf(1)
        nexus.script.postsToFail.set(1)
        compose.runOnUiThread { holder = other }
        waitFor { exists(TestTags.POST_DETAIL_ERROR) }
        assertEquals(listOf(post), panes())
        compose.runOnUiThread { holder.refresh() }
        waitFor { !exists(TestTags.POST_DETAIL_ERROR) && holder.state.value.post != null }
        assertEquals(listOf(post), panes())
    }

    private fun show() {
        compose.setContent {
            navigation = rememberNavController()
            PubkyTheme { PubkyApp(container, navigation) }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        waitForPanes(string(R.string.destination_home))
    }

    private fun open(post: PostLink.Post) = compose.runOnUiThread { navigation.openPost(post) }

    private fun open(profile: PostLink.Profile) = compose.runOnUiThread { navigation.openProfile(profile) }

    private fun press(tag: String) {
        node(tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** Those of the screen and of what is open over it, and of nothing else. */
    private fun waitForPanes(vararg titles: String) = compose.waitUntil("the panes are ${titles.toList()}", 10_000L) { panes().sorted() == titles.sorted() }

    private fun panes(): List<String> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)).fetchSemanticsNodes().map { it.config[SemanticsProperties.PaneTitle] }

    private fun string(id: Int) = context.getString(id)

    private fun isEnabled(tag: String) = SemanticsProperties.Disabled !in node(tag).fetchSemanticsNode().config

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
