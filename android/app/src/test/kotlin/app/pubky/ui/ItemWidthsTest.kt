package app.pubky.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ItemWidthsTest {
    @Test
    fun anItemThatNeedsMoreThanAnEqualShareGetsItAndTheOthersShareTheRest() {
        assertWidths(listOf(50f, 50f), listOf(10f, 40f), 100f)
        assertWidths(listOf(60f, 20f, 20f), listOf(60f, 10f, 15f), 100f)
        // The share left by the widest is too little for the second widest too.
        assertWidths(listOf(50f, 28f, 11f, 11f), listOf(50f, 28f, 1f, 2f), 100f)
        assertWidths(listOf(68f, 32f), listOf(60f, 10f), 100f, gap = 8f)
    }

    /** The bottom bar's own labels at the default font size, in what 320 dp leave between insets of 8 dp and of 14 dp. */
    @Test
    fun theGapsGoBeforeALabelIsCutAndALabelBeforeATarget() {
        val labels = listOf(32f, 38f, 20f, 59f, 44f, 34f)
        // 16 more than the targets: 11 for the long label, and 5 of the 12 the two gaps would take.
        assertWidths(listOf(48f, 48f, 48f, 59f + 8 * 5 / 12f, 48f + 4 * 5 / 12f, 48f), labels, 304f, target = 48f, gap = 8f)
        assertWidths(listOf(48f, 48f, 48f, 52f, 48f, 48f), labels, 292f, target = 48f, gap = 8f)
        assertWidths(listOf(48f, 48f, 48f, 48f, 48f, 48f), labels, 288f, target = 48f, gap = 8f)
    }

    @Test
    fun targetsShrinkTogetherOnlyWhereNotEvenTheyFit() {
        assertWidths(listOf(40f, 40f, 40f), listOf(100f, 10f, 60f), 120f, target = 48f, gap = 8f)
    }

    private fun assertWidths(expected: List<Float>, labels: List<Float>, total: Float, target: Float = 0f, gap: Float = 0f) {
        val widths = itemWidths(labels, total, target, gap)
        assertEquals("all of it is used", total, widths.sum(), 0.01f)
        expected.zip(widths).forEachIndexed { index, (one, other) -> assertEquals("$index of $widths", one, other, 0.01f) }
        assertEquals(expected.size, widths.size)
    }
}
