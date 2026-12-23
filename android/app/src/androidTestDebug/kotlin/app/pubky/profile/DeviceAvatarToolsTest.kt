package app.pubky.profile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentUploadService
import app.pubky.attachments.DeclaredFile
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PicturePreparer
import app.pubky.attachments.PreparedAttachment
import app.pubky.attachments.TestPictures.jpeg
import app.pubky.attachments.TestPictures.marked
import app.pubky.attachments.TestPictures.metadata
import app.pubky.attachments.TestPictures.png
import app.pubky.attachments.TestPictures.taggedJpeg
import app.pubky.attachments.TestPictures.taggedPng
import app.pubky.attachments.TestPictures.webP
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.CoroutineContext

/** iOS `AvatarCropTests`, by reading the file that would be uploaded. */
@RunWith(AndroidJUnit4::class)
class DeviceAvatarToolsTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @get:Rule
    val folder = TemporaryFolder(app.cacheDir)

    private val directory by lazy { File(folder.root, "attachments") }
    private val scratch by lazy { AttachmentScratch(directory) { Written(it) } }

    /** Called once each, when work is about to start on its thread and when a file has been written. */
    private var onWork: (() -> Unit)? = null
    private var onWritten: (() -> Unit)? = null

    private inner class Written(file: File) : FileOutputStream(file) {
        override fun close() {
            super.close()
            onWritten?.also { onWritten = null }?.invoke()
        }
    }

    private val dispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            onWork?.also { onWork = null }?.invoke()
            Dispatchers.Default.dispatch(context, block)
        }
    }

    /** Nobody is signed in: nothing is sent here. */
    private val tools by lazy {
        DeviceAvatarTools(scratch, AttachmentUploadService(SessionHolder(), SessionLogin("nobody", epoch = 1), RustMediaFiles), dispatcher)
    }

    private class Bytes(private val bytes: ByteArray?) : PickedContent {
        override fun declared() = DeclaredFile("IMG_0001.jpg", null)

        override fun open(): InputStream = bytes?.inputStream() ?: throw IOException()

        override fun cancel() = Unit
    }

    private fun open(bytes: ByteArray?): AvatarPick = runBlocking { tools.open(Bytes(bytes)) }

    private fun source(bytes: ByteArray) = (open(bytes) as AvatarPick.Opened).source

    private fun AvatarSource.cut(area: CropArea = CropFrame(width.toFloat(), height.toFloat()).area): PreparedAttachment? = runBlocking { tools.cut(this@cut, area) }

    private fun files() = directory.listFiles().orEmpty().toList()

    private fun PreparedAttachment.decoded(): Bitmap = BitmapFactory.decodeFile(file.path)

    private fun Bitmap.isRed(x: Int, y: Int) = getPixel(x, y).let { Color.red(it) > 200 && Color.green(it) < 60 && Color.blue(it) < 60 }

    /** The point of the whole detour: a phone's photo says where it was taken. */
    @Test
    fun theAvatarCarriesNoPlaceAndNothingElseOfThePhoto() {
        for ((bytes, type) in listOf(taggedJpeg(jpeg(marked(640, 480))) to "image/jpeg", taggedPng(png(marked(640, 480))) to "image/png")) {
            assertTrue("the fixture has it all", metadata(bytes).size >= 5)
            if (type == "image/jpeg") assertTrue(ExifInterface(bytes.inputStream()).getLatLong(FloatArray(2)))
            val source = source(bytes)
            assertEquals("the picked copy is gone before the crop", emptyList<File>(), files())
            val avatar = checkNotNull(source.cut())
            assertEquals("the upload is all that is left", listOf(avatar.file), files())
            assertEquals(type, avatar.mimeType)
            assertEquals(emptyList<String>(), metadata(avatar.file.readBytes()))
            val exif = ExifInterface(avatar.file.path)
            assertFalse(exif.getLatLong(FloatArray(2)))
            for (tag in listOf(ExifInterface.TAG_MAKE, ExifInterface.TAG_XMP, ExifInterface.TAG_DATETIME)) assertNull(tag, exif.getAttribute(tag))
            assertEquals(480 to 480, avatar.decoded().let { it.width to it.height })
            tools.remove(avatar)
            assertEquals(emptyList<File>(), files())
        }
    }

    /** Stored lying down with the red quarter top left, and shown turned to the right: red is top right. */
    @Test
    fun aPhotoIsCroppedAsItIsSeen() {
        val source = source(taggedJpeg(jpeg(marked(300, 200)), orientation = 6))
        assertEquals(200 to 300, source.width to source.height)
        val picture = checkNotNull(source.cut(CropArea(0f, 0f, 200f))).decoded()
        assertTrue(picture.isRed(190, 10))
        assertFalse(picture.isRed(10, 10))
    }

    @Test
    fun theSquareIsTheOneChosenAndItsCornersStay() {
        val source = source(png(marked(400, 300)))
        val picture = checkNotNull(source.cut(CropArea(101f, 0f, 300f))).decoded()
        assertEquals(300 to 300, picture.width to picture.height)
        assertTrue("from 100 on, a pixel back inside", picture.isRed(50, 10) && !picture.isRed(150, 10))
        for ((x, y) in listOf(0 to 0, 299 to 0, 0 to 299, 299 to 299)) assertEquals("the circle is on the screen only", 255, Color.alpha(picture.getPixel(x, y)))
        assertNull("beside the picture", source.cut(CropArea(500f, 0f, 300f)))
    }

    @Test
    fun aTransparentPictureStaysPngAndOthersBecomeJpegOrStayAsTheyAre() {
        fun typeOf(bytes: ByteArray) = checkNotNull(source(bytes).cut()).mimeType
        assertEquals("image/jpeg", typeOf(webP(marked(200, 200))))
        assertEquals("image/png", typeOf(webP(marked(200, 200, isTransparent = true))))
        assertEquals("image/png", typeOf(png(marked(200, 200))))
    }

    @Test
    fun aLargePictureIsOpenedAtMost2048Long() {
        val source = source(png(marked(4096, 3072)))
        assertEquals(2048 to 1536, source.width to source.height)
    }

    @Test
    fun whatCannotBeOpenedSaysWhyAndLeavesNoFile() {
        val jpeg = jpeg(marked(640, 480))
        assertEquals(AvatarPick.NotAPicture, open("no picture".toByteArray()))
        assertEquals("cut off", AvatarPick.NotAPicture, open(jpeg.copyOf(20)))
        assertEquals(AvatarPick.TooLarge, open(jpeg.copyOf(PicturePreparer.MAX_RAW_BYTES.toInt() + 1)))
        assertEquals(AvatarPick.NotLoaded, open(null))
        assertEquals(emptyList<File>(), files())
    }

    /** At a sign-out, say: once the cut has begun and before its file is there, and once that is written and not yet sanitized. */
    @Test
    fun aPurgeWhileACropWaitsLeavesNothingBehindAfterIt() {
        val source = source(jpeg(marked(640, 480)))
        var purges = 0
        val purge = {
            purges += 1
            scratch.purge()
        }
        for (arrange in listOf({ onWork = purge }, { onWritten = purge })) {
            arrange()
            assertNull("no picture comes back", source.cut())
            assertEquals(emptyList<File>(), files())
        }
        assertEquals("each during a cut", 2, purges)
        assertEquals("the next is as good as any", listOf(checkNotNull(source.cut()).file), files())
    }

    @Test
    fun aPurgeDeletesAnAvatarThatWasCropped() {
        val avatar = checkNotNull(source(jpeg(marked(640, 480))).cut())
        scratch.purge()
        assertFalse(avatar.file.exists())
        assertEquals(emptyList<File>(), files())
    }
}
