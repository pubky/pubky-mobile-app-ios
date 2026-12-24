package app.pubky.acknowledgements

import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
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
import app.pubky.navigation.PubkyApp
import app.pubky.settings.SettingsSection
import app.pubky.settings.SettingsTags
import app.pubky.ui.TestTags
import app.pubky.ui.tapInPlace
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

/** The licence notices, from Settings and back, over the notices the app ships. */
@RunWith(AndroidJUnit4::class)
class AcknowledgementsJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = File(context.cacheDir, "acknowledgements-journey-${UUID.randomUUID()}")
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

    private val notices = LicenceNotices.parse(asset(LicenceNotices.PATH))
    private val long = notices.entries.maxBy { entry -> entry.texts.sumOf { asset(it).length } }
    private val short = notices.entries.single { it.title == "Inter Tight" }

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aLongAndAShortTextOpenFromTheListAndBackReturnsToWhereItWas() {
        compose.setContent { PubkyTheme { PubkyApp(container) } }
        openList()
        assertPane(context.getString(R.string.acknowledgements))

        open(long)
        assertPane(long.title)
        // One text: the licence, the line over the text, then its paragraphs.
        val paragraphs = paragraphs(asset(long.texts.single()))
        assertTrue("a long one", paragraphs.size > 100)
        node(AcknowledgementTags.ENTRY).performScrollToIndex(1 + paragraphs.size)
        assertEndIsShown(paragraphs)
        node(AcknowledgementTags.BACK).performClick()
        waitFor { exists(AcknowledgementTags.LIST) }
        node(AcknowledgementTags.row(long.title)).assertIsDisplayed()

        open(short)
        node(AcknowledgementTags.ENTRY).performScrollToNode(hasText(paragraphs(asset(short.texts.single())).first()))
        pressBack()
        waitFor { exists(AcknowledgementTags.LIST) }
        pressBack()
        waitFor { exists(SettingsTags.section(SettingsSection.LEGAL)) }
    }

    @Test
    fun theOpenTextAndItsPlaceSurviveARotation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container) } }
        openList()
        open(long)
        val paragraphs = paragraphs(asset(long.texts.single()))
        node(AcknowledgementTags.ENTRY).performScrollToIndex(1 + paragraphs.size)
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(AcknowledgementTags.ENTRY) }
        node(AcknowledgementTags.TITLE).assertTextEquals(long.title)
        assertEndIsShown(paragraphs)
    }

    @Test
    fun everythingCanBeReadOnANarrowPhoneAtTwiceTheTextSize() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { PubkyApp(container) }
            }
        }
        openLegal()
        // The end of the legal card, which does not fit here.
        node(AcknowledgementTags.OPEN).performScrollTo()
        compose.waitForIdle()
        val place = node(AcknowledgementTags.OPEN).fetchSemanticsNode().boundsInRoot
        val scrolled = settingsScroll()
        assertTrue("the card is scrolled", scrolled > 0f)
        openFromLegal()
        assertTouchable(AcknowledgementTags.BACK)
        assertTextsAreWhole(AcknowledgementTags.LIST)
        for (entry in listOf(notices.entries.maxBy { it.title.length }, notices.entries.maxBy { it.licences.size })) {
            node(AcknowledgementTags.LIST).performScrollToNode(hasTestTag(AcknowledgementTags.row(entry.title)))
            node(AcknowledgementTags.row(entry.title)).performScrollTo()
            assertTouchable(AcknowledgementTags.row(entry.title))
            assertTextsAreWhole(AcknowledgementTags.LIST)
            open(entry)
            node(AcknowledgementTags.TITLE).assertTextEquals(entry.title)
            assertTextsAreWhole(AcknowledgementTags.ENTRY)
            node(AcknowledgementTags.BACK).performClick()
            waitFor { exists(AcknowledgementTags.LIST) }
        }
        node(AcknowledgementTags.BACK).performClick()
        waitFor { exists(AcknowledgementTags.OPEN) }
        compose.waitForIdle()
        assertEquals("the settings page is where it was", scrolled, settingsScroll(), 1f)
        assertEquals(place, node(AcknowledgementTags.OPEN).fetchSemanticsNode().boundsInRoot)
    }

    private fun openList() {
        openLegal()
        openFromLegal()
    }

    private fun openLegal() {
        waitFor { exists(TestTags.HOME_LIST) }
        compose.waitForIdle()
        node(TestTags.TAB_SETTINGS).performClick()
        waitFor { exists(TestTags.SCREEN_SETTINGS) }
        compose.waitForIdle()
        node(SettingsTags.tab(SettingsSection.LEGAL)).performScrollTo().performClick()
        waitFor { exists(SettingsTags.section(SettingsSection.LEGAL)) }
    }

    private fun openFromLegal() {
        compose.tapInPlace(AcknowledgementTags.OPEN, scrollTo = true)
        waitFor { exists(AcknowledgementTags.LIST) }
    }

    private fun settingsScroll(): Float {
        val page = hasAnyDescendant(hasTestTag(AcknowledgementTags.OPEN)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        return compose.onNode(page).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
    }

    private fun open(entry: LicenceEntry) {
        node(AcknowledgementTags.LIST).performScrollToNode(hasTestTag(AcknowledgementTags.row(entry.title)))
        // A row that is only partly in sight counts as found.
        compose.tapInPlace(AcknowledgementTags.row(entry.title), scrollTo = true)
        waitFor { exists(AcknowledgementTags.ENTRY) }
    }

    /** The same paragraph can stand in the licence before it too. */
    private fun assertEndIsShown(paragraphs: List<String>) {
        compose.onAllNodes(hasText(paragraphs.last()) and hasAnyAncestor(hasTestTag(AcknowledgementTags.ENTRY))).onLast().assertIsDisplayed()
    }

    private fun assertPane(title: String) {
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title)).assertExists()
        compose.onNode(hasTestTag(AcknowledgementTags.TITLE) and isHeading()).assertTextEquals(title)
    }

    /** Every text composed in the list with [tag]. */
    private fun assertTextsAreWhole(tag: String) {
        val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes()
            .mapNotNull { it.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action }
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

    private fun pressBack() = instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun asset(name: String) = context.assets.open("licenses/$name").bufferedReader().use { it.readText() }

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
