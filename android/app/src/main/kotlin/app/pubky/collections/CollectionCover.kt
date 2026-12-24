package app.pubky.collections

import android.graphics.ImageDecoder
import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.AttachmentTypes
import app.pubky.attachments.IntakeResult
import app.pubky.attachments.OriginalPicture
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PicturePreparer
import app.pubky.attachments.PictureType
import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparationException.Reason
import app.pubky.attachments.PreparedAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** What came of a pick for a collection's cover. */
sealed interface CoverPick {
    data class Taken(val picture: PreparedAttachment) : CoverPick

    data class Refused(@param:StringRes val message: Int) : CoverPick

    /** The provider gave nothing, or the login's files were just deleted. Nothing is said of it, as on iOS. */
    data object NotLoaded : CoverPick
}

/**
 * Takes a collection's cover in as the attachments are: the picked file is copied, prepared by [PicturePreparer] and deleted at once, whatever
 * came of it. iOS keeps it until the save and prepares it then. So what a picture is refused for is said when it is picked.
 *
 * A photo is drawn anew, without anything that says where it was taken. A GIF is not: as on iOS it goes up byte for byte, its comments included, and
 * so it alone has to be decoded here first ([isBrokenGif]). An attachment does without that, as on iOS.
 */
class CoverPicker internal constructor(
    /** [app.pubky.attachments.AttachmentIntake.accept]. */
    private val accept: suspend (PickedContent, PickOrigin, onVideo: () -> Unit) -> IntakeResult,
    /** [PicturePreparer.prepare]. */
    private val prepare: suspend (OriginalPicture) -> PreparedAttachment,
    private val scratch: AttachmentScratch,
    /** [Companion.isBrokenGif]. */
    private val isBroken: suspend (File) -> Boolean,
) {
    constructor(tools: AttachmentTools) : this(tools.accept, PicturePreparer(tools.scratch)::prepare, tools.scratch, ::isBrokenGif)

    suspend fun take(content: PickedContent): CoverPick {
        val original = when (val result = accept(content, PickOrigin.PHOTO_LIBRARY) {}) {
            is IntakeResult.Taken -> OriginalPicture(result.attachment.file)
            is IntakeResult.Refused -> return when (result.reason) {
                AttachmentRefusal.UNSUPPORTED_TYPE -> CoverPick.Refused(R.string.collection_cover_invalid)
                AttachmentRefusal.PICTURE_TOO_LARGE -> CoverPick.Refused(R.string.collection_cover_too_large)
                else -> CoverPick.NotLoaded
            }
        }
        return try {
            if (isBroken(original.file)) CoverPick.Refused(R.string.collection_cover_invalid) else CoverPick.Taken(prepare(original))
        } catch (error: PreparationException) {
            CoverPick.Refused(
                when (error.reason) {
                    Reason.UNSUPPORTED_TYPE, Reason.UNREADABLE -> R.string.collection_cover_invalid
                    Reason.TOO_LARGE -> R.string.collection_cover_too_large
                    Reason.GIF_TOO_LARGE -> R.string.composer_failed_gif_size
                    Reason.CANNOT_COMPRESS -> R.string.composer_failed_compress
                },
            )
        } finally {
            // Also when nobody waits for it any more.
            scratch.remove(original.file)
        }
    }

    /** Deletes the file of a cover that is not needed any more. */
    fun remove(picture: PreparedAttachment) = scratch.remove(picture.file)

    private companion object {
        /** iOS's `kCGImageSourceThumbnailMaxPixelSize`. */
        const val CHECKED_EDGE = 64

        /** Whether [file] is a GIF whose first picture cannot be decoded, or that declares more pixels than are decoded of one. Another picture is decoded when it is prepared. */
        suspend fun isBrokenGif(file: File): Boolean = withContext(Dispatchers.Default) {
            try {
                val header = file.inputStream().use { input ->
                    val start = ByteArray(AttachmentTypes.HEADER_BYTES)
                    start.copyOf(maxOf(input.read(start), 0))
                }
                if (PictureType.of(header) != PictureType.GIF) return@withContext false
                val maxPixels = PicturePreparer.maxPixels(PictureType.GIF, header, file)
                PicturePreparer.decoding {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                        val (width, height) = info.size.run { width to height }
                        if (width.toLong() * height > maxPixels) throw IllegalArgumentException()
                        val scale = CHECKED_EDGE.toDouble() / maxOf(width, height)
                        if (scale < 1) decoder.setTargetSize(maxOf(1, (width * scale).roundToInt()), maxOf(1, (height * scale).roundToInt()))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }.recycle()
                }
                false
            } catch (_: IOException) {
                true
            }
        }
    }
}
