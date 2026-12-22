package app.pubky.home

import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FilterDrawerTest {
    private val clock = BroadcastFrameClock()
    private var time = 0L
    private var closed = 0
    private val drag = PanelDrag()

    private fun TestScope.release() = drag.release(WIDTH, scope()) { closed += 1 }

    private fun TestScope.scope(): CoroutineScope = backgroundScope + clock

    private fun TestScope.frames(count: Int) = repeat(count) {
        runCurrent()
        time += 16_000_000L
        clock.sendFrame(time)
        runCurrent()
    }

    /** iOS `SideDrawer`: past a third of the panel, at either of its widths. */
    @Test
    fun aDragPastAThirdOfTheWidthCloses() {
        for (width in listOf(256f, 360f)) {
            assertFalse("$width", isDraggedShut(-width / 3 + 1, width))
            assertTrue("$width", isDraggedShut(-width / 3 - 1, width))
        }
    }

    @Test
    fun aReleaseRightAfterADragShortOfAThirdSpringsBack() = runTest {
        drag.dragBy(-80f)
        release()
        frames(5)
        assertTrue("on its way: ${drag.offset}", drag.offset > -80f && drag.offset < 0f)
        frames(200)
        assertEquals(0f, drag.offset, 0f)
        assertEquals(0, closed)
    }

    @Test
    fun aReleaseCountsEveryDeltaBeforeItAndTheOpenPlaceIsTheLimit() = runTest {
        drag.dragBy(50f)
        assertEquals(0f, drag.offset, 0f)
        drag.dragBy(-60f)
        drag.dragBy(-60f)
        release()
        assertEquals(1, closed)
        assertEquals(-120f, drag.offset, 0f)
    }

    @Test
    fun aNewDragDuringTheReturnTakesOverFromWhereThePanelIs() = runTest {
        drag.dragBy(-80f)
        release()
        frames(5)
        val caught = drag.offset
        assertTrue("on its way: $caught", caught > -80f && caught < 0f)
        drag.dragBy(-10f)
        frames(20)
        assertEquals("the return moves it no more", caught - 10f, drag.offset, 0f)
    }

    private companion object {
        const val WIDTH = 300f
    }
}
