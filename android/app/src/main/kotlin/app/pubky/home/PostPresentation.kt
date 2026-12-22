package app.pubky.home

import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.CollectionContent
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import java.util.Locale

/** How long ago a post was indexed, as the card's time shows it (iOS `RelativeTime.string`, Figma "Pubky / Post / Time"). */
sealed interface PostAge {
    /** Under a minute, or a timestamp ahead of the clock. */
    data object Now : PostAge

    data class Minutes(val count: Int) : PostAge

    data class Hours(val count: Int) : PostAge

    data class Days(val count: Int) : PostAge

    /** A week or more: the date itself, in the device's locale and time zone. */
    data class OnDate(val epochMillis: Long) : PostAge

    companion object {
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        private const val DAY = 24 * HOUR

        /** "now", "5m", "2h", "3d", then a date after seven days, as on iOS. */
        fun of(indexedAt: Long, now: Long): PostAge {
            val elapsed = maxOf(0L, now - indexedAt)
            return when {
                elapsed < MINUTE -> Now
                elapsed < HOUR -> Minutes((elapsed / MINUTE).toInt())
                elapsed < DAY -> Hours((elapsed / HOUR).toInt())
                elapsed < 7 * DAY -> Days((elapsed / DAY).toInt())
                else -> OnDate(indexedAt)
            }
        }
    }
}

/** `h3trk…g7cy`, the web's short rendering of a key (iOS `shortPubky`); a key of 12 characters or fewer is kept whole. */
fun shortPubky(pubky: String): String =
    if (pubky.length <= 12) pubky else "${pubky.take(5)}…${pubky.takeLast(4)}"

/** The author's name as a card shows it, trimmed; null when there is none, which the card shows as "Unnamed". */
fun displayName(post: TimelinePost): String? = post.author?.name?.trim()?.takeIf { it.isNotEmpty() }

/**
 * What the card's tags and counts belong to (iOS `TimelinePost.actionTarget`): the original of the viewer's own plain
 * repost, else the post itself. Null, and no tags or counts, when that original is missing, deleted, or a collection.
 * A repost that is itself deleted is the post itself, and shows the placeholder.
 */
fun actionTarget(post: TimelinePost, viewer: String?, cache: PostTextCache = PostTextCache.shared): TimelinePost? {
    val ownPlainRepost = post.isPlainRepost && !post.isTombstone && post.post.relationships.replied == null &&
        viewer != null && post.details.author == viewer
    if (!ownPlainRepost) return post
    val original = post.original?.asTimelinePost() ?: return null
    if (original.isTombstone || collectionOf(original.details, cache) != null) return null
    return original
}

/**
 * The post a card opens (iOS `PostCardView.link(opening:actionTarget:)`): the one its tags and counts belong to, so the
 * viewer's own plain repost opens its original, else the card's own.
 */
fun openedPost(post: TimelinePost, viewer: String?, cache: PostTextCache = PostTextCache.shared): PostLink.Post =
    (actionTarget(post, viewer, cache) ?: post).link

/** The link that opens this post. */
val TimelinePost.link: PostLink.Post get() = PostLink.Post(details.author, details.id)

/**
 * The colour of a tag, as `#RRGGBB` (iOS `TagColor.hex`, the web's `generateRandomColor`): a few brand labels have
 * their own, every other label a colour hashed from its text the way the web's JavaScript does.
 */
object TagColor {
    private val SPECIAL = mapOf(
        "bitcoin" to "#FF9900",
        "synonym" to "#FF6600",
        "bitkit" to "#FF4400",
        "pubky" to "#C8FF00",
        "blocktank" to "#FFAE00",
        "tether" to "#26A17B",
    )

    fun hex(label: String): String {
        SPECIAL[label.lowercase()]?.let { return it }
        var hash = 0.0
        var offset = 0
        while (offset < label.length) {
            val codePoint = label.codePointAt(offset)
            // iOS takes each Unicode scalar's first UTF-16 unit: the character itself, or a high surrogate.
            val unit = Character.toChars(codePoint)[0].code
            val shifted = (toInt32(hash) shl 5).toDouble()
            hash = unit + (shifted - hash)
            offset += Character.charCount(codePoint)
        }
        val positive = kotlin.math.abs(hash)
        val byte = toInt32(positive) and 0xFF
        val hex = String.format(Locale.ROOT, "%02x", byte)
        val patterns = listOf("FF00$hex", "FF${hex}00", "${hex}FF00", "${hex}00FF", "00${hex}FF", "00FF$hex")
        val index = (positive % patterns.size).toInt()
        return "#" + patterns[index]
    }

    /** JavaScript `ToInt32`: modulo 2^32 into the signed 32-bit range. */
    private fun toInt32(value: Double): Int {
        if (!value.isFinite()) return 0
        val truncated = if (value < 0) kotlin.math.ceil(value) else kotlin.math.floor(value)
        val modulo = truncated % 4_294_967_296.0
        val wrapped = if (modulo < 0) modulo + 4_294_967_296.0 else modulo
        return wrapped.toLong().toInt()
    }
}

/** The `kind` of a collection. */
internal const val COLLECTION = "collection"

/** The `kind` of an article, in the v1 spelling and the 0.x one. */
private val ARTICLES = setOf("article", "long")

/** The article [details] hold; null for any other kind, and for a malformed one, which is shown as any post is (iOS). */
internal fun articleOf(details: NexusPostDetails, cache: PostTextCache): ArticleContent? =
    if (isArticle(details)) cache.article(details.content) else null

/** Whether [details] say they are an article; their content may still be malformed. */
internal fun isArticle(details: NexusPostDetails): Boolean = details.kind.lowercase(Locale.ROOT) in ARTICLES

/** The collection [details] hold; null for any other kind, and for a malformed one. */
internal fun collectionOf(details: NexusPostDetails, cache: PostTextCache): CollectionContent? =
    if (details.kind == COLLECTION) cache.collection(details.content) else null
