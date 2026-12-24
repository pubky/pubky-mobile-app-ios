package app.pubky.nexus

// Each enum's rawValue is the iOS case's raw value, spelled out so that R8's renaming never changes a cache key.

/** The filter drawer's reach (iOS `FeedReach`, web `REACH`). Titles are UI copy, in the drawer. */
enum class FeedReach(val source: StreamSource, val rawValue: String) {
    NETWORK(StreamSource.WOT, "network"),
    FOLLOWING(StreamSource.FOLLOWING, "following"),
    FRIENDS(StreamSource.FRIENDS, "friends"),
    ME(StreamSource.AUTHOR, "me"),
    ALL(StreamSource.ALL, "all"),
}

/** The drawer's sort (iOS `FeedSort`, web `SORT`). */
enum class FeedSort(val sorting: StreamSorting, val rawValue: String) {
    RECENT(StreamSorting.TIMELINE, "recent"),
    POPULARITY(StreamSorting.ENGAGEMENT, "popularity"),
}

/** The drawer's content filter (iOS `FeedKind`, web `CONTENT`): its Nexus `/v1` `kind`, null for no filter. */
enum class FeedKind(val kind: String?, val rawValue: String) {
    ALL(null, "all"),
    POSTS("note", "posts"),
    COLLECTIONS("collection", "collections"),
    ARTICLES("article", "articles"),
    IMAGES("image", "images"),
    VIDEOS("video", "videos"),
    LINKS("link", "links"),
    FILES("file", "files"),
}

/**
 * The filter drawer's state plus an optional tag scope, or an author's posts or replies, or what the viewer saved (iOS `FeedFilter`).
 */
data class FeedFilter(
    val reach: FeedReach = FeedReach.NETWORK,
    val sort: FeedSort = FeedSort.RECENT,
    val kind: FeedKind = FeedKind.ALL,
    val tags: List<String> = emptyList(),
    /** When set, the feed is that user's posts whatever [reach] is (profile screens). */
    val author: String? = null,
    /** With [author]: their replies (`source=author_replies`) instead of their posts. */
    val authorReplies: Boolean = false,
    /** What the viewer saved, of [kind], whatever [reach] is. The list is on their homeserver: Nexus has none and is never asked for one ([query]). */
    val bookmarks: Boolean = false,
) {
    override fun toString(): String = "FeedFilter(<redacted>)"

    /** Popularity streams and the viewer's bookmarks page by offset; timeline streams by `indexed_at` cursor. */
    val pagesByOffset: Boolean get() = bookmarks || sort == FeedSort.POPULARITY

    /** This filter's part of the timeline cache key: iOS `cacheKeyComponent`, character for character. */
    val cacheKeyComponent: String
        get() = (if (bookmarks) "bookmarks" else author ?: reach.rawValue) + (if (authorReplies) ":replies" else "") +
            ":${sort.rawValue}:${kind.rawValue}:${tags.joinToString(",")}"

    fun query(viewer: String): PostStreamQuery {
        check(!bookmarks) { "Bookmarks are no stream of Nexus's" }
        val source = when {
            author == null -> reach.source
            authorReplies -> StreamSource.AUTHOR_REPLIES
            else -> StreamSource.AUTHOR
        }
        val base = PostStreamQuery(source = source, viewerId = viewer, sorting = sort.sorting, kind = kind.kind, tags = tags)
        if (author != null) return base.copy(authorId = author)
        return when (reach) {
            FeedReach.NETWORK, FeedReach.FOLLOWING, FeedReach.FRIENDS -> base.copy(observerId = viewer)
            FeedReach.ME -> base.copy(authorId = viewer)
            FeedReach.ALL -> base
        }
    }
}
