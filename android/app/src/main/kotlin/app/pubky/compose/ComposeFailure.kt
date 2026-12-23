package app.pubky.compose

import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparationException.Reason

/**
 * What the user is told when a publish failed, one line for each: iOS `ComposeFailure`, the web's copy. There is no other way
 * from an error to the screen, so nothing the crate or the homeserver says gets there.
 */
enum class ComposeFailure {
    SESSION_EXPIRED,
    STORAGE_FULL,
    POST,
    REPLY,
    REPOST,
    EDIT,

    /** A picture cannot be made into one that may be uploaded. */
    PICTURE_TOO_LARGE,
    GIF_TOO_LARGE,
    CANNOT_COMPRESS,
    UNSUPPORTED_TYPE,
    ;

    companion object {
        fun of(error: WriteException, context: ComposeContext): ComposeFailure = when {
            error is WriteException.NotSignedIn -> SESSION_EXPIRED
            // As on web and iOS, whose edits do not tell a full store apart.
            context is ComposeContext.Edit -> EDIT
            error is WriteException.StorageFull -> STORAGE_FULL
            else -> of(context)
        }

        fun of(error: PreparationException, context: ComposeContext): ComposeFailure = when (error.reason) {
            Reason.UNSUPPORTED_TYPE -> UNSUPPORTED_TYPE
            Reason.TOO_LARGE -> PICTURE_TOO_LARGE
            Reason.GIF_TOO_LARGE -> GIF_TOO_LARGE
            Reason.CANNOT_COMPRESS -> CANNOT_COMPRESS
            Reason.UNREADABLE -> of(context)
        }

        private fun of(context: ComposeContext): ComposeFailure = when (context) {
            is ComposeContext.Edit -> EDIT
            is ComposeContext.Repost -> REPOST
            is ComposeContext.Reply -> REPLY
            ComposeContext.Post -> POST
        }
    }
}
