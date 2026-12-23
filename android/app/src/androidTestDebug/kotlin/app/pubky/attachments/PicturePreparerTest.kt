package app.pubky.attachments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.attachments.PreparationException.Reason
import app.pubky.attachments.TestPictures.jpeg
import app.pubky.attachments.TestPictures.marked
import app.pubky.attachments.TestPictures.metadata
import app.pubky.attachments.TestPictures.noise
import app.pubky.attachments.TestPictures.png
import app.pubky.attachments.TestPictures.solid
import app.pubky.attachments.TestPictures.taggedJpeg
import app.pubky.attachments.TestPictures.taggedPng
import app.pubky.attachments.TestPictures.taggedWebP
import app.pubky.attachments.TestPictures.webP
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/** iOS `ImagePreparerTests`, by reading the file that would be uploaded. */
@RunWith(AndroidJUnit4::class)
class PicturePreparerTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @get:Rule
    val folder = TemporaryFolder(app.cacheDir)

    private val directory by lazy { File(folder.root, "attachments") }
    private val scratch by lazy { AttachmentScratch(directory) }

    private fun original(bytes: ByteArray): OriginalPicture {
        val (file, output) = scratch.create(scratch.generation)
        output.use { it.write(bytes) }
        return OriginalPicture(file)
    }

    private fun prepare(bytes: ByteArray): PreparedAttachment = runBlocking { PicturePreparer(scratch).prepare(original(bytes)) }

    private fun assertRefused(reason: Reason, bytes: ByteArray, scratch: AttachmentScratch = this.scratch) {
        val original = original(bytes)
        try {
            runBlocking { PicturePreparer(scratch).prepare(original) }
            fail("not refused")
        } catch (refused: PreparationException) {
            assertEquals(reason, refused.reason)
        }
        assertEquals("the original stays, alone", listOf(original.file), directory.listFiles()!!.toList())
        original.file.delete()
    }

    private fun PreparedAttachment.decoded(): Bitmap = BitmapFactory.decodeFile(file.path)

    private fun Bitmap.isRed(x: Int, y: Int) = getPixel(x, y).let { Color.red(it) > 200 && Color.green(it) < 60 && Color.blue(it) < 60 }

    private fun assertClean(prepared: PreparedAttachment) {
        assertEquals(emptyList<String>(), metadata(prepared.file.readBytes()))
        val exif = ExifInterface(prepared.file.path)
        assertFalse("a place", exif.getLatLong(FloatArray(2)))
        for (tag in listOf(ExifInterface.TAG_MAKE, ExifInterface.TAG_XMP, ExifInterface.TAG_DATETIME)) {
            assertNull(tag, exif.getAttribute(tag))
        }
    }

    // Metadata, orientation, colour

    @Test
    fun nothingButThePixelsIsLeftOfAPhoto() {
        val pictures = mapOf(
            taggedJpeg(jpeg(marked(640, 480))) to "image/jpeg",
            taggedPng(png(marked(640, 480))) to "image/png",
        )
        for ((bytes, type) in pictures) {
            val before = metadata(bytes)
            assertTrue("the fixture has it all: $before", before.size >= 5 && "a profile that is not sRGB" in before)
            val place = FloatArray(2)
            if (type == "image/jpeg") {
                assertTrue(ExifInterface(bytes.inputStream()).getLatLong(place))
                assertEquals(51.5f, place[0], 0.01f)
            }
            val prepared = prepare(bytes)
            assertClean(prepared)
            assertEquals(type, prepared.mimeType)
            assertEquals(prepared.file.length(), prepared.byteCount)
            assertTrue(prepared.name, Regex("[0-9a-f]{32}\\.(jpg|png)").matches(prepared.name))
            assertFalse("nobody changes it afterwards", prepared.file.canWrite())
            assertEquals("the original is gone", listOf(prepared.file), directory.listFiles()!!.toList())
            assertNotEquals("another name every time", prepared.name, prepare(bytes).name)
            scratch.purge()
        }
    }

    @Test
    fun aWebPBecomesAJpegOrAPngWhenItIsTransparent() {
        for ((isTransparent, type) in listOf(false to "image/jpeg", true to "image/png")) {
            val bytes = taggedWebP(webP(marked(200, 100, isTransparent)), 200, 100, isTransparent)
            assertTrue(TestPictures.SENTINEL in String(bytes, Charsets.ISO_8859_1))
            val prepared = prepare(bytes)
            assertEquals(type, prepared.mimeType)
            assertClean(prepared)
            assertEquals(isTransparent, prepared.decoded().hasAlpha())
        }
    }

    @Test
    fun aHeicBecomesAJpeg() {
        assertTrue(TestPictures.SENTINEL in String(TestPictures.heic, Charsets.ISO_8859_1))
        // The decoder is the device's own HEVC one, which a device need not have.
        val decodes = ImageDecoder.isMimeTypeSupported("image/heic") &&
            BitmapFactory.decodeByteArray(TestPictures.heic, 0, TestPictures.heic.size) != null
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("decodes-heic", "$decodes") })
        assumeTrue("this device decodes no HEIC", decodes)
        val prepared = prepare(TestPictures.heic)
        assertEquals("image/jpeg", prepared.mimeType)
        assertClean(prepared)
        val picture = prepared.decoded()
        assertEquals(64 to 48, picture.width to picture.height)
        assertTrue(picture.isRed(8, 8) && !picture.isRed(56, 8) && !picture.isRed(8, 40))
    }

    @Test
    fun theOrientationIsInThePixels() {
        // 6: shown turned by 90 degrees clockwise, which takes the red quarter to the top right.
        for (width in listOf(400, 3000)) {
            val height = width / 2
            val prepared = prepare(taggedJpeg(jpeg(marked(width, height)), orientation = 6))
            val picture = prepared.decoded()
            val long = minOf(width, 2048)
            assertEquals(long / 2 to long, picture.width to picture.height)
            assertTrue("top right", picture.isRed(picture.width - 10, 10))
            assertFalse("top left", picture.isRed(10, 10))
            assertFalse("bottom left", picture.isRed(10, picture.height - 10))
            assertClean(prepared)
        }
    }

    @Test
    fun aColourIsConvertedNotRelabelled() {
        val stored = Color.rgb(77, 179, 77)
        val wide = ColorSpace.Rgb("wide", floatArrayOf(0.680f, 0.320f, 0.265f, 0.690f, 0.150f, 0.060f), ColorSpace.ILLUMINANT_D65, 2.2)
        val expected = ColorSpace.connect(wide, ColorSpace.get(ColorSpace.Named.SRGB))
            .transform(77 / 255f, 179 / 255f, 77 / 255f).map { (it * 255).roundToInt() }
        assertTrue("the conversion moves this colour: $expected", abs(expected[0] - 77) > 20)
        for (bytes in listOf(taggedJpeg(jpeg(solid(stored), quality = 100)), taggedPng(png(solid(stored))))) {
            val pixel = prepare(bytes).decoded().getPixel(150, 100)
            val actual = listOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            assertTrue("$actual, expected $expected", actual.zip(expected).all { (one, other) -> abs(one - other) <= 5 })
        }
    }

    // Types

    @Test
    fun aPngKeepsItsTransparencyAndAnOpaqueOneHasNoAlpha() {
        val transparent = prepare(png(marked(300, 200, isTransparent = true)))
        assertEquals("image/png", transparent.mimeType)
        assertEquals(128, Color.alpha(transparent.decoded().getPixel(290, 190)))
        val opaque = prepare(png(marked(300, 200)))
        assertEquals("image/png", opaque.mimeType)
        assertEquals("the colour type is RGB", 2, opaque.file.readBytes()[25].toInt())
    }

    @Test
    fun aGifIsCopiedAsItIs() {
        val gif = "GIF89a synthetic".toByteArray()
        val prepared = prepare(gif)
        assertArrayEquals(gif, prepared.file.readBytes())
        assertEquals("image/gif", prepared.mimeType)
        assertTrue(prepared.name.endsWith(".gif"))
        scratch.purge()
        assertRefused(Reason.GIF_TOO_LARGE, gif.copyOf(PicturePreparer.MAX_UPLOAD_BYTES.toInt() + 1))
    }

    @Test
    fun whatIsNoPictureIsRefused() {
        assertRefused(Reason.UNSUPPORTED_TYPE, "not a picture".toByteArray())
        assertRefused(Reason.UNSUPPORTED_TYPE, ByteArray(0))
        val jpeg = jpeg(marked(640, 480))
        assertRefused(Reason.UNREADABLE, jpeg.copyOf(jpeg.size / 2))
        assertRefused(Reason.UNREADABLE, jpeg.copyOf(20))
        assertRefused(Reason.TOO_LARGE, jpeg.copyOf(PicturePreparer.MAX_RAW_BYTES.toInt() + 1))
    }

    // Sizes

    @Test
    fun aSmallPictureIsNotUpscaledAndALargeOneStepsDownUntilItFits() {
        prepare(jpeg(marked(120, 60))).decoded().let { assertEquals(120 to 60, it.width to it.height) }

        val large = png(noise(2048))
        assertTrue("${large.size}", large.size > PicturePreparer.MAX_UPLOAD_BYTES && large.size <= PicturePreparer.MAX_RAW_BYTES)
        val prepared = prepare(large)
        assertEquals("image/png", prepared.mimeType)
        assertTrue("${prepared.byteCount}", prepared.byteCount <= PicturePreparer.MAX_UPLOAD_BYTES)
        assertEquals(1280, prepared.decoded().width)
        assertEquals("the steps before it left no file", 2, directory.listFiles()!!.size)
    }

    @Test
    fun enormousDimensionsDoNotExhaustMemory() {
        val bomb = TestPictures.hugePng(60_000, rows = 10)
        assertTrue("${bomb.size}", bomb.size < 10_000)
        assertRefused(Reason.UNREADABLE, bomb)

        // 144 megapixels, 576 MB if it were ever decoded whole.
        val large = prepare(TestPictures.hugePng(12_000, rows = 12_000)).decoded()
        assertEquals(2048 to 2048, large.width to large.height)
    }

    @Test
    fun aDeepInterlacedPngIsRefusedByWhatItWouldTake() {
        prepare(TestPictures.deepInterlacedPng(100)).decoded().let { assertEquals(100 to 100, it.width to it.height) }
        scratch.purge()
        // Whole and valid, and just over 32 Mi pixels: 256 MiB if it had an alpha too.
        val bomb = TestPictures.deepInterlacedPng(5_800)
        assertTrue("${bomb.size}", bomb.size < 1_000_000)
        assertRefused(Reason.UNREADABLE, bomb)
    }

    // Failures

    @Test
    fun aFullDiskOrACancellationKeepsTheOriginal() = runBlocking {
        val full = AttachmentScratch(directory) { file ->
            file.createNewFile()
            object : OutputStream() {
                override fun write(byte: Int) = throw IOException()
            }
        }
        assertRefused(Reason.UNREADABLE, jpeg(marked(640, 480)), full)
        assertRefused(Reason.UNREADABLE, "GIF89a synthetic".toByteArray(), full)

        val original = original(png(noise(2048)))
        val caller = async { PicturePreparer(scratch).prepare(original) }
        yield()
        caller.cancelAndJoin()
        try {
            caller.await()
            fail("not cancelled")
        } catch (_: CancellationException) {
            assertEquals(listOf(original.file), directory.listFiles()!!.toList())
        }
    }
}
