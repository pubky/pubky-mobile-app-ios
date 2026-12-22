package app.pubky.profile

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.NexusUserCounts
import app.pubky.nexus.UserStreamSource

/**
 * A profile's sections, in the iPhone app's order (`ProfileTab`), without Notifications, which only the viewer's own
 * profile has. [rawValue] is what saved state holds, spelled out so that R8's renaming never changes it.
 */
enum class ProfileTab(val rawValue: String) {
    /** Header, links, "Tagged as" and the latest posts. */
    OVERVIEW("overview"),
    POSTS("posts"),
    REPLIES("replies"),
    FOLLOWERS("followers"),
    FOLLOWING("following"),
    FRIENDS("friends"),
    TAGGED("tagged"),
    COLLECTIONS("collections"),
    ;

    /** The figure beside the tab's title; null for the overview, which has none. */
    fun count(counts: NexusUserCounts): Long? = when (this) {
        OVERVIEW -> null
        POSTS -> counts.posts
        REPLIES -> counts.replies
        FOLLOWERS -> counts.followers
        FOLLOWING -> counts.following
        FRIENDS -> counts.friends
        TAGGED -> counts.uniqueTags
        COLLECTIONS -> counts.collections
    }

    /** The people behind a list tab; null for the others. */
    val userSource: UserStreamSource?
        get() = when (this) {
            FOLLOWERS -> UserStreamSource.FOLLOWERS
            FOLLOWING -> UserStreamSource.FOLLOWING
            FRIENDS -> UserStreamSource.FRIENDS
            OVERVIEW, POSTS, REPLIES, TAGGED, COLLECTIONS -> null
        }

    /** The posts of [pubky] this tab lists (the overview lists the Posts tab's); null for tabs without posts. */
    fun filter(pubky: String): FeedFilter? = when (this) {
        OVERVIEW, POSTS -> FeedFilter(author = pubky)
        REPLIES -> FeedFilter(author = pubky, authorReplies = true)
        COLLECTIONS -> FeedFilter(author = pubky, kind = FeedKind.COLLECTIONS)
        FOLLOWERS, FOLLOWING, FRIENDS, TAGGED -> null
    }

    companion object {
        fun of(rawValue: String?): ProfileTab = entries.firstOrNull { it.rawValue == rawValue } ?: OVERVIEW
    }
}
