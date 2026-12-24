package app.pubky.compose

import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.collections.OwnCollections
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusUser
import app.pubky.nexus.TimelinePost
import app.pubky.profile.SavedProfile
import app.pubky.session.SessionLogin
import app.pubky.social.OwnTags
import java.io.File

/**
 * What the viewer published, edited and deleted in one login, shown before Nexus knows it (seconds to minutes): iOS's
 * `LocalPostsModel`, `EditedPostsModel` and `DeletedPostsModel`. In memory only, and part of the login's [app.pubky.Feed].
 *
 * Screens ask while composing and call [reconcile] when what they loaded changed, never while composing. What is recorded applies
 * for [LIFETIME_MILLIS], checked whenever it is read; the viewer's [tags] apply for the whole login, and cards ask for them themselves, as what
 * is blurred goes by Nexus's. All on the main thread. Once the login has ended ([NexusReader.isOpen]) nothing
 * is shown and nothing is recorded any more, whatever answers late.
 */
class OwnPosts(
    private val reader: NexusReader,
    login: SessionLogin,
    now: () -> Long = System::currentTimeMillis,
) {
    val published = PublishedPosts(reader, login, now)
    val edited = EditedPosts(reader, login, now)
    val tags = OwnTags(reader)
    val deleted = DeletedPosts(reader, published, tags, now)

    /** Their collections, for the whole login too. */
    val collections = OwnCollections(reader, now)

    /** The viewer's own profile as saved in this login, for the whole of it. */
    val profile = SavedProfile(reader)

    /**
     * [post] as Nexus gave it, as it is now, and the post it reposts too: the edited text, what a collection holds, a tombstone where it is deleted, the files it
     * was published with ([localFile]), the counts with what the viewer added and took away, and their name and picture as they last saved
     * them. The same object when nothing applies. Once per post: the counts are not to be
     * worked out from counts this has given.
     */
    fun shown(post: TimelinePost): TimelinePost {
        if (isEmpty) return post
        val edited = edited.shown(post)
        val own = shown(edited.post)
        val files = attachments(edited)
        val original = edited.original?.let(::shownOriginal)
        val author = edited.author?.let(profile::shown)
        val isUnchanged = own === edited.post && files === edited.attachments && original === edited.original && author === edited.author
        return if (isUnchanged) edited else edited.copy(post = own, author = author, attachments = files, original = original)
    }

    /** The same for a post drawn inside another. */
    fun shown(post: EmbeddedPost): EmbeddedPost = shown(post.asTimelinePost()).let {
        val isUnchanged = it.post === post.post && it.author === post.author && it.attachments === post.attachments
        if (isUnchanged) post else post.copy(post = it.post, author = it.author, attachments = it.attachments)
    }

    /** The files of [post]: as the viewer published them while the device keeps them, else as Nexus gave them. */
    fun attachments(post: TimelinePost): List<NexusFileDetails> = if (reader.isOpen) published.files.shown(post.details, post.attachments) else post.attachments

    /** The device's copy of the file at [uri], if the viewer published it a moment ago: shown and played in place of the CDN's. */
    fun localFile(uri: String): File? = if (reader.isOpen) published.files.file(uri) else null

    /** The login has ended. */
    fun deleteFiles() = published.files.deleteAll()

    private fun shownOriginal(original: EmbeddedPost): EmbeddedPost {
        val post = shown(original.post)
        val author = original.author?.let(profile::shown)
        val files = attachments(original.asTimelinePost())
        val isUnchanged = post === original.post && author === original.author && files === original.attachments
        return if (isUnchanged) original else original.copy(post = post, author = author, attachments = files)
    }

    private fun shown(post: NexusPost): NexusPost {
        if (post.details.isTombstone) return post
        val asked = TimelinePost(post, attachments = emptyList())
        if (deleted.isDeleted(asked)) return post.copy(details = post.details.copy(content = "", deleted = true))
        val replies = deleted.replyCount(published.replyCount(asked), asked.id)
        val reposts = published.repostCount(asked)
        val counts = post.counts
        val content = collections.content(asked)
        if (replies == counts.replies && reposts == counts.reposts && content == post.details.content) return post
        return post.copy(details = post.details.copy(content = content), counts = counts.copy(replies = replies, reposts = reposts))
    }

    /** [user] with the posts and replies the viewer has now, and the profile they saved, when it is the viewer. */
    fun shown(user: NexusUser): NexusUser {
        if (isEmpty || user.details.id != reader.viewer) return user
        val counts = user.counts
        val posts = deleted.ownPostCount(published.ownPostCount(counts.posts))
        val replies = deleted.ownReplyCount(published.ownReplyCount(counts.replies))
        val details = profile.shown(user.details)
        val isSame = posts == counts.posts && replies == counts.replies && details === user.details
        return if (isSame) user else user.copy(details = details, counts = counts.copy(posts = posts, replies = replies))
    }

    /** The list of [filter], of which Nexus gave [loaded]: with the new posts on top and without the deleted ones. */
    fun listed(filter: FeedFilter, loaded: List<TimelinePost>): List<TimelinePost> = deleted.visible(published.onTop(filter, loaded).joinedTo(loaded) { own, rest -> own + rest })

    /** The replies to [parentCompositeId], of which Nexus gave [loaded]: with the new ones at the end and without the deleted ones. */
    fun replies(parentCompositeId: String, loaded: List<TimelinePost>): List<TimelinePost> =
        deleted.visible(published.replies(parentCompositeId, loaded).joinedTo(loaded) { own, rest -> rest + own })

    /** [loaded] itself when there is nothing to add. */
    private inline fun List<TimelinePost>.joinedTo(loaded: List<TimelinePost>, join: (List<TimelinePost>, List<TimelinePost>) -> List<TimelinePost>) =
        if (isEmpty()) loaded else join(this, loaded)

    /** Forgets what [loaded], a list as Nexus gave it, shows that Nexus knows by now. */
    fun reconcile(loaded: List<TimelinePost>) {
        published.reconcile(loaded)
        deleted.reconcile(loaded)
    }

    private val isEmpty: Boolean get() = published.isEmpty && edited.isEmpty && deleted.isEmpty && profile.isEmpty && collections.isEmpty

    companion object {
        /** Longer than Nexus takes: after this its own answer is what is shown. */
        const val LIFETIME_MILLIS: Long = 15 * 60 * 1_000L

        internal fun isExpired(recordedAt: Long, now: Long): Boolean = now - recordedAt >= LIFETIME_MILLIS
    }
}

