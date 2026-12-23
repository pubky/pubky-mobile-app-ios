package app.pubky.home

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the tag field keeps of what is typed. `TagJourneyTest` has the same on a device, whose [java.text.BreakIterator] is another one. */
class TagFieldTest {
    @Test
    fun theFieldTakesTwentyWholeCharacters() {
        for (label in listOf("x".repeat(20), "x".repeat(19) + "\uD83D\uDC4D\uD83C\uDFFD", "x".repeat(20) + "\u0301")) {
            assertEquals(label, kept(label))
            assertEquals(label, kept(label + "yyyyy"))
        }
        assertEquals("", kept(""))
        assertEquals("short", kept("short"))
    }

    private fun kept(typed: String) = typed.substring(0, endOfTyped(typed))
}
