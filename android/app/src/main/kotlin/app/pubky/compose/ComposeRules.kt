package app.pubky.compose

import app.pubky.posttext.PostContentParser
import app.pubky.posttext.WebUrlFinder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.BreakIterator
import java.util.Locale

/** The kind of a post the app writes, as social v1 names it. */
enum class PostKind(val wire: String) {
    NOTE("note"),
    LINK("link"),
    VIDEO("video"),
    IMAGE("image"),
    FILE("file"),
    ARTICLE("article"),

    /** Not the composer's: [app.pubky.collections.CollectionWriteService] writes them. */
    COLLECTION("collection"),
    ;

    companion object {
        /** The kind the composer writes that v1 names [wire]; null when it writes none. */
        fun ofComposer(wire: String): PostKind? = entries.firstOrNull { it.wire == wire && it != COLLECTION }
    }
}

/** Whether the composer writes posts of the kind Nexus calls [kind], and so can edit one. */
internal fun isComposerKind(kind: String): Boolean = PostKind.ofComposer(v1Kind(kind)) != null

/** The specs' limits a composer needs, from the crate's own list ([from]), so that a specs bump is followed. */
data class ComposeLimits(
    /** Of a post's text: [ComposeRules.length] while it is typed, [ComposeRules.specsLength] when it is written. */
    val postLength: Int,
    /** Tags written with one post, those of its hashtags included. */
    val tags: Int,
    /** Characters of one tag. */
    val tagLength: Int = 20,
    /** Files of one post. */
    val attachments: Int = 10,
    /** Of an article's title: [ComposeRules.length], which is never less than what the specs count. */
    val articleTitle: Int = 100,
    /** Of its body, in the same way. */
    val articleBody: Int = 50_000,
    /** Code points of the name of a saved feed's icon. */
    val feedIcon: Int = 50,
) {
    companion object {
        /** A limit the list lacks is today's, as on iOS. */
        fun from(validationLimitsJson: String): ComposeLimits {
            val limits = Json.parseToJsonElement(validationLimitsJson).jsonObject
            fun limit(name: String) = limits[name]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
            return ComposeLimits(
                postLength = limit("postNoteContentMaxLength") ?: 2_000,
                tags = limit("feedTagsMaxCount") ?: 5,
                tagLength = limit("tagLabelMaxLength") ?: 20,
                attachments = limit("postAttachmentsMaxCount") ?: 10,
                articleTitle = limit("articleTitleMaxLength") ?: 100,
                articleBody = limit("articleBodyMaxLength") ?: 50_000,
                feedIcon = limit("feedIconMaxLength") ?: 50,
            )
        }
    }
}

/** The rules of writing a post: iOS's `ComposeRules`, ported from the web. Pure: no IO, no state, no Android class. */
object ComposeRules {
    /** What the composer counts, as web and iOS do: UTF-16 units of the text as typed, its outer spaces included. */
    fun length(text: String): Int = text.length

    /**
     * What of [replacement] lands when it replaces [replaced] units of [text] in a field that holds [limit]: all of it, else
     * its longest start that fits, cut between characters (grapheme clusters), so that no emoji loses its skin tone and no
     * letter its accent. A deletion always lands. Null when nothing of it fits: the edit is refused, and what it would have
     * replaced stays.
     *
     * [leading] and [trailing] are what stays before and after it, where that is known: they can be parts of the same characters.
     */
    fun fittingReplacement(replacement: String, replaced: Int, text: String, limit: Int, leading: String = "", trailing: String = ""): String? {
        val room = limit - (length(text) - replaced)
        if (replacement.isEmpty() || length(replacement) <= room) return replacement
        if (room <= 0) return null
        val characters = characters(leading + replacement + trailing)
        val last = leading.length + room
        val end = (if (characters.isBoundary(last)) last else characters.preceding(last)) - leading.length
        return if (end <= 0) null else replacement.substring(0, end)
    }

    /** A field's text and where its caret is. */
    data class Edited(val text: String, val caret: Int) {
        override fun toString(): String = "Edited(<redacted>)"
    }

