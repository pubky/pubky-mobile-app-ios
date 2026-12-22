package app.pubky.home

import app.pubky.nexus.NexusFileDetails

/**
 * How a post's attachments are laid out: the rules of iOS's `MediaAttachmentsView`, which are the web's `PostAttachments`.
 * Pictures and videos share a grid; audio and any other file have a row each under it. A card shows at most
 * [MAX_VISIBLE] of the grid, with "+[hidden]" on the last; the post's own screen ([showsAll]) all of it.
 */
internal class PostMediaLayout(files: List<NexusFileDetails>, showsAll: Boolean) {
    private val visual = files.filter { it.isImage || it.isVideo }

    /** The grid's pictures and videos, and how many more the post has. */
    val shown: List<NexusFileDetails> = if (showsAll) visual else visual.take(MAX_VISIBLE)
    val hidden: Int = visual.size - shown.size

    val audios: List<NexusFileDetails> = files.filter { it.isAudio }
    val others: List<NexusFileDetails> = files.filterNot { it.isImage || it.isVideo || it.isAudio }

    /** Of the whole post, those left out included. */
    val pictureCount: Int = visual.count { it.isImage }
    val videoCount: Int = visual.count { it.isVideo }

    /** A single picture is drawn whole, outside the grid. */
    val single: NexusFileDetails? = shown.singleOrNull()

    /** The grid in rows: pairs, and an odd last one across both columns. */
    val rows: List<List<NexusFileDetails>> = shown.chunked(COLUMNS)

    companion object {
        /** Web `MAX_VISIBLE_MEDIA`. */
        const val MAX_VISIBLE = 4
        private const val COLUMNS = 2
    }
}

internal val NexusFileDetails.isVideo: Boolean get() = contentType.startsWith("video/")
internal val NexusFileDetails.isAudio: Boolean get() = contentType.startsWith("audio/")
