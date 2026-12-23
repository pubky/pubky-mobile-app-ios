package app.pubky.attachments

import app.pubky.attachments.AttachmentTypes.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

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
    fun aVideoOfThePhotoLibraryIsToldByItsFirstBytes() {
        val cases = mapOf(
            ftyp("isom", "mp42") to true,
            ftyp("qt  ") to true,
            ftyp("3gp4", "isom") to true,
            "\u0000\u0000\u0000\u0008wide\u0000\u0000\u0000\u0000mdat".toByteArray() to true,
            ftyp("heic", "mif1") to false,
            ftyp("mif1", "avif") to false,
            ftyp("avif", "mif1") to false,
            ftyp("hevc", "msf1") to false,
            JPEG to false,
            // Its first segment is as long as "fr" says, and starts with "ee".
            JPEG + "free".toByteArray() to false,
            "RIFF\u0000\u0000\u0000\u0000AVI ".toByteArray() to false,
            ByteArray(0) to false,
        )
        for ((header, expected) in cases) assertEquals(String(header), expected, AttachmentTypes.isMovie(header))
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

    // 256 MiB for a picture the decoder has to hold whole, by what it takes for a pixel.

    private val megaPixels = 1024L * 1024

    @Test
    fun anInterlacedPngMayDeclareWhatItsDepthAndColourAllow() {
        fun limit(depth: Int, colour: Int, interlace: Int) = PicturePreparer.maxPixels(
            PictureType.PNG,
            PNG + ByteArray(16) + byteArrayOf(depth.toByte(), colour.toByte(), 0, 0, interlace.toByte()),
            folder.root,
        )
        val gray = 0; val rgb = 2; val palette = 3; val grayAlpha = 4; val rgba = 6
        val upTo4Bytes = listOf(1, 2, 4, 8, 16).map { it to gray } + listOf(1, 2, 4, 8).map { it to palette } +
            listOf(8, 16).map { it to grayAlpha } + listOf(8 to rgb, 8 to rgba)
        for ((depth, colour) in upTo4Bytes) assertEquals("$depth bits, colour $colour", 64 * megaPixels, limit(depth, colour, 1))
        for (colour in listOf(rgb, rgba)) assertEquals("16 bits, colour $colour", 32 * megaPixels, limit(16, colour, 1))
        for ((depth, colour) in upTo4Bytes + (16 to rgba)) assertEquals("row by row", 256 * megaPixels, limit(depth, colour, 0))
    }

    @Test
    fun aJpegMayDeclareWhatItsCoefficientsAllow() {
        val app1 = listOf(0xFF, 0xE1, 0, 4, 1, 2)
        fun frame(marker: Int, vararg factors: Int) =
            listOf(0xFF, marker, 0, 8 + 3 * factors.size, 8, 0, 9, 0, 9, factors.size) + factors.flatMap { listOf(1, it, 0) }
        fun scan(components: Int) = listOf(0xFF, 0xDA, 0, 6 + 2 * components, components, 0, 0, 0, 0, 0, 0, 0, 0)
        fun limit(vararg parts: List<Int>): Long {
            val file = folder.newFile().apply { writeBytes((listOf(0xFF, 0xD8) + parts.flatMap { it }).map(Int::toByte).toByteArray()) }
            return PicturePreparer.maxPixels(PictureType.JPEG, JPEG, file)
        }
        val streamed = 256 * megaPixels
        assertEquals("baseline", streamed, limit(app1, frame(0xC0, 0x22, 0x11, 0x11), scan(3)))
        assertEquals("after fill and a marker of its own", streamed, limit(listOf(0xFF, 0xFF, 0x01), app1, frame(0xC1, 0x11), scan(1)))
        assertEquals("a scan for each component", 256 * megaPixels / 6, limit(app1, frame(0xC0, 0x11, 0x11, 0x11), scan(1)))
        assertEquals("progressive 4:2:0, 3 bytes", 64 * megaPixels, limit(app1, frame(0xC2, 0x22, 0x11, 0x11), scan(3)))
        assertEquals("progressive 4:2:2, 4 bytes", 64 * megaPixels, limit(app1, frame(0xC2, 0x21, 0x11, 0x11), scan(3)))
        assertEquals("progressive 4:4:4, 6 bytes", 256 * megaPixels / 6, limit(app1, frame(0xC2, 0x11, 0x11, 0x11), scan(3)))
        assertEquals("progressive CMYK, 8 bytes", 32 * megaPixels, limit(app1, frame(0xC2, 0x11, 0x11, 0x11, 0x11), scan(4)))
        for (unclear in listOf(emptyList(), frame(0xC0), frame(0xC0, 0x00), listOf(0, 0, 0, 0), frame(0xC0, 0x11).take(10))) {
            assertEquals("$unclear", 32 * megaPixels, limit(app1, unclear))
        }
    }

    @Test
    fun webPAndHeicMayDeclare64Megapixels() {
        for (type in listOf(PictureType.WEBP, PictureType.HEIC)) {
            assertEquals(64 * megaPixels, PicturePreparer.maxPixels(type, ByteArray(0), folder.root))
        }
    }

    @Test
    fun aPictureThereIsNoMemoryForCannotBeRead() {
        for (error in listOf(OutOfMemoryError(), IllegalArgumentException())) {
            assertThrows(IOException::class.java) { PicturePreparer.decoding<Unit> { throw error } }
        }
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
