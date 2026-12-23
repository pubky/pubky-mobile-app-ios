package app.pubky.profile

import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparedAttachment

/** A square of a picture, in its pixels. */
data class CropArea(val left: Float, val top: Float, val side: Float)

/** A picked picture waiting for its crop: upright, and with nothing of the original but the pixels. */
interface AvatarSource {
    val width: Int
    val height: Int

    /** It is drawn no more. */
    fun release()
}

/** What came of a pick. */
sealed interface AvatarPick {
    data class Opened(val source: AvatarSource) : AvatarPick

    data object NotAPicture : AvatarPick

    data object TooLarge : AvatarPick

    /** The provider gave nothing, or the login's files were just deleted. Nothing is said of it, as on iOS. */
    data object NotLoaded : AvatarPick
}

/** What the form makes and uploads an avatar with. No build constructs one yet. */
interface AvatarTools {
    /** Copies the picked picture, opens it and deletes the copy, whatever came of it. */
    suspend fun open(content: PickedContent): AvatarPick

    /** Cuts [area] out of [source] into the file that will be uploaded; null when nothing can be written. */
    suspend fun cut(source: AvatarSource, area: CropArea): PreparedAttachment?

    /** Uploads it and answers its address. Throws as [app.pubky.attachments.AttachmentUploadService] does. */
    suspend fun upload(picture: PreparedAttachment): String

    /** Deletes the file of a picture that is not needed any more. */
    fun remove(picture: PreparedAttachment)
}
