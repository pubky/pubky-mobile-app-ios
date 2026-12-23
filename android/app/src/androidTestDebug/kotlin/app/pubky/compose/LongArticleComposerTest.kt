package app.pubky.compose

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.ui.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** The longest bodies an article can have, in the editor. How long they keep the main thread is logged; what a slow emulator needs is no limit for a phone. */
@RunWith(AndroidJUnit4::class)
class LongArticleComposerTest {
    @get:Rule
    val compose = createComposeRule()

    private val rig = ComposerRig()

    @After
    fun cleanUp() = rig.close()

    @Test
    fun theLongestTextCanBeTypedInAndPreviewed() = check("text", "A synthetic sentence of **some** length, with a #tag in it.\n\n".repeat(1_000).take(LENGTH - 10))

    @Test
    fun theLongestListCanBeTypedInAndPreviewed() = check("list", "- a\n".repeat(LENGTH / 4).dropLast(10))

    @Test
    fun theMostLinesCanBeTypedInAndPreviewed() = check("lines", "a\n".repeat(LENGTH / 2).dropLast(10))

    @Test
    fun theLongestParagraphCanBeTypedInAndPreviewed() = check("paragraph", "word ".repeat(LENGTH / 5).dropLast(10))

    private fun check(name: String, body: String) {
        val model = rig.model
        compose.setContent { rig.Around { Composer(model, close = {}) } }
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        compose.runOnUiThread { model.startArticle() }
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }

        blocked(name, "paste") { compose.runOnUiThread { model.textField.edit { replace(0, length, body) } } }
        assertEquals(body.length, rig.text.length)
        repeat(5) { blocked(name, "letter ${it + 1}") { compose.onNodeWithTag(TestTags.COMPOSER_ARTICLE_BODY).performTextInput("x") } }
        assertEquals(body.length + 5, rig.text.length)
        blocked(name, "to preview") { open("preview") }
        waitFor { exists(TestTags.articleBlock(0)) }
        val blocks = compose.onAllNodes(
            SemanticsMatcher("a block") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(BLOCK) == true },
            useUnmergedTree = true,
        ).fetchSemanticsNodes().size
        assertTrue("only those near the screen: $blocks", blocks in 1..60)
        blocked(name, "to the text") { open("content") }
        assertEquals(body.length + 5, rig.text.length)
    }

    private fun open(section: String) {
        compose.onNodeWithTag(TestTags.composerArticleSection(section)).performScrollTo().performClick()
    }

    /** Runs [action] until the screen is at rest, and asks the main thread for an answer all the while. */
    private fun blocked(body: String, name: String, action: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val longest = AtomicLong()
        val isDone = AtomicBoolean()
        val asking = thread {
            while (!isDone.get()) {
                val asked = SystemClock.uptimeMillis()
                val isAnswered = CountDownLatch(1)
                main.post { isAnswered.countDown() }
                isAnswered.await()
                longest.accumulateAndGet(SystemClock.uptimeMillis() - asked, ::maxOf)
                Thread.sleep(2)
            }
        }
        try {
            action()
            compose.waitForIdle()
        } finally {
            isDone.set(true)
            asking.join()
        }
        Log.i(LOG, "$body, $name: main thread busy for up to ${longest.get()} ms")
        assertTrue("$body, $name: ${longest.get()} ms", longest.get() < NOT_RESPONDING_MILLIS)
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 20_000L, condition = condition)

    private companion object {
        const val LOG = "LongArticleComposer"
        const val LENGTH = 50_000
        val BLOCK = TestTags.articleBlock(0).removeSuffix("0")

        /** When Android says that the app does not respond. */
        const val NOT_RESPONDING_MILLIS = 5_000L
    }
}
