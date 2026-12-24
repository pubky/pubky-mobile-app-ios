package app.pubky.settings

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.then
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
import app.pubky.navigation.PubkyApp
import app.pubky.support.SupportTags
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/** Settings' FAQ and legal tabs: the iPhone app's `SettingsLegalUITests`. The browser is never started, only asked for. */
@RunWith(AndroidJUnit4::class)
class HelpAndLegalJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = File(context.cacheDir, "help-journey-${UUID.randomUUID()}")
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container = AppContainer(
        syntheticHomeFeed(
            root,
            SyntheticNexus(latencyMillis = 0),
            login = writes.login,
            composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope),
            preferences = writes.preferences(File(root, "preferences"), scope),
        ),
    )

    private val started: MutableList<Intent> = Collections.synchronizedList(mutableListOf())
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            started += intent
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    @Before
    fun catchIntents() = instrumentation.addMonitor(monitor)

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(monitor)
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun eachLegalPageOpensInTheBrowserAndSettingsStaysBehindIt() {
        show()
        open(SettingsSection.LEGAL)
        // Terms a second time, as on iOS: a page can be opened again.
        for (page in listOf(SettingsPage.TERMS, SettingsPage.PRIVACY, SettingsPage.TERMS)) assertOpens(page)
        node(SettingsTags.section(SettingsSection.LEGAL)).assertIsDisplayed()
    }

    @Test
    fun theUserGuideAndSupportOpenInTheBrowser() {
        show()
        open(SettingsSection.HELP)
        for (page in listOf(SettingsPage.GUIDE, SettingsPage.SUPPORT)) assertOpens(page)
        assertTrue(exists(SettingsTags.section(SettingsSection.HELP)))
    }

    @Test
    fun everyQuestionShowsItsAnswerAndHidesItAgain() {
        show()
        open(SettingsSection.HELP)
        val questions = FAQ.flatMap { it.questions }
        assertEquals("iOS's", 13, questions.size)
        questions.forEachIndexed { index, question ->
            question(index).assert(hasText(string(question.text))).assert(!hasText(string(question.answer)))
            assertTrue("it says it is closed", SemanticsActions.Expand in question(index).fetchSemanticsNode().config)
            question(index).performClick().assert(hasText(string(question.answer)))
            assertTrue("it says it is open", SemanticsActions.Collapse in question(index).fetchSemanticsNode().config)
            question(index).performClick().assert(!hasText(string(question.answer)))
        }
    }

    @Test
    fun theTabAndAnOpenAnswerSurviveARotation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container) } }
        waitFor { exists(TestTags.HOME_LIST) }
        open(SettingsSection.HELP)
        question(1).performClick()
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(SettingsTags.section(SettingsSection.HELP)) }
        node(SettingsTags.tab(SettingsSection.HELP)).assertIsSelected()
        question(1).assert(hasText(string(FAQ.first().questions[1].answer)))

        // So does what is typed in the feedback form, a window over it.
        node(SupportTags.SEND_FEEDBACK).performScrollTo().performClick()
        waitFor { exists(SupportTags.FEEDBACK_TEXT) }
        node(SupportTags.FEEDBACK_TEXT).performTextInput("Half a thought")
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(SupportTags.FEEDBACK_TEXT) }
        node(SupportTags.FEEDBACK_TEXT).assert(hasText("Half a thought"))
        node(SupportTags.FEEDBACK_CANCEL).performClick()
        node(SupportTags.FEEDBACK_DISCARD).performClick()
        waitFor { !exists(SupportTags.FEEDBACK) }
    }

    @Test
    fun everythingCanBeReachedOnANarrowPhoneAtTwiceTheTextSize() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { PubkyApp(container) }
            }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        open(SettingsSection.HELP)
        question(0).performClick()
        for (tag in listOf(SettingsTags.question(12), SettingsTags.page(SettingsPage.GUIDE), SettingsTags.page(SettingsPage.SUPPORT), SettingsTags.VERSION)) {
            node(tag).performScrollTo().assertIsDisplayed()
        }
        open(SettingsSection.LEGAL)
        for (page in listOf(SettingsPage.TERMS, SettingsPage.PRIVACY)) node(SettingsTags.page(page)).performScrollTo().assertIsDisplayed()
    }

    private fun show() {
        compose.setContent { PubkyTheme { PubkyApp(container) } }
        waitFor { exists(TestTags.HOME_LIST) }
        compose.waitForIdle()
    }

    private fun open(section: SettingsSection) {
        node(TestTags.TAB_SETTINGS).performClick()
        waitFor { exists(TestTags.SCREEN_SETTINGS) }
        compose.waitForIdle()
        node(SettingsTags.tab(section)).performScrollTo().performClick()
        waitFor { exists(SettingsTags.section(section)) }
    }

    private fun assertOpens(page: SettingsPage) {
        started.clear()
        node(SettingsTags.page(page)).performScrollTo().performClick()
        waitFor { started.isNotEmpty() }
        val intent = started.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        val expected = when (page) {
            SettingsPage.GUIDE -> "https://support.synonym.to/hc/pubky-app-help-center/en"
            SettingsPage.SUPPORT -> "https://t.me/pubkychat"
            SettingsPage.TERMS -> "https://pubky.app/terms-of-use"
            SettingsPage.PRIVACY -> "https://pubky.app/privacy-policy"
        }
        assertEquals(expected, intent.dataString)
        assertFalse("the app's own page: no question", exists(TestTags.LEAVE))
    }

    private fun question(index: Int): SemanticsNodeInteraction = node(SettingsTags.question(index)).performScrollTo()

    private fun string(id: Int) = context.getString(id)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
