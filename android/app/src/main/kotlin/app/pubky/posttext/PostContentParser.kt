package app.pubky.posttext

import app.pubky.home.shortPubky
import app.pubky.nexus.SocialUri

/** The links of one article: where each leads, worked out once per address, and how much they may still add to what its author wrote. */
internal class ArticleLinks(private val resolver: InAppLinkResolver, private var left: Int) {
    private val targets = HashMap<String, PostLink?>()

    fun target(address: String): PostLink? = targets.getOrPut(address) { resolver.target(address) }

    val isOver: Boolean get() = left < 0

    /** Whether there is room for [count] characters more, which are then taken. */
    fun take(count: Int): Boolean {
        left -= maxOf(0, count)
        return !isOver
    }
}

/** A stretch of post text with one look and one destination. [mention] is the pubky a `pk:` or `pubky` mention names. */
data class RichRun(
    val text: String,
    val marks: Set<TextStyleMark> = emptySet(),
    val link: PostLink? = null,
    val mention: String? = null,
)

/**
 * Post text ready to draw: iOS's `AttributedString` of a post, as plain data. Every link found is kept with its
 * destination, whether or not the app can open that kind yet.
 */
data class RichText(val runs: List<RichRun>) {
    /** What is shown, without its looks. */
    val text: String get() = runs.joinToString("") { it.text }

    /** The pubkys the mentions name, in order of appearance, each once (iOS `mentionedPubkys`). */
    val mentionedPubkys: List<String> get() = runs.mapNotNull { it.mention }.distinct()

    /**
     * The same text with each mention whose pubky has a name in [names] shown as `@name`, the name as it is (iOS
     * `applyingMentionNames`, web `PostMentions`). The others keep the short pubky.
     */
    fun withMentionNames(names: Map<String, String>): RichText {
        if (runs.none { it.mention in names }) return this
        return RichText(runs.map { run -> names[run.mention]?.let { run.copy(text = "@$it") } ?: run })
    }

    companion object {
        /** [text] as it is, nothing read into it. */
        fun plain(text: String): RichText = RichText(if (text.isEmpty()) emptyList() else listOf(RichRun(text)))
    }
}

/**
 * Turns a short post's content into [RichText], as iOS's `PostContentParser` and the web's `PostText` do: inline
 * markdown; hashtags; `pk:`/`pubky` mentions; bare web addresses shown as their host; addresses that point into Pubky
 * shown as their destination. `[text](url)` is not honoured: it reads `text (url)`, so the address stays in sight. Only
 * web and Pubky addresses are links; one with any other scheme is plain text. Plain Kotlin, no Android.
 */
object PostContentParser {
    /**
     * The longest content the data model accepts for the kinds shown through this parser, in code points: the crate's
     * `postNoteContentMaxLength` (`ValidationLimitsContractTest` pins it across the bindings). An article's body has a
     * limit of its own ([ArticleMarkdown]) and comes here in parts, through [articleText].
     */
    const val MAX_CONTENT_CODE_POINTS = 2_000

    /** Whitespace as ICU (iOS, and Android's regex engine) reads `\s`; the JVM's own `\s` is ASCII only. */
    private const val SPACE = "\\t\\n\\f\\r\\p{Z}"

    /** `#tag` after the start or whitespace; the label stops at a comma, a colon or whitespace (specs `tagInvalidChars`). */
    internal val HASHTAG = Regex("(^|[$SPACE])(#[a-zA-Z0-9][^,:$SPACE]*)")

    /** `pk:` or `pubky` and 52 characters, after the start or whitespace (web `PUBKY_IDENTIFIER_WITH_PREFIX_SOURCE`). */
    internal val MENTION = Regex("(^|[$SPACE])((?:pk:|pubky)[a-z0-9]{52})")
    private val PUBKY_URI = Regex("pubky://[a-z0-9]{52}(?:/[^$SPACE]*)?")

    /**
     * The `(url)` of a `[text](url)`, which may hold brackets in pairs. The group is possessive (`*+`): the JVM's engine
     * recurses for each turn of any other kind, and a post holds enough pairs to overflow the stack.
     */
    private val LINK_ADDRESS = Regex("\\(([^()$SPACE]*(?:\\([^()]*\\)[^()$SPACE]*)*+)\\)")

    /** Content over [MAX_CONTENT_CODE_POINTS], which no valid post has, is shown as it is, so the work here is bounded. */
    fun parse(content: String, resolver: InAppLinkResolver = InAppLinkResolver.PRODUCTION): RichText {
        if (isTooLong(content)) return RichText.plain(content)
        return read(content, resolver)
    }

