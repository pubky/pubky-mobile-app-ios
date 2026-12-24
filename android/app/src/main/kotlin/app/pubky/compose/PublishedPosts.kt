package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.attachments.UploadedAttachment
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.session.SessionLogin

/**
 * The posts, replies, quotes and reposts the viewer published, as Nexus will report them: iOS `LocalPostsModel`, with the
 * files they carry ([files]). One is merged into a list until a loaded list has it ([reconcile]), or its time is up ([OwnPosts]).
 *
 * A count is Nexus's from before the earliest of them plus all of them, or Nexus's count now when that is higher: Nexus's count now plus
 * all of them would take a post twice once Nexus has indexed it and no list has brought it yet. That still happens to the viewer's own
 * two counts when the count from before is not known (no cached profile, and no earlier post that knew it) or had the post already:
 * then each outstanding post can be counted twice, until a list brings it or its time is up, as on iOS.
 */
class PublishedPosts internal constructor(
    private val reader: NexusReader,
    private val login: SessionLogin,
    private val now: () -> Long,
) {
    /** [viewerPosts] and [viewerReplies] are what the viewer's cached profile counted before this post; null when it was not cached. */
    private data class Entry(
        val post: TimelinePost,
        val parentCompositeId: String?,
        val parentReplyCount: Long?,
        val repostedCompositeId: String?,
        val originalRepostCount: Long?,
        val recordedAt: Long,
        val viewerPosts: Long? = null,
        val viewerReplies: Long? = null,
        val isDeleted: Boolean = false,
    ) {
        override fun toString(): String = "Entry(<redacted>)"
    }

    /** In the order they were recorded. */
    private var entries by mutableStateOf(emptyList<Entry>())

    internal val files = LocalFiles(now)

    internal val isEmpty: Boolean get() = entries.isEmpty() && files.isEmpty

    private fun current(): List<Entry> {
        if (entries.isEmpty() || !reader.isOpen) return emptyList()
        val at = now()
        return entries.filterNot { OwnPosts.isExpired(it.recordedAt, at) }
    }

    /**
     * The homeserver accepted [post]. It is in place before this first suspends, in place of an earlier record of the same post.
     * Then the cached pages that lack it are dropped.
     *
     * [author] is the viewer. [parentReplyCount] is what the composer showed as the parent's replies, before this one; [original] is
     * the post it reposts, with the count from before. [uploads] are its files, in its order, which are kept here from now on.
     * What is shown for it, or null when the login has ended.
     */
    suspend fun record(
        post: PreparedPost,
        writtenTags: List<String>,
        author: NexusUserDetails?,
        parentReplyCount: Long? = null,
        original: EmbeddedPost? = null,
        uploads: List<UploadedAttachment> = emptyList(),
    ): TimelinePost? {
        if (post.login != login || !reader.isOpen) return null
        val recordedAt = now()
        val id = post.compositeId
        val parent = compositeIdOf(post.parentUrl)
        val reposted = compositeIdOf(post.repostedUrl)
        val details = uploads.map { LocalFiles.describe(it.url, it.attachment, login.owner, recordedAt) }
        files.record(uploads, details, recordedAt)
        val shown = synthesized(post, writtenTags, author, recordedAt, original, details)
        entries = current().filterNot { it.post.id == id } + Entry(
            post = shown,
            parentCompositeId = parent,
            parentReplyCount = parentReplyCount,
            repostedCompositeId = reposted,
            originalRepostCount = original?.post?.counts?.reposts,
            recordedAt = recordedAt,
        )
        // Before the cached profile is dropped below.
        val cached = try {
            reader.read { repository, _ -> repository.cachedUser(reader.viewer, reader.viewer) }.valueOrNull?.counts
        } catch (_: NexusException.Cancelled) {
            null
        }
        val counts = cached?.let { it.posts to it.replies } ?: countsBefore(id)
        if (counts != null) {
            entries = entries.map { if (it.post.id == id) it.copy(viewerPosts = counts.first, viewerReplies = counts.second) else it }
        }
        val listings = listingKeys(reader.viewer, post.kind.wire, parent, post.tagLabels, listOf(FeedSort.RECENT))
        reader.forget(listings + listOfNotNull(reposted?.let { Key.post(it, reader.viewer) }))
        return shown
    }

    /**
     * The viewer's posts and replies before [compositeId] when their profile is not cached, as after the post before it, which dropped it:
     * what an earlier post knew, and what was published since.
     */
    private fun countsBefore(compositeId: String): Pair<Long, Long>? {
        val earlier = entries.takeWhile { it.post.id != compositeId }
        val known = earlier.indexOfLast { it.viewerPosts != null && it.viewerReplies != null }
        if (known < 0) return null
        val (replies, posts) = earlier.drop(known).partition { it.parentCompositeId != null }
        return checkNotNull(earlier[known].viewerPosts) + posts.size to checkNotNull(earlier[known].viewerReplies) + replies.size
    }

    /** Forgets what [loaded], a list Nexus gave, has by now, and what is too old. The files of a post stay until their own time is up. */
    fun reconcile(loaded: List<TimelinePost>) {
        files.dropExpired()
        if (entries.isEmpty()) return
        val ids = loaded.mapTo(HashSet()) { it.id }
        val kept = current().filterNot { it.post.id in ids }
        if (kept.size != entries.size) entries = kept
    }

    /** The post [compositeId], for its own screen while Nexus does not have it. */
    fun post(compositeId: String): TimelinePost? = current().lastOrNull { it.post.id == compositeId && !it.isDeleted }?.post

    /**
     * What goes above [loaded] in the list of [filter], newest first. Only recent-first lists without a tag get any: a feed, of
     * whichever reach, posts of the kinds it lists, and never replies; the viewer's own profile, posts on Posts and replies on Replies.
     */
    fun onTop(filter: FeedFilter, loaded: List<TimelinePost>): List<TimelinePost> {
        if (entries.isEmpty() || filter.bookmarks || filter.sort != FeedSort.RECENT || filter.tags.isNotEmpty()) return emptyList()
        if (if (filter.author == null) filter.authorReplies else filter.author != reader.viewer) return emptyList()
        return listed(loaded) { (it.parentCompositeId != null) == filter.authorReplies && filter.kind.admits(it.post.details.kind) }.asReversed()
    }

    /** The replies to [parentCompositeId] that [loaded] lacks, oldest first: they go after it. */
    fun replies(parentCompositeId: String, loaded: List<TimelinePost>): List<TimelinePost> =
        listed(loaded) { it.parentCompositeId == parentCompositeId }

    private inline fun listed(loaded: List<TimelinePost>, belongs: (Entry) -> Boolean): List<TimelinePost> {
        val found = current().filter { !it.isDeleted && belongs(it) }
        if (found.isEmpty()) return emptyList()
        val ids = loaded.mapTo(HashSet()) { it.id }
        return found.map { it.post }.filterNot { it.id in ids }
    }

    // Counts. Deleted posts still count, but for reposts: [DeletedPosts] takes them off, so that one Nexus never counted is not taken off its count.

    fun replyCount(post: TimelinePost): Long =
        counted(post.post.counts.replies, current().filter { it.parentCompositeId == post.id }) { it.parentReplyCount }

    fun repostCount(post: TimelinePost): Long =
        current().filter { it.repostedCompositeId == post.id }.let { own ->
            // The count from before a later one can have a deleted one in it; that from before the earliest has none of them.
            counted(post.post.counts.reposts, own, added = own.count { !it.isDeleted }) { it.originalRepostCount }
        }

    /** The viewer's own posts, of which their profile [reported] so many. */
    fun ownPostCount(reported: Long): Long = counted(reported, current().filter { it.parentCompositeId == null }) { it.viewerPosts }

    /** The same for their replies. */
    fun ownReplyCount(reported: Long): Long = counted(reported, current().filter { it.parentCompositeId != null }) { it.viewerReplies }

    /** [added] is how many of [own] count; with none, what Nexus [reported] stands. */
    private inline fun counted(reported: Long, own: List<Entry>, added: Int = own.size, before: (Entry) -> Long?): Long {
        if (added == 0) return reported
        return maxOf(reported, (before(own.first()) ?: reported) + added)
    }

    /** Whether the viewer deleted [compositeId]. It is not listed then, but stays recorded for the counts. */
    internal fun setDeleted(compositeId: String, isDeleted: Boolean) {
        if (entries.none { it.post.id == compositeId && it.isDeleted != isDeleted }) return
        entries = entries.map { if (it.post.id == compositeId) it.copy(isDeleted = isDeleted) else it }
    }

    private fun synthesized(
        post: PreparedPost,
        writtenTags: List<String>,
        author: NexusUserDetails?,
        indexedAt: Long,
        original: EmbeddedPost?,
        files: List<NexusFileDetails>,
    ): TimelinePost {
        // Those of a plain repost are on the post it reposts.
        val tags = if (post.isPlainRepost) emptyList() else writtenTags.map { NexusTag(it, listOf(login.owner), taggersCount = 1, relationship = true) }
        return TimelinePost(
            post = NexusPost(
                details = NexusPostDetails(
                    id = post.version.id,
                    content = post.content,
                    indexedAt = indexedAt,
                    author = login.owner,
                    kind = post.kind.wire,
                    uri = post.version.url,
                    attachments = post.attachments.ifEmpty { null },
                ),
                counts = NexusPostCounts(tags = tags.size.toLong(), uniqueTags = tags.size.toLong(), replies = 0, reposts = 0),
                tags = tags,
                relationships = NexusPostRelationships(replied = post.parentUrl, reposted = post.repostedUrl, mentioned = emptyList()),
            ),
            author = author,
            // An article's cover is a file of its own, named in its envelope: Nexus does not list it among the post's.
            attachments = files.filter { it.uri in post.attachments },
            original = original,
        )
    }
}
