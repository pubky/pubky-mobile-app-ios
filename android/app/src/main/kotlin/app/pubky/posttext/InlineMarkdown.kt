package app.pubky.posttext

/** How a run of post text is drawn. */
enum class TextStyleMark { BOLD, ITALIC, STRIKETHROUGH, CODE }

/**
 * A stretch of parsed markdown with one look. [address] is set for an address the markdown itself marks as a link
 * (typed bare, or between angle brackets); [isHtml] for a raw HTML tag, which is shown as written, as on iOS.
 */
internal data class InlineRun(
    val text: String,
    val marks: Set<TextStyleMark> = emptySet(),
    val address: String? = null,
    val isHtml: Boolean = false,
)

/**
 * Inline markdown as iOS reads a short post (`AttributedString(markdown:)`, inline only, whitespace preserved): bold,
 * italic, strikethrough, code, backslash escapes, character references, `<address>` autolinks and raw HTML tags. Blocks
 * (headings, lists, quotes) and line breaks stay as typed. The delimiter rules are CommonMark's, with GitHub's `~`.
 *
 * Left as written: links with a label (`[text](url)`; the caller has already unfolded the common form), so a label can
 * never hide where a link goes, and the named character references other than the common ones in [ENTITIES].
 */
internal object InlineMarkdown {
    private const val ASCII_PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
    private val AUTOLINK = Regex("<([A-Za-z][A-Za-z0-9+.-]{1,31}:[^\\p{Z}\\p{Cc}<>]*)>")