    /**
     * The hashtags typed in [content], without their `#`, in order and as written: exactly those [parse] shows as hashtags
     * (iOS `hashtagLabels(in:)`). A link into the app's search, which is also shown as `#tag`, is not one.
     */
    fun hashtagLabels(content: String): List<String> = if (isTooLong(content)) emptyList() else readHashtagLabels(content)

    /** [hashtagLabels] whatever the length, for a part of an article, which has a limit of its own. */
    internal fun readHashtagLabels(content: String): List<String> =
        InlineMarkdown.parse(unfoldLinks(content))
            .filter { it.address == null && TextStyleMark.CODE !in it.marks }
            .flatMap { run -> shownTokens(run.text, InAppLinkResolver.PRODUCTION, hashtags = true) }
            .filter { it.isHashtag }
            .map { it.run.text.drop(1) }

    /** [parse] whatever the length, for a part of an article, which has a limit of its own. */
    internal fun read(content: String, resolver: InAppLinkResolver = InAppLinkResolver.PRODUCTION): RichText {
        val runs = mutableListOf<RichRun>()
        for (run in InlineMarkdown.parse(unfoldLinks(content))) text(run, resolver, into = runs)
        return RichText(merged(runs))
    }

    /**
     * [runs] of an article as text to draw (iOS `enrich`, with `allowMarkdownLinks`): as [parse], but `[text](url)` is a link
     * under its own text. A text that is the address itself is shown as its host. Where the text reads like the address of
     * another host, or the address is one the app does not follow, the real one is said after it, so no label hides it. Stops once
     * [links] is over: what it returns then is not to be shown.
     */
    internal fun articleText(runs: List<InlineRun>, resolver: InAppLinkResolver, links: ArticleLinks): RichText {
        val shown = mutableListOf<RichRun>()
        var index = 0
        while (index < runs.size && !links.isOver) {
            val run = runs[index]
            var end = index + 1
            while (run.label != null && end < runs.size && runs[end].label == run.label) end += 1
            if (run.label != null) {
                labelled(runs.subList(index, end), run.address.orEmpty(), resolver, links, into = shown)
            } else {
                text(run, resolver, into = shown)
            }
            index = end
        }
        return RichText(merged(shown))
    }

    private fun labelled(runs: List<InlineRun>, address: String, resolver: InAppLinkResolver, links: ArticleLinks, into: MutableList<RichRun>) {
        val target = links.target(address)
        val label = runs.joinToString("") { it.text }
        if (target != null && (label == address || address == "http://$label" || address == "https://$label" || address == "$label/")) {
            val name = resolver.label(target)
            if (links.take(name.length - label.length)) into += RichRun(name, link = target)
            return
        }
        for (run in runs) into += RichRun(run.text, run.marks, link = target)
        val note = if (target == null) address else (target as? PostLink.External)?.url?.takeIf { isDisguised(label, it) }?.label
        if (!note.isNullOrEmpty() && links.take(note.length + 3)) into += RichRun(" ($note)", setOf(TextStyleMark.NOTE))
    }

    /** Whether [label] is itself an address, of another host than [url]'s (iOS `disguisedHost`). */
    internal fun isDisguised(label: String, url: WebUrl): Boolean {
        val text = label.trim()
        if (text.length > MAX_ADDRESS_LABEL) return false
        val written = ADDRESS.matchEntire(text)?.groupValues?.get(1) ?: return false
        val shown = WebUrl.parse("http://$written")?.host ?: written.lowercase()
        fun canonical(host: String) = host.removeSuffix(".").removePrefix("www.")
        return canonical(shown) != canonical(url.host)
    }

    private const val MAX_ADDRESS_LABEL = 300

    /** `example.com`, `https://example.com/a`, `www.example.com:8080`; the group is the host (iOS `addressPattern`). */
    private val ADDRESS = Regex(
        "(?:[a-z][a-z0-9+.-]*://)?(?:[^/?#@$SPACE]*@)?((?:[\\p{L}\\p{N}-]+\\.)+\\p{L}{2,}\\.?)(?::\\d+)?(?:[/?#][^$SPACE]*)?",
        RegexOption.IGNORE_CASE,
    )

    private fun text(run: InlineRun, resolver: InAppLinkResolver, into: MutableList<RichRun>) {
        if (run.address != null) {
            val target = resolver.target(run.address)
            into += if (target == null) RichRun(run.text, run.marks) else RichRun(resolver.label(target), link = target)
        } else {
            // Code is literal: `#tag` inside backticks is not a hashtag. Addresses in it are links, as on iOS.
            linkify(run, resolver, hashtags = TextStyleMark.CODE !in run.marks, into = into)
        }
    }

