package app.pubky.attachments

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import kotlin.coroutines.CoroutineContext
import kotlin.math.max
import kotlin.math.roundToInt

/** Why a picture cannot be uploaded: iOS's `ImagePreparationError`. */
class PreparationException(val reason: Reason) : Exception() {
    enum class Reason {
        /** No [PictureType]. */
        UNSUPPORTED_TYPE,

        /** Over [PicturePreparer.MAX_RAW_BYTES]. */
        TOO_LARGE,

        /** A GIF over [PicturePreparer.MAX_UPLOAD_BYTES]: it is never compressed. */
        GIF_TOO_LARGE,

        /** Nothing [PicturePreparer] tried came under [PicturePreparer.MAX_UPLOAD_BYTES]. */
        CANNOT_COMPRESS,

        /** It could not be read, decoded or written, or it declares more pixels than a phone can decode. */
        UNREADABLE,
    }
}

/**
 * Makes the picture that is uploaded from the one that was picked: iOS's `ImagePreparer`, after web's `stripImageMetadata`.
 *
 * - The pixels are drawn anew as 8-bit sRGB, turned the way the platform's decoder turns them, so nothing else of the original can come along: no EXIF, GPS, XMP or IPTC, no
 *   colour profile (which can name the device), no HDR gain map, no second picture.
 * - A JPEG, WebP or HEIC comes out upright. A PNG with an orientation (`eXIf`, rare) does not: the decoder ignores it, and what is
 *   uploaded looks as it does in any other app that uses the decoder.
 * - PNG stays PNG, HEIC or WebP with transparency becomes PNG, the rest JPEG. The longest edge goes from 2048 to 768 pixels, for JPEG with
 *   qualities from 0.82 to 0.52 at each, never upscaled, and the first result of at most 5 MiB is taken.
 * - A GIF is copied as it is, up to 5 MiB.
 *
 * One picture at a time, whoever asks. Decoding is bounded: the decoder samples a large picture down as it reads it, and one that it would
 * have to hold whole ([maxPixels]) is refused by the size it declares.
 */
class PicturePreparer(private val scratch: AttachmentScratch, private val dispatcher: CoroutineDispatcher = Dispatchers.Default) {
    private val oneAtATime = Mutex()

    /**
     * The sanitized picture, in a file of its own. The original is deleted once that exists, and not before: after a
     * [PreparationException] or a cancellation it is still there, and nothing else is.
     */
    suspend fun prepare(original: OriginalPicture): PreparedAttachment {
        var written: File? = null
        val prepared = try {
            oneAtATime.withLock {
                withContext(dispatcher) { prepare(original.file, scratch.generation, coroutineContext).also { written = it.file } }
            }
        } catch (error: Throwable) {
            // Also when the caller was cancelled as the result was on its way.
            written?.let(scratch::remove)
            throw error
        }
        scratch.remove(original.file)
        return prepared
    }

    private fun prepare(original: File, generation: Int, context: CoroutineContext): PreparedAttachment = try {
        val header = original.inputStream().use { input ->
            val start = ByteArray(AttachmentTypes.HEADER_BYTES)
            start.copyOf(maxOf(input.read(start), 0))
        }
        val type = PictureType.of(header) ?: throw PreparationException(PreparationException.Reason.UNSUPPORTED_TYPE)
        if (original.length() > MAX_RAW_BYTES) throw PreparationException(PreparationException.Reason.TOO_LARGE)
        if (type == PictureType.GIF) copyGif(original, generation) else redraw(original, type, header, generation, context)
    } catch (_: IOException) {
        // Its text can hold the path.
        throw PreparationException(PreparationException.Reason.UNREADABLE)
    }

    private fun copyGif(original: File, generation: Int): PreparedAttachment {
        if (original.length() > MAX_UPLOAD_BYTES) throw PreparationException(PreparationException.Reason.GIF_TOO_LARGE)
        return checkNotNull(write(generation, "gif", "image/gif") { output -> original.inputStream().use { it.copyTo(output) } })
    }

