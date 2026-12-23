package app.pubky.account

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticViewerPolicy
import app.pubky.debug.syntheticHomeFeed
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusRepository
import app.pubky.pictures.PictureUrls
import app.pubky.pictures.Pictures
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.session.SessionLogin
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * The shell over an account's feed as logins come and go. The synthetic Nexus answers, and the test says who is signed in in the
 * engine's place, so no session, wallet or network is involved.
 */
@RunWith(AndroidJUnit4::class)
class AccountFeedJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "account-feed-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()))
    private val viewer = SyntheticNexus.VIEWER.id
    private val repository = NexusRepository(
        NexusClient(nexus),
        NexusEndpoints(SyntheticNexus.CONFIGURATION),
        CrateV1MediaNames,
        NexusCache(File(cacheRoot, "cache")),
        SyntheticNexus.CONFIGURATION.moderation,
    )
    private lateinit var pictures: Pictures

    /** Not snapshot state: another one stands for another process, which the old screens never see. */
    private lateinit var feeds: AccountFeed
    private val writes = ScriptedWrites(latencyMillis = 0, ScriptedWrites.Script.SLOW)
    private val scope = MainScope()
    private val restoration = StateRestorationTester(compose)

    @Before
    fun show() {
        pictures = Pictures(context, PictureUrls(SyntheticNexus.CONFIGURATION, CrateV1MediaNames), syntheticHomeFeed(cacheRoot, nexus).pictures)
        feeds = newProcess()
        restoration.setContent { PubkyTheme { ShellOver(feeds) } }
    }

    @After
    fun cleanUp() {
        scope.cancel()
        cacheRoot.deleteRecursively()
    }

    private fun newProcess() = AccountFeed(
        repository,
        SyntheticNexus.CONFIGURATION.moderation,
        pictures,
        composers = writes.composers(ComposerDraftStore(File(cacheRoot, "drafts")), scope),
    )

    private fun AccountFeed.signedIn(epoch: Long) = follow(
        AccountState.SignedIn(SessionLogin(viewer, epoch)),
        ViewerPreferencesState.Known(viewer, blursModerated = true, mutedAuthors = emptySet(), isFresh = true),
        SyntheticViewerPolicy,
    )

    private fun AccountFeed.signedOut() = follow(AccountState.SignedOut(), ViewerPreferencesState.NotKnown, SyntheticViewerPolicy)

    /** Each is a window over the shell, and each kept its state somewhere else. */
    @Test
    fun whatIsOpenClosesWithTheLoginAndIsNotThereForTheNextOneOfTheSameAccount() {
        val picture = SyntheticNexus.compositeId(SyntheticNexus.CY, 41)
        val link = SyntheticNexus.compositeId(SyntheticNexus.BO, 9)
        val open = listOf<Pair<String, () -> Unit>>(
            TestTags.FILTER_DRAWER to { compose.onNodeWithTag(TestTags.HOME_FILTERS_BUTTON).performClick() },
            TestTags.MEDIA_VIEWER to {
                scrollTo(picture)
                val file = nexus.filesOf(picture).first()
                compose.onNode(hasTestTag(TestTags.media(file.uri)) and hasAnyAncestor(hasTestTag(TestTags.postCard(picture))), useUnmergedTree = true).performClick()
            },
            // With a post on its way, whose answer comes too late.
            TestTags.SCREEN_COMPOSER to {
                compose.onNodeWithTag(TestTags.HOME_COMPOSE).performClick()
                waitFor { exists(TestTags.COMPOSER_TEXT) }
                compose.onNodeWithTag(TestTags.COMPOSER_TEXT).performTextInput("Hello")
                compose.onNodeWithTag(TestTags.COMPOSER_POST).performClick()
                waitFor { writes.sent.isNotEmpty() }
            },
            TestTags.LEAVE to {
                scrollTo(link)
                val label = context.getString(R.string.post_a11y_open_link, "example.com")
                val action = compose.onNodeWithTag(TestTags.postCard(link)).fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == label }
                compose.runOnUiThread { action.action() }
            },
        )
        open.forEachIndexed { index, (tag, openIt) ->
            compose.runOnUiThread { feeds.signedIn(epoch = index.toLong()) }
            waitFor { exists(TestTags.HOME_LIST) }
            assertTrue("nothing is open: before $tag", open.none { exists(it.first) })
            openIt()
            waitFor { exists(tag) }

            compose.runOnUiThread { feeds.signedOut() }
            waitFor { !exists(tag) && !exists(TestTags.SCREEN_HOME) }
        }
        compose.runOnUiThread { feeds.signedIn(epoch = 9) }
        waitFor { exists(TestTags.HOME_LIST) }
        assertTrue(open.none { exists(it.first) })
    }

    @Test
    fun anOpenPostSurvivesARecreationAndAProcessDeathOfTheSameLoginAndNoOther() {
        compose.runOnUiThread { feeds.signedIn(epoch = 1) }
        val post = SyntheticNexus.compositeId(SyntheticNexus.BO, 9)
        scrollTo(post)
        compose.onNodeWithTag(TestTags.postCard(post)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) }

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.SCREEN_POST) }

        // Another process that found the session saved: another feed, whose shell goes on.
        feeds = newProcess()
        restoration.emulateSavedInstanceStateRestore()
        assertTrue("nothing while it is restored", !exists(TestTags.SCREEN_POST))
        compose.runOnUiThread { feeds.signedIn(epoch = 1) }
        waitFor { exists(TestTags.SCREEN_POST) }

        // And one in which the same account signed in again.
        feeds = newProcess()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnUiThread {
            feeds.signedOut()
            feeds.signedIn(epoch = 2)
        }
        waitFor { exists(TestTags.HOME_LIST) }
        assertEquals(false, exists(TestTags.SCREEN_POST))
    }

    private fun scrollTo(id: String) {
        for (listed in nexus.compositeIds) {
            waitFor { indexOf(listed) >= 0 }
            compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(listed)
            if (listed == id) break
        }
        compose.waitForIdle()
    }

    private fun indexOf(key: Any): Int {
        val lists = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes(atLeastOneRootRequired = false)
        return if (lists.isEmpty()) -1 else lists.single().config[SemanticsProperties.IndexForKey](key)
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}

@Composable
private fun ShellOver(feeds: AccountFeed) {
    val state by feeds.state.collectAsState()
    FeedShell(state) { shell -> shell() }
}
