package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.TimelinePost
import app.pubky.session.SessionLogin

/**
 * The new texts of the posts the viewer edited, over the copies Nexus still gives: iOS `EditedPostsModel`. Nexus stamps an edited post
 * anew, so a copy indexed after the edit was accepted is its answer and is left alone; any other is from before.
 */
class EditedPosts internal constructor(
    private val reader: NexusReader,
    private val login: SessionLogin,
    private val now: () -> Long,
) {
    /** [recordedAt] is when the homeserver had accepted it, on this device's clock. */
    private class Entry(val content: String, val recordedAt: Long)

    /** By composite id. */
    private var entries by mutableStateOf(emptyMap<String, Entry>())

    internal val isEmpty: Boolean get() = entries.isEmpty()

    /**
     * The homeserver accepted [edit], made of [original]: call it then, not before. It is in place before this first suspends. Then the
     * cached pages with the old text are dropped.
     */
    suspend fun record(edit: PreparedPost, original: TimelinePost) {
        if (edit.login != login || !reader.isOpen) return
        val recordedAt = now()
        entries = entries.filterValues { !OwnPosts.isExpired(it.recordedAt, recordedAt) } + (edit.compositeId to Entry(edit.content, recordedAt))
        val tags = original.post.tags.map { it.label }
        val listings = listingKeys(reader.viewer, edit.kind.wire, compositeIdOf(edit.parentUrl), tags, FeedSort.entries)
        reader.forget(listings + Key.post(edit.compositeId, reader.viewer))
    }

    /** [post], and the post it reposts, with the text they have now. A deleted post stays one. */
    fun shown(post: TimelinePost): TimelinePost {
        if (entries.isEmpty() || !reader.isOpen) return post
        val edited = edited(post.post)
        val original = post.original?.let { original -> edited(original.post)?.let { original.copy(post = it) } }
        return if (edited == null && original == null) post else post.copy(post = edited ?: post.post, original = original ?: post.original)
    }

    private fun edited(post: NexusPost): NexusPost? {
        val details = post.details
        val entry = entries[details.compositeId] ?: return null
        if (details.isTombstone || details.indexedAt > entry.recordedAt || OwnPosts.isExpired(entry.recordedAt, now())) return null
        return post.copy(details = details.copy(content = entry.content))
    }
}
