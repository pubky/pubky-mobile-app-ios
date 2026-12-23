package app.pubky.notifications

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.home.shortPubky
import app.pubky.nexus.SocialUri
import app.pubky.posttext.PostLink
import java.util.Locale

/** What a notification says, by the name of who did it, its icon, and where a tap leads: iOS `NotificationPresentation`. */
internal data class NotificationPresentation(
    /** With one argument, the name; [R.string.notification_unknown] has [unknownType] as its second. */
    @param:StringRes val text: Int,
    @param:DrawableRes val icon: Int,
    /** Null leads nowhere: a deleted post, or a type this version does not know. */
    val destination: PostLink? = null,
    /** The type in words, for one that is not known. */
    val unknownType: String? = null,
) {
    override fun toString(): String = "NotificationPresentation(<redacted>)"

    companion object {
        /** Of [notification], one of [viewer]'s. */
        fun of(notification: NexusNotification, viewer: String): NotificationPresentation {
            val body = notification.body
            // The kinds by their wire names, as iOS's `PostKind(wireValue:)`; "long" is an article's 0.x one.
            fun subject(@StringRes post: Int, @StringRes collection: Int, @StringRes article: Int): Int = when (body.postKind?.lowercase(Locale.ROOT)) {
                "collection" -> collection
                "article", "long" -> article
                else -> post
            }
            val actor = notification.actor?.let { PostLink.Profile(it) }
            return when (body.type) {
                "follow" -> NotificationPresentation(R.string.notification_follow, R.drawable.ic_user_round_plus, actor)
                "unfollow", "lost_friend" -> NotificationPresentation(R.string.notification_unfollow, R.drawable.ic_user_round_minus, actor)
                "new_friend" -> NotificationPresentation(R.string.notification_new_friend, R.drawable.ic_heart_handshake, actor)
                "tag_post" -> NotificationPresentation(
                    subject(R.string.notification_tag_post, R.string.notification_tag_collection, R.string.notification_tag_article),
                    R.drawable.ic_tag,
                    post(body.postUri),
                )
                "tag_profile" -> NotificationPresentation(R.string.notification_tag_profile, R.drawable.ic_tag, PostLink.Profile(viewer))
                "untag_profile" -> NotificationPresentation(R.string.notification_untag_profile, R.drawable.ic_tag, PostLink.Profile(viewer))
                "untag_post" -> NotificationPresentation(R.string.notification_untag_post, R.drawable.ic_tag, post(body.postUri))
                "reply" -> NotificationPresentation(
                    subject(R.string.notification_reply_post, R.string.notification_reply_collection, R.string.notification_reply_article),
                    R.drawable.ic_message_circle,
                    post(body.parentPostUri) ?: post(body.replyUri),
                )
                "repost" -> NotificationPresentation(
                    subject(R.string.notification_repost_post, R.string.notification_repost_collection, R.string.notification_repost_article),
                    R.drawable.ic_repeat,
                    post(body.repostUri) ?: post(body.embedUri),
                )
                "mention" -> NotificationPresentation(
                    subject(R.string.notification_mention_post, R.string.notification_mention_collection, R.string.notification_mention_article),
                    R.drawable.ic_at_sign,
                    post(body.postUri),
                )
                "post_deleted" -> NotificationPresentation(
                    subject(R.string.notification_deleted_post, R.string.notification_deleted_collection, R.string.notification_deleted_article),
                    R.drawable.ic_trash_2,
                )
                "post_edited" -> NotificationPresentation(R.string.notification_edited, R.drawable.ic_pencil, post(body.editedUri))
                else -> NotificationPresentation(R.string.notification_unknown, R.drawable.ic_bell, unknownType = body.type.replace('_', ' '))
            }
        }

        private fun post(uri: String?): PostLink? = uri?.let(SocialUri::post)?.let { PostLink.Post(it.author, it.id) }

        /** Who did it, by their [name] or, without one, the short form of their key; null when the entry does not say who. */
        fun nameOf(notification: NexusNotification, name: String?): String? =
            name?.trim()?.ifEmpty { null } ?: notification.actor?.let { shortPubky(it).uppercase(Locale.ROOT) }
    }
}

/** The filter's entries, in iOS's order; [type] null shows every one. */
internal enum class NotificationFilter(val type: String?, @param:StringRes val title: Int) {
    ALL(null, R.string.notifications_filter_all),
    FOLLOWS("follow", R.string.notifications_filter_follows),
    FRIENDS("new_friend", R.string.notifications_filter_friends),
    TAGS("tag_post", R.string.notifications_filter_tags),
    PROFILE_TAGS("tag_profile", R.string.notifications_filter_profile_tags),
    MENTIONS("mention", R.string.notifications_filter_mentions),
    REPLIES("reply", R.string.notifications_filter_replies),
    REPOSTS("repost", R.string.notifications_filter_reposts),
    DELETED("post_deleted", R.string.notifications_filter_deleted),
    EDITED("post_edited", R.string.notifications_filter_edited),
    REMOVED_TAGS("untag_profile", R.string.notifications_filter_removed_tags),
    ;

    companion object {
        fun of(type: String?): NotificationFilter = entries.firstOrNull { it.type == type } ?: ALL
    }
}
