package app.pubky.media

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** On a page of 400 x 800 pixels a square picture is 400 x 400, 200 from the page's top and bottom. */
class ZoomStateTest {
    private val pulled = mutableFloatStateOf(0f)
    private val zoom = ZoomState(pulled, CoroutineScope(Dispatchers.Unconfined)).apply { layout(PAGE, Size(1000f, 1000f)) }

    @Test
    fun aPinchZoomsBetweenTheWholePictureAndFourTimes() {
        zoom.transform(MIDDLE, Offset.Zero, 3f)
        assertEquals(3f, zoom.scale, 0f)
        zoom.transform(MIDDLE, Offset.Zero, 3f)
        assertEquals(4f, zoom.scale, 0f)
        assertEquals(Offset.Zero, zoom.offset)
        zoom.transform(MIDDLE, Offset.Zero, 0.01f)
        assertEquals(1f, zoom.scale, 0f)
    }

    @Test
    fun thePointBetweenTheFingersStaysUnderThem() {
        zoom.transform(Offset(300f, 400f), Offset.Zero, 2f)
        // 100 right of the middle before, so 200 at twice the size: the picture moves 100 left.
        assertEquals(Offset(-100f, 0f), zoom.offset)
        zoom.transform(Offset(300f, 400f), Offset(50f, 0f), 1f)
        assertEquals("and with them", Offset(-50f, 0f), zoom.offset)
    }

    @Test
    fun aZoomedPictureStopsAtItsEdgesAndDoesNotMoveWhereItFits() {
        zoom.transform(MIDDLE, Offset.Zero, 2f)
        zoom.panBy(Offset(5000f, 5000f))
        assertEquals("800 x 800 on 400 x 800", Offset(200f, 0f), zoom.offset)
        zoom.transform(MIDDLE, Offset.Zero, 2f)
        zoom.panBy(Offset(-5000f, -5000f))
        assertEquals("1600 x 1600 on 400 x 800", Offset(-600f, -400f), zoom.offset)
    }

    @Test
    fun zoomingOutBringsAPictureBackToTheMiddle() {
        zoom.transform(MIDDLE, Offset.Zero, 4f)
        zoom.panBy(Offset(600f, 400f))
        zoom.transform(MIDDLE, Offset.Zero, 0.5f)
        assertEquals("within the room there is at twice the size", Offset(200f, 0f), zoom.offset)
        zoom.transform(MIDDLE, Offset.Zero, 0.1f)
        assertEquals(Offset.Zero, zoom.offset)
    }

    @Test
    fun aDoubleTapGoesToThePointAsFarAsTheEdgesAllowAndAnotherBack() {
        assertEquals(2.5f to Offset(-125f, 0f), zoom.afterDoubleTap(Offset(250f, 400f)))
        assertEquals("the corner cannot be in the middle", 2.5f to Offset(300f, 100f), zoom.afterDoubleTap(Offset(0f, 200f)))
        zoom.transform(MIDDLE, Offset.Zero, 1.5f)
        assertEquals(1f to Offset.Zero, zoom.afterDoubleTap(Offset(0f, 0f)))
    }

    @Test
    fun aPictureAtItsNormalSizeIsPulledDownAndLeavesSidewaysToThePager() {
        assertEquals(Drag.PULL, zoom.dragFor(Offset(5f, 20f)))
        assertEquals(Drag.PAGE, zoom.dragFor(Offset(-20f, 5f)))
        assertEquals(Drag.PAGE, zoom.dragFor(Offset(20f, 5f)))
        assertEquals(Drag.NONE, zoom.dragFor(Offset(5f, -20f)))
    }

    @Test
    fun aZoomedPictureTurnsThePageOnlyFromTheEdgeItIsAt() {
        zoom.transform(MIDDLE, Offset.Zero, 2f)
        val left = Offset(-20f, 5f)
        val right = Offset(20f, 5f)
        assertEquals(listOf(Drag.PAN, Drag.PAN), listOf(left, right).map(zoom::dragFor))
        assertEquals("not pulled down", Drag.PAN, zoom.dragFor(Offset(0f, 20f)))
        zoom.panBy(Offset(-5000f, 0f))
        assertEquals("its right edge is on screen", listOf(Drag.PAGE, Drag.PAN), listOf(left, right).map(zoom::dragFor))
        zoom.panBy(Offset(5000f, 0f))
        assertEquals("its left edge is", listOf(Drag.PAN, Drag.PAGE), listOf(left, right).map(zoom::dragFor))
    }