    private fun redraw(
        original: File,
        type: PictureType,
        header: ByteArray,
        generation: Int,
        context: CoroutineContext,
    ): PreparedAttachment {
        val maxPixels = maxPixels(type, header, original)
        var drawn = draw(original, EDGES.first(), maxPixels)
        try {
            val isPng = type == PictureType.PNG || drawn.bitmap.hasAlpha()
            for (attempt in attempts(drawn.longestEdge, lossy = !isPng)) {
                context.ensureActive()
                if (attempt.edge != max(drawn.bitmap.width, drawn.bitmap.height)) {
                    drawn.bitmap.recycle()
                    drawn = draw(original, attempt.edge, maxPixels)
                }
                val format = if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                val encoded = write(generation, if (isPng) "png" else "jpg", if (isPng) "image/png" else "image/jpeg") { output ->
                    if (!drawn.bitmap.compress(format, attempt.quality ?: 100, output)) throw IOException()
                }
                if (encoded != null) return encoded
            }
        } finally {
            drawn.bitmap.recycle()
        }
        throw PreparationException(PreparationException.Reason.CANNOT_COMPRESS)
    }

    private class Drawn(val bitmap: Bitmap, /** Of the original. */ val longestEdge: Int)

    /** The picture as the decoder turns it, its longest edge at most [edge], in a new bitmap that has nothing of the decoder's but the pixels. */
    private fun draw(original: File, edge: Int, maxPixels: Long): Drawn {
        val sRgb = ColorSpace.get(ColorSpace.Named.SRGB)
        var longest = 0
        val decoded = decoding {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(original)) { decoder, info, _ ->
                val width = info.size.width
                val height = info.size.height
                if (width.toLong() * height > maxPixels) throw IllegalArgumentException()
                longest = max(width, height)
                if (longest > edge) {
                    val scale = edge.toDouble() / longest
                    decoder.setTargetSize(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(sRgb)
            }
        }
        try {
            val drawn = decoding { createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888, decoded.hasAlpha(), sRgb) }
            Canvas(drawn).drawBitmap(decoded, null, Rect(0, 0, decoded.width, decoded.height), null)
            return Drawn(drawn, longest)
        } finally {
            decoded.recycle()
        }
    }

    /** A new file of what [encode] writes; null, and no file, when that is more than [MAX_UPLOAD_BYTES]. */
    private fun write(generation: Int, extension: String, mimeType: String, encode: (OutputStream) -> Unit): PreparedAttachment? {
        val (file, output) = scratch.create(generation, extension)
        var isKept = false
        try {
            val bounded = BoundedOutput(output, MAX_UPLOAD_BYTES)
            bounded.use(encode)
            bounded.failure?.let { throw it }
            if (bounded.total > MAX_UPLOAD_BYTES) return null
            // False also when a purge took the file away.
            if (!file.setReadOnly()) throw IOException()
            isKept = true
            return PreparedAttachment(file, file.name, mimeType, bounded.total)
        } finally {
            if (!isKept) scratch.remove(file)
        }
    }

    /**
     * Writes up to [limit] bytes and only counts the rest. A failure to write is kept in [failure], as `Bitmap.compress` prints what its
     * stream throws, with the path, to the log.
     */
    private class BoundedOutput(private val output: OutputStream, private val limit: Long) : OutputStream() {
        var total = 0L
            private set
        var failure: IOException? = null
            private set

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            total += count
            if (total <= limit && failure == null) keepFailure { output.write(bytes, offset, count) }
        }

        override fun close() = keepFailure(output::close)

