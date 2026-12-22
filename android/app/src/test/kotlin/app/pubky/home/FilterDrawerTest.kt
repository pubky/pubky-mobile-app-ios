package app.pubky.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterDrawerTest {
    /** iOS `SideDrawer`: past a third of the panel, at either of its widths. */
    @Test
    fun aDragPastAThirdOfTheWidthCloses() {
        for (width in listOf(256f, 360f)) {
            assertFalse("$width", isDraggedShut(-width / 3 + 1, width))
            assertTrue("$width", isDraggedShut(-width / 3 - 1, width))
        }
    }
}
