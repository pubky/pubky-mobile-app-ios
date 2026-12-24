package app.pubky.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TalkBack says a pane when it gets its name, and again with every other name it gets. */
class PaneNameTest {
    @Test
    fun aScreenWhoseTitleArrivesLateIsNamedOnceAndNotByWhatStoodInForIt() {
        val pane = PaneName()
        assertNull("still loading", pane.of("Profile", isSettled = false))
        assertEquals("Ada", pane.of("Ada", isSettled = true))
        assertEquals("a new name is no new screen", "Ada", pane.of("Ada Lovelace", isSettled = true))
        assertEquals("Ada", pane.of("Profile", isSettled = false))
    }
}