        private inline fun keepFailure(block: () -> Unit) {
            try {
                block()
            } catch (error: IOException) {
                failure = failure ?: error
            }
        }
    }

    /** One encoding to try. [quality] is null for PNG, which has none. */
    internal data class Attempt(val edge: Int, val quality: Int?)

    companion object {
        /** Web `IMAGE_MAX_RAW_SIZE`: of a picture as it was picked. */
        const val MAX_RAW_BYTES = 20L * 1024 * 1024

        /** Web `IMAGE_MAX_UPLOAD_SIZE`: of the picture that is uploaded. */
        const val MAX_UPLOAD_BYTES = 5L * 1024 * 1024

        /** Web `IMAGE_COMPRESSION_DIMENSION_STEPS` and `IMAGE_COMPRESSION_QUALITY_STEPS`. */
        private val EDGES = listOf(2048, 1536, 1280, 1024, 768)
        private val QUALITIES = listOf(82, 72, 62, 52)

        /** Every quality at an edge, then the next edge. No edge is longer than the picture's own. */
        internal fun attempts(longestEdge: Int, lossy: Boolean): List<Attempt> {
            val qualities = if (lossy) QUALITIES else listOf(null)
            return EDGES.flatMap { edge -> qualities.map { Attempt(minOf(edge, longestEdge), it) } }.distinct()
        }

        /** [call], in which a picture that is broken or too large for the memory there is counts as one that cannot be read. */
        internal inline fun <T> decoding(call: () -> T): T = try {
            call()
        } catch (_: RuntimeException) {
            throw IOException()
        } catch (_: OutOfMemoryError) {
            throw IOException()
        }

        /** About the most a decoder that holds the whole picture may take for it: a JPEG's is rounded up to whole blocks. */
        private const val MAX_BYTES_HELD = 256L * 1024 * 1024

        /** At 4 bytes a pixel, which is what WebP takes. */
        internal const val MAX_PIXELS_HELD = MAX_BYTES_HELD / 4

        /** At 8 bytes a pixel, the most there is: 16-bit RGBA, or a JPEG of four full components. */
        internal const val MAX_DEEP_PIXELS_HELD = MAX_BYTES_HELD / 8

        /** The largest cameras have 200 megapixels. Read row by row, their pictures take no more memory than others. */
        internal const val MAX_PIXELS_STREAMED = 256L * 1024 * 1024

        /** How many pixels a picture may declare: fewer for one that cannot be read row by row, by what it takes for each. */
        internal fun maxPixels(type: PictureType, header: ByteArray, file: File): Long = when (type) {
            PictureType.PNG -> maxPngPixels(header)
            PictureType.JPEG -> RandomAccessFile(file, "r").use(::maxJpegPixels)
            PictureType.GIF, PictureType.WEBP, PictureType.HEIC -> MAX_PIXELS_HELD
        }

        /**
         * From IHDR, always the first chunk. The decoder (Skia's `SkPngCodec`, Android 9 to 16) holds an interlaced PNG as its rows are:
         * 16-bit gray is cut to 8 bits before that, 16-bit colour is not, and RGB can get an alpha from a `tRNS` chunk further on.
         */
        private fun maxPngPixels(header: ByteArray): Long {
            if (header.size <= 28) return MAX_DEEP_PIXELS_HELD
            val isInterlaced = header[28] != 0.toByte()
            val isDeepColour = header[24] == 16.toByte() && header[25] in listOf<Byte>(PNG_RGB, PNG_RGBA)
            return when {
                !isInterlaced -> MAX_PIXELS_STREAMED
                isDeepColour -> MAX_DEEP_PIXELS_HELD
                else -> MAX_PIXELS_HELD
            }
        }

        private const val PNG_RGB: Byte = 2
        private const val PNG_RGBA: Byte = 6

        /**
         * From the frame header and the first scan. The decoder (libjpeg-turbo) reads a sequential JPEG row by row if its first scan has every
         * component. Of any other, a progressive one above all, it holds the coefficients, 2 bytes a sample: 3 bytes a pixel at 4:2:0,
         * 6 at 4:4:4. A file this cannot follow gets the lowest limit.
         */
        private fun maxJpegPixels(input: RandomAccessFile): Long {
            var isSequential = false
            var components = 0
            var held = MAX_DEEP_PIXELS_HELD
            var position = 2L
            while (position + 4 <= input.length()) {
                input.seek(position)
                if (input.read() != 0xFF) break
                val marker = input.read()
                when (marker) {
                    // Fill, and the markers that stand alone.
                    0xFF -> {
                        position += 1
                        continue
                    }
                    0x01, in 0xD0..0xD7 -> {
                        position += 2
                        continue
                    }
                    0xD9 -> break
                }
                val length = input.readUnsignedShort()
                when (marker) {
                    0xDA -> return if (isSequential && input.read() == components) MAX_PIXELS_STREAMED else held
                    0xC4, 0xC8, 0xCC -> Unit
                    in 0xC0..0xCF -> {
                        isSequential = marker == 0xC0 || marker == 0xC1
                        // Precision, height and width.
                        input.skipBytes(5)
                        components = input.read()
                        held = maxPixelsOfCoefficients(input, components)
                    }
                }
                position += 2 + length
            }
            return MAX_DEEP_PIXELS_HELD
        }

        private fun maxPixelsOfCoefficients(input: RandomAccessFile, components: Int): Long {
            val factors = List(maxOf(components, 0)) {
                input.read()
                val factor = input.read()
                input.read()
                (factor shr 4) to (factor and 0x0F)
            }
            // Others are not valid, and are not decoded.
            if (factors.isEmpty() || factors.any { (across, down) -> across !in 1..4 || down !in 1..4 }) return MAX_DEEP_PIXELS_HELD
            val whole = factors.maxOf { it.first } * factors.maxOf { it.second }
            val samples = factors.sumOf { (across, down) -> across * down }
            return minOf(MAX_PIXELS_HELD, MAX_BYTES_HELD * whole / (2 * samples))
        }
    }
}
