package app.pubky.attachments

import app.pubky.compose.PostWrites
import app.pubky.rustadapter.MediaFiles
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin

/** What the composers of one login attach files with. One per login, as its [publisher] has to be. */
class AttachmentTools internal constructor(
    val publisher: AttachmentPublisher,
    /** [AttachmentIntake.accept]. */
    val accept: suspend (PickedContent, PickOrigin, onVideo: () -> Unit) -> IntakeResult,
    val scratch: AttachmentScratch,
) {
    companion object {
        /** Those of [login], whose posts [posts] writes. */
        fun of(holder: SessionHolder, login: SessionLogin, posts: PostWrites, files: MediaFiles, scratch: AttachmentScratch) = AttachmentTools(
            publisher = AttachmentPublisher(posts, AttachmentUploadService(holder, login, files), PicturePreparer(scratch)::prepare),
            accept = AttachmentIntake(scratch)::accept,
            scratch = scratch,
        )
    }
}