    // The repeated groups here are possessive (`*+`): the JVM's engine recurses for each turn of any other kind, and a
    // post holds enough of them to overflow the stack. What follows each group cannot start another turn, so nothing
    // that matched without it is lost.
    private val EMAIL = Regex("<([A-Za-z0-9.!#$%&'*+/=?^_`\\{|\\}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*+)>")
    private val TAG = Regex(
        "<[A-Za-z][A-Za-z0-9-]*(?:[ \\t\\r\\n]+[A-Za-z_:][A-Za-z0-9_.:-]*" +
            "(?:[ \\t\\r\\n]*=[ \\t\\r\\n]*(?:[^ \\t\\r\\n\"'=<>`]+|'[^']*'|\"[^\"]*\"))?)*+[ \\t\\r\\n]*/?>" +
            "|</[A-Za-z][A-Za-z0-9-]*[ \\t\\r\\n]*>",
    )
    private val ENTITY = Regex("&(?:#([0-9]{1,7})|#[xX]([0-9A-Fa-f]{1,6})|([A-Za-z][A-Za-z0-9]{1,31}));")
    private val ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0",
        "copy" to "©", "reg" to "®", "trade" to "™", "hellip" to "…", "ndash" to "–", "mdash" to "—",
        "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”", "laquo" to "«", "raquo" to "»",
        "bull" to "•", "middot" to "·", "deg" to "°", "times" to "×", "euro" to "€", "pound" to "£",
    )

    private class Piece(
        val text: StringBuilder,
        val address: String? = null,
        val isHtml: Boolean = false,
        val marks: MutableSet<TextStyleMark> = mutableSetOf(),
    )

    /** A run of `*`, `_` or `~`; [piece] is its index among the pieces, and holds the characters not used up yet. */
    private class Delimiter(val char: Char, val piece: Int, val length: Int, val canOpen: Boolean, val canClose: Boolean) {
        var left = length
        var active = true
    }

    fun parse(source: String): List<InlineRun> = Parser(source).parse()

    private class Parser(private val source: String) {
        private val pieces = mutableListOf<Piece>()
        private val delimiters = mutableListOf<Delimiter>()

        /** Addresses by where they start: taken whole, so a `_` or `~` inside one is never emphasis. */
        private val urls = WebUrlFinder.find(source).associateBy { it.start }
        private var index = 0

        /** Set once no `-->` lies ahead: no later `<!--` is searched for one. */
        private var commentsOver = false

        fun parse(): List<InlineRun> {
            while (index < source.length) step()
            matchDelimiters()
            return merged()
        }

        private fun step() {
            val url = urls[index]
            if (url != null) {
                pieces += Piece(StringBuilder(source.substring(url.start, url.end)), address = url.url.address)
                index = url.end
                return
            }
            when (val char = source[index]) {
                '\\' -> escape()
                '`' -> code()
                '<' -> angle()
                '&' -> reference()
                '*', '_', '~' -> delimiter(char)
                else -> literal(char.toString(), 1)
            }
        }

        private fun literal(text: String, consumed: Int) {
            val last = pieces.lastOrNull()
            val open = last != null && last.address == null && !last.isHtml && last.marks.isEmpty() &&
                delimiters.lastOrNull()?.piece != pieces.lastIndex
            if (open) last.text.append(text) else pieces += Piece(StringBuilder(text))
            index += consumed
        }

        private fun escape() {
            val next = source.getOrNull(index + 1)
            when {
                next == null -> literal("\\", 1)
                next in ASCII_PUNCTUATION -> literal(next.toString(), 2)
                // A backslash before a line break is markdown's hard break: the break alone.
                next == '\n' -> literal("\n", 2)
                else -> literal("\\", 1)
            }
        }

        private fun code() {
            val length = runLength('`', index)
            var close = source.indexOf('`', index + length)
            while (close >= 0) {
                val closing = runLength('`', close)
                if (closing == length) {
                    val text = StringBuilder(source.substring(index + length, close))
                    pieces += Piece(text, marks = mutableSetOf(TextStyleMark.CODE))
                    index = close + length
                    return
                }
                close = source.indexOf('`', close + closing)
            }
            literal("`".repeat(length), length)
        }

        private fun angle() {
            val address = AUTOLINK.matchAt(source, index)
            val email = if (address == null) EMAIL.matchAt(source, index) else null
            val html = if (address == null && email == null) htmlEnd() else null
            when {
                address != null -> {
                    pieces += Piece(StringBuilder(address.groupValues[1]), address = address.groupValues[1])
                    index = address.range.last + 1
                }
                // A mail address is not something the app opens: its text, never a link.
                email != null -> {
                    pieces += Piece(StringBuilder(email.groupValues[1]), address = "mailto:" + email.groupValues[1])
                    index = email.range.last + 1
                }
                html != null -> {
                    pieces += Piece(StringBuilder(source.substring(index, html)), isHtml = true)
                    index = html
                }
                else -> literal("<", 1)
            }
        }

        /** Where the HTML tag or comment that starts here ends; null when none does. */
        private fun htmlEnd(): Int? {
            if (!source.startsWith("<!--", index)) return TAG.matchAt(source, index)?.let { it.range.last + 1 }
            if (commentsOver) return null
            val close = source.indexOf("-->", index + 4)
            commentsOver = close < 0
            return if (commentsOver) null else close + 3
        }

        private fun reference() {
            val match = ENTITY.matchAt(source, index) ?: return literal("&", 1)
            val (decimal, hex, name) = match.destructured
            val text = when {
                decimal.isNotEmpty() -> character(decimal.toInt())
                hex.isNotEmpty() -> character(hex.toInt(16))
                else -> ENTITIES[name] ?: return literal("&", 1)
            }
            literal(text, match.value.length)
        }

        private fun character(code: Int): String =
            if (code == 0 || !Character.isValidCodePoint(code) || code in 0xD800..0xDFFF) "\uFFFD" else String(Character.toChars(code))

        private fun delimiter(char: Char) {
            val length = runLength(char, index)
            if (char == '~' && length > 2) return literal("~".repeat(length), length)
            val before = if (index == 0) '\n'.code else source.codePointBefore(index)
            val after = if (index + length == source.length) '\n'.code else source.codePointAt(index + length)
            val left = !isSpace(after) && (!isPunctuation(after) || isSpace(before) || isPunctuation(before))
            val right = !isSpace(before) && (!isPunctuation(before) || isSpace(after) || isPunctuation(after))
            val canOpen = if (char == '_') left && (!right || isPunctuation(before)) else left
            val canClose = if (char == '_') right && (!left || isPunctuation(after)) else right
            pieces += Piece(StringBuilder(source.substring(index, index + length)))
            delimiters += Delimiter(char, pieces.lastIndex, length, canOpen, canClose)
            index += length
        }

        /** CommonMark's "process emphasis": each closer, first to last, takes the nearest opener that fits it. */
        private fun matchDelimiters() {
            // Below these, no opener fits a closer of that kind: keeps a long run of closers from searching again.
            val bottoms = HashMap<List<Any>, Int>()
            for (closing in delimiters.indices) {
                val closer = delimiters[closing]
                while (closer.active && closer.canClose && closer.left > 0) {
                    val kind = listOf(closer.char, closer.canOpen, if (closer.char == '~') closer.length else closer.length % 3)
                    val bottom = bottoms[kind] ?: 0
                    val opening = (closing - 1 downTo bottom).firstOrNull { fits(delimiters[it], closer) }
                    if (opening == null) {
                        bottoms[kind] = closing
                        break
                    }
                    pair(opening, closing)
                }
            }
        }

        private fun fits(opener: Delimiter, closer: Delimiter): Boolean {
            if (!opener.active || !opener.canOpen || opener.left == 0 || opener.char != closer.char) return false
            if (closer.char == '~') return opener.length == closer.length
            val eitherWay = closer.canOpen || opener.canClose
            return !(eitherWay && closer.length % 3 != 0 && (opener.length + closer.length) % 3 == 0)
        }

        private fun pair(opening: Int, closing: Int) {
            val opener = delimiters[opening]
            val closer = delimiters[closing]
            val used = if (closer.char == '~') closer.length else if (opener.left >= 2 && closer.left >= 2) 2 else 1
            val mark = when {
                closer.char == '~' -> TextStyleMark.STRIKETHROUGH
                used == 2 -> TextStyleMark.BOLD
                else -> TextStyleMark.ITALIC
            }
            for (inside in opener.piece + 1 until closer.piece) pieces[inside].marks += mark
            for (between in opening + 1 until closing) delimiters[between].active = false
            for (delimiter in listOf(opener, closer)) {
                delimiter.left -= used
                pieces[delimiter.piece].text.setLength(delimiter.left)
            }
        }

        /** Neighbouring plain runs with the same look are one run, as in iOS's attributed string. */
        private fun merged(): List<InlineRun> {
            val runs = mutableListOf<Piece>()
            for (piece in pieces) {
                if (piece.text.isEmpty()) continue
                val last = runs.lastOrNull()
                val continues = last != null && last.address == null && piece.address == null &&
                    last.isHtml == piece.isHtml && last.marks == piece.marks
                if (continues) last.text.append(piece.text) else runs += piece
            }
            return runs.map { InlineRun(it.text.toString(), it.marks, it.address, it.isHtml) }
        }

        private fun runLength(char: Char, from: Int): Int {
            var end = from
            while (end < source.length && source[end] == char) end += 1
            return end - from
        }

        private fun isSpace(codePoint: Int): Boolean =
            codePoint == '\t'.code || codePoint == '\n'.code || codePoint == '\r'.code || codePoint == 0x0C ||
                Character.getType(codePoint) == Character.SPACE_SEPARATOR.toInt()

        private fun isPunctuation(codePoint: Int): Boolean =
            if (codePoint < 128) {
                codePoint.toChar() in ASCII_PUNCTUATION
            } else {
                when (Character.getType(codePoint).toByte()) {
                    Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                    Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                    Character.OTHER_PUNCTUATION,
                    -> true
                    else -> false
                }
            }
    }
}
