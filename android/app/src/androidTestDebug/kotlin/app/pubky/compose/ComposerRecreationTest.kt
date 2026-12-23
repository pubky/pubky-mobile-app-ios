package app.pubky.compose

import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import app.pubky.R
import app.pubky.debug.AccountLaunches
import app.pubky.debug.AccountScript
import app.pubky.debug.DebugPubkyApplication
import app.pubky.debug.ScriptedWrites
import app.pubky.nexus.FeedFilter
import app.pubky.ui.TestTags
import kotlinx.coroutines.Job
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

    /** What a test may have the homeserver's answers wait for. */
    private val answers = Job()

    /** The tests share one process: the next one finds no composer. */
    @After
    fun leave() {
        answers.complete()
        application.scriptedWrites.held = null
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
        application.scriptedWrites.held = answers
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
        waitFor { exists(TestTags.ANNOUNCEMENT) }
        assertTrue("still on its way", onOwnPosts { deleted.isPending(post.id) && deleted.hides(post) })

        val heard = mutableListOf(said())
        fun listen() = said().let { if (it != heard.last()) heard += it }
        answers.complete()
        waitFor {
            listen()
            heard.size > 1 && heard.last() == null
        }
        // Longer than the words stay, so that a second time would begin.
        repeat(100) {
            compose.mainClock.advanceTimeBy(50)
            listen()
        }
        assertEquals("told once, here", listOf(null, application.getString(R.string.post_a11y_deleted), null), heard)
        assertTrue("and accepted", onOwnPosts { !deleted.isPending(post.id) && deleted.hides(post) && deleted.lastError == null })
    }

    /** What accessibility services are told at this moment. */
    private fun said(): String? = compose.onAllNodesWithTag(TestTags.ANNOUNCEMENT).fetchSemanticsNodes(atLeastOneRootRequired = false)
        .singleOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()

    private fun <T> onOwnPosts(read: OwnPosts.() -> T): T {
        var value: Result<T>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            value = runCatching { checkNotNull(application.container.feed(application)).ownPosts.read() }
        }
        return checkNotNull(value).getOrThrow()
    }

    /** The debug app with an empty composer, whose post meets [script]. */
    private fun open(script: ScriptedWrites.Script): ActivityScenario<MainActivity> {
        val intent = Intent(application, MainActivity::class.java)
            .putExtra(AccountScript.EXTRA, AccountLaunches.FEED)
            .putExtra(ScriptedWrites.EXTRA, script.value)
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
