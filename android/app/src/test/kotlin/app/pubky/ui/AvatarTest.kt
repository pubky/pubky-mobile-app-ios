package app.pubky.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The placeholder's initial, as iOS's `AvatarView` takes it: the first whole character, upper-cased. */
class AvatarTest {
    @Test
    fun theInitialIsTheFirstWholeCharacterUpperCased() {
        assertEquals("A", initialOf("  ada "))
        assertEquals("an emoji with its skin tone and joiner", "\uD83D\uDC69\uD83C\uDFFD\u200D\uD83D\uDCBB", initialOf("\uD83D\uDC69\uD83C\uDFFD\u200D\uD83D\uDCBB Coder"))
        assertEquals("the letter with its accent", "E\u0301", initialOf("e\u0301mile"))
        assertNull(initialOf("   "))
    }
}
