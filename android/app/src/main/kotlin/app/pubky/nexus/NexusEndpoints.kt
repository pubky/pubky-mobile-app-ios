package app.pubky.nexus

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Stream sources `v1/stream/posts` accepts that the reader needs (iOS `StreamSource`, web `StreamSource`). */
enum class StreamSource(val wire: String) {
    ALL("all"),
    FOLLOWING("following"),
    FOLLOWERS("followers"),
    FRIENDS("friends"),
    WOT("wot"),
    POST_REPLIES("post_replies"),
    AUTHOR("author"),
    AUTHOR_REPLIES("author_replies"),
}

/** The lists of people `v1/stream/users` answers with that profiles show (iOS `UserStreamSource`). */
enum class UserStreamSource(val wire: String) {
    FOLLOWERS("followers"),
    FOLLOWING("following"),
    FRIENDS("friends"),
}

enum class StreamSorting(val wire: String) {
    TIMELINE("timeline"),
    ENGAGEMENT("total_engagement"),
}

enum class StreamOrder(val wire: String) {
    ASCENDING("ascending"),
    DESCENDING("descending"),
}

/**
 * Query parameters for a post stream (iOS `PostStreamQuery`). Only present, non-empty values are sent, in this order.
 * Timeline streams are descending: [start] is the newest `indexed_at` to return (inclusive), [end] the oldest. Paging
 * older sends `start = oldest - 1`, as the web's `setStreamPagination` does. An ascending stream pages the other way, by
 * [end] ([NexusRepository.fetchMoreReplies]).
 */
data class PostStreamQuery(
    val source: StreamSource,
    val observerId: String? = null,
    val viewerId: String? = null,
    val authorId: String? = null,
    val postId: String? = null,
    val sorting: StreamSorting = StreamSorting.TIMELINE,
    val order: StreamOrder? = null,
    val kind: String? = null,
    val tags: List<String> = emptyList(),
    val limit: Int = NexusPolicy.POSTS_PER_PAGE,
    val skip: Int? = null,
    val start: Long? = null,
    val end: Long? = null,
) {
    override fun toString(): String = "PostStreamQuery(<redacted>)"

    val queryItems: List<Pair<String, String>>
        get() {
            val items = mutableListOf("source" to source.wire)
            fun add(name: String, value: String?) {
                if (!value.isNullOrEmpty()) items += name to value
            }
            add("observer_id", observerId)
            add("viewer_id", viewerId)
            add("author_id", authorId)
            add("post_id", postId)
            add("sorting", sorting.wire)
            add("order", order?.wire)
            add("kind", kind)
            add("tags", if (tags.isEmpty()) null else tags.joinToString(","))
            add("limit", limit.toString())
            add("skip", skip?.toString())
            add("start", start?.toString())
            add("end", end?.toString())
            return items
        }
}

/**
 * URL builders for the Nexus API and CDN: the iPhone app's `NexusEndpoints` (`PubkyApp/Nexus/NexusEndpoints.swift`),
 * the part the reader needs. Each returns the same string as iOS's `absoluteString`: a route is split on `/` and each
 * part percent-encoded as `URL.append(component:)` does, and query items are encoded as `URLComponents.queryItems` does
 * (`&`, `=`, `#`, space and non-ASCII escaped; `+`, `,`, `/`, `?`, `:` and `@` left as they are).
 */
class NexusEndpoints(val configuration: NexusConfiguration) {
    /** [segment] is text somebody typed, and exactly one part of the path whatever is in it. */
    private fun nexus(path: String, query: List<Pair<String, String>> = emptyList(), segment: String? = null): String {
        val url = StringBuilder(configuration.nexusUrl.trimEnd('/'))
        for (part in path.split('/').filter { it.isNotEmpty() }) {
            url.append('/').append(encode(part, PATH_ALLOWED))
        }
        if (segment != null) url.append('/').append(encodeTyped(segment))
        if (query.isNotEmpty()) {
            url.append('?').append(query.joinToString("&") { (name, value) -> "${encode(name, QUERY_ALLOWED)}=${encode(value, QUERY_ALLOWED)}" })
        }
        return url.toString()
    }

    private fun viewerQuery(viewerId: String?): List<Pair<String, String>> =
        if (viewerId == null) emptyList() else listOf("viewer_id" to viewerId)

    // Streams

    fun postStream(query: PostStreamQuery): String = nexus("v1/stream/posts", query.queryItems)

    /** The ids of the page [postStream] answers with, and where Nexus has the last of them ([NexusPostKeys]). */
    fun postKeys(query: PostStreamQuery): String = nexus("v1/stream/posts/keys", query.queryItems)

    val postsByIds: String get() = nexus("v1/stream/posts/by_ids")

    val usersByIds: String get() = nexus("v1/stream/users/by_ids")

    /** Kept on `/v0/` for legacy 0.x files; v1 media URIs resolve directly to `/v1/static/files/` ([fileUrl]). */
    val filesByIds: String get() = nexus("v0/files/by_ids")

    // Posts

    fun postView(author: String, postId: String, viewerId: String?): String =
        nexus("v1/post/$author/$postId", viewerQuery(viewerId))

