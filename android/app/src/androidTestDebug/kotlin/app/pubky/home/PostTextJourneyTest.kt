package app.pubky.home

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * Reading a post with a mention, a hashtag, code and a web link in Home, on the debug build's synthetic feed. Every
 * activity the app tries to start is caught by the test's monitor and never launched, so nothing leaves the app.
 */
@RunWith(AndroidJUnit4::class)
class PostTextJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val cacheRoot = File(instrumentation.targetContext.cacheDir, "post-text-${UUID.randomUUID()}")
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
        cacheRoot.deleteRecursively()
    }

    @Test
    fun theWebLinkOpensTheBrowserTheMentionTheirProfileTheHashtagSearchAndAnyOtherTextThePost() {
        show()
        val id = SyntheticNexus.compositeId(SyntheticNexus.BO, 9)
        showPost(id)
        val shown = "Hello @${SyntheticNexus.CY.name}, in bold.\n\nSome code #literal for #synthetic readers.\n\nexample.com"
        waitFor { textOf(id) == shown }
        text(id).assertIsDisplayed()

        tap(id, "@${SyntheticNexus.CY.name}")
        waitFor { compose.onAllNodesWithTag(TestTags.PROFILE_NAME).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TestTags.PROFILE_NAME).assertTextEquals(SyntheticNexus.CY.name)
        compose.onNodeWithTag(TestTags.PROFILE_BACK).performClick()
        compose.waitForIdle()
        tap(id, "#synthetic")
        waitFor { compose.onAllNodesWithTag(TestTags.searchTag("synthetic")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(TestTags.SEARCH_BACK).performClick()
        compose.waitForIdle()
        tap(id, "#literal")
        compose.onNodeWithTag(TestTags.SCREEN_POST).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        compose.waitForIdle()
        assertEquals(emptyList<Intent>(), started.toList())

        tap(id, "example.com")
        compose.onNodeWithTag(TestTags.LEAVE_ADDRESS).assertTextEquals("https://www.example.com/a/page?of=links")
        assertEquals("not before the reader says so", emptyList<Intent>(), started.toList())
        compose.onNodeWithTag(TestTags.LEAVE_OPEN).performClick()
        waitFor { started.size == 1 }
        assertOpensThePage(started.single())

        // The same for a listener, as actions of the card: its author, then the mention, the hashtag and the web link.
        val actions = card(id).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(
            listOf(profileAction(SyntheticNexus.BO.name), profileAction(SyntheticNexus.CY.name)) +
                listOf("#synthetic", "example.com").map { string(R.string.post_a11y_open_link, it) },
            actions.map { it.label },
        )
        assertTrue(compose.runOnUiThread { actions.last().action() })
        compose.onNodeWithTag(TestTags.LEAVE_OPEN).performClick()
        waitFor { started.size == 2 }
        assertOpensThePage(started.last())
    }

    @Test
    fun aLinkToAPostOpensThatPost() {
        show()
        val id = SyntheticNexus.compositeId(SyntheticNexus.BO, 15)
        showPost(id)
        tap(id, "post by @")

        val linked = SyntheticNexus.compositeId(SyntheticNexus.ADA, 1)
        compose.onNode(hasTestTag(TestTags.postCard(linked)) and hasAnyAncestor(hasTestTag(TestTags.SCREEN_POST))).assertIsDisplayed()
        assertEquals(emptyList<Intent>(), started.toList())
    }

    @Test
    fun aMentionOfSomeoneNotInTheFeedTakesTheirNameOnceItIsLookedUp() {
        show()
        val id = SyntheticNexus.compositeId(SyntheticNexus.ADA, 14)
        showPost(id)
        waitFor { textOf(id)?.contains("@${SyntheticNexus.DEE.name} is looked up") == true }
        assertTrue(textOf(id).orEmpty().contains("@${shortPubky(SyntheticNexus.UNINDEXED.id)} has no profile"))
        waitFor {
            card(id).fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label } ==
                listOf(SyntheticNexus.ADA.name, SyntheticNexus.DEE.name, shortPubky(SyntheticNexus.UNINDEXED.id)).map(::profileAction)
        }
    }

    private fun string(id: Int, vararg values: Any): String = instrumentation.targetContext.getString(id, *values)

    private fun profileAction(name: String): String = string(R.string.post_a11y_open_profile, name)

    private fun assertOpensThePage(intent: Intent) {
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://www.example.com/a/page?of=links", intent.dataString)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue("in a task of its own", intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    private fun show() {
        val script = SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0)
        val container = AppContainer(syntheticHomeFeed(cacheRoot, SyntheticNexus(latencyMillis = 0, script = script)))
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
    }

    /** Scrolls to the post [id], showing the last post listed until its page has come. */
    private fun showPost(id: String) {
        waitFor { indexOf(id) >= 0 || indexOf(FIRST_PAGE_END) >= 0 }
        if (indexOf(id) < 0) {
            list().performScrollToKey(FIRST_PAGE_END)
            waitFor { indexOf(id) >= 0 }
        }
        list().performScrollToKey(id)
        compose.waitForIdle()
    }

    /** Taps the middle of the first [part] of the post's text, where it is drawn. */
    private fun tap(id: String, part: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        assertTrue(text(id).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) == true)
        val layout = layouts.single()
        val start = layout.layoutInput.text.text.indexOf(part)
        assertTrue("$part is not in the text", start >= 0)
        val middle = layout.getBoundingBox(start + part.length / 2).center
        text(id).performTouchInput { click(middle) }
        compose.waitForIdle()
    }

    private fun list() = compose.onNodeWithTag(TestTags.HOME_LIST)

    private fun card(id: String) = compose.onNodeWithTag(TestTags.postCard(id))

    private fun text(id: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(TestTags.POST_TEXT) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)

    private fun textOf(id: String): String? =
        text(id).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun indexOf(key: Any): Int {
        val lists = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes()
        return if (lists.isEmpty()) -1 else lists.single().config[SemanticsProperties.IndexForKey](key)
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        val FIRST_PAGE_END = SyntheticNexus.compositeId(SyntheticNexus.ADA, 10)
    }
}
