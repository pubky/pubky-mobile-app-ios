package app.pubky.posttext

/** What `[text][label]` can name in an article: each defined address by its label ([key]). */
internal class Labels(private val definitions: Map<String, String> = emptyMap(), val links: Boolean = true) {
    fun address(label: String): String? = if (definitions.isEmpty()) null else definitions[key(label)]

    /** The same inside a link's own text, which can hold images but no link. */
    fun inLink(): Labels = Labels(definitions, links = false)

    companion object {
        /** CommonMark's limit. */
        const val MAX_LENGTH = 999
        private val SPACES = Regex("\\s+")

        fun key(label: String): String = label.trim().replace(SPACES, " ").lowercase()
    }
}

/**
 * The address in a markdown link, `(address "title")`, or in a definition. An address or title longer than [MAX_LENGTH] is
 * none, so a text full of openings that never close costs no more than its length.
 */
internal object LinkAddress {
    private const val MAX_LENGTH = 2_048

    class Found(val address: String, val end: Int)

    /** The link whose `(` is at [open] in [text]: its address, unescaped, and where the text after it starts. */
    fun inParentheses(text: String, open: Int): Found? {
        if (text.getOrNull(open) != '(') return null
        val found = address(text, spaces(text, open + 1)) ?: return null
        val close = afterTitle(text, found.end) ?: return null
        return if (text.getOrNull(close) == ')') Found(found.address, close + 1) else null
    }

    /** The address of a definition, from [start] to the end of [line]. */
    fun ofDefinition(line: String, start: Int): String? {
        val from = spaces(line, start)
        if (from == line.length) return null
        val found = address(line, from) ?: return null
        return found.address.takeIf { afterTitle(line, found.end) == line.length }
    }

    private fun address(text: String, start: Int): Found? {
        val limit = minOf(text.length, start + MAX_LENGTH)
        var index = start
        if (text.getOrNull(start) == '<') {
            index += 1
            while (index < limit && text[index] !in "<>\n") index += if (text[index] == '\\') 2 else 1
            if (index >= limit || text[index] != '>') return null
            return Found(InlineMarkdown.unescaped(text.substring(start + 1, index)), index + 1)
        }
        var depth = 0
        while (index < limit) {
            val char = text[index]
            when {
                char.isWhitespace() || char.isISOControl() -> break
                char == '\\' -> index += 1
                char == '(' -> depth += 1
                char == ')' -> if (depth == 0) break else depth -= 1
            }
            index += 1
        }
        if (depth != 0 || index > text.length || (index == limit && limit < text.length)) return null
        return Found(InlineMarkdown.unescaped(text.substring(start, index)), index)
    }

    /** Past a title, if there is one, and the spaces around it; null when one starts and does not end. */
    private fun afterTitle(text: String, start: Int): Int? {
        var index = spaces(text, start)
        val quote = text.getOrNull(index)
        if (index == start || quote == null || quote !in "\"'(") return index
        val close = if (quote == '(') ')' else quote
        val limit = minOf(text.length, index + MAX_LENGTH)
        index += 1
        while (index < limit && text[index] != close) index += if (text[index] == '\\') 2 else 1
        return if (index < limit) spaces(text, index + 1) else null
    }

    private fun spaces(text: String, start: Int): Int {
        var index = start
        while (index < text.length && text[index].isWhitespace()) index += 1
        return index
    }
}
