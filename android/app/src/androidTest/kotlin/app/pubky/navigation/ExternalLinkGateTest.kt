package app.pubky.navigation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.moderation.LocalProtections
import app.pubky.moderation.Protections
import app.pubky.moderation.ViewerPolicy
import app.pubky.posttext.WebUrl
import app.pubky.ui.TestTags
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
    val compose = createComposeRule()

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

    private fun show(confirms: Boolean): StateRestorationTester {
        val policy = object : ViewerPolicy {
            override val blursModerated = true
            override val mutedAuthors = emptySet<String>()
            override val confirmsLinks = confirms
        }
        return StateRestorationTester(compose).apply {
            setContent {
                PubkyTheme {
                    CompositionLocalProvider(LocalProtections provides Protections(policy = policy)) {
                        ExternalLinkGate { links = LocalExternalLinks.current }
                    }
                }
            }
        }
    }

    private fun asks() = compose.onAllNodesWithTag(TestTags.LEAVE).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun itShowsTheWholeAddressAndOpensItOnlyWhenTold() {
        val restoration = show(confirms = true)
        compose.runOnIdle { links.open(url) }
        compose.onNodeWithText(instrumentation.targetContext.getString(R.string.leave_title)).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.LEAVE_ADDRESS).assertTextEquals(url.address)
        compose.onNodeWithTag(TestTags.LEAVE_OPEN).assertTextEquals(instrumentation.targetContext.getString(R.string.leave_open, "www.example.com"))
        compose.onNodeWithTag(TestTags.LEAVE_CANCEL).performClick()
        compose.waitUntil { !asks() }
        assertEquals(emptyList<Intent>(), started.toList())

        compose.runOnIdle { links.open(url) }
        restoration.emulateSavedInstanceStateRestore()
        assertTrue("still asked after a recreation", asks())
        compose.onNodeWithTag(TestTags.LEAVE_OPEN).performClick()
        compose.waitUntil { started.size == 1 && !asks() }
        assertEquals(url.address, started.single().dataString)
    }

    @Test
    fun withTheSettingOffTheLinkOpensAtOnce() {
        show(confirms = false)
        compose.runOnIdle { links.open(url) }
        compose.waitUntil { started.size == 1 }
        assertTrue(!asks())
    }
}
