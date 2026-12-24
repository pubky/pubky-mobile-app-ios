package app.pubky.feeds

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Immutable
import app.pubky.R
import app.pubky.compose.v1Kind
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.session.decodeRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * A saved feed's filters exactly as its file has them (iOS `CustomFeedConfig`): the raw values, so that an edit writes back what
 * another client made, what this app cannot filter by included.
 */
@Immutable
@Serializable
data class CustomFeedConfig(
    /** Null when the file has none. */
    val tags: List<String>?,
    val domainTags: List<String>?,
    /** The value of the specs (`wot`, `followers`) or whatever another client wrote; empty when the file has none, as for the two below. */
    val reach: String,
    val layout: String,
    val sort: String,
    /** A post kind (`note`, `image`), null for all. */
    val content: String?,
) {
    /**
     * What the feed's tab lists. What is not known falls back to web's defaults (`all`, `recent`, any kind), and `followers` lists as
     * Following. The layout and the profile tags are no part of it.
     */
    val filter: FeedFilter
        get() = FeedFilter(
            reach = when (reach.lowercase()) {
                "following", "followers" -> FeedReach.FOLLOWING
                "friends" -> FeedReach.FRIENDS
                "wot" -> FeedReach.NETWORK
                "me" -> FeedReach.ME
                else -> FeedReach.ALL
            },
            sort = if (sort.lowercase() == "popularity") FeedSort.POPULARITY else FeedSort.RECENT,
            kind = content?.let(::contentKind) ?: FeedKind.ALL,
            tags = tags.orEmpty(),
        )

    override fun toString(): String = "CustomFeedConfig(<redacted>)"
}

/** The kind a stored `content` names, in any case and by its 0.x name too (iOS `PostKind(wireValue:)`); null when it is not known. */
private fun contentKind(stored: String): FeedKind? = v1Kind(stored.lowercase()).let { kind -> FeedKind.entries.firstOrNull { it.kind == kind } }

/** [stored] as v1 spells it, for an edit (iOS `CustomFeedFormModel`); what is not known stays as it is. */
internal fun canonicalContent(stored: String): String = contentKind(stored)?.kind ?: stored

/** A feed the viewer saved, on any client (iOS `CustomFeed`): private, so it says nothing of itself. */
@Immutable
@Serializable
data class CustomFeed(
    /** Its file's name: the hash of [config] for a feed written through the specs. */
    val id: String,
    val name: String,
    /** The name of a Lucide icon; the oldest feeds have none. */
    val icon: String?,
    val config: CustomFeedConfig,
    val createdAt: Long,
) {
    val filter: FeedFilter get() = config.filter

    override fun toString(): String = "CustomFeed(<redacted>)"

    companion object {
        /** The feed in the file at [url], or null when [json] is none. */
        fun parse(url: String, json: String): CustomFeed? {
            val file = decodeRecord(json.encodeToByteArray()) ?: return null
            val stored = file["feed"] as? JsonObject ?: return null
            return CustomFeed(
                id = url.substringAfterLast('/').removeSuffix(".json"),
                name = file["name"].string ?: return null,
                icon = file["icon"].string,
                config = CustomFeedConfig(
                    tags = stored["tags"].strings,
                    domainTags = stored["domain_tags"].strings,
                    reach = stored["reach"].string.orEmpty(),
                    layout = stored["layout"].string.orEmpty(),
                    sort = stored["sort"].string.orEmpty(),
                    content = stored["content"].string,
                ),
                createdAt = (file["created_at"] as? JsonPrimitive)?.takeIf { !it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: 0,
            )
        }

        private val JsonElement?.string: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
        private val JsonElement?.strings: List<String>? get() = (this as? JsonArray)?.mapNotNull { it.string }
    }
}

/** The feed's own icon when the app has it, else a tag, as on iOS. */
@get:DrawableRes
internal val CustomFeed.iconRes: Int get() = icon?.let(ICONS::get) ?: R.drawable.ic_tag

/** The icons of the app that are called what Lucide, and so another client, calls them. */
private val ICONS = mapOf(
    "activity" to R.drawable.ic_activity,
    "at-sign" to R.drawable.ic_at_sign,
    "bell" to R.drawable.ic_bell,
    "check" to R.drawable.ic_check,
    "chevron-down" to R.drawable.ic_chevron_down,
    "chevron-right" to R.drawable.ic_chevron_right,
    "circle-check" to R.drawable.ic_circle_check,
    "circle-play" to R.drawable.ic_circle_play,
    "circle-plus" to R.drawable.ic_circle_plus,
    "circle-question-mark" to R.drawable.ic_circle_question_mark,
    "circle-user-round" to R.drawable.ic_circle_user_round,
    "clock" to R.drawable.ic_clock,
    "columns-3" to R.drawable.ic_columns_3,
    "download" to R.drawable.ic_download,
    "ellipsis" to R.drawable.ic_ellipsis,
    "eye-off" to R.drawable.ic_eye_off,
    "file" to R.drawable.ic_file,
    "file-text" to R.drawable.ic_file_text,
    "flame" to R.drawable.ic_flame,
    "github" to R.drawable.ic_github,
    "grid-2x2" to R.drawable.ic_grid_2x2,
    "heart-handshake" to R.drawable.ic_heart_handshake,
    "house" to R.drawable.ic_house,
    "key-round" to R.drawable.ic_key_round,
    "layers" to R.drawable.ic_layers,
    "layout-dashboard" to R.drawable.ic_layout_dashboard,
    "library" to R.drawable.ic_library,
    "link" to R.drawable.ic_link,
    "lock" to R.drawable.ic_lock,
    "lock-keyhole" to R.drawable.ic_lock_keyhole,
    "log-in" to R.drawable.ic_log_in,
    "log-out" to R.drawable.ic_log_out,
    "megaphone-off" to R.drawable.ic_megaphone_off,
    "message-circle" to R.drawable.ic_message_circle,
    "music" to R.drawable.ic_music,
    "newspaper" to R.drawable.ic_newspaper,
    "paperclip" to R.drawable.ic_paperclip,
    "pencil" to R.drawable.ic_pencil,
    "play" to R.drawable.ic_play,
    "plus" to R.drawable.ic_plus,
    "radio" to R.drawable.ic_radio,
    "repeat" to R.drawable.ic_repeat,
    "rows-2" to R.drawable.ic_rows_2,
    "rows-4" to R.drawable.ic_rows_4,
    "search" to R.drawable.ic_search,
    "send" to R.drawable.ic_send,
    "settings" to R.drawable.ic_settings,
    "shield" to R.drawable.ic_shield,
    "sliders-horizontal" to R.drawable.ic_sliders_horizontal,
    "smartphone" to R.drawable.ic_smartphone,
    "square-asterisk" to R.drawable.ic_square_asterisk,
    "square-pen" to R.drawable.ic_square_pen,
    "square-play" to R.drawable.ic_square_play,
    "sticky-note" to R.drawable.ic_sticky_note,
    "tag" to R.drawable.ic_tag,
    "tags" to R.drawable.ic_tags,
    "trash-2" to R.drawable.ic_trash_2,
    "triangle-alert" to R.drawable.ic_triangle_alert,
    "user-round" to R.drawable.ic_user_round,
    "user-round-check" to R.drawable.ic_user_round_check,
    "user-round-minus" to R.drawable.ic_user_round_minus,
    "user-round-plus" to R.drawable.ic_user_round_plus,
    "users-round" to R.drawable.ic_users_round,
    "waypoints" to R.drawable.ic_waypoints,
    "x" to R.drawable.ic_x,
)
