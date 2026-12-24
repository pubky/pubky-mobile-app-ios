package app.pubky.navigation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.moderation.LocalProtections
import app.pubky.moderation.Protections
import app.pubky.moderation.ViewerPolicy
import app.pubky.posttext.WebUrl
import app.pubky.ui.NarrowPhoneWithLargeText
import app.pubky.ui.TestTags
import app.pubky.ui.assertTextsAreWhole
import app.pubky.ui.assertTouchable
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections

/** "Leave Pubky?" by itself. The test's monitor catches what the app tries to start, so nothing leaves it. */
@RunWith(AndroidJUnit4::class)
class ExternalLinkGateTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val started: MutableList<Intent> = Collections.synchronizedList(mutableListOf())
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            started += intent
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }
    private val url = checkNotNull(WebUrl.parse("https://user@www.example.com:8443/a/page?of=links#end"))
    private lateinit var links: ExternalLinks

    @Before
    fun catchIntents() = instrumentation.addMonitor(monitor)

    @After
    fun letGo() = instrumentation.removeMonitor(monitor)

    private fun show(confirms: Boolean): StateRestorationTester = StateRestorationTester(compose).apply { setContent { Gate(confirms) } }

    @Composable
    private fun Gate(confirms: Boolean) {
        val policy = object : ViewerPolicy {
            override val blursModerated = true
            override val mutedAuthors = emptySet<String>()
            override val confirmsLinks = confirms
        }
        PubkyTheme {
            CompositionLocalProvider(LocalProtections provides Protections(policy = policy)) {
                ExternalLinkGate { links = LocalExternalLinks.current }
            }
        }
    }

    private fun asks() = compose.onAllNodesWithTag(TestTags.LEAVE).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun itShowsTheWholeAddressAndOpensItOnlyWhenTold() {
        show(confirms = true)
        compose.runOnIdle { links.open(url) }
        compose.onNodeWithText(instrumentation.targetContext.getString(R.string.leave_title)).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.LEAVE_ADDRESS).assertTextEquals(url.address)
        compose.onNodeWithTag(TestTags.LEAVE_OPEN).assertTextEquals(instrumentation.targetContext.getString(R.string.leave_open, "www.example.com"))
        compose.onNodeWithTag(TestTags.LEAVE_CANCEL).performClick()
        compose.waitUntil { !asks() }
        assertEquals(emptyList<Intent>(), started.toList())

        compose.runOnIdle { links.open(url) }
        compose.onNodeWithTag(TestTags.LEAVE_OPEN).performClick()
        compose.waitUntil { started.size == 1 && !asks() }
        assertEquals(url.address, started.single().dataString)
    }

    @Test
    fun aRotationKeepsTheQuestion() {
        // The activity's own content, as in the app: the rule sets its content only once.
        fun showInActivity() = compose.activityRule.scenario.onActivity { it.setContent { Gate(confirms = true) } }
        showInActivity()
        compose.runOnIdle { links.open(url) }
        compose.waitUntil { asks() }

        compose.activityRule.scenario.recreate()
        showInActivity()
        compose.onNodeWithTag(TestTags.LEAVE_ADDRESS).assertTextEquals(url.address)
    }

    @Test
    fun onANarrowPhoneAtTwiceTheTextSizeTheQuestionIsWholeAndALongAddressScrolls() {
        compose.setContent { NarrowPhoneWithLargeText { Gate(confirms = true) } }
        val long = checkNotNull(WebUrl.parse("https://www.example.com/" + "a-long-way/".repeat(40)))
        for (asked in listOf(url, long)) {
            compose.runOnIdle { links.open(asked) }
            compose.waitUntil { asks() }
            assertTrue("the title, the address and two buttons", compose.assertTextsAreWhole(TestTags.LEAVE) >= 4)
            compose.onNodeWithTag(TestTags.LEAVE_ADDRESS).assertTextEquals(asked.address).assertIsDisplayed()
            if (asked == long) assertAddressScrollsToItsEnd()
            compose.onNodeWithTag(TestTags.LEAVE_OPEN).assertIsDisplayed().assertTouchable()
            compose.onNodeWithTag(TestTags.LEAVE_CANCEL).assertIsDisplayed().assertTouchable().performClick()
            compose.waitUntil { !asks() }
        }
    }

    private fun assertAddressScrollsToItsEnd() {
        val address = compose.onNodeWithTag(TestTags.LEAVE_ADDRESS)
        fun range() = address.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val end = range().maxValue()
        assertTrue("it has $end to scroll", end > 0f)
        address.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, end) }
        compose.waitUntil("the address is at its end", 5_000L) { range().value() == end }
    }

    /** A link can carry a token, so nothing of it is in the saved state; and a shell that has left takes its question along. */
    @Test
    fun theQuestionIsNotSavedAndClosesWithItsShell() {
        val restoration = show(confirms = true)
        compose.runOnIdle { links.open(url) }
        compose.waitUntil { asks() }
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertTrue(!asks())
        assertEquals(emptyList<Intent>(), started.toList())
    }

    @Test
    fun withTheSettingOffTheLinkOpensAtOnce() {
        show(confirms = false)
        compose.runOnIdle { links.open(url) }
        compose.waitUntil { started.size == 1 }
        assertTrue(!asks())
    }
}
