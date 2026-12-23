package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.attachments.PreparedAttachment
import app.pubky.attachments.UploadedAttachment
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.nexus.NexusPostDetails
import java.io.File

/**
 * The files of the posts the viewer published, which cards and the viewer show from the device: iOS `LocalPostsModel.localFiles`. Nexus
 * can list a post before it knows all of its files, and the CDN can have a file later still, so they are kept for
 * [OwnPosts.LIFETIME_MILLIS] and not only until the post is listed. They were the composer's until the post was recorded; now they are
 * deleted here, once their time is up, another copy of the same file has taken the place, or the login has ended ([deleteAll]).
 */
internal class LocalFiles(private val now: () -> Long) {
    private data class Kept(val file: File, val details: NexusFileDetails, val recordedAt: Long) {
        override fun toString(): String = "Kept(<redacted>)"
    }

    /** By address. */
    private var kept by mutableStateOf(emptyMap<String, Kept>())

    val isEmpty: Boolean get() = kept.isEmpty()

    /** Keeps the files of [uploads], which [details] describe, one for one. */
    fun record(uploads: List<UploadedAttachment>, details: List<NexusFileDetails>, recordedAt: Long) {
        dropExpired()
        uploads.zip(details) { upload, described ->
            val before = kept[upload.url]
            kept = kept + (upload.url to Kept(upload.attachment.file, described, recordedAt))
            if (before != null && before.file != upload.attachment.file) before.file.delete()
        }
    }

    fun dropExpired() {
        val at = now()
        val (expired, current) = kept.entries.partition { OwnPosts.isExpired(it.value.recordedAt, at) }
        if (expired.isEmpty()) return
        kept = current.associate { it.key to it.value }
        expired.forEach { it.value.file.delete() }
    }

    fun deleteAll() {
        val all = kept.values
        kept = emptyMap()
        all.forEach { it.file.delete() }
    }

    private fun current(uri: String): Kept? = kept[uri]?.takeUnless { OwnPosts.isExpired(it.recordedAt, now()) }

    /** The device's copy of the file at [uri], while it is kept. */
    fun file(uri: String): File? = current(uri)?.file

    /** The files of [post] as they were published, while any is kept: all of them, whatever Nexus has by now. Else [loaded], Nexus's. */
    fun shown(post: NexusPostDetails, loaded: List<NexusFileDetails>): List<NexusFileDetails> {
        if (isEmpty) return loaded
        val own = post.attachments.orEmpty().mapNotNull { current(it)?.details }
        return if (own.isEmpty() || own == loaded) loaded else own
    }

    companion object {
        /** What Nexus and the CDN will say of [attachment] at [url], a v1 file of [owner], and what they never do: its name and size. */
        fun describe(url: String, attachment: PreparedAttachment, owner: String, at: Long): NexusFileDetails {
            val filename = url.substringAfterLast('/')
            val path = "$owner/$filename"
            val isImage = attachment.mimeType.startsWith("image/")
            return NexusFileDetails(
                id = "$owner:${filename.substringBefore('.')}",
                name = attachment.name,
                src = url,
                contentType = attachment.mimeType,
                size = attachment.byteCount,
                // In microseconds, as Nexus has it.
                createdAt = at * 1_000,
                indexedAt = at,
                ownerId = owner,
                uri = url,
                urls = NexusFileUrls(main = "$path/main", feed = if (isImage) "$path/feed" else null, small = if (isImage) "$path/small" else null),
            )
        }
    }
}
