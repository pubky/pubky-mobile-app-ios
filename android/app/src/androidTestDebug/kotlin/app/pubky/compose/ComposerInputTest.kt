package app.pubky.compose

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.debug.SyntheticNexus
import app.pubky.ui.TestTags
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The composer's text under a keyboard that composes, as every Android keyboard does. The test is the keyboard: it has the field's own
 * [InputConnection], and between two of its calls the screen and the model have had their say.
 */
@OptIn(ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
class ComposerInputTest {
    @get:Rule
    val compose = createComposeRule()

    private val rig = ComposerRig()
    private var request: PlatformTextInputMethodRequest? = null

    @After
    fun cleanUp() = rig.close()

    @Test
    fun whatIsComposedAtTheLimitStaysWholeUntilItIsCommittedAndIsThenCut() {
        show()
        type { commitText(a(1_998), 1) }
        for (typed in listOf("に", "にほ", "にほん", "日本語")) {
            type { setComposingText(typed, 1) }
            assertEquals(a(1_998) + typed, rig.text)
            assertEquals("still being composed", TextRange(1_998, 1_998 + typed.length), rig.model.textField.composition)
        }
        assertFalse(rig.model.canPublish)
        type { finishComposingText() }
        assertEquals("as much as fits", a(1_998) + "日本", rig.text)
        assertEquals(TextRange(2_000), rig.model.textField.selection)

        // Committed in one call, a character of two halves is in or out whole.
        type { deleteSurroundingText(1, 0) }
        type { setComposingText("so", 1) }
        type { commitText("😀", 1) }
        assertEquals(a(1_998) + "日", rig.text)
        type { deleteSurroundingText(1, 0) }
        type { commitText("😀", 1) }
        assertEquals(a(1_998) + "😀", rig.text)
        type { deleteSurroundingTextInCodePoints(1, 0) }
        assertEquals(a(1_998), rig.text)
    }

    @Test
    fun theKeyboardReplacesAndDeletesAroundWhatItComposes() {
        show()
        type { commitText("say ", 1) }
        type { setComposingText("helo", 1) }
        // Compose deletes before the caret, also in what is composed, and the rest of it is composed on.
        type { deleteSurroundingText(1, 0) }
        assertEquals("say hel", rig.text)
        assertEquals(TextRange(4, 7), rig.model.textField.composition)
        type { setComposingText("hell", 1) }
        type { commitText("hello ", 1) }
        assertEquals("say hello ", rig.text)
        assertNull(rig.model.textField.composition)
        // Autocorrection of a word already written, and a dead key.
        type { setComposingRegion(4, 9) }
        type { setComposingText("hallo", 1) }
        type { finishComposingText() }
        assertEquals("say hallo ", rig.text)
        type { setSelection(10, 10) }
        type { setComposingText("´", 1) }
        type { commitText("é", 1) }
        assertEquals("say hallo é", rig.text)
    }

    @Test
    fun theFieldSaysWhatAnEditReplaced() {
        show()
        type { commitText(".", 1) }
        type { setSelection(0, 1) }
        // Put in as a paste from the menu is, not by the keyboard.
        compose.onNodeWithTag(TestTags.COMPOSER_TEXT).performTextInput("x".repeat(2_000) + ".")
        compose.waitForIdle()
        assertEquals("x".repeat(2_000), rig.text)

        // The keyboard's are reported without what they share with the selection: the known limit.
        type { setSelection(0, 2_000) }
        type { commitText(".", 1) }
        type { setSelection(0, 1) }
        type { commitText("x".repeat(2_000) + ".", 1) }
        assertEquals("x".repeat(1_999) + ".", rig.text)

        // A correction in one batch, elsewhere than what was selected before.
        val full = a(1_990) + "helo world"
        type { setSelection(0, 2_000) }
        type { commitText(full, 1) }
        type { setSelection(1_990, 2_000) }
        type {
            beginBatchEdit()
            setSelection(2_000, 2_000)
            setComposingRegion(1_990, 1_994)
            commitText("hello", 1)
            setSelection(2_001, 2_001)
            endBatchEdit()
        }
        assertEquals(full, rig.text)
    }

    @Test
    fun aMentionChosenWhileItIsComposedTakesItsPlaceAndTypingGoesOnAfterIt() {
        show()
        type { commitText("👍 @ there", 1) }
        type { setSelection(4, 4) }
        type { setComposingText("Fix", 1) }
        type { setComposingText("Fixture", 1) }
        val ada = SyntheticNexus.ADA.id
        compose.waitUntil(10_000) { exists(TestTags.mentionSuggestion(ada)) }
        assertEquals(TextRange(4, 11), rig.model.textField.composition)
        compose.onNodeWithTag(TestTags.mentionSuggestion(ada)).performClick()
        compose.waitForIdle()

        val mention = "👍 pubky$ada "
        assertEquals("$mention there", rig.text)
        assertEquals(TextRange(mention.length), rig.model.textField.selection)
        assertNull(rig.model.textField.composition)
        assertFalse(exists(TestTags.MENTION_SUGGESTIONS))
        type { setComposingText("hi", 1) }
        type { setComposingText("hi,", 1) }
        type { finishComposingText() }
        assertEquals("${mention}hi, there", rig.text)
    }

    @Test
    fun postTakesWhatIsStillBeingComposed() {
        show()
        type { commitText("say ", 1) }
        type { setComposingText("にほん", 1) }
        compose.onNodeWithTag(TestTags.COMPOSER_POST).performClick()
        compose.waitUntil(10_000) { rig.model.phase == ComposerModel.Phase.Published }
        assertEquals(listOf("say にほん"), rig.writes.published.map { it.content })
        assertNull(rig.model.textField.composition)
    }

    @Test
    fun aTagStaysAsItIsComposedAndIsTidiedOnceItIsCommitted() {
        show()
        focusTheTagField()
        for (typed in listOf("A", "Ar", "Art")) {
            type { setComposingText(typed, 1) }
            assertEquals(typed, tagField())
            assertEquals("without what no tag can hold", typed.lowercase(), rig.model.tagDraft)
        }
        type { finishComposingText() }
        assertEquals("art", tagField())
        type { commitText(", x", 1) }
        assertEquals("artx", tagField())
        // Done takes a word that is still composed, tidied too.
        type { setComposingText(" Y", 1) }
        type { performEditorAction(EditorInfo.IME_ACTION_DONE) }
        assertEquals(listOf("artxy"), rig.model.explicitTags)
        assertEquals("", tagField())
    }

    @Test
    fun theAtButtonAndAPersonChosenGoBackToTheTextFromTheTagField() {
        show()
        type { commitText("hi", 1) }
        focusTheTagField()
        compose.onNodeWithTag(TestTags.COMPOSER_MENTION).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(TestTags.COMPOSER_TEXT).assertIsFocused()
        type { commitText("fix", 1) }
        assertEquals("hi @fix", rig.text)
        assertEquals("", tagField())

        val ada = SyntheticNexus.ADA.id
        compose.waitUntil(10_000) { exists(TestTags.mentionSuggestion(ada)) }
        focusTheTagField()
        compose.onNodeWithTag(TestTags.mentionSuggestion(ada)).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(TestTags.COMPOSER_TEXT).assertIsFocused()
        type { commitText("!", 1) }
        assertEquals("hi pubky$ada !", rig.text)
    }

    /** The keyboard is then the tag field's. */
    private fun focusTheTagField() {
        val before = request
        compose.onNodeWithTag(TestTags.COMPOSER_TAG_FIELD).performScrollTo().performClick()
        compose.waitUntil(10_000) { request !== before }
        compose.onNodeWithTag(TestTags.COMPOSER_TAG_FIELD).assertIsFocused()
    }

    private fun tagField() = compose.onNodeWithTag(TestTags.COMPOSER_TAG_FIELD).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    /** The composer, whose keyboard the test is, once the text has the focus. */
    private fun show() {
        compose.setContent {
            rig.Around {
                InterceptPlatformTextInput(
                    interceptor = { asked, _ ->
                        connection = asked.createInputConnection(EditorInfo())
                        request = asked
                        awaitCancellation()
                    },
                ) { ComposerContent(rig.model, ComposerPickers({}, {}), cancel = {}) }
            }
        }
        compose.waitUntil(10_000) { request != null }
        type { assertTrue(setSelection(0, 0)) }
    }

    /** One call of the keyboard, and what the app makes of it. */
    private fun type(call: InputConnection.() -> Unit) {
        compose.runOnIdle { connection.call() }
        compose.waitForIdle()
    }

    /** The focused field's. */
    private lateinit var connection: InputConnection

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun a(count: Int) = "a".repeat(count)
}
