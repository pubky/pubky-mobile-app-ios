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

    @Test
    fun aPostThatCouldNotBeLoadedIsNamedAndNamedAnewOnlyWhenItTurnsOutToBeACollection() {
        for (found in listOf("Collection", "Post")) {
            val pane = PaneName()
            assertNull("still loading", pane.of("Post", isSettled = false))
            assertEquals("failed", "Post", pane.of("Post", isSettled = false, standsIn = true))
            assertEquals("tried again, and not without a name meanwhile", "Post", pane.of("Post", isSettled = false))
            assertEquals(found, pane.of(found, isSettled = true))
            assertEquals("kept", found, pane.of("Another", isSettled = false, standsIn = true))
        }
    }
}
