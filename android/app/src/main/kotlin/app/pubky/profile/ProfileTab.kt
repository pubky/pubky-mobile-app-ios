package app.pubky.profile

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.NexusUserCounts
import app.pubky.nexus.UserStreamSource

/**
 * A profile's sections, in the iPhone app's order (`ProfileTab`). [rawValue] is what saved state holds, spelled out so that R8's renaming never changes it.
 */
enum class ProfileTab(val rawValue: String) {
    /** On the viewer's own profile only, in a build that shows them ([shown]). */
    NOTIFICATIONS("notifications"),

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

    /** The figure beside the tab's title; null for those that have none. */
    fun count(counts: NexusUserCounts): Long? = when (this) {
        NOTIFICATIONS, OVERVIEW -> null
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
            NOTIFICATIONS, OVERVIEW, POSTS, REPLIES, TAGGED, COLLECTIONS -> null
        }

    /** The posts of [pubky] this tab lists (the overview lists the Posts tab's); null for tabs without posts. */
    fun filter(pubky: String): FeedFilter? = when (this) {
        OVERVIEW, POSTS -> FeedFilter(author = pubky)
        REPLIES -> FeedFilter(author = pubky, authorReplies = true)
        COLLECTIONS -> FeedFilter(author = pubky, kind = FeedKind.COLLECTIONS)
        NOTIFICATIONS, FOLLOWERS, FOLLOWING, FRIENDS, TAGGED -> null
    }

    companion object {
        fun shown(withNotifications: Boolean): List<ProfileTab> = if (withNotifications) entries else entries - NOTIFICATIONS

        fun of(rawValue: String?): ProfileTab = entries.firstOrNull { it.rawValue == rawValue } ?: OVERVIEW
    }
}
