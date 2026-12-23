package app.pubky.compose

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import app.pubky.debug.DebugPubkyApplication
import app.pubky.debug.ScriptedWrites
import app.pubky.nexus.FeedFilter
import app.pubky.ui.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        val opened = open(ScriptedWrites.Script.FAIL_ONCE)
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

    @Test
    fun aPublishOutlivesTheActivityItWasStartedIn() {
        val sentBefore = application.scriptedWrites.sent.size
        val opened = open(ScriptedWrites.Script.SLOW)
        compose.onNodeWithTag(TestTags.COMPOSER_TEXT).performTextInput("On its way")
        compose.onNodeWithTag(TestTags.COMPOSER_POST).performClick()
        waitFor { application.scriptedWrites.sent.size > sentBefore }
        opened.recreate()
        waitFor { exists(TestTags.SCREEN_COMPOSER) }
        assertTrue("still on its way", isPublishing())
        assertFalse(exists(TestTags.PUBLISH_NOTICE))

        waitFor { exists(TestTags.PUBLISH_NOTICE) }
        assertEquals("one notice", 1, compose.onAllNodesWithTag(TestTags.PUBLISH_NOTICE).fetchSemanticsNodes().size)
        waitFor { !exists(TestTags.SCREEN_COMPOSER) }
        assertEquals("one request", 1, application.scriptedWrites.sent.size - sentBefore)
        // It goes by itself, and neither it nor the composer is there for the next activity.
        waitFor { !exists(TestTags.PUBLISH_NOTICE) }
        opened.recreate()
        waitFor { exists(TestTags.HOME_COMPOSE) }
        compose.waitForIdle()
        assertFalse(exists(TestTags.PUBLISH_NOTICE))
        assertFalse(exists(TestTags.SCREEN_COMPOSER))
        assertEquals(1, application.scriptedWrites.sent.size - sentBefore)
    }

    @Test
    fun aDeletionOutlivesTheActivityItWasStartedIn() {
        val deletedBefore = application.scriptedWrites.deleted.size
        val opened = open(ScriptedWrites.Script.SUCCESS)
        compose.onNodeWithTag(TestTags.COMPOSER_TEXT).performTextInput("Not for long")
        compose.onNodeWithTag(TestTags.COMPOSER_POST).performClick()
        waitFor { exists(TestTags.PUBLISH_NOTICE) && !exists(TestTags.SCREEN_COMPOSER) }
        val post = onOwnPosts { published.onTop(FeedFilter(), emptyList()).first() }
        application.scriptedWrites.script = ScriptedWrites.Script.SLOW
        // The composer can be done before Home's first page is there.
        waitFor { isInHomeList(post.id) }
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(post.id)
        compose.onNode(hasTestTag(TestTags.POST_MENU) and hasAnyAncestor(hasTestTag(TestTags.postCard(post.id))), useUnmergedTree = true)
            .performScrollTo().performClick()
        waitFor { exists(TestTags.POST_MENU_DELETE) }
        compose.onNodeWithTag(TestTags.POST_MENU_DELETE).performClick()
        waitFor { exists(TestTags.POST_DELETE_CONFIRM) }
        compose.onNodeWithTag(TestTags.POST_DELETE_CONFIRM).performClick()
        waitFor { application.scriptedWrites.deleted.size > deletedBefore }
        opened.recreate()
        waitFor { exists(TestTags.HOME_LIST) }
        assertTrue("still on its way", onOwnPosts { deleted.isPending(post.id) && deleted.hides(post) })
        waitFor { onOwnPosts { !deleted.isPending(post.id) } }
        assertTrue("and accepted", onOwnPosts { deleted.hides(post) && deleted.lastError == null })
    }

    private fun <T> onOwnPosts(read: OwnPosts.() -> T): T {
        var value: Result<T>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            value = runCatching { checkNotNull(application.container.feed(application)).ownPosts.read() }
        }
        return checkNotNull(value).getOrThrow()
    }

    /** The debug app with an empty composer, whose post meets [script]. */
    private fun open(script: ScriptedWrites.Script): ActivityScenario<MainActivity> {
        val intent = Intent(application, MainActivity::class.java).putExtra(ScriptedWrites.EXTRA, script.value)
        val opened = ActivityScenario.launch<MainActivity>(intent).also { scenario = it }
        waitFor { exists(TestTags.HOME_COMPOSE) }
        compose.onNodeWithTag(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        return opened
    }

    private fun isPublishing(): Boolean {
        var isPublishing = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            isPublishing = application.container.feed(application)?.composers?.open?.isPublishing == true
        }
        return isPublishing
    }

    private fun typed() = compose.onNodeWithTag(TestTags.COMPOSER_TEXT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun isInHomeList(key: String): Boolean {
        val lists = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes(atLeastOneRootRequired = false)
        return lists.size == 1 && lists.single().config[SemanticsProperties.IndexForKey](key) >= 0
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 20_000L, condition = condition)
}
