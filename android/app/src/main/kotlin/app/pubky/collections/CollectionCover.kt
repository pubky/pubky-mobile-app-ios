package app.pubky.collections

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.IntakeResult
import app.pubky.attachments.OriginalPicture
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PicturePreparer
import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparationException.Reason
import app.pubky.attachments.PreparedAttachment

/** What came of a pick for a collection's cover. */
sealed interface CoverPick {
    data class Taken(val picture: PreparedAttachment) : CoverPick

    data class Refused(@param:StringRes val message: Int) : CoverPick

    /** The provider gave nothing, or the login's files were just deleted. Nothing is said of it, as on iOS. */
    data object NotLoaded : CoverPick
}

/**
 * Takes a collection's cover in as the attachments are: the picked file is copied, sanitized by [PicturePreparer] and deleted at once, whatever
 * came of it. iOS keeps it until the save and sanitizes it then. So a form never holds the original, which can say where it was taken, and what a
 * picture is refused for is said when it is picked.
 */
class CoverPicker internal constructor(
    /** [app.pubky.attachments.AttachmentIntake.accept]. */
    private val accept: suspend (PickedContent, PickOrigin, onVideo: () -> Unit) -> IntakeResult,
    /** [PicturePreparer.prepare]. */
    private val prepare: suspend (OriginalPicture) -> PreparedAttachment,
    private val scratch: AttachmentScratch,
) {
    constructor(tools: AttachmentTools) : this(tools.accept, PicturePreparer(tools.scratch)::prepare, tools.scratch)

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
            CoverPick.Taken(prepare(original))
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
}
