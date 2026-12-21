package app.pubky.nexus

/** The filter drawer's reach (iOS `FeedReach`, web `REACH`). Titles are UI copy and come with the drawer. */
enum class FeedReach(val source: StreamSource) {
    NETWORK(StreamSource.WOT),
    FOLLOWING(StreamSource.FOLLOWING),
    FRIENDS(StreamSource.FRIENDS),
    ME(StreamSource.AUTHOR),
    ALL(StreamSource.ALL),
}

/** The drawer's sort (iOS `FeedSort`, web `SORT`). */
enum class FeedSort(val sorting: StreamSorting) {
    RECENT(StreamSorting.TIMELINE),
    POPULARITY(StreamSorting.ENGAGEMENT),
}

/** The drawer's content filter (iOS `FeedKind`, web `CONTENT`): its Nexus `/v1` `kind`, null for no filter. */
enum class FeedKind(val kind: String?) {
    ALL(null),
    POSTS("note"),
    COLLECTIONS("collection"),
    ARTICLES("article"),
    IMAGES("image"),
    VIDEOS("video"),
    LINKS("link"),
    FILES("file"),
}

/**
 * The filter drawer's state plus an optional tag scope, or an author's posts or replies (iOS `FeedFilter`, without the
 * bookmarks feed, which reads the viewer's homeserver and comes with sign-in).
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
) {
    /** Popularity streams page by offset; timeline streams by `indexed_at` cursor. */
    val pagesByOffset: Boolean get() = sort == FeedSort.POPULARITY

    fun query(viewer: String): PostStreamQuery {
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