    /**
     * [content] with each `[text](url)` as `text (url)`. A label runs from its `[` to the first `]`, so every `[` before
     * that one `]` stands or falls with it: the first is tried, and the search goes on after the `]`.
     */
    private fun unfoldLinks(content: String): String {
        val unfolded = StringBuilder(content.length)
        var copied = 0
        var open = content.indexOf('[')
        while (open >= 0) {
            val close = content.indexOf(']', open + 1)
            if (close < 0) break
            val address = LINK_ADDRESS.matchAt(content, close + 1)
            if (address != null) {
                unfolded.append(content, copied, open).append(content, open + 1, close)
                    .append(" (").append(address.groupValues[1]).append(')')
                copied = address.range.last + 1
            }
            open = content.indexOf('[', maxOf(copied, close + 1))
        }
        return unfolded.append(content, copied, content.length).toString()
    }

    private fun isTooLong(content: String): Boolean =
        content.length > 2 * MAX_CONTENT_CODE_POINTS || content.codePointCount(0, content.length) > MAX_CONTENT_CODE_POINTS

    private class Token(val start: Int, val end: Int, val run: RichRun, val isHashtag: Boolean = false)

    /** Earliest first; what overlaps an earlier one is dropped (an address wins over a hashtag inside it). */
    private fun shownTokens(text: String, resolver: InAppLinkResolver, hashtags: Boolean): List<Token> {
        var cursor = 0
        return tokens(text, resolver, hashtags).sortedBy { it.start }.filter { token ->
            (token.start >= cursor).also { if (it) cursor = token.end }
        }
    }

    /** Appends [run] with its tokens as runs of their own. A token has no marks, as on iOS: `**#tag**` is not bold. */
    private fun linkify(run: InlineRun, resolver: InAppLinkResolver, hashtags: Boolean, into: MutableList<RichRun>) {
        var cursor = 0
        for (token in shownTokens(run.text, resolver, hashtags)) {
            if (token.start > cursor) into += RichRun(run.text.substring(cursor, token.start), run.marks)
            into += token.run
            cursor = token.end
        }
        if (cursor < run.text.length) into += RichRun(run.text.substring(cursor), run.marks)
    }

    private fun tokens(text: String, resolver: InAppLinkResolver, hashtags: Boolean): List<Token> {
        val tokens = mutableListOf<Token>()
        for (found in WebUrlFinder.find(text)) {
            val target = resolver.target(found.url)
            tokens += Token(found.start, found.end, RichRun(resolver.label(target), link = target))
        }
        for (match in PUBKY_URI.findAll(text)) {
            val target = resolver.target(match.value)
            // Another Pubky app's data: shortened, and no link.
            val shown = if (target == null) compactPubkyUri(match.value) else resolver.label(target)
            tokens += Token(match.range.first, match.range.last + 1, RichRun(shown, link = target))
        }
        for (match in MENTION.findAll(text)) {
            val group = match.groups[2]!!
            val pubky = group.value.removePrefix(if (group.value.startsWith("pk:")) "pk:" else "pubky")
            tokens += Token(
                group.range.first,
                group.range.last + 1,
                RichRun("@" + shortPubky(pubky), link = PostLink.Profile(pubky), mention = pubky),
            )
        }
        if (hashtags) {
            for (match in HASHTAG.findAll(text)) {
                val group = match.groups[2]!!
                val shown = RichRun(group.value, link = PostLink.Tag(group.value.drop(1)))
                tokens += Token(group.range.first, group.range.last + 1, shown, isHashtag = true)
            }
        }
        return tokens
    }

    /** `pubky://3jubj…4rjo/pub/loopky/decks/…` (iOS `compactPubkyURI`). */
    private fun compactPubkyUri(uri: String): String {
        val parts = SocialUri.parse(uri) ?: return uri
        return "pubky://" + shortPubky(parts.authority) + parts.path
    }

    /** Neighbouring plain runs with the same look as one. Links stay apart, each its own. */
    private fun merged(runs: List<RichRun>): List<RichRun> {
        val merged = mutableListOf<RichRun>()
        var index = 0
        while (index < runs.size) {
            val first = runs[index]
            var end = index + 1
            while (first.link == null && end < runs.size && runs[end].link == null && runs[end].marks == first.marks) end += 1
            merged += if (end == index + 1) first else first.copy(text = runs.subList(index, end).joinToString("") { it.text })
            index = end
        }
        return merged
    }
}
