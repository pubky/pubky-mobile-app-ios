package app.pubky.home

import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * All of the text is drawn: no line is ellipsized or wider than the text's own box, the last line ends with the
 * text, and every line fits the box's height. Not `hasVisualOverflow`: a `Text`'s semantics lay it out again at the
 * full width it was offered but report the size it took, so a text narrower than its row counts as overflowing.
 */
internal fun assertShownWhole(layout: TextLayoutResult) {
    val text = layout.layoutInput.text
    assertFalse("$text: more lines than allowed, or cut in height", layout.didOverflowHeight)
    for (line in 0 until layout.lineCount) {
        assertFalse("$text: line $line ellipsized", layout.isLineEllipsized(line))
        // The box is a whole number of pixels.
        assertTrue("$text: line $line cut", layout.getLineRight(line) - layout.getLineLeft(line) <= layout.size.width + 1f)
    }
    assertEquals("$text: its end is not shown", text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
}
