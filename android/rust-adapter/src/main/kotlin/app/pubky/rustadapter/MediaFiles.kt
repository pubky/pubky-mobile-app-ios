package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.v1CreateFileFromPath

/** Where a media file goes, by its content: the same bytes of the same type always have the same [url]. */
data class MediaFileDescriptor(
    /** The start of the content's BLAKE3 hash, in Crockford base32. */
    val id: String,
    /** `/pub/social/v1/files/{id}.{ext}`. */
    val path: String,
    /** `pubky://{author}/pub/social/v1/files/{id}.{ext}`: what a post names, and where the bytes are stored. */
    val url: String,
    val size: Long,
    /** The whole hash, in base64. */
    val contentHash: String,
) {
    override fun toString(): String = "MediaFileDescriptor(<redacted>)"
}

/** The crate's description of a media file. An interface so that tests can stand in for it; the app's is [RustMediaFiles]. */
interface MediaFiles {
    /**
     * Describes the file at [filePath], which the crate reads in parts: no copy of it is ever in the JVM. No network, and no
     * initialisation needed. The crate stops reading when the caller is cancelled, before that gets its cancellation.
     *
     * [GrantException.Invalid] for what the specs refuse (an empty file, one over their limit), [GrantException.NotFound] when there is
     * no whole file there.
     */
    suspend fun describe(author: String, filePath: String, mimeType: String): MediaFileDescriptor
}

object RustMediaFiles : MediaFiles {
    override suspend fun describe(author: String, filePath: String, mimeType: String): MediaFileDescriptor = grantCall {
        withCancelToken { token -> v1CreateFileFromPath(author, filePath, mimeType, token) }
            .let { MediaFileDescriptor(it.id, it.path, it.url, it.size.toLong(), it.contentHash) }
    }
}
