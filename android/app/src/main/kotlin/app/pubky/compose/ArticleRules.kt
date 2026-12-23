package app.pubky.compose

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.V1MediaNames
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.ArticleMarkdown
import app.pubky.posttext.PostContentParser
import java.net.URLDecoder
import java.util.Locale

/**
 * The rules of writing an article: iOS's `ArticleRules`, ported from the web. When it can be published, what is said near its limit, what
 * stops a publish and which hashtags become tags. Pure, but reading the longest body takes a while: [blocker] and
 * [hashtagLabels] belong on a background thread.
 */
object ArticleRules {
    /** A title and a body that are not blank, both within their limits, which count as [ComposeRules.length] does. */
    fun canPublish(title: String, body: String, limits: ComposeLimits): Boolean =
        !isBlank(title) && !isBlank(body) &&
            ComposeRules.length(title) <= limits.articleTitle && ComposeRules.length(body) <= limits.articleBody

    /** What JavaScript's `trim` leaves nothing of. It takes U+FEFF and leaves U+0085, the reverse of [ComposeRules.trimmed]. */
    internal fun isBlank(text: String): Boolean = text.all { it == '\uFEFF' || (it != '\u0085' && ComposeRules.isWhiteSpace(it)) }

    /** What stands under a body that nears its limit, or has reached it. */
    enum class LengthWarning(@StringRes val message: Int) {
        APPROACHING(R.string.article_limit_near),
        REACHED(R.string.article_limit_reached),
    }

    fun lengthWarning(body: String, limits: ComposeLimits): LengthWarning? {
        val remaining = limits.articleBody - ComposeRules.length(body)
        return if (remaining <= 0) LengthWarning.REACHED else if (remaining < 100) LengthWarning.APPROACHING else null
    }

    /** Why a body is not published: it shows a picture the article does not have. */
    enum class Blocker(@StringRes val message: Int) {
        /** `attachment:n`, typed by hand. */
        ATTACHMENT_REFERENCE(R.string.article_blocked_attachment),
        BLOB_URL(R.string.article_blocked_blob),

        /** A file of the author's own, which is no part of this article. */
        FOREIGN_FILE(R.string.article_blocked_file),
    }

    /**
     * The first reason not to publish [body], or null. Only the addresses of images count, as the reader sees them ([ArticleMarkdown.images]):
     * not an example in code, nor a link. An edit keeps the post's own [keptSlots] attachments: `attachment:n` below that is
     * fine. [author] is who publishes it. A file of theirs is reported after the others, wherever it stands.
     */
    fun blocker(body: String, author: String, keptSlots: Int = 0, names: V1MediaNames = CrateV1MediaNames): Blocker? {
        var showsOwnFile = false
        for (address in ArticleMarkdown.images(body)) {
            when (address.substringBefore(':', "").lowercase(Locale.ROOT)) {
                "attachment" -> if ((ArticleContent.attachmentSlot(address) ?: Int.MAX_VALUE) >= keptSlots) return Blocker.ATTACHMENT_REFERENCE
                "blob" -> return Blocker.BLOB_URL
                "pubky" -> {
                    val (host, path) = PUBKY.matchEntire(address)?.destructured ?: continue
                    val decoded = decoded(path)
                    if (decoded.startsWith(BLOBS)) return Blocker.BLOB_URL
                    if (host.equals(author, ignoreCase = true) && (names.filename(address) != null || isLegacyFile(decoded))) showsOwnFile = true
                }
            }
        }
        return if (showsOwnFile) Blocker.FOREIGN_FILE else null
    }

    private fun isLegacyFile(path: String): Boolean = path.startsWith(FILES) && path.length > FILES.length && path.indexOf('/', FILES.length) < 0

    /** iOS reads the path of a URL, which is decoded. */
    private fun decoded(path: String): String = try {
        URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        path
    }

    /**
     * The labels of the hashtags in the plain text of [body]'s paragraphs, lists and quotes ([ArticleMarkdown.plainTexts]), each once
     * and as [stored]. The title's never count.
     */
    fun hashtagLabels(body: String, stored: (String) -> String?): List<String> {
        if ('#' !in body) return emptyList()
        return ArticleMarkdown.plainTexts(body).filter { '#' in it }.flatMap(PostContentParser::readHashtagLabels).mapNotNull(stored).distinct()
    }

    private const val BLOBS = "/pub/pubky.app/blobs/"
    private const val FILES = "/pub/pubky.app/files/"

    /** The host and the path. */
    private val PUBKY = Regex("pubky://([^/?#]*)([^?#]*).*", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
}
