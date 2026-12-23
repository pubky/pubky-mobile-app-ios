package app.pubky.attachments

import app.pubky.compose.PostAttachment
import app.pubky.compose.PostWrites
import app.pubky.compose.PreparedPost
import app.pubky.compose.TagOutcome
import app.pubky.compose.WriteException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A post the homeserver has accepted, with its files and what became of its tags. */
class PublishedAttachments(val post: PreparedPost, val uploads: List<UploadedAttachment>, val tags: TagOutcome)

/**
 * The files were uploaded and [post] was sent, but whether it was stored is not known ([failure] says how it ended). Both are kept:
 * the next try is [AttachmentPublisher.resend] of exactly these. Making the post again could publish a second one.
 */
class PostOutcomeUnknownException(
    val failure: WriteException,
    val post: PreparedPost,
    val uploads: List<UploadedAttachment>,
) : Exception()

/**
 * Publishes a post with its attachments: iOS's `MediaWriteService.publish` and `resend`. It joins the parts, [AttachmentUploadService]
 * for the files and [PostWrites] for the post and its tags, which are made for one login and send nothing once that has ended.
 *
 * **Two posts of one login can have the same file**, which then has one address. A rollback of the one must not delete what the other
 * names, so from the first check of its files until its post is answered, and rolled back if it was refused, a first try has the
 * publisher to itself; the next waits. Then the check of the second finds the file either gone, and uploads it, or there, and never
 * deletes it. An avatar takes its turn too ([uploadAlone]). There has to be one publisher per login for this. It knows neither of another device, nor of a deletion whose answer was lost
 * and which the homeserver carries out late.
 *
 * On a cancellation nothing further is sent, and nothing is rolled back: what was stored stays.
 */
class AttachmentPublisher(
    private val posts: PostWrites,
    private val uploads: AttachmentUploadService,
    /** [PicturePreparer.prepare]. */
    private val prepare: suspend (OriginalPicture) -> PreparedAttachment,
) {
    private val firstTries = Mutex()

    /**
     * The first try, also after one that failed for certain. In this order: every picture is sanitized, [makePost] makes the post of the
     * files' addresses, the files are uploaded, and the post is sent, then its tags.
     *
     * [PostOutcomeUnknownException] when the post may have been stored. Any other failure, a [PreparationException] or a [WriteException],
     * says that it was not. If that is because the homeserver refused it, the files it did not have before are deleted again.
     */
    suspend fun publish(
        attachments: List<Attachment>,
        /**
         * The picture at this place of [attachments] has been sanitized, and its original deleted. Told also when a later step fails: the
         * next try is of the sanitized one.
         */
        onPrepared: (index: Int, picture: PreparedAttachment) -> Unit = { _, _ -> },
        /** The post is stored; its tags are still to come. */
        onAccepted: () -> Unit = {},
        makePost: suspend (List<PostAttachment>) -> PreparedPost,
    ): PublishedAttachments {
        val prepared = attachments.mapIndexed { index, attachment ->
            when (attachment) {
                is PreparedAttachment -> attachment
                is OriginalPicture -> prepare(attachment).also { onPrepared(index, it) }
            }
        }
        val described = uploads.describe(prepared)
        val post = makePost(described.map { PostAttachment(it.url, it.attachment.name, it.attachment.mimeType) })
        val uploaded = firstTries.withLock {
            uploads.upload(described).also { send(post, it) }
        }
        onAccepted()
        return PublishedAttachments(post, uploaded, posts.writeTags(post))
    }

    /**
     * Uploads a file that no post names, an avatar, and answers its address. It waits for the first try under way: that post can have the same
     * file, and if it were refused after this had stored it, its rollback would take it away.
     */
    suspend fun uploadAlone(file: PreparedAttachment): String {
        val described = uploads.describe(listOf(file))
        return firstTries.withLock { uploads.upload(described) }.single().url
    }

    /**
     * Sends the post of a [PostOutcomeUnknownException] again, as it is. Nothing is uploaded, and nothing is ever rolled back, whatever the
     * answer: the try before may have been stored, and it needs its files. So every failure is another [PostOutcomeUnknownException].
     */
    suspend fun resend(kept: PostOutcomeUnknownException, onAccepted: () -> Unit = {}): PublishedAttachments {
        try {
            posts.publish(kept.post)
        } catch (error: WriteException) {
            throw PostOutcomeUnknownException(error, kept.post, kept.uploads)
        }
        onAccepted()
        return PublishedAttachments(kept.post, kept.uploads, posts.writeTags(kept.post))
    }

    private suspend fun send(post: PreparedPost, uploaded: List<UploadedAttachment>) {
        try {
            posts.publish(post)
        } catch (error: WriteException) {
            if (!error.isDefiniteRefusal) throw PostOutcomeUnknownException(error, post, uploaded)
            uploads.rollback(uploaded)
            throw error
        }
    }
}
