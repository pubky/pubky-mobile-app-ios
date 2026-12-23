package app.pubky.attachments

import java.io.File

/** One attachment of a draft, as its files are on the device. None of these prints a name, a path or a type. */
sealed interface Attachment {
    /** In the [AttachmentScratch]. Whoever holds the attachment removes it from there once it is dropped. */
    val file: File
}

/** A picture as it was picked, with all it says about its place and device. Never uploaded: [PicturePreparer] makes the other one. */
data class OriginalPicture(override val file: File) : Attachment {
    override fun toString(): String = "OriginalPicture(<redacted>)"
}

/** What is uploaded, byte for byte, now and on every retry: a sanitized picture, a cleaned video of the photo library, or any other file as it was picked. */
data class PreparedAttachment(
    override val file: File,
    /** The name the post gives it: a random one for a picture and a video of the photo library, a file's own otherwise. */
    val name: String,
    /** One of [AttachmentTypes.mimeTypes]. */
    val mimeType: String,
    val byteCount: Long,
) : Attachment {
    override fun toString(): String = "PreparedAttachment(<redacted>)"
}

/** Why a pick is not attached: iOS's `AttachmentRejection`. */
enum class AttachmentRefusal {
    /** The provider failed, gave nothing or gave one of this app's own files, or there was no room for the copy. */
    PHOTO_LOAD_FAILED,

    /** The same, of a file or a video. Also a video of the photo library that cannot be cleaned. */
    FILE_LOAD_FAILED,
    UNSUPPORTED_TYPE,

    /** A file without a byte, which the specs refuse. iOS notices only when it publishes. */
    EMPTY,

    /** A picture over [PicturePreparer.MAX_RAW_BYTES]. */
    PICTURE_TOO_LARGE,

    /** Any other file over [AttachmentTypes.MAX_FILE_BYTES]. */
    FILE_TOO_LARGE,

    /** The draft can hold only some of the pick. Not the intake's to say, as [NO_ROOM]: the rest was not looked at. */
    TOO_MANY,

    /** The draft was full before. */
    NO_ROOM,

    /** It was attached, and its post has become an article, which has a cover alone. */
    ARTICLE,
}

sealed interface IntakeResult {
    data class Taken(val attachment: Attachment) : IntakeResult
    data class Refused(val reason: AttachmentRefusal) : IntakeResult
}
