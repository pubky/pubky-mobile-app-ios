package app.pubky.attachments

import java.util.Locale

/**
 * The files a post can carry: iOS's `AttachmentTypes`, which are the types the specs accept, in their order. A file is known by the
 * exact extension of its name, never by a wider type or by what its provider says it is, and is sent under the name browsers use for
 * the type. QuickTime, M4V, M4A, HEIC, Markdown and SVG are not in it, so they are refused, as on web and iOS. Pure: no IO.
 */
object AttachmentTypes {
    sealed interface Category {
        /** JPEG, PNG, GIF or WebP: [PicturePreparer] makes it anew before it is uploaded. */
        data object Picture : Category

        /** Uploaded byte for byte as [mimeType]. */
        data class File(val mimeType: String) : Category
    }

    private val ROWS: List<Pair<String, List<String>>> = listOf(
        "application/javascript" to listOf("js"),
        "application/json" to listOf("json"),
        "application/pdf" to listOf("pdf"),
        "application/zip" to listOf("zip"),
        "audio/mpeg" to listOf("mp3"),
        "audio/wav" to listOf("wav"),
        "image/gif" to listOf("gif"),
        "image/jpeg" to listOf("jpg", "jpeg"),
        "image/png" to listOf("png"),
        "image/webp" to listOf("webp"),
        "text/css" to listOf("css"),
        "text/html" to listOf("html", "htm"),
        "text/plain" to listOf("txt"),
        "text/xml" to listOf("xml"),
        "video/mp4" to listOf("mp4"),
        "video/mpeg" to listOf("mpg", "mpeg"),
    )

    val mimeTypes: List<String> = ROWS.map { it.first }

    /** What the refusal of another type lists, in web's format. */
    val supportedList: String = mimeTypes.joinToString(", ") { it.substringAfter('/') }

    /** The same for an article's cover, which is a picture. */
    val supportedPictures: String = mimeTypes.filter { it.startsWith("image/") }.joinToString(", ") { it.substringAfter('/') }

    /** Specs `maxFileSizeBytes`: of any file but a picture. */
    const val MAX_FILE_BYTES = 100L * 1024 * 1024

    /** What [VideoCleaner] writes. */
    const val CLEAN_VIDEO = "video/mp4"

    /** How much of a file [PictureType.of], [isUnsanitizablePicture] and [isMovie] look at. */
    const val HEADER_BYTES = 512

    /** The category of a file by its name, or null: it cannot be attached. */
    fun category(fileName: String): Category? {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mimeType = ROWS.firstOrNull { extension in it.second }?.first ?: return null
        return if (mimeType.startsWith("image/")) Category.Picture else Category.File(mimeType)
    }

    /**
     * Whether a file that is no [PictureType] is a picture web cleans and the apps cannot, by its first bytes and whatever its name:
     * an animated WebP, or an SVG. Uploaded as it is, it would carry what web removes.
     */
    fun isUnsanitizablePicture(header: ByteArray): Boolean {
        if (header.isWebP()) return true
        val text = header.decodeToString().dropWhile { it == '\uFEFF' || it == '\u0085' || it.isWhitespace() }.lowercase(Locale.ROOT)
        return text.startsWith("<svg") || (text.startsWith("<?xml") && "<svg" in text)
    }

    /**
     * Whether a file is a video in the container of MP4 and QuickTime, by its first bytes. Whether it can be uploaded is [VideoCleaner]'s to
     * say. Pictures come in that container too, and are told by their brand; and a JPEG can have the letters of an old QuickTime file at the
     * same place.
     */
    fun isMovie(header: ByteArray): Boolean = PictureType.of(header) == null && when (header.ascii(4, 4)) {
        "ftyp" -> header.ascii(8, 4) !in PICTURE_BRANDS
        // QuickTime from before it had brands.
        "moov", "mdat", "wide", "free", "skip", "pnot" -> true
        else -> false
    }

    /** HEIF's, AVIF's and Canon's raw pictures'. Those of [PictureType.HEIC] are known there. */
    private val PICTURE_BRANDS = setOf("mif1", "msf1", "avif", "avis", "hevc", "hevx", "hevm", "hevs", "crx ")
}

/** The pictures [PicturePreparer] takes, told by their first bytes alone. */
enum class PictureType {
    JPEG,
    PNG,
    GIF,

    /** A still one: an animated WebP would lose its frames. */
    WEBP,

    /** HEIC, or HEIF in general, but no sequence of pictures and no AVIF, which is another codec in the same container. */
    HEIC,
    ;

    companion object {
        /** Null for anything else: TIFF and with it DNG, BMP, AVIF, an animated WebP, or no picture at all. */
        fun of(header: ByteArray): PictureType? = when {
            header.startsWith(0xFF, 0xD8, 0xFF) -> JPEG
            header.startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> PNG
            header.ascii(0, 6) in listOf("GIF87a", "GIF89a") -> GIF
            header.isWebP() -> WEBP.takeUnless { header.isAnimatedWebP() }
            header.ascii(4, 4) == "ftyp" -> HEIC.takeIf { header.isStillHeif() }
            else -> null
        }

        /** The extended header (`VP8X`) says so in one bit of its flags. */
        private fun ByteArray.isAnimatedWebP() = ascii(12, 4) == "VP8X" && size > 20 && this[20].toInt() and 0x02 != 0

        private fun ByteArray.isStillHeif(): Boolean {
            val boxBytes = (0..3).fold(0L) { length, index -> (length shl 8) or (this[index].toLong() and 0xFF) }
            val major = ascii(8, 4)
            val compatible = (16 until minOf(boxBytes, size.toLong()).toInt() step 4).map { ascii(it, 4) }
            return major in HEIC_BRANDS || (major == "mif1" && compatible.none { it in AVIF_BRANDS })
        }

        private val HEIC_BRANDS = setOf("heic", "heix", "heim", "heis")
        private val AVIF_BRANDS = setOf("avif", "avis")
    }
}

private fun ByteArray.startsWith(vararg bytes: Int) = size >= bytes.size && bytes.indices.all { this[it] == bytes[it].toByte() }

/** [length] characters from [offset], or an empty string when they are not all there. */
private fun ByteArray.ascii(offset: Int, length: Int): String =
    if (size < offset + length) "" else String(this, offset, length, Charsets.ISO_8859_1)

private fun ByteArray.isWebP() = ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP"