    /**
     * What stays of an edit that made [after], with its [caret], out of [before] in a field that holds [limit]: all of it, or of
     * what it put in as much as [fittingReplacement] lets land. What it did not replace always stays, and a text over the limit only gets
     * shorter.
     *
     * [replaced] is what of [before] the field says was replaced. When it says nothing, or something the two texts rule out, they are
     * compared, and they do not always tell: `cb` over a selected `b` looks like a `c` put in before it.
     */
    fun fittingEdit(before: String, after: String, caret: Int, limit: Int, replaced: IntRange? = null): Edited {
        if (length(after) <= limit) return Edited(after, caret)
        var (start, end) = replaced?.let { unchangedAround(before, after, it) } ?: unchangedAroundChange(before, after, caret)
        // The keyboard's edits are reported without what both texts share there, which can be half of an emoji.
        if (before.hasPairAround(start)) start--
        if (before.hasPairAround(before.length - end)) end--
        val leading = before.substring(0, start)
        val trailing = before.substring(before.length - end)
        val replacement = after.substring(start, after.length - end)
        if (replacement.isEmpty()) return Edited(after, caret)
        val landed = fittingReplacement(replacement, before.length - end - start, before, limit, leading, trailing)
        if (landed != null) return Edited(leading + landed + trailing, start + landed.length)
        // Refused: the caret is where the edit ended, past an emoji that it joined.
        val characters = characters(after)
        val edited = after.length - end
        val shown = if (characters.isBoundary(edited)) edited else characters.following(edited)
        return Edited(before, before.length - (after.length - shown))
    }

