package app.pubky.attachments

import app.pubky.attachments.AttachmentTypes.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `AttachmentTypesTests`, and what [PicturePreparer] decides without Android. */
class AttachmentTypesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun theTableIsTheSpecsListInItsOrder() {
        val expected = listOf(
            "application/javascript", "application/json", "application/pdf", "application/zip",
            "audio/mpeg", "audio/wav",
            "image/gif", "image/jpeg", "image/png", "image/webp",
            "text/css", "text/html", "text/plain", "text/xml",
            "video/mp4", "video/mpeg",
        )
        assertEquals(expected, AttachmentTypes.mimeTypes)
        assertEquals(
            "javascript, json, pdf, zip, mpeg, wav, gif, jpeg, png, webp, css, html, plain, xml, mp4, mpeg",
            AttachmentTypes.supportedList,
        )
        assertEquals(104_857_600L, AttachmentTypes.MAX_FILE_BYTES)
    }

    @Test
    fun filesAreMatchedOnTheirExactExtension() {
        val files = mapOf(
            "Report.pdf" to "application/pdf", "REPORT.PDF" to "application/pdf", "voice.wav" to "audio/wav",
            "app.js" to "application/javascript", "data.xml" to "text/xml", "old.htm" to "text/html", "page.html" to "text/html",
            "notes.txt" to "text/plain", "style.css" to "text/css", "clip.mp4" to "video/mp4", "clip.mpg" to "video/mpeg",
            "clip.mpeg" to "video/mpeg", "song.mp3" to "audio/mpeg", "bundle.zip" to "application/zip", "data.json" to "application/json",
        )
        for ((name, type) in files) assertEquals(name, Category.File(type), AttachmentTypes.category(name))
        for (name in listOf("photo.jpg", "photo.JPEG", "photo.png", "anim.gif", "still.webp")) {
            assertEquals(name, Category.Picture, AttachmentTypes.category(name))
        }
        for (name in listOf(
            "notes.md", "main.swift", "table.csv", "memo.m4a", "clip.mov", "clip.m4v", "photo.heic", "drawing.svg", "blob.bin",
            "noextension", "pdf", "archive.tar.gz", "trailing.", "",
        )) assertNull(name, AttachmentTypes.category(name))
    }

    @Test
    fun picturesAreToldByTheirFirstBytes() {
        val cases = mapOf(
            JPEG to PictureType.JPEG,
            PNG to PictureType.PNG,
            "GIF89a".toByteArray() to PictureType.GIF,
            webP("VP8 ") to PictureType.WEBP,
            webP("VP8X", flags = 0x10) to PictureType.WEBP,
            webP("VP8X", flags = 0x12) to null,
            ftyp("heic", "mif1", "heic") to PictureType.HEIC,
            ftyp("mif1", "mif1", "heic") to PictureType.HEIC,
            ftyp("mif1", "mif1", "avif") to null,
            ftyp("avif", "mif1") to null,
            ftyp("hevc", "msf1") to null,
            ftyp("isom", "mp42") to null,
            "II*\u0000".toByteArray() to null,
            "BM".toByteArray() to null,
            "%PDF-1.7".toByteArray() to null,
            ByteArray(0) to null,
        )
        for ((header, type) in cases) assertEquals(String(header, Charsets.ISO_8859_1), type, PictureType.of(header))
    }

    @Test
    fun theWebsSniffFindsWebPAndSvg() {
        val cases = mapOf(
            webP("VP8X", flags = 2) to true,
            """<svg xmlns="http://www.w3.org/2000/svg"/>""".toByteArray() to true,
            "\uFEFF \n <SVG ".toByteArray() to true,
            "<?xml version=\"1.0\"?>\n<svg width=\"1\"/>".toByteArray() to true,
            "<?xml version=\"1.0\"?><note/>".toByteArray() to false,
            "%PDF-1.7".toByteArray() to false,
            "RIFF\u0000\u0000\u0000\u0000WAVEfmt ".toByteArray() to false,
            ByteArray(0) to false,
        )
        for ((header, expected) in cases) assertEquals(String(header), expected, AttachmentTypes.isUnsanitizablePicture(header))
    }

    @Test
    fun theLadderTriesEveryQualityAtAnEdgeAndNeverUpscales() {
        val lossy = PicturePreparer.attempts(4032, lossy = true)
        assertEquals(20, lossy.size)
        assertEquals(listOf(2048 to 82, 2048 to 72, 2048 to 62, 2048 to 52, 1536 to 82), lossy.take(5).map { it.edge to it.quality })
        assertEquals(PicturePreparer.Attempt(768, 52), lossy.last())
        assertEquals(listOf(2048, 1536, 1280, 1024, 768), PicturePreparer.attempts(4032, lossy = false).map { it.edge })
        assertEquals("no try is made twice", listOf(1000, 768), PicturePreparer.attempts(1000, lossy = false).map { it.edge })
        assertEquals(listOf(300), PicturePreparer.attempts(300, lossy = false).map { it.edge })
    }

    @Test
    fun aPictureThatHasToBeHeldWholeMayDeclareFewerPixels() {
        fun jpeg(vararg frame: Int) = folder.newFile().apply {
            // An APP1 segment comes first, as in any photo.
            writeBytes((listOf(0xFF, 0xD8, 0xFF, 0xE1, 0, 4, 1, 2) + frame.toList()).map(Int::toByte).toByteArray())
        }
        fun of(type: PictureType, header: ByteArray = JPEG, frame: IntArray = intArrayOf()) =
            PicturePreparer.maxPixels(type, header, jpeg(*frame))
        val held = PicturePreparer.MAX_PIXELS_HELD
        val streamed = PicturePreparer.MAX_PIXELS_STREAMED
        assertTrue(held < streamed)
        assertEquals(streamed, of(PictureType.JPEG, frame = intArrayOf(0xFF, 0xC0, 0, 17)))
        assertEquals("progressive", held, of(PictureType.JPEG, frame = intArrayOf(0xFF, 0xC2, 0, 17)))
        assertEquals("cut off", held, of(PictureType.JPEG))
        assertEquals(streamed, of(PictureType.PNG, PNG + ByteArray(21)))
        assertEquals("interlaced", held, of(PictureType.PNG, PNG + ByteArray(20) + 1))
        assertEquals(held, of(PictureType.WEBP))
        assertEquals(held, of(PictureType.HEIC))
    }

    companion object {
        val JPEG = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte())
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        fun webP(chunk: String, flags: Int = 0) =
            "RIFF\u0000\u0000\u0000\u0000WEBP$chunk\u0000\u0000\u0000\u0000".toByteArray() + flags.toByte() + ByteArray(9)

        fun ftyp(major: String, vararg compatible: String) =
            byteArrayOf(0, 0, 0, (16 + 4 * compatible.size).toByte()) + "ftyp$major".toByteArray() + ByteArray(4) +
                compatible.joinToString("").toByteArray() + "avif".toByteArray()
    }
}
