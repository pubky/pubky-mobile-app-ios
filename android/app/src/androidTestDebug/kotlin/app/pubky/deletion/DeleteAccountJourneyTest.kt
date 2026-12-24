package app.pubky.deletion

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticViewerPolicy
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.assertShownWhole
import app.pubky.navigation.PubkyApp
import app.pubky.preferences.PreferencesPolicy
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.CompletableDeferred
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

/** "Delete your account" over the synthetic Nexus and the homeserver of [ScriptedWrites], where nothing real can be deleted. */
@RunWith(AndroidJUnit4::class)
class DeleteAccountJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = File(context.cacheDir, "deletion-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0)
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val preferences = writes.preferences(File(root, "preferences"), scope)
    private val container = AppContainer(
        syntheticHomeFeed(
            root,
            nexus,
            policy = PreferencesPolicy(preferences.state, scope, before = SyntheticViewerPolicy),
            login = writes.login,
            composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope),
            preferences = preferences,
        ),
    )

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    /** Cancelled first, then failed, then held up: nothing closes it, not even a rotation, until every file is gone. */
    @Test
    fun cancelledFirstAndThenDeletedWithARetryOnANarrowPhoneAtTwiceTheTextSize() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Narrow { PubkyApp(container, rememberNavController()) } }
        compose.runOnUiThread { preferences.load(writes.login) }
        waitFor { exists(TestTags.HOME_LIST) && preferences.state.value is ViewerPreferencesState.Known }
        node(TestTags.TAB_SETTINGS).performClick()
        waitFor { exists(DeletionTags.OPEN) }
        node(DeletionTags.OPEN).performScrollTo().assertIsDisplayed()
        assertButton(DeletionTags.OPEN, string(R.string.delete_account))
        openSheet()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, string(R.string.delete_account))).assertExists()
        node(DeletionTags.CANCEL).performScrollTo().performClick()
        waitFor { !exists(DeletionTags.SHEET) }
        assertEquals("nothing is deleted by looking", emptyList<String>(), writes.deleted.toList())

        openSheet()
        writes.script = ScriptedWrites.Script.FAIL_DELETE
        node(DeletionTags.CONFIRM).performScrollTo().performClick()
        waitFor { exists(DeletionTags.FAILURE) }
        assertEquals("one file, three times", 1 to 3, writes.deleted.toSet().size to writes.deleted.size)
        node(DeletionTags.CONFIRM).assertIsEnabled().assertTextEquals(string(R.string.delete_account))
        assertTrue("the profile is there", writes.profileJson != null)

        val held = CompletableDeferred<Unit>().also { writes.held = it }
        node(DeletionTags.CONFIRM).performScrollTo().performClick()
        waitFor { writes.deleted.size == 4 }
        assertRunning()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertRunning()
        // TalkBack's own way to close a sheet, if it is offered at all.
        val dismissals = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss), useUnmergedTree = true).fetchSemanticsNodes()
        compose.runOnUiThread { dismissals.forEach { it.config[SemanticsActions.Dismiss].action?.invoke() } }
        compose.waitForIdle()
        assertRunning()
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(DeletionTags.CONFIRM) }
        assertRunning()

        held.complete(Unit)
        waitFor { !exists(DeletionTags.SHEET) }
        assertEquals("the profile last", writes.login.owner.let { "pubky://$it/pub/social/v1/profile.json" }, writes.deleted.last())
        assertEquals(null, writes.profileJson)
        assertEquals("each once after the failure", writes.deleted.drop(3).distinct(), writes.deleted.drop(3))
    }

    /** The sheet is a window of its own, so what is in it is sized apart from it. */
    @Test
    fun everyWordIsShownWholeAndEverythingIsNamedOnANarrowPhoneAtTwiceTheTextSize() {
        var tell: (Int) -> Unit = {}
        var gate = CompletableDeferred<Unit>()
        val deletion = AccountDeletion(deleteAll = { tell = it; gate.await() }, withoutOtherWrites = { it() }, signOut = {}, scope)
        compose.runOnUiThread { deletion.open() }
        compose.setContent { Narrow { Box(Modifier.size(320.dp, 640.dp)) { DeleteAccountContent(deletion) } } }

        assertWhole(DeletionTags.SHEET, listOf(R.string.delete_account, R.string.delete_account_question).map(::string))
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertTextEquals(string(R.string.delete_account))
        assertButton(DeletionTags.CONFIRM, string(R.string.delete_account))
        assertButton(DeletionTags.CANCEL, string(R.string.delete_account_cancel))
        assertEquals(null, spoken())

        node(DeletionTags.CONFIRM).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("said at the start", running(0), spoken())
        for ((progress, said) in listOf(24 to 0, 25 to 25, 63 to 50, 100 to 100)) {
            compose.runOnUiThread { tell(progress) }
            compose.waitForIdle()
            node(DeletionTags.CONFIRM).assertIsNotEnabled()
            assertButton(DeletionTags.CONFIRM, running(progress))
            assertEquals("a quarter at a time", running(said), spoken())
        }
        assertEquals(LiveRegionMode.Polite, node(DeletionTags.PROGRESS).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])

        compose.runOnUiThread {
            val failing = gate
            gate = CompletableDeferred()
            failing.completeExceptionally(AccountDeletionException(AccountDeletionException.Reason.DELETE))
        }
        waitFor { exists(DeletionTags.FAILURE) }
        assertWhole(DeletionTags.FAILURE, listOf(string(R.string.delete_account_failed)))
        val isSaid = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and hasAnyAncestor(hasTestTag(DeletionTags.FAILURE))
        compose.onNode(isSaid, useUnmergedTree = true).assertTextEquals(string(R.string.delete_account_failed))
        assertButton(DeletionTags.CONFIRM, string(R.string.delete_account))
        assertEquals("nothing runs any more", null, spoken())
    }

    @Composable
    private fun Narrow(content: @Composable () -> Unit) =
        DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
            PubkyTheme(content)
        }

    private fun openSheet() {
        node(DeletionTags.OPEN).performClick()
        waitFor { exists(DeletionTags.CONFIRM) }
        compose.waitForIdle()
    }

    private fun assertRunning() {
        compose.waitForIdle()
        node(DeletionTags.SHEET).assertIsDisplayed()
        node(DeletionTags.CONFIRM).assertIsNotEnabled().assertTextEquals(running(0))
        node(DeletionTags.CANCEL).assertIsNotEnabled()
        assertEquals("nothing goes on", 4, writes.deleted.size)
    }

    /** A button named [label], shown whole, with 48 dp to touch. */
    private fun assertButton(tag: String, label: String) {
        node(tag).performScrollTo().assertIsDisplayed().assertTextEquals(label)
        assertWhole(tag, listOf(label))
        val button = node(tag).fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        val least = with(button.layoutInfo.density) { 48.dp.toPx() } - 1f
        val touched = button.touchBoundsInRoot
        assertTrue("$tag $touched, at least $least", touched.width >= least && touched.height >= least)
    }

    /** [words] are under [tag], each drawn to its end. */
    private fun assertWhole(tag: String, words: List<String>) {
        val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .fetchSemanticsNodes()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnUiThread { texts.forEach { checkNotNull(it.config[SemanticsActions.GetTextLayoutResult].action)(layouts) } }
        val shown = layouts.map { it.layoutInput.text.text }
        assertTrue("$shown", shown.containsAll(words))
        layouts.forEach(::assertShownWhole)
    }

    private fun spoken(): String? = node(DeletionTags.PROGRESS).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)?.single()

    private fun running(progress: Int) = context.getString(R.string.delete_account_running, progress)

    private fun string(id: Int) = context.getString(id)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
