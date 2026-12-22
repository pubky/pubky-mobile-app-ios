package app.pubky.pictures

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PictureRequestTest {
    private fun step(points: Float, density: Float) = PictureRequest.of("https://cdn.example/a", points, density).maxPixelSize

    @Test
    fun aPictureIsDecodedAtTheFirstStepThatCoversWhatIsDrawn() {
        assertEquals(64, step(32f, 2f))
        assertEquals("a pixel more takes the next step", 128, step(32.1f, 2f))
        assertEquals(128, step(40f, 2.625f))
        assertEquals(1024, step(384f, 2.625f))
        assertEquals("never past the last step", 2048, step(2000f, 4f))
    }

    @Test
    fun theSameAddressAtTwoSizesIsTwoPicturesInMemory() {
        val small = PictureRequest("https://cdn.example/a", 64)
        val large = PictureRequest("https://cdn.example/a", 128)
        assertNotEquals(small.memoryKey, large.memoryKey)
    }
}