    // Users

    fun userView(pubky: String, viewerId: String?): String = nexus("v1/user/$pubky", viewerQuery(viewerId))

    fun userDetails(pubky: String): String = nexus("v1/user/$pubky/details")

    /**
     * [pubky]'s notifications, newest first; [start] is the newest `timestamp` to return (inclusive), as web's `userApi.notifications` pages.
     * iOS pages by `end`, which is the oldest to return: Nexus answers that with the first page again.
     */
    fun notifications(pubky: String, limit: Int, start: Long? = null): String =
        nexus("v1/user/$pubky/notifications", listOfNotNull("limit" to limit.toString(), start?.let { "start" to it.toString() }))

    /** A page of the people who follow [userId], whom they follow, or their friends; [skip] is left out of the first. */
    fun userStream(source: UserStreamSource, userId: String, viewerId: String?, limit: Int, skip: Int? = null): String {
        val query = listOf("source" to source.wire, "user_id" to userId) + viewerQuery(viewerId) + ("limit" to limit.toString())
        return nexus("v1/stream/users", if (skip == null) query else query + ("skip" to skip.toString()))
    }

    /** The most active people of [filter] for [viewerId] (`source=influencers`). */
    fun activeUsers(filter: HotFilter, viewerId: String, limit: Int): String {
        val query = listOf("source" to "influencers", "user_id" to viewerId) + viewerQuery(viewerId)
        val reach = filter.reach.hotReach?.let { listOf("reach" to it) }.orEmpty()
        return nexus("v1/stream/users", query + reach + listOf("timeframe" to filter.timeframe.wire, "limit" to limit.toString()))
    }

    /** The most used tags of [filter], each with up to [taggersLimit] of the people who applied it. A reach is one around [viewerId]. */
    fun hotTags(filter: HotFilter, viewerId: String, limit: Int, taggersLimit: Int): String {
        val query = listOf("limit" to limit.toString(), "taggers_limit" to taggersLimit.toString(), "timeframe" to filter.timeframe.wire)
        return nexus("v1/tags/hot", query + filter.reach.hotReach?.let { listOf("reach" to it, "user_id" to viewerId) }.orEmpty())
    }

    /** The most used tags of all, for Search while nothing is typed. */
    fun hotTags(limit: Int): String = nexus("v1/tags/hot", listOf("limit" to limit.toString()))

    // The onboarding

    /** The month's most used tags of all. */
    fun interestTags(limit: Int): String = nexus("v1/tags/hot", listOf("limit" to limit.toString(), "timeframe" to HotTimeframe.THIS_MONTH.wire))

    /** The ids of the people to follow for [tags], whose order counts. */
    fun starterPackIds(tags: List<String>, viewerId: String, limit: Int): String =
        nexus("v1/stream/users/ids", listOf("source" to "starter_pack", "tags" to tags.joinToString(",")) + viewerQuery(viewerId) + ("limit" to limit.toString()))

    /** The people most active this month. */
    fun mostActiveUsers(viewerId: String, limit: Int): String =
        nexus("v1/stream/users", listOf("source" to "influencers", "timeframe" to HotTimeframe.THIS_MONTH.wire) + viewerQuery(viewerId) + ("limit" to limit.toString()))

    /** Asked with a PUT, Nexus indexes [pubky]. */
    fun ingest(pubky: String): String = nexus("v1/ingest/$pubky")

    /** A page of the profile's tags, most tagged first; the user view carries only the first five. */
    fun userTags(pubky: String, viewerId: String?, skip: Int, limit: Int): String =
        nexus("v1/user/$pubky/tags", listOf("skip_tags" to skip.toString(), "limit_tags" to limit.toString()) + viewerQuery(viewerId))

    /** A page of a post's tags, most tagged first; the post view carries only the first five. */
    fun postTags(author: String, id: String, viewerId: String?, skip: Int, limit: Int): String =
        nexus("v1/post/$author/$id/tags", listOf("skip_tags" to skip.toString(), "limit_tags" to limit.toString()) + viewerQuery(viewerId))

    // Search

    /** The ids of the people whose name starts with [prefix], as typed: it can hold spaces and any script. */
    fun searchUsersByName(prefix: String, limit: Int): String =
        nexus("v1/search/users/by_name", listOf("limit" to limit.toString()), segment = prefix)

    /** The ids that start with [prefix]. */
    fun searchUsersById(prefix: String, limit: Int): String =
        nexus("v1/search/users/by_id", listOf("limit" to limit.toString()), segment = prefix)

    /** The labels that start with [prefix]. */
    fun searchTags(prefix: String, limit: Int): String =
        nexus("v1/search/tags/by_prefix", listOf("limit" to limit.toString()), segment = prefix)

    /** The people tagged with all of [tags]. */
    fun searchUsersByTags(tags: List<String>, limit: Int): String =
        nexus("v1/search/users/by_tags", listOf("tags" to tags.joinToString(","), "limit" to limit.toString()))

    /** The posts whose text has [query]. */
    fun searchPosts(query: String, limit: Int): String =
        nexus("v1/search/posts/by_content", listOf("q" to query, "limit" to limit.toString()))

