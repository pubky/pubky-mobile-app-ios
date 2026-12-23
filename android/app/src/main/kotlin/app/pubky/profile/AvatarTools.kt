package app.pubky.profile

import androidx.compose.ui.graphics.ImageBitmap
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparedAttachment
import kotlin.math.roundToInt

/** A square of a picture, in its pixels. */
data class CropArea(val left: Float, val top: Float, val side: Float) {
    /**
     * In whole pixels of a picture of [width] by [height], and a square whatever happens: rounded as on web and iOS, no larger than the
     * picture, and moved inside where it hangs over an edge. Null when it misses the picture.
     */
    fun inside(width: Int, height: Int): CropSquare? {
        if (left >= width || top >= height || left + side <= 0 || top + side <= 0) return null
        val whole = minOf(side.roundToInt(), width, height)
        if (whole < 1) return null
        return CropSquare(left.roundToInt().coerceIn(0, width - whole), top.roundToInt().coerceIn(0, height - whole), whole)
    }
}

data class CropSquare(val left: Int, val top: Int, val side: Int)

/** A picked picture waiting for its crop: upright, and with nothing of the original but the pixels. */
interface AvatarSource {
    val width: Int
    val height: Int

    /** What the crop screen draws: [width] by [height] pixels. */
    val image: ImageBitmap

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

/** What the form makes and uploads an avatar with. [DeviceAvatarTools] in the app, which no build constructs yet. */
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
