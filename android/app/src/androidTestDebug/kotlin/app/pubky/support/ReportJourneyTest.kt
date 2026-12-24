package app.pubky.support

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedSupport
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.ui.NARROW_WITH_LARGE_TEXT
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.assertTextsAreWhole
import app.pubky.ui.assertTouchable
import app.pubky.ui.theme.PubkyTheme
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

/** iOS's `ReportPostUITests` in one journey through the app. The made-up support desk answers, so nothing reaches the real one. */
@RunWith(AndroidJUnit4::class)
class ReportJourneyTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "report-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0)
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private val post = SyntheticNexus.compositeId(SyntheticNexus.ADA, 1)

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aReportIsRefusedOnceThenSentAndCopyrightLeadsToTheWebsForm() {
        writes.support.toRefuse.set(1)
        compose.setContent { WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container) } } }
        waitFor { (compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(post) ?: -1) >= 0 }

        openReport()
        node(SupportTags.REPORT_CONTINUE).assertIsNotEnabled()
        for (issue in ReportIssue.entries) {
            val row = node(SupportTags.reportIssue(issue)).performScrollTo()
            row.assertTextEquals(context.getString(issue.label))
            assertTrue(row.fetchSemanticsNode().touchBoundsInRoot.height >= with(compose.density) { 48.dp.toPx() } - 1)
        }
        node(SupportTags.reportIssue(ReportIssue.HARASSMENT)).performScrollTo().performClick().assertIsSelected()
        node(SupportTags.REPORT_CONTINUE).assertIsEnabled().performClick()

        waitFor { exists(SupportTags.REPORT_REASON) }
        node(SupportTags.REPORT_COUNTER).assertTextEquals("0/1000")
        node(SupportTags.REPORT_SUBMIT).assertIsNotEnabled()
        node(SupportTags.REPORT_REASON).performTextInput("Spam and threats")
        node(SupportTags.REPORT_COUNTER).assertTextEquals("16/1000")
        node(SupportTags.REPORT_SUBMIT).performClick()
        waitFor { exists(SupportTags.REPORT_ERROR) }
        val error = node(SupportTags.REPORT_ERROR).performScrollTo().assertIsDisplayed().fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        waitFor { announced(error) }
        assertEquals("the reason is kept", "Spam and threats", node(SupportTags.REPORT_REASON).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)

        node(SupportTags.REPORT_SUBMIT).performClick()
        waitFor { exists(SupportTags.REPORT_DONE) }
        waitFor { announced(context.getString(R.string.report_sent)) }
        node(SupportTags.REPORT_DONE).performClick()
        waitFor { !exists(SupportTags.REPORT) }
        val (author, id) = post.split(':')
        val body = """{"pubky":"${SyntheticNexus.VIEWER.id}","postUrl":"https://pubky.app/post/$author/$id","issueType":"harassment","reason":"Spam and threats","name":"${SyntheticNexus.VIEWER.name}"}"""
        val sent = ScriptedSupport.Message("https://synthetic-web.invalid/api/report", body)
        assertEquals("one message for each tap", listOf(sent, sent), writes.support.received)

        openReport()
        node(SupportTags.reportIssue(ReportIssue.COPYRIGHT)).performScrollTo().performClick()
        node(SupportTags.REPORT_CONTINUE).performClick()
        waitFor { exists(TestTags.LEAVE) && !exists(SupportTags.REPORT) }
        node(TestTags.LEAVE_ADDRESS).assertTextEquals("https://pubky.app/copyright")
        node(TestTags.LEAVE_CANCEL).performClick()
        waitFor { !exists(TestTags.LEAVE) }
        assertEquals("nothing more was sent", 2, writes.support.received.size)
    }

    /** The form in the place of its window, which would ignore the size. */
    @Test
    fun everyStepIsWholeAndInReachOnANarrowPhoneAtTwiceTheTextSize() {
        val support = checkNotNull(checkNotNull(container.feed(context)).composers?.support)
        writes.support.toRefuse.set(1)
        compose.runOnUiThread { support.openReport("https://synthetic-web.invalid/post") }
        compose.setContent {
            DeviceConfigurationOverride(NARROW_WITH_LARGE_TEXT) {
                WithoutDeviceKeyboard { PubkyTheme { support.report?.let { ReportContent(it, open = {}) } } }
            }
        }
        // The viewer's name is one line, as on iOS.
        fun assertWhole() = assertTrue(compose.assertTextsAreWhole(SupportTags.REPORT, SyntheticNexus.VIEWER.name) > 0)
        assertWhole()
        for (issue in ReportIssue.entries) node(SupportTags.reportIssue(issue)).performScrollTo().assertIsDisplayed().assertTouchable()
        node(SupportTags.reportIssue(ReportIssue.SEXUAL_CONTENT)).performScrollTo().performClick().assertIsSelected()
        // The buttons do not scroll.
        node(SupportTags.REPORT_CANCEL).assertIsDisplayed().assertTouchable()
        node(SupportTags.REPORT_CONTINUE).assertIsDisplayed().assertTouchable().performClick()

        waitFor { exists(SupportTags.REPORT_REASON) }
        node(SupportTags.REPORT_REASON).performScrollTo().performTextInput("Spam and threats")
        node(SupportTags.REPORT_CANCEL).assertIsDisplayed().assertTouchable()
        node(SupportTags.REPORT_SUBMIT).assertIsDisplayed().assertTouchable().performClick()
        waitFor { exists(SupportTags.REPORT_ERROR) }
        node(SupportTags.REPORT_ERROR).performScrollTo().assertIsDisplayed()
        assertWhole()

        node(SupportTags.REPORT_SUBMIT).performClick()
        waitFor { exists(SupportTags.REPORT_DONE) }
        assertWhole()
        node(SupportTags.REPORT_DONE).assertIsDisplayed().assertTouchable()
    }

    private fun openReport() {
        node(TestTags.HOME_LIST).performScrollToKey(post)
        compose.onNode(hasTestTag(TestTags.POST_MENU) and hasAnyAncestor(hasTestTag(TestTags.postCard(post))), useUnmergedTree = true)
            .performScrollTo().performClick()
        waitFor { exists(SupportTags.POST_MENU_REPORT) }
        node(SupportTags.POST_MENU_REPORT).performClick()
        waitFor { exists(SupportTags.REPORT) }
    }

    private fun announced(words: String) =
        compose.onAllNodesWithTag(TestTags.ANNOUNCEMENT).fetchSemanticsNodes().any { words in it.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } }

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
