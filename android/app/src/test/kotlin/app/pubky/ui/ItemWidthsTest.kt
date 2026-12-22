package app.pubky.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ItemWidthsTest {
    @Test
    fun anItemThatNeedsMoreThanAnEqualShareGetsItAndTheOthersShareTheRest() {
        assertEquals(listOf(50f, 50f), itemWidths(listOf(10f, 40f), 100f))
        assertEquals(listOf(60f, 20f, 20f), itemWidths(listOf(60f, 10f, 15f), 100f))
        // The share left by the widest is too little for the second widest too.
        assertEquals(listOf(50f, 28f, 11f, 11f), itemWidths(listOf(50f, 28f, 1f, 2f), 100f))
        assertEquals(listOf(80f, 40f), itemWidths(listOf(80f, 40f), 100f))
    }
}
