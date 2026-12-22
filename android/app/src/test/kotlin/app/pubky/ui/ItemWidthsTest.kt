package app.pubky.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemWidthsTest {
    @Test
    fun anItemThatNeedsMoreThanAnEqualShareGetsItAndTheOthersShareTheRest() {
        assertWidths(listOf(50, 50), listOf(10, 40), 100)
        assertWidths(listOf(60, 20, 20), listOf(60, 10, 15), 100)
        // The share left by the widest is too little for the second widest too.
        assertWidths(listOf(50, 28, 11, 11), listOf(50, 28, 1, 2), 100)
        assertWidths(listOf(68, 32), listOf(60, 10), 100, gap = 8)
    }

    /** The bottom bar's own labels at the default font size, in what 320 dp leave between insets of 8 dp and of 14 dp. */
    @Test
    fun theGapsGoBeforeALabelIsCutAndALabelBeforeATarget() {
        val labels = listOf(32, 38, 20, 59, 44, 34)
        // 16 more than the targets: 11 for the long label, and 5 of the 12 the two gaps would take.
        assertWidths(listOf(48, 48, 48, 59 + 4, 48 + 1, 48), labels, 304, target = 48, gap = 8)
        assertWidths(listOf(48, 48, 48, 52, 48, 48), labels, 292, target = 48, gap = 8)
        assertWidths(listOf(48, 48, 48, 48, 48, 48), labels, 288, target = 48, gap = 8)
    }

    /** Halves, 167.5 and 134.5, which the row would round up and then take a pixel from an item that has none to spare. */
    @Test
    fun aPixelLeftOverGoesToAnItemAboveTheTarget() {
        assertWidths(listOf(132, 132, 132, 168, 134, 132), listOf(80, 90, 50, 162, 120, 85), 830, target = 132, gap = 22)
    }

    @Test
    fun targetsShrinkTogetherOnlyWhereNotEvenTheyFit() {
        assertWidths(listOf(40, 40, 40), listOf(100, 10, 60), 120, target = 48, gap = 8)
        assertWidths(listOf(41, 41, 40), listOf(100, 10, 60), 122, target = 48, gap = 8)
    }

    /** They are the row's weights, which must be more than 0. */
    @Test
    fun aBarWithoutRoomStillGivesEveryItemTheSamePositiveShare() {
        for (total in 0..2) assertEquals(listOf(1, 1, 1), itemWidths(listOf(100, 10, 60), total, target = 48, gap = 8))
    }

    @Test
    fun noItemIsBelowTheTargetWhileAllTargetsFit() {
        val labels = listOf(80, 90, 50, 162, 120, 85)
        for (total in 6 * 132..1_200) {
            val widths = itemWidths(labels, total, target = 132, gap = 22)
            assertEquals(total, widths.sum())
            assertTrue("$widths of $total", widths.all { it >= 132 })
        }
    }

    private fun assertWidths(expected: List<Int>, labels: List<Int>, total: Int, target: Int = 0, gap: Int = 0) {
        assertEquals("all of it is used", total, expected.sum())
        assertEquals(expected, itemWidths(labels, total, target, gap))
    }
}
