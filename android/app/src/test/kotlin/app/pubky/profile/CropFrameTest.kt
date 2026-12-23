package app.pubky.profile

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which square is cut: how gestures move it, and iOS `AvatarCropTests`' rounding. */
class CropFrameTest {
    private val middle = Offset(100f, 100f)

    @Test
    fun itStartsAsTheLargestSquareInTheMiddle() {
        assertEquals(CropArea(50f, 0f, 300f), CropFrame(400f, 300f).area)
        assertEquals(CropArea(0f, 100f, 300f), CropFrame(300f, 500f).area)
    }

    @Test
    fun aDragMovesThePictureUnderTheFrameUpToItsEdges() {
        val frame = CropFrame(400f, 300f)
        frame.transform(middle, pan = Offset(-20f, -20f), zoom = 1f, size = 200f)
        assertEquals("30 pixels to the right, and there is no more below", CropArea(80f, 0f, 300f), frame.area)
        frame.transform(middle, pan = Offset(-500f, 0f), zoom = 1f, size = 200f)
        assertEquals(CropArea(100f, 0f, 300f), frame.area)
        frame.transform(middle, pan = Offset(500f, 0f), zoom = 1f, size = 200f)
        assertEquals(CropArea(0f, 0f, 300f), frame.area)
    }

    @Test
    fun aPinchKeepsWhatIsUnderItAndStopsAtThreeTimes() {
        val frame = CropFrame(400f, 300f)
        frame.transform(middle, pan = Offset.Zero, zoom = 2f, size = 200f)
        assertEquals(CropArea(125f, 75f, 150f), frame.area)
        frame.transform(Offset.Zero, pan = Offset.Zero, zoom = 10f, size = 200f)
        assertEquals("around the corner it is held at", CropArea(125f, 75f, 100f), frame.area)
        frame.transform(middle, pan = Offset.Zero, zoom = 0.01f, size = 200f)
        assertEquals("back, inside the picture", CropArea(25f, 0f, 300f), frame.area)
        frame.transform(middle, pan = Offset.Zero, zoom = Float.NaN, size = 200f)
        frame.transform(middle, pan = Offset.Zero, zoom = 2f, size = 0f)
        assertEquals(CropArea(25f, 0f, 300f), frame.area)
    }

    @Test
    fun theCutIsWholePixelsAndSquareInsideThePicture() {
        fun cut(left: Float, top: Float, side: Float) = CropArea(left, top, side).inside(400, 300)
        assertEquals(CropSquare(50, 0, 300), cut(50f, 0f, 300f))
        assertEquals("a pixel over the edge", CropSquare(100, 0, 300), cut(101f, 0f, 300f))
        assertEquals(CropSquare(50, 0, 250), cut(50.4f, 0.4f, 250.4f))
        assertEquals(CropSquare(0, 0, 300), cut(0f, 0f, 500f))
        assertNull("beside the picture", cut(500f, 0f, 300f))
        assertNull(cut(0f, 0f, 0.2f))
    }
}
