package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.TimelinePost
import app.pubky.social.OwnTags
import app.pubky.social.TagTarget

/**
 * The posts the viewer deleted, gone at once and back when the homeserver refuses: iOS `DeletedPostsModel`. Nexus drops a post
 * nothing points at and keeps any other as a tombstone; until it has done so, the same is foreseen from the counts the viewer sees.
 */
class DeletedPosts internal constructor(
    private val reader: NexusReader,
    private val published: PublishedPosts,
    private val tags: OwnTags,
    private val now: () -> Long,
) {
    /** [isRemoved] is false for a post that is expected to stay as a tombstone. */
    private class Entry(val isRemoved: Boolean, val parentCompositeId: String?, val recordedAt: Long)

    /** By composite id. */
    private var entries by mutableStateOf(emptyMap<String, Entry>())

    internal val isEmpty: Boolean get() = entries.isEmpty()

    /** The posts whose deletion is on its way. */
    private var pending by mutableStateOf(emptySet<String>())

    /** Every post deleted in this login, by composite id: [entries] forgets them when Nexus has followed, or after a while. */
    private val accepted = HashSet<String>()

    /** Why the last deletion failed, until the next one or [dismissError]. */
    var lastError: WriteException? by mutableStateOf(null)
        private set

    private fun current(): Map<String, Entry> {
        if (entries.isEmpty() || !reader.isOpen) return emptyMap()
        val at = now()
        return entries.filterValues { !OwnPosts.isExpired(it.recordedAt, at) }
    }

    /** Whether the viewer may delete [post]: their own, and not deleted yet. Collections come later. */
    fun canDelete(post: TimelinePost): Boolean =
        reader.isOpen && post.details.author == reader.viewer && post.details.kind != "collection" && !isDeleted(post)

    /** Whether [post] is shown as deleted: Nexus says so, or the viewer has just done it. */
    fun isDeleted(post: TimelinePost): Boolean = post.isTombstone || post.id in current()

    fun isPending(compositeId: String): Boolean = compositeId in pending

    /**
     * Whether the post is being deleted or was deleted in this login. An edit sent now could be stored after the deletion and bring the post
     * back, also one made of an old copy that a list still shows once [isDeleted] has ended. An earlier edit whose answer was lost is not
     * known here: the homeserver could still carry it out after the deletion, as on iOS.
     */
    fun takesNoEdit(compositeId: String): Boolean = compositeId in pending || compositeId in accepted

    /** Whether lists leave [post] out: deleted, and nothing keeps it. */
    fun hides(post: TimelinePost): Boolean = current()[post.id]?.isRemoved == true

    /** The posts lists leave out, by composite id. */
    val removedIds: Set<String> get() = current().filterValues { it.isRemoved }.keys

    fun visible(posts: List<TimelinePost>): List<TimelinePost> {
        val current = current()
        return if (current.isEmpty()) posts else posts.filterNot { current[it.id]?.isRemoved == true }
    }

    // Counts. Each takes what [PublishedPosts] says and reads one low between Nexus processing a deletion and its entry's end.

    fun replyCount(shown: Long, compositeId: String): Long = less(shown) { it.parentCompositeId == compositeId }

    fun ownPostCount(shown: Long): Long = less(shown) { it.parentCompositeId == null }

    fun ownReplyCount(shown: Long): Long = less(shown) { it.parentCompositeId != null }

    private inline fun less(shown: Long, counts: (Entry) -> Boolean): Long =
        maxOf(0, shown - current().values.count { it.isRemoved && counts(it) })

    /** Forgets what [loaded], a list Nexus gave, has as a tombstone, and what is too old. A post Nexus dropped is in no list. */
    fun reconcile(loaded: List<TimelinePost>) {
        if (entries.isEmpty()) return
        val kept = current() - loaded.filter { it.isTombstone }.mapTo(HashSet()) { it.id }
        if (kept.size != entries.size) entries = kept
    }

    /**
     * Deletes [post] as shown. It is gone, or a tombstone, before [request] starts, and back when that fails, with [lastError]. Whether
     * it was accepted; false also when there was nothing to do: the post cannot be deleted, or already is being deleted.
     *
     * [request] is [PostWriteService.delete] of the same login. Call this from a scope that lives as long as the login, not one screen:
     * a cancelled deletion comes back without an error, though the homeserver may have got it.
     */
    suspend fun delete(post: TimelinePost, request: suspend (id: String) -> Unit): Boolean {
        val id = post.id
        if (id in pending || !canDelete(post)) return false
        lastError = null
        val parent = compositeIdOf(post.post.relationships.replied)
        val isRemoved = !isLinked(post)
        entries = current() + (id to Entry(isRemoved, parent, now()))
        pending += id
        if (isRemoved) published.setDeleted(id, true)
        var isAccepted = false
        try {
            request(post.details.id)
            isAccepted = true
            accepted += id
        } catch (error: WriteException) {
            if (reader.isOpen) lastError = error
        } finally {
            pending -= id
            if (!isAccepted) {
                entries -= id
                published.setDeleted(id, false)
            }
        }
        if (isAccepted) {
            val listings = listingKeys(reader.viewer, post.details.kind, parent, post.post.tags.map { it.label }, FeedSort.entries)
            reader.forget(listings + Key.post(id, reader.viewer) + Key.replies(id, reader.viewer))
        }
        return isAccepted
    }

    fun dismissError() {
        lastError = null
    }

    /**
     * Whether something points at [post] (web `isPostLinked`), the viewer's own tags, replies and reposts that Nexus lacks included.
     * [replyCount] can read one low, so a reply Nexus counts or one just published counts whatever it says.
     */
    private fun isLinked(post: TimelinePost): Boolean {
        val counts = post.post.counts
        return counts.tags > 0 || tags.shown(TagTarget.of(post), post.post.tags).any(tags::isOwn) || published.repostCount(post) > 0 || counts.replies > 0 ||
            published.replies(post.id, loaded = emptyList()).isNotEmpty() || replyCount(published.replyCount(post), post.id) > 0
    }
}
