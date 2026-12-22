package app.pubky.compose

import java.util.Locale

/** The mention the caret is in, as a search needs it. Offsets are UTF-16, as a text field's are. */
data class MentionQuery(
    /** A name's start; also beside [id], as a name can hold spaces: `@john pubkyabc` may be either. */
    val name: String?,
    /** A pubky's start. */
    val id: String?,
    /** What a choice is written over, from the `@`, `pk:` or `pubky` to the caret: the id's when there is one. */
    val range: IntRange,
) {
    override fun toString(): String = "MentionQuery(<redacted>)"
}

/** Finding and completing the mention being typed: iOS's `MentionRules`, ported from the web. Pure. */
object MentionRules {
    const val DEBOUNCE_MILLIS = 250L
    const val USER_LIMIT = 10

    private const val MIN_NAME_LENGTH = 2
    private const val MIN_ID_LENGTH = 3
    private const val PUBKY_LENGTH = 52
    private const val PREFIX = "pubky"
    private const val LEGACY_PREFIX = "pk:"

    /**
     * What a name can hold: letters, marks, digits, symbols, what emoji are joined from, and `._'’-`. The web names Unicode's
     * Emoji_Component and Join_Control, which Java's and Android's engines do not both know: what those add is written out.
     */
    private const val NAME = "\\p{L}\\p{M}\\p{N}\\p{S}#*\\x{200C}\\x{200D}\\x{E0020}-\\x{E007F}._'’\\-"

    /** Words of a name have spaces between them, so a name goes on over them; a line break or a comma ends it. Possessive: the JVM's engine recurses for any other group. */
    private val NAME_AT_END = Regex("@(?:[$NAME][$NAME ]*+)?\\z")

    /** `pubky:` is another thing's scheme. Java's `\s` knows ASCII only. */
    private val ID_AT_END = Regex("(?:pk:|pubky(?!:))[^\\s\\p{Z}\\x{85}]*+\\z")

    /** What the text before the caret ends in. There can be a [range] with nothing in it to search for yet. */
    private class Found(val name: String?, val id: String?, val range: IntRange?)

    private fun find(text: String, caret: Int): Found {
        val before = text.substring(0, clamped(caret, text))
        val nameMatch = NAME_AT_END.find(before)
        val idMatch = ID_AT_END.find(before)
        val name = nameMatch?.value?.drop(1)?.trim()?.takeIf { it.length >= MIN_NAME_LENGTH }
        val id = idMatch?.value
            ?.let { if (it.startsWith(LEGACY_PREFIX)) it.removePrefix(LEGACY_PREFIX) else it.removePrefix(PREFIX) }
            ?.takeIf { it.length >= MIN_ID_LENGTH && !isWholePubky(it) }
        return Found(name, id, (idMatch ?: nameMatch)?.range)
    }

    /** What to search for with the caret there; null when it is in no mention, or one too short. */
    fun query(text: String, caret: Int): MentionQuery? {
        val found = find(text, caret)
        if (found.range == null || (found.name == null && found.id == null)) return null
        return MentionQuery(found.name, found.id, found.range)
    }

    /**
     * [text] with `pubky<id> ` in place of the mention the caret is in, and the caret after it. Without one it goes in at the
     * caret, apart from a word before it.
     */
    fun complete(pubky: String, text: String, caret: Int): ComposeRules.Edited {
        val mention = "$PREFIX$pubky "
        val range = find(text, caret).range
        if (range != null) return ComposeRules.Edited(text.replaceRange(range, mention), range.first + mention.length)
        val at = clamped(caret, text)
        val inserted = if (needsSpace(text, at)) " $mention" else mention
        return ComposeRules.Edited(text.replaceRange(at, at, inserted), at + inserted.length)
    }

    /** Whether what goes in at [at] would join the word before it. */
    fun needsSpace(text: String, at: Int): Boolean = at > 0 && !ComposeRules.isWhiteSpace(text[at - 1])

    /**
     * Whether nobody's name can start with [query], as nobody's starts with [empty]. Nexus looks between the prefix and the
     * prefix with a `~`, so only what is typed on below that is within it: an emoji or an accent is not.
     */
    fun isWithinEmptyPrefix(query: String, empty: String): Boolean {
        val prefix = query.lowercase(Locale.ROOT)
        val known = empty.lowercase(Locale.ROOT)
        return prefix.startsWith(known) && (prefix.length == known.length || prefix[known.length] < '~')
    }

    /** Whether [current] is [previous] with more typed at the caret, in the same mention. */
    fun continuesAttempt(previous: ComposeRules.Edited, current: ComposeRules.Edited): Boolean {
        val before = previous.caret.coerceIn(0, previous.text.length)
        val after = current.caret.coerceIn(0, current.text.length)
        if (after <= before) return false
        val typedOver = previous.text.substring(0, before)
        val typed = current.text.substring(0, after)
        return typed.startsWith(typedOver) &&
            current.text.substring(after) == previous.text.substring(before) &&
            typed.lastIndexOf('@') == typedOver.lastIndexOf('@')
    }

    /** Inside [text], and never between the halves of one character. */
    private fun clamped(caret: Int, text: String): Int {
        val at = caret.coerceIn(0, text.length)
        return if (at in 1..<text.length && text[at - 1].isHighSurrogate() && text[at].isLowSurrogate()) at - 1 else at
    }

    private fun isWholePubky(id: String) = id.length >= PUBKY_LENGTH && id.all { it in 'a'..'z' || it in '0'..'9' }
}