    // CDN

    /** `{cdn}/avatar/{pubky}?v={indexed_at}`. */
    fun avatarUrl(pubky: String, indexedAt: Long): String =
        "${configuration.cdnUrl.trimEnd('/')}/avatar/${encode(pubky, PATH_ALLOWED)}?v=$indexedAt"

    /**
     * `{cdn}/files/{owner}/{fileId}/{variant}`, from the relative path Nexus gives in `urls`. The form of the file id
     * picks the route (web `filesApi.getFileUrl`): a v1 file's `{hash}.{ext}` has a dot and is served under
     * [v1StaticUrl] (the bare hash, or the 0.x route, answers 400); a 0.x id has none.
     */
    fun fileUrl(relativePath: String): String {
        val segments = relativePath.split('/').filter { it.isNotEmpty() }
        val isV1 = segments.size > 1 && '.' in segments[1]
        val url = StringBuilder(if (isV1) v1StaticUrl else configuration.cdnUrl.trimEnd('/')).append("/files")
        for (segment in segments) url.append('/').append(encode(segment, PATH_ALLOWED))
        return url.toString()
    }

    /**
     * Where Nexus serves v1 media: the CDN without its trailing `static`, plus `v1/static` (web `getV1CdnUrl`),
     * `https://nexus.pubky.app/v1/static` in production.
     */
    val v1StaticUrl: String
        get() = configuration.cdnUrl.trimEnd('/').removeSuffix("/static") + "/" + V1_STATIC_PATH

    companion object {
        /** Web `NEXUS_V1_STATIC_PATH`. */
        const val V1_STATIC_PATH = "v1/static"

        private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

        /** Foundation's `urlPathAllowed` without `/`: what `URL.append(component:)` leaves as it is. */
        private val PATH_ALLOWED = (UNRESERVED + "!$&'()*+,;=:@").toSet()

        /** Foundation's `urlQueryAllowed` without `&` and `=`: what `URLComponents.queryItems` leaves as it is. */
        private val QUERY_ALLOWED = (UNRESERVED + "!$'()*+,;:@/?").toSet()

        /** What JavaScript's `encodeURIComponent` leaves as it is, as web and iOS encode typed text. */
        private val TYPED_ALLOWED = (UNRESERVED + "!*'()").toSet()

        /** One of dots alone would be read as a step up the path. */
        private fun encodeTyped(text: String): String =
            if (text.isNotEmpty() && text.all { it == '.' }) "%2E".repeat(text.length) else encode(text, TYPED_ALLOWED)

        private fun encode(text: String, allowed: Set<Char>): String {
            val out = StringBuilder()
            for (byte in text.encodeToByteArray()) {
                val char = (byte.toInt() and 0xFF).toChar()
                if (byte >= 0 && char in allowed) {
                    out.append(char)
                } else {
                    out.append('%').append(HEX[(byte.toInt() shr 4) and 0xF]).append(HEX[byte.toInt() and 0xF])
                }
            }
            return out.toString()
        }

        private const val HEX = "0123456789ABCDEF"
    }
}

/** Product-wide read policy (iOS `NexusPolicy`, web `src/config/nexus.ts`): the values the reader uses. */
object NexusPolicy {
    const val POSTS_PER_PAGE = 10
    const val STREAM_MAX_LIMIT = 50

    /** Nexus refuses a `users/by_ids` request with more (web `NEXUS_USERS_BY_IDS_MAX_IDS`). */
    const val USERS_BY_IDS_MAX = 100

    /** Followers, following and friends. */
    const val USERS_PER_PAGE = 10

    /** Web `USER_TAGS_PER_PAGE`. */
    const val USER_TAGS_PER_PAGE = 20

    /** As iOS: web asks for 3, but a first page takes the place of the five the post view carries. */
    const val POST_TAGS_PER_PAGE = 20

    /** The most `v1/tags/hot` answers with. */
    const val HOT_TAGS = 40

    /** Those of Hot with a card of their own, before the cloud. */
    const val HOT_FEATURED_TAGS = 3

    /** The people drawn on such a card. */
    const val HOT_TAGGERS_PER_TAG = 3

    /** Web `DEFAULT_USERS_LIMIT`. */
    const val HOT_USERS = 10

    /** Hot tags offered in Search (iOS `hotTagsCount`). */
    const val SEARCH_HOT_TAGS = 3

    /** Tags, people and posts found for a text, and people found for tags. */
    const val SEARCH_RESULTS_PER_SECTION = 10

    /** Searches remembered for each account. */
    const val RECENT_SEARCHES = 8

    /** iOS `notificationsPerPage`. */
    const val NOTIFICATIONS_PER_PAGE = 20

    /** Ids per `by_ids` request when resolving repost originals. */
    const val BY_IDS_CHUNK = 20

    /** `ttlPostMs`: how long a cached post or post stream is fresh. */
    val POST_TTL: Duration = 300.seconds

    /** How long cached hot tags and active users are fresh. */
    val HOT_TTL: Duration = 300.seconds

    /** `ttlUserMs`: how long a cached user is fresh. */
    val USER_TTL: Duration = 600.seconds
}