    private fun characters(text: String): BreakIterator = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }

    private fun String.hasPairAround(index: Int) = index in 1 until length && this[index - 1].isHighSurrogate() && this[index].isLowSurrogate()

    /** How much is before and after [replaced]; null when that is not the same in both texts. */
    private fun unchangedAround(before: String, after: String, replaced: IntRange): Pair<Int, Int>? {
        val start = replaced.first
        val end = before.length - (replaced.last + 1)
        val isSame = start >= 0 && end >= 0 && start + end <= minOf(before.length, after.length) &&
            after.startsWith(before.substring(0, start)) && after.endsWith(before.substring(before.length - end))
        return if (isSame) start to end else null
    }

    /** How much before and after the change is the same in both texts, as far as they and the [caret] tell. */
    private fun unchangedAroundChange(before: String, after: String, caret: Int): Pair<Int, Int> {
        // What was put in ends at the caret, as after typing and pasting; unless that would make more of the change than it is, as
        // when the keyboard corrects a word further up.
        fun startFor(end: Int) = before.substring(0, before.length - end).commonPrefixWith(after.substring(0, after.length - end)).length
        val shared = before.commonSuffixWith(after).length
        val end = (after.length - caret).takeIf { it <= shared && it + startFor(it) >= shared + startFor(shared) } ?: shared
        return startFor(end) to end
    }

    /** What the specs count and the write path checks: code points of the trimmed text. Never more than [length]. */
    fun specsLength(text: String): Int = trimmed(text).let { it.codePointCount(0, it.length) }

    /** [text] as the specs trim it. Their list is Unicode's `White_Space`, which Kotlin's own `trim` is not. */
    fun trimmed(text: String): String = text.trim(::isWhiteSpace)

    internal fun isWhiteSpace(char: Char): Boolean = char in WHITE_SPACE

    private const val WHITE_SPACE = "\t\n\u000B\u000C\r \u0085\u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006" +
        "\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000"

    /**
     * The kind of a post of [content] and files of [mimeTypes] (web `inferContentKind`): the first link decides, a video or any other,
     * and without one the files do, a video before a picture before anything else.
     */
    fun inferKind(content: String, mimeTypes: List<String> = emptyList()): PostKind {
        val link = firstLink(content)
        return when {
            link != null -> if (isVideoUrl(link)) PostKind.VIDEO else PostKind.LINK
            mimeTypes.any { it.startsWith("video/") } -> PostKind.VIDEO
            mimeTypes.any { it.startsWith("image/") } -> PostKind.IMAGE
            else -> if (mimeTypes.isEmpty()) PostKind.NOTE else PostKind.FILE
        }
    }

    /**
     * The first web address in [content], as typed: with a scheme, with `www.`, or a domain typed alone, which counts here as
     * on web and iOS although the card shows it as text. The address of a `[text](url)` does not count, nor does what is shown
     * as a hashtag or a mention (`#foo.com`).
     */
    fun firstLink(content: String): String? {
        val text = MARKDOWN_LINK.replace(content, "<stripped-link>")
        val claimed = (PostContentParser.HASHTAG.findAll(text) + PostContentParser.MENTION.findAll(text))
            .map { it.groups[2]!!.range }
            .toList()
        val written = WebUrlFinder.find(text).map { it.start until it.end }
        return (written.asSequence() + bareDomains(text))
            .sortedBy { it.first }
            .firstOrNull { link -> claimed.none { it.first <= link.last && link.first <= it.last } }
            ?.let(text::substring)
    }

    /** The domains typed alone, with what follows them in the address: read as if they had their scheme. */
    private fun bareDomains(text: String): Sequence<IntRange> = BARE_DOMAIN.findAll(text).mapNotNull { match ->
        val found = WebUrlFinder.find(SCHEME + match.value).firstOrNull() ?: return@mapNotNull null
        match.range.first until match.range.first + found.end - SCHEME.length
    }

    /** A YouTube or Vimeo address with a video's id, or a video file (web `isVideoUrl`). [address] may lack its scheme. */
    fun isVideoUrl(address: String): Boolean {
        val (scheme, writtenHost, path) = ADDRESS.find(address)?.destructured ?: return false
        if (scheme.isNotEmpty() && scheme.lowercase(Locale.ROOT) !in listOf("http", "https")) return false
        return when (writtenHost.lowercase(Locale.ROOT)) {
            "" -> false
            in YOUTUBE_HOSTS -> YOUTUBE.any { it.containsMatchIn(address) }
            in VIMEO_HOSTS -> VIMEO.any { it.containsMatchIn(address) }
            else -> VIDEO_FILES.any { path.endsWith(it, ignoreCase = true) }
        }
    }

    /** The id of the video a YouTube address names, as it is written, as case matters in it; null for any other address (iOS `youTubeVideoID`). */
    fun youTubeVideoId(address: String): String? {
        val host = ADDRESS.find(address)?.groupValues?.get(2)?.lowercase(Locale.ROOT)
        return if (host in YOUTUBE_HOSTS) YOUTUBE.firstNotNullOfOrNull { it.find(address)?.groupValues?.get(1) } else null
    }

    /**
     * The labels of the hashtags [content] shows, each once and as it is stored. A hashtag that is no valid label, for which
     * [stored] is null, stays a plain hashtag.
     */
    fun hashtagLabels(content: String, stored: (String) -> String?): List<String> =
        PostContentParser.hashtagLabels(content).mapNotNull(stored).distinct()

    /** What is typed as a tag without what no tag can hold: in lower case and of at most [max] code points. */
    fun tidiedTag(text: String, max: Int): String {
        val tidied = text.lowercase(Locale.ROOT).filterNot { isWhiteSpace(it) || it == ',' || it == ':' }
        val length = tidied.codePointCount(0, tidied.length)
        return if (length <= max) tidied else tidied.substring(0, tidied.offsetByCodePoints(0, max))
    }

    /** [label] as labels are compared: trimmed and in ASCII lower case (iOS `canonicalLabel`). */
    fun canonicalLabel(label: String): String = trimmed(label).map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")

    /** The tags of a post: the [explicit] ones, none dropped, then those of its hashtags up to [max] in all. All as stored. */
    fun mergeTagLabels(explicit: List<String>, hashtags: List<String>, max: Int): List<String> {
        val chosen = explicit.distinct()
        return chosen + (hashtags.distinct() - chosen.toSet()).take(maxOf(0, max - chosen.size))
    }

    private const val SCHEME = "https://"

    /** Web `stripMarkdownLinks`. Possessive, as in [PostContentParser]: the JVM's engine recurses for any other group. */
    private val MARKDOWN_LINK = Regex("\\[([^\\]]*)\\]\\(([^()]*(?:\\([^()]*\\)[^()]*)*+)\\)")

    /** The top-level domains a domain typed alone may end in: web's (linkify-it's own list), so `file.txt` is no address. */
    private const val TOP_LEVEL = "biz|com|edu|gov|net|org|pro|web|xxx|aero|asia|coop|info|museum|name|shop|рф|xn--[a-z0-9-]{1,59}|" +
        "a[cdefgilmnoqrstuwxz]|b[abdefghijmnorstvwyz]|c[acdfghiklmnoruvwxyz]|d[ejkmoz]|e[cegrstu]|f[ijkmor]|" +
        "g[abdefghilmnpqrstuwy]|h[kmnrtu]|i[delmnoqrst]|j[emop]|k[eghimnprwyz]|l[abcikrstuvy]|m[acdeghklmnopqrstuvwxyz]|" +
        "n[acefgilopruz]|om|p[aefghklmnrstwy]|qa|r[eosuw]|s[abcdeghijklmnortuvxyz]|t[cdfghjklmnortvwz]|u[agksyz]|v[aceginu]|" +
        "w[fs]|y[et]|z[amw]"

    /** A character of a domain's name, a hyphen apart. */
    private const val LETTER = "[^\\p{Z}\\p{P}\\p{Cc}<>\\uFF5C]"

    /**
     * linkify-it's "fuzzy" link: a domain after the start, a space or punctuation that does not make it a part of something
     * else (a path, a mail address), and ending where a domain can.
     */
    private val BARE_DOMAIN = Regex(
        "(?<![^\\p{Z}\\p{P}\\p{Cc}\\$+<=>^`|\\uFF5C])(?<![.:/\\\\_@-])" +
            "(?:$LETTER(?:(?:-|$LETTER){0,61}$LETTER)?\\.){1,10}(?:$TOP_LEVEL)" +
            "(?=$|[\\p{Z}\\p{P}\\p{Cc}<>\\uFF5C])(?![-_]|:[0-9]|\\.-|\\.[^\\p{Z}\\p{P}\\p{Cc}])" +
            "(?:[/?#][^\\p{Z}]*)?",
        RegexOption.IGNORE_CASE,
    )

    /** Scheme (which may be missing), host and path. */
    private val ADDRESS = Regex("^(?:([a-z][a-z0-9+.-]*)://)?(?:[^/?#@]*@)?([^/?#:]*)(?::[0-9]*)?([^?#]*)", RegexOption.IGNORE_CASE)

    private val YOUTUBE_HOSTS = setOf(
        "youtube.com", "www.youtube.com", "youtu.be", "m.youtube.com", "music.youtube.com",
        "www.youtube-nocookie.com", "youtube-nocookie.com",
    )
    private val VIMEO_HOSTS = setOf("vimeo.com", "www.vimeo.com", "player.vimeo.com")
    private val VIDEO_FILES = listOf(".mp4", ".webm", ".mov", ".m4v", ".ogv")

    /** Web `extractYouTubeVideoId`: an id is 11 characters, no more and no fewer. */
    private val YOUTUBE = listOf(
        "youtube\\.com/watch\\?v=([a-zA-Z0-9_-]{11})(?:[&#]|$)",
        "youtu\\.be/([a-zA-Z0-9_-]{11})(?:[?&#]|$)",
        "youtube(?:-nocookie)?\\.com/embed/([a-zA-Z0-9_-]{11})(?:[?&#]|$)",
        "youtube\\.com/(?:shorts|live|v)/([a-zA-Z0-9_-]{11})(?:[?&#]|$)",
    ).map { Regex(it, RegexOption.IGNORE_CASE) }

    /** Web `extractVimeoVideoId`. The names of channels and groups ignore case there, the rest does not. */
    private val VIMEO = listOf(
        Regex("vimeo\\.com/[0-9]+(?:[?#]|$)"),
        Regex("player\\.vimeo\\.com/video/[0-9]+(?:[?#]|$)"),
        Regex("vimeo\\.com/channels/[a-z0-9_-]{1,100}/[0-9]+(?:[?#]|$)", RegexOption.IGNORE_CASE),
        Regex("vimeo\\.com/groups/[a-z0-9_-]{1,100}/videos/[0-9]+(?:[?#]|$)", RegexOption.IGNORE_CASE),
        Regex("vimeo\\.com/album/[0-9]+/video/[0-9]+(?:[?#]|$)"),
    )
}
