package app.pubky.attachments

import app.pubky.compose.WriteException
import app.pubky.compose.writeException
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MediaFiles
import app.pubky.session.NotSignedInException
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/** An attachment and the address it will have, which its bytes and type alone decide. Nothing has been sent. */
data class DescribedAttachment(
    /** The login it was described in, and the only one it is uploaded as. */
    val login: SessionLogin,
    val attachment: PreparedAttachment,
    /** `pubky://{owner}/pub/social/v1/files/{hash}.{ext}`: what the post names. */
    val url: String,
) {
    override fun toString(): String = "DescribedAttachment(<redacted>)"
}

/** An attachment the homeserver has accepted. */
data class UploadedAttachment(
    /** The login it was uploaded in, and the only one it is rolled back as: what was absent then may be another post's by the next. */
    val login: SessionLogin,
    val attachment: PreparedAttachment,
    val url: String,
    /**
     * The homeserver said, before the upload, that it had no such file. Only then may a rollback delete it: a file that was there, or may
     * have been, can be another post's.
     */
    val wasAbsent: Boolean,
) {
    override fun toString(): String = "UploadedAttachment(<redacted>)"
}

/**
 * Uploads a post's attachments: iOS's `MediaWriteService`, up to the post. One is made for one [login], and everything it sends goes
 * through [SessionHolder.perform] as that login: once it has ended nothing more is sent, not even after a new sign-in to the same pubky.
 *
 * In this order: [describe], then the post is made, which needs the addresses; [upload]; the post is sent; and if the homeserver
 * definitely refused it, [rollback]. When that is, and that a post sent again is never rolled back, is for the caller to know. A retry
 * starts again with the same [PreparedAttachment]s, and so with the same addresses.
 *
 * Failures are [WriteException]s, or a [PreparationException] for a file that cannot be read; a cancelled caller gets its cancellation,
 * after the calls under way have stopped. No build constructs it yet.
 */
class AttachmentUploadService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val files: MediaFiles,
) {
    /** The addresses, in the order of [attachments]. Nothing is sent: one file that cannot be described and no request is ever made. */
    suspend fun describe(attachments: List<PreparedAttachment>): List<DescribedAttachment> {
        if (!holder.isCurrent(login)) throw WriteException.NotSignedIn()
        return attachments.map { attachment ->
            try {
                DescribedAttachment(login, attachment, files.describe(login.owner, attachment.file.path, attachment.mimeType).url)
            } catch (_: GrantException.NotFound) {
                throw PreparationException(PreparationException.Reason.UNREADABLE)
            } catch (error: GrantException) {
                throw writeException(error)
            }
        }
    }

    /**
     * Uploads all of them, [WIDTH] at a time, and answers in the order of [attachments]. Attachments with one address are one upload.
     *
     * After a failure no other upload starts, but those under way are waited for; then the first failure in the order of the attachments
     * is thrown. What was stored stays, as on web and iOS: the next attempt finds it there.
     *
     * [WriteException.NotSignedIn], with nothing sent, if any of them was described in another login, also one of the same pubky.
     */
    suspend fun upload(attachments: List<DescribedAttachment>): List<UploadedAttachment> {
        if (attachments.any { it.login != login }) throw WriteException.NotSignedIn()
        val slots = Semaphore(WIDTH)
        val hasFailed = AtomicBoolean()
        val outcomes = coroutineScope {
            attachments.distinctBy { it.url }.map { file ->
                async {
                    slots.withPermit {
                        if (hasFailed.get()) return@withPermit null
                        try {
                            Outcome(file.url, wasAbsent = uploadOne(file))
                        } catch (failure: WriteException) {
                            hasFailed.set(true)
                            Outcome(file.url, wasAbsent = false, failure)
                        }
                    }
                }
            }.awaitAll()
        }.filterNotNull()
        outcomes.firstNotNullOfOrNull { it.failure }?.let { throw it }
        val wasAbsent = outcomes.associate { it.url to it.wasAbsent }
        return attachments.map { UploadedAttachment(login, it.attachment, it.url, wasAbsent.getValue(it.url)) }
    }

    private class Outcome(val url: String, val wasAbsent: Boolean, val failure: WriteException? = null)

    /** Whether the file was absent before. Two requests: what another device stores between them is not noticed. */
    private suspend fun uploadOne(file: DescribedAttachment): Boolean {
        val wasAbsent = try {
            !holder.perform(login) { it.exists(file.url) }
        } catch (_: GrantException) {
            false
        } catch (_: NotSignedInException) {
            // The upload itself says so.
            false
        }
        send { it.putFile(file.url, file.attachment.file.path) }
        return wasAbsent
    }

    /**
     * Deletes the files of a post that was definitely refused, but only those the homeserver did not have before. Best effort: up to
     * [DELETE_ATTEMPTS] requests for each, [DELETE_PAUSE] times the attempt apart. Answers the addresses that are gone.
     *
     * If any of them was uploaded in another login, also one of the same pubky, nothing is sent and the answer is empty, as after a
     * sign-out: the files stay.
     */
    suspend fun rollback(attachments: List<UploadedAttachment>): Set<String> {
        if (attachments.any { it.login != login }) return emptySet()
        return attachments.groupBy { it.url }.filterValues { same -> same.all { it.wasAbsent } }.keys
            .filterTo(mutableSetOf()) { deleteOne(it) }
    }

    private suspend fun deleteOne(url: String): Boolean {
        for (attempt in 1..DELETE_ATTEMPTS) {
            try {
                holder.perform(login) { it.delete(url) }
                return true
            } catch (_: GrantException.NotFound) {
                return true
            } catch (_: NotSignedInException) {
                return false
            } catch (_: GrantException) {
                if (attempt < DELETE_ATTEMPTS) delay(DELETE_PAUSE * attempt)
            }
        }
        return false
    }

    private suspend fun send(call: suspend (GrantSession) -> Unit) = try {
        holder.perform(login, call)
    } catch (_: NotSignedInException) {
        throw WriteException.NotSignedIn()
    } catch (error: GrantException) {
        throw writeException(error)
    }

    private companion object {
        const val WIDTH = 2

        /** Web `DELETE_IDEMPOTENT_MAX_ATTEMPTS` and `DELETE_IDEMPOTENT_RETRY_DELAY_MS`. */
        const val DELETE_ATTEMPTS = 3
        val DELETE_PAUSE = 500.milliseconds
    }
}
