package app.pubky.compose

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusRepository.Key
import app.pubky.session.SessionLogin

/**
 * What the viewer published, edited and deleted in one login, shown before Nexus knows it (seconds to minutes): iOS's
 * `LocalPostsModel`, `EditedPostsModel` and `DeletedPostsModel`. In memory only, and part of the login's [app.pubky.Feed].
 *
 * Screens ask while composing and call [reconcile] when what they loaded changed, never while composing. What is recorded applies
 * for [LIFETIME_MILLIS], checked whenever it is read. All on the main thread. Once the login has ended ([NexusReader.isOpen]) nothing
 * is shown and nothing is recorded any more, whatever answers late.
 *
 * Nothing records yet: that comes with the composer and the actions of a card.
 */
class OwnPosts(
    reader: NexusReader,
    login: SessionLogin,
    now: () -> Long = System::currentTimeMillis,
) {
    val published = PublishedPosts(reader, login, now)
    val edited = EditedPosts(reader, login, now)
    val deleted = DeletedPosts(reader, published, now)

    companion object {
        /** Longer than Nexus takes: after this its own answer is what is shown. */
        const val LIFETIME_MILLIS: Long = 15 * 60 * 1_000L

        internal fun isExpired(recordedAt: Long, now: Long): Boolean = now - recordedAt >= LIFETIME_MILLIS
    }
}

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
private fun v1Kind(kind: String): String = when (kind) {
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