    @Test
    fun aPictureNarrowerThanThePageEvenZoomedLeavesSidewaysToThePager() {
        zoom.layout(PAGE, Size(100f, 1000f))
        zoom.transform(MIDDLE, Offset.Zero, 4f)
        assertEquals(Drag.PAGE, zoom.dragFor(Offset(20f, 0f)))
        assertEquals(Drag.PAN, zoom.dragFor(Offset(0f, 20f)))
    }

    @Test
    fun aPulledPictureClosesPastADistanceOrWithAFlick() {
        fun closes(distance: Float, velocity: Float): Boolean {
            pulled.floatValue = 0f
            zoom.pullBy(distance * DENSITY)
            return zoom.closesAt(velocity * DENSITY, DENSITY)
        }
        assertFalse(closes(distance = 119f, velocity = 0f))
        assertTrue(closes(distance = 121f, velocity = 0f))
        assertTrue(closes(distance = 21f, velocity = 1600f))
        assertFalse("too slow", closes(distance = 21f, velocity = 1400f))
        assertFalse("too short", closes(distance = 19f, velocity = 1600f))
        assertFalse("thrown back up", closes(distance = 21f, velocity = -1600f))
    }

    @Test
    fun aPictureIsNotPulledUp() {
        zoom.pullBy(30f)
        zoom.pullBy(-50f)
        assertEquals(0f, zoom.pull, 0f)
    }

    @Test
    fun theFullPictureTakesTheCardsPlaceWithoutLosingTheZoomAndARotationStartsAgain() {
        zoom.transform(MIDDLE, Offset.Zero, 2f)
        zoom.panBy(Offset(50f, 0f))
        zoom.layout(PAGE, Size(2048f, 2047f))
        assertEquals(2f to Offset(50f, 0f), zoom.scale to zoom.offset)
        zoom.layout(Size(800f, 400f), Size(2048f, 2047f))
        assertEquals(1f to Offset.Zero, zoom.scale to zoom.offset)
        zoom.transform(MIDDLE, Offset.Zero, 2f)
        zoom.layout(Size(800f, 400f), Size(2048f, 1024f))
        assertEquals("a picture of another shape", 1f, zoom.scale, 0f)
    }

    /** Else the picture would hang there, and the backdrop stay dimmed. */
    @Test
    fun aPictureOnItsWayBackGetsThereWhenOneOfAnotherShapeTakesItsPlace() {
        val clock = BroadcastFrameClock()
        val moving = ZoomState(pulled, CoroutineScope(Dispatchers.Unconfined + clock)).apply { layout(PAGE, Size(1000f, 1000f)) }
        var frame = 0L
        fun frames(count: Int) = repeat(count) { clock.sendFrame(frame++ * 16_000_000L) }
        moving.pullBy(200f)
        moving.returnToPlace()
        frames(3)
        assertTrue("halfway: ${moving.pull}", moving.pull > 0f && moving.pull < 200f)
        moving.layout(PAGE, Size(1000f, 500f))
        frames(200)
        assertEquals(0f, moving.pull, 0f)

        moving.pullBy(200f)
        moving.layout(PAGE, Size(1000f, 1000f))
        frames(200)
        assertEquals("a finger still holds it", 200f, moving.pull, 0f)
    }

    @Test
    fun withoutAPictureThereIsNothingToZoom() {
        val empty = ZoomState(pulled, CoroutineScope(Dispatchers.Unconfined))
        empty.transform(MIDDLE, Offset.Zero, 2f)
        empty.doubleTap(MIDDLE)
        assertEquals(1f, empty.scale, 0f)
        assertEquals("but the viewer still closes", Drag.PULL, empty.dragFor(Offset(0f, 20f)))
    }

    private companion object {
        val PAGE = Size(400f, 800f)
        val MIDDLE = Offset(200f, 400f)
        const val DENSITY = 3f
    }
}
