package app.pubky.compose

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange

/**
 * The text of a field that holds [limit] characters ([ComposeRules.length]): a composer's text, and an article's title.
 *
 * The text is [field]'s alone. The keyboard and this change it there, and nothing copies it back, so what an input method is still
 * composing is never replaced by an older text. The limit waits for it: it applies to what was put in once that is no longer being
 * composed ([changed]). Until then the text can be over the limit. One that was opened over it stays whole and only gets shorter.
 *
 * On the main thread.
 */
class LimitedText internal constructor(
    initial: String,
    /**
     * Whether what would run over the limit is refused whole, as iOS's title does it, and not cut to what fits. A word that was being composed is
     * cut all the same: iOS sees it letter by letter, and takes those that fit.
     */
    private val refusesWhole: Boolean = false,
    private val limit: () -> Int,
) {
    val field = TextFieldState(initial)

    /** The text at the last [changed]. */
    internal var text: String = initial
        private set

    /** The text at the last [changed] while nothing was being composed: the limit measures against that. */
    private var settled = initial
    private var wasComposed = false

    /** How much of [settled] the user's edits since have left alone, from its start and from its end. What is between was replaced. */
    private var untouchedStart = Int.MAX_VALUE
    private var untouchedEnd = Int.MAX_VALUE

    /**
     * For the field of [field]: it only reads what each edit of the user replaces, and changes nothing, which leaves a composition as it is.
     *
     * Pasting from the menu and a hardware keyboard replace what they say. Of the keyboard's edits Compose reports only what differs: where its
     * text starts or ends like the selection it replaces, the part they share counts as untouched. That shows only when the result would run
     * over the limit: the shared end stays, and what was put in is cut before it. After one edit nothing the user did not replace is lost. Of edits
     * in several places before the text has settled, all from the first place to the last counts as replaced: when the result runs over the
     * limit, untouched text between them can be cut too. Undo, redo and [TextFieldState.edit] are not
     * seen here; [ComposeRules.fittingEdit] then compares the texts.
     */
    val inputTransformation = InputTransformation {
        for (index in 0 until changes.changeCount) {
            val replaced = changes.getOriginalRange(index)
            untouchedStart = minOf(untouchedStart, replaced.min)
            untouchedEnd = minOf(untouchedEnd, originalText.length - replaced.max)
        }
    }

    /**
     * [field] changed: its text, its caret, or what is being composed. While something is being composed the text is left alone, over the limit or
     * not. Whether [text] is another now.
     */
    internal fun changed(): Boolean {
        if (field.composition == null) {
            if (field.text.toString() != settled) applyLimit()
            settle(field.text.toString())
        } else {
            wasComposed = true
        }
        val now = field.text.toString()
        if (now == text) return false
        text = now
        return true
    }

    private fun applyLimit() {
        val now = field.text.toString()
        val caret = field.selection.end
        val fitting = when {
            !refusesWhole || wasComposed -> {
                val replaced = if (untouchedStart == Int.MAX_VALUE) null else untouchedStart until settled.length - untouchedEnd
                ComposeRules.fittingEdit(settled, now, caret, limit(), replaced)
            }
            ComposeRules.length(now) <= limit() || ComposeRules.length(now) < ComposeRules.length(settled) -> return
            else -> ComposeRules.Edited(settled, (settled.length - (now.length - caret)).coerceIn(0, settled.length))
        }
        if (fitting.text != now) put(fitting)
    }

    private fun settle(text: String) {
        settled = text
        wasComposed = false
        untouchedStart = Int.MAX_VALUE
        untouchedEnd = Int.MAX_VALUE
    }

    /** Back to [text]: what was typed since, in the moment before the field became read-only, is not taken. */
    internal fun revert() {
        if (field.text.toString() != text) put(ComposeRules.Edited(text, text.length))
        settle(text)
    }

    /** Ends what the input method is composing and keeps it, as the keyboard itself does. */
    internal fun commitComposition() {
        val composing = field.composition ?: return
        val caret = field.selection
        field.edit {
            // Put in again as it is: that is what ends a composition from here.
            replace(composing.start, composing.end, asCharSequence().substring(composing.start, composing.end))
            selection = caret
        }
    }

    /** Changes only what differs, so the rest keeps its place for the keyboard. */
    internal fun put(edited: ComposeRules.Edited) {
        val old = field.text.toString()
        val start = old.commonPrefixWith(edited.text).length
        val end = old.substring(start).commonSuffixWith(edited.text.substring(start)).length
        field.edit {
            replace(start, old.length - end, edited.text.substring(start, edited.text.length - end))
            selection = TextRange(edited.caret)
        }
    }

    override fun toString(): String = "LimitedText(<redacted>)"
}
