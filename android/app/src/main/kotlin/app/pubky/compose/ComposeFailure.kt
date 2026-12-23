package app.pubky.compose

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
    ;

    companion object {
        fun of(error: WriteException, context: ComposeContext): ComposeFailure = when {
            error is WriteException.NotSignedIn -> SESSION_EXPIRED
            // As on web and iOS, whose edits do not tell a full store apart.
            context is ComposeContext.Edit -> EDIT
            error is WriteException.StorageFull -> STORAGE_FULL
            context is ComposeContext.Repost -> REPOST
            context is ComposeContext.Reply -> REPLY
            else -> POST
        }
    }
}
