package app.pubky.support

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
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
import app.pubky.home.assertShownWhole
import app.pubky.settings.HelpCard
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** iOS's `FeedbackUITests` in one journey. The made-up support desk answers, so nothing reaches the real one. */
@RunWith(AndroidJUnit4::class)
class FeedbackJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "feedback-journey-${UUID.randomUUID()}")
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container = AppContainer(
        syntheticHomeFeed(root, SyntheticNexus(latencyMillis = 0), login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)),
    )

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    /** The form in the place of its window, which would ignore the size; `HelpAndLegalJourneyTest` opens that. */
    @Test
    fun feedbackIsRefusedOnceThenSentOnANarrowPhoneAtTwiceTheTextSize() {
        val support = checkNotNull(checkNotNull(container.feed(context)).composers?.support)
        writes.support.toRefuse.set(1)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                WithoutDeviceKeyboard {
                    PubkyTheme {
                        CompositionLocalProvider(LocalSupport provides support) {
                            val open = support.feedback
                            if (open == null) Column(Modifier.verticalScroll(rememberScrollState())) { HelpCard(open = {}) } else FeedbackContent(open)
                        }
                    }
                }
            }
        }
        node(SupportTags.SEND_FEEDBACK).performScrollTo().performClick()
        waitFor { exists(SupportTags.FEEDBACK) }
        assertFalse("nothing to send yet", exists(SupportTags.FEEDBACK_SEND) || exists(SupportTags.FEEDBACK_COUNTER))
        node(SupportTags.FEEDBACK_TEXT).performTextInput("Love it 👍")
        node(SupportTags.FEEDBACK_COUNTER).performScrollTo().assertTextEquals("9/1000")
        assertLabelsAreWhole()
        assertTouchable(SupportTags.FEEDBACK_CANCEL)
        // Under the field, so out of sight until it is scrolled to; Cancel is in the bar, which does not scroll.
        node(SupportTags.FEEDBACK_SEND).performScrollTo()
        assertTouchable(SupportTags.FEEDBACK_SEND)

        node(SupportTags.FEEDBACK_SEND).performScrollTo().performClick()
        waitFor { exists(SupportTags.FEEDBACK_ERROR) }
        val error = node(SupportTags.FEEDBACK_ERROR).performScrollTo().assertIsDisplayed().fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        waitFor { announced(error) }
        assertEquals("the text is kept", "Love it 👍", node(SupportTags.FEEDBACK_TEXT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertLabelsAreWhole()

        node(SupportTags.FEEDBACK_SEND).performScrollTo().performClick()
        waitFor { exists(SupportTags.FEEDBACK_DONE) }
        waitFor { announced(context.getString(R.string.feedback_sent)) }
        assertLabelsAreWhole()
        assertTouchable(SupportTags.FEEDBACK_DONE)
        node(SupportTags.FEEDBACK_DONE).assertIsDisplayed().performClick()
        waitFor { exists(SupportTags.SEND_FEEDBACK) }
        assertEquals("one message for each tap", 2, writes.support.received.size)
        assertTrue(writes.support.received.all { (url, body) -> url == "https://synthetic-web.invalid/api/feedback" && "Love it 👍" in body })
    }

    /** All words of the screen but the viewer's name, which is one line as on iOS. */
    private fun assertLabelsAreWhole() {
        val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag(SupportTags.FEEDBACK)), useUnmergedTree = true).fetchSemanticsNodes()
            .filter { node -> node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.none { it.text == SyntheticNexus.VIEWER.name } }
            .mapNotNull { it.config.getOrElseNullable(SemanticsActions.GetTextLayoutResult) { null }?.action }
        assertTrue(texts.isNotEmpty())
        for (layoutOf in texts) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.runOnUiThread { layoutOf(layouts) }
            assertShownWhole(layouts.single())
        }
    }

    private fun assertTouchable(tag: String) {
        val bounds = node(tag).fetchSemanticsNode().touchBoundsInRoot
        val least = with(compose.density) { 48.dp.toPx() } - 1
        assertTrue("$tag: $bounds", bounds.width >= least && bounds.height >= least)
    }

    private fun announced(words: String) =
        compose.onAllNodesWithTag(TestTags.ANNOUNCEMENT).fetchSemanticsNodes().any { words in it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } }

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
