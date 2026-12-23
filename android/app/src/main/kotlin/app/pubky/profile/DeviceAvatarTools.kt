package app.pubky.profile

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.pubky.attachments.AttachmentIntake
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTypes
import app.pubky.attachments.AttachmentUploadService
import app.pubky.attachments.IntakeResult
import app.pubky.attachments.OriginalPicture
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PicturePreparer
import app.pubky.attachments.PictureType
import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparedAttachment
import app.pubky.rustadapter.MediaFiles
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/**
 * [AvatarTools] over the attachments' own: a pick is taken in and an avatar sanitized and uploaded as a post's picture is, and what is
 * between, iOS's `AvatarCrop`, is here. The picked file is decoded once, upright, in sRGB and at most [MAX_EDGE] pixels long, and deleted.
 * The square is cut out of that and drawn anew by [PicturePreparer], so no metadata can come along.
 */
class DeviceAvatarTools(
    private val scratch: AttachmentScratch,
    private val uploads: AttachmentUploadService,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AvatarTools {
    private val intake = AttachmentIntake(scratch)
    private val preparer = PicturePreparer(scratch, dispatcher)

    /** [isPng]: a crop of it is one too. Of anything else it is a JPEG. */
    private class Source(val bitmap: Bitmap, val isPng: Boolean) : AvatarSource {
        override val width = bitmap.width
        override val height = bitmap.height
        override val image: ImageBitmap = bitmap.asImageBitmap()

        /** The screen may be drawing it, and a cut may be under way: it goes with the last who holds it. */
        override fun release() = Unit
    }

    override suspend fun open(content: PickedContent): AvatarPick {
        val taken = when (val result = intake.accept(content, PickOrigin.PHOTO_LIBRARY)) {
            is IntakeResult.Taken -> result.attachment.file
            is IntakeResult.Refused -> return when (result.reason) {
                AttachmentRefusal.UNSUPPORTED_TYPE -> AvatarPick.NotAPicture
                AttachmentRefusal.PICTURE_TOO_LARGE -> AvatarPick.TooLarge
                else -> AvatarPick.NotLoaded
            }
        }
        return try {
            withContext(dispatcher) { AvatarPick.Opened(decode(taken)) }
        } catch (_: IOException) {
            AvatarPick.NotAPicture
        } finally {
            // It can say where it was taken.
            withContext(NonCancellable + dispatcher) { scratch.remove(taken) }
        }
    }

    private fun decode(file: File): Source {
        val header = file.inputStream().use { input ->
            val start = ByteArray(AttachmentTypes.HEADER_BYTES)
            start.copyOf(maxOf(input.read(start), 0))
        }
        val type = PictureType.of(header) ?: throw IOException()
        val maxPixels = PicturePreparer.maxPixels(type, header, file)
        val bitmap = PicturePreparer.decoding {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                val (width, height) = info.size.run { width to height }
                if (width.toLong() * height > maxPixels) throw IllegalArgumentException()
                val longest = maxOf(width, height)
                if (longest > MAX_EDGE) {
                    val scale = MAX_EDGE.toDouble() / longest
                    decoder.setTargetSize(maxOf(1, (width * scale).roundToInt()), maxOf(1, (height * scale).roundToInt()))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
        }
        val isPng = when (type) {
            PictureType.JPEG -> false
            PictureType.HEIC, PictureType.WEBP -> bitmap.hasAlpha()
            PictureType.PNG, PictureType.GIF -> true
        }
        return Source(bitmap, isPng)
    }

    override suspend fun cut(source: AvatarSource, area: CropArea): PreparedAttachment? {
        source as Source
        val square = area.inside(source.width, source.height) ?: return null
        val generation = scratch.generation
        var written: File? = null
        return try {
            withContext(dispatcher) {
                val (file, output) = scratch.create(generation)
                written = file
                PicturePreparer.decoding {
                    val cut = Bitmap.createBitmap(source.bitmap, square.left, square.top, square.side, square.side)
                    val format = if (source.isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                    val isWritten = output.use { cut.compress(format, JPEG_QUALITY, it) }
                    if (cut !== source.bitmap) cut.recycle()
                    if (!isWritten) throw IOException()
                }
                preparer.prepare(OriginalPicture(file))
            }
        } catch (_: IOException) {
            null
        } catch (_: PreparationException) {
            null
        } finally {
            written?.let(scratch::remove)
        }
    }

    override suspend fun upload(picture: PreparedAttachment): String = uploads.upload(uploads.describe(listOf(picture))).single().url

    override fun remove(picture: PreparedAttachment) = scratch.remove(picture.file)

    companion object {
        /** Those of [login]. */
        fun of(holder: SessionHolder, login: SessionLogin, files: MediaFiles, scratch: AttachmentScratch) =
            DeviceAvatarTools(scratch, AttachmentUploadService(holder, login, files))

        /** iOS `AvatarCrop.maxPixelSize`. */
        private const val MAX_EDGE = 2048

        /** iOS `AvatarCrop.jpegQuality`, of what [PicturePreparer] then encodes. */
        private const val JPEG_QUALITY = 92
    }
}
