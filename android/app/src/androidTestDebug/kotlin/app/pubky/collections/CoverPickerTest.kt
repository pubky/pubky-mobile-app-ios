package app.pubky.collections

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.DeclaredFile
import app.pubky.attachments.PickedContent
import app.pubky.attachments.TestPictures
import app.pubky.compose.RecordedWrites
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.session.SessionHolder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/** What [CoverPicker] takes, with the device's own decoder. */
@RunWith(AndroidJUnit4::class)
class CoverPickerTest {
    @get:Rule
    val folder = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    private val directory by lazy { File(folder.root, "attachments") }

    /** Nobody is signed in: nothing is sent here. */
    private val covers by lazy {
        val writes = RecordedWrites()
        CoverPicker(AttachmentTools.of(SessionHolder(), writes.login, writes, RustMediaFiles, AttachmentScratch(directory)))
    }

    private fun take(bytes: ByteArray): CoverPick = runBlocking {
        covers.take(
            object : PickedContent {
                override fun declared(): DeclaredFile? = null

                override fun open() = bytes.inputStream()

                override fun cancel() = Unit
            },
        )
    }

    private fun files() = directory.listFiles().orEmpty().toList()

    /** One pixel, and a comment. */
    private val gif = "GIF89a".toByteArray() + bytes(1, 0, 1, 0, 0x80, 0, 0, 0, 0, 0, 0xFF, 0xFF, 0xFF) +
        bytes(0x21, 0xFE, COMMENT.length) + COMMENT.toByteArray() + bytes(0) +
        bytes(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0, 0x3B)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun aGifThatCannotBeDecodedIsNoImageAndLeavesNoFile() {
        for (broken in listOf("GIF89a and rubbish after it".toByteArray(), "GIF89a".toByteArray(), gif.copyOf(13))) {
            assertEquals(CoverPick.Refused(R.string.collection_cover_invalid), take(broken))
            assertEquals(emptyList<File>(), files())
        }
    }

    @Test
    fun aGoodGifIsTakenByteForByteAndAPhotoIsDrawnAnew() {
        val animated = (take(gif) as CoverPick.Taken).picture
        assertEquals("image/gif", animated.mimeType)
        assertArrayEquals(gif, animated.file.readBytes())
        val tagged = TestPictures.taggedJpeg(TestPictures.jpeg(TestPictures.marked(400, 300)))
        assertTrue(TestPictures.metadata(tagged).isNotEmpty())
        val photo = (take(tagged) as CoverPick.Taken).picture
        assertEquals(emptyList<String>(), TestPictures.metadata(photo.file.readBytes()))
        assertEquals("the picked copies are gone", setOf(animated.file, photo.file), files().toSet())
    }

    private companion object {
        const val COMMENT = "a comment"
    }
}
