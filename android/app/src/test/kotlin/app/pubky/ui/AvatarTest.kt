package app.pubky.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    /** A flagged picture shown enlarged must not be clearer than the profile's header has it. */
    @Test
    fun aFlaggedPictureIsBlurredInProportionToItsSize() {
        for (small in listOf(24, 32, 64)) assertEquals(4f, avatarBlur(small.dp).value, 0f)
        for (large in listOf(96, 288, 362)) {
            assertTrue("$large dp", avatarBlur(large.dp).value / large >= avatarBlur(64.dp).value / 64)
        }
    }
}
