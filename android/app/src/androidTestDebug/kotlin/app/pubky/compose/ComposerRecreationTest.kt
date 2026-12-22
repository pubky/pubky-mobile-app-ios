package app.pubky.compose

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.debug.DebugPubkyApplication
import app.pubky.debug.ScriptedWrites
import app.pubky.ui.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The composer of the debug app itself, opened with the extra that says what becomes of its posts. */
@RunWith(AndroidJUnit4::class)
class ComposerRecreationTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DebugPubkyApplication
    private var scenario: ActivityScenario<MainActivity>? = null

    /** The tests share one process: the next one finds no composer. */
    @After
    fun leave() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            application.scriptedWrites.script = ScriptedWrites.Script.SUCCESS
            application.container.feed(application)?.composers?.let { composers ->
                composers.open?.discard()
                composers.close()
            }
        }
        scenario?.close()
    }

    @Test
    fun aRebuiltActivityHasTheSameComposerAndAFailedPostIsTriedAgainFromIt() {
        val sentBefore = application.scriptedWrites.sent.size
        val opened = ActivityScenario.launch<MainActivity>(Intent(application, MainActivity::class.java).putExtra(ScriptedWrites.EXTRA, "failOnce")).also { scenario = it }
        waitFor { exists(TestTags.HOME_COMPOSE) }
        compose.onNodeWithTag(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        compose.onNodeWithTag(TestTags.COMPOSER_TEXT).performTextInput("Half a tho")
        opened.recreate()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        assertEquals("Half a tho", typed())
        compose.onNodeWithTag(TestTags.COMPOSER_TEXT).performTextInput("ught")
        assertEquals("the caret stayed at the end", "Half a thought", typed())

        compose.onNodeWithTag(TestTags.COMPOSER_POST).performClick()
        waitFor { exists(TestTags.COMPOSER_ERROR) }
        // And one that failed is still that one.
        opened.recreate()
        waitFor { exists(TestTags.COMPOSER_ERROR) }
        compose.onNodeWithTag(TestTags.COMPOSER_POST).performClick()
        waitFor { exists(TestTags.PUBLISH_NOTICE) && !exists(TestTags.SCREEN_COMPOSER) }
        val sent = application.scriptedWrites.sent.drop(sentBefore)
        assertEquals(2, sent.size)
        assertEquals(1, sent.distinct().size)
    }

    private fun typed() = compose.onNodeWithTag(TestTags.COMPOSER_TEXT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 20_000L, condition = condition)
}