/** The login's [OwnPosts], for the lists and cards; null, or nothing recorded in it, draws what Nexus gave. */
val LocalOwnPosts = staticCompositionLocalOf<OwnPosts?> { null }

/** `author:id` of the post at [url]. */
internal fun compositeIdOf(url: String?): String? = url?.let { NexusRepository.compositeIds(listOf(it)).firstOrNull() }

internal val PreparedPost.compositeId: String get() = "${login.owner}:${version.id}"

/** Drops cached entries, unless the login ended meanwhile: they are the next one's then. */
internal suspend fun NexusReader.forget(keys: List<String>) {
    try {
        read { repository, epoch -> repository.cache.remove(keys, epoch) }
    } catch (_: NexusException.Cancelled) {
        // The login has ended.
    }
}

/** The v1 name of a post's kind, which 0.x called `short` and `long`. */
internal fun v1Kind(kind: String): String = when (kind) {
    "short" -> "note"
    "long" -> "article"
    else -> kind
}

/** Whether a feed of [this] kind holds posts of [kind]. */
internal fun FeedKind.admits(kind: String): Boolean = this.kind == null || v1Kind(checkNotNull(this.kind)) == v1Kind(kind)

/**
 * The cache keys of every view that lists or counts a post of the viewer's (iOS `LocalPostsModel.listingKeys`): their profile, and
 * for a reply the post it answers with its replies and their Replies tab; for any other post the feeds of every reach and of the kinds
 * that admit it, plain and of each of its tags, and their Posts tab. A new post is only in recent-first feeds ([sorts]).
 */
internal fun listingKeys(
    viewer: String,
    kind: String,
    parentCompositeId: String?,
    tagLabels: List<String>,
    sorts: List<FeedSort>,
): List<String> = buildList {
    add(Key.userView(viewer, viewer))
    val kinds = FeedKind.entries.filter { it.admits(kind) }
    if (parentCompositeId != null) {
        add(Key.post(parentCompositeId, viewer))
        add(Key.replies(parentCompositeId, viewer))
    } else {
        val scopes = listOf(emptyList<String>()) + tagLabels.map { listOf(it) }
        for (reach in FeedReach.entries) for (sort in sorts) for (feedKind in kinds) for (tags in scopes) {
            add(Key.timeline(FeedFilter(reach, sort, feedKind, tags), viewer))
        }
    }
    kinds.mapTo(this) { Key.timeline(FeedFilter(kind = it, author = viewer, authorReplies = parentCompositeId != null), viewer) }
}
