package app.pubky.posttext

/** A part of an article's body, laid out on its own (iOS `MarkdownBlock`). */
sealed interface ArticleBlock {
    data class Heading(val level: Int, val text: RichText) : ArticleBlock

    data class Paragraph(val text: RichText) : ArticleBlock

    /** [ordinal] is null for a bullet; [depth] is 1 for an item of an outermost list. */
    data class ListItem(val ordinal: Int?, val depth: Int, val text: RichText) : ArticleBlock

    data class Quote(val text: RichText) : ArticleBlock

    data class Code(val text: String) : ArticleBlock

    /** [address] as the body has it, `attachment:n` or a web address: `PostCovers` says whether it can be shown. */
    data class Image(val address: String, val alt: String) : ArticleBlock

    data object Rule : ArticleBlock
}

/**
 * An article's markdown body as blocks, as iOS's `MarkdownBlockParser` gives them: headings, paragraphs, lists, quotes,
 * code, images and rules, by CommonMark's rules for them. Text inside is [PostContentParser]'s, with `[text](url)` honoured.
 * An image stands on its own even in the middle of a line, and lists and quotes inside each other come out flat, an item
 * with its depth.
 *
 * Not read: tables, whose rows stay as typed, a line each; HTML, shown as typed; footnotes.
 */
object ArticleMarkdown {
    /** The most an article's content may hold (the crate's `articleContentMaxLength`). A longer body is shown as it is. */
    const val MAX_BODY_CODE_POINTS = 50_000

    /**
     * The most characters the notes after links may add to a body. An address written out with each link cannot reach it;
     * repeated links to one definition with a long address can. The body is shown as it is then, its addresses in sight.
     */
    private const val MAX_ADDED = 50_000

    /** Lists and quotes deeper than this are text: nobody writes them, and each level is a call inside the last. */
    private const val MAX_DEPTH = 16

    fun parse(body: String, resolver: InAppLinkResolver = InAppLinkResolver.PRODUCTION): List<ArticleBlock> {
        if (isTooLong(body)) return listOf(ArticleBlock.Paragraph(RichText.plain(body)))
        val parser = Parser().apply { parse(lines(body), Kind.Text, depth = 0) }
        val links = ArticleLinks(resolver, MAX_ADDED)
        val blocks = mutableListOf<ArticleBlock>()
        for (raw in parser.raws) {
            blocks += blocks(raw, parser.definitions, resolver, links)
            if (links.isOver) return listOf(ArticleBlock.Paragraph(RichText.plain(body)))
        }
        return blocks
    }

    /** The address of every image in [body], in order. */
    fun images(body: String): List<String> {
        if (isTooLong(body)) return emptyList()
        val parser = Parser().apply { parse(lines(body), Kind.Text, depth = 0) }
        return parser.raws.filter { it.kind.holdsText && "![" in it.text }
            .flatMap { raw -> InlineMarkdown.parse(raw.text, Labels(parser.definitions)).mapNotNull { it.image } }
    }

    /**
     * The plain text in [body], a piece for each run of it, in order: of paragraphs, list items and quotes, without what is emphasized, code,
     * HTML, a link's or an image's.
     */
    fun plainTexts(body: String): List<String> {
        if (isTooLong(body)) return emptyList()
        val parser = Parser().apply { parse(lines(body), Kind.Text, depth = 0) }
        return parser.raws.filter { it.kind.holdsText && it.kind !is Kind.Heading }
            .flatMap { raw -> InlineMarkdown.parse(raw.text, Labels(parser.definitions)) }
            .filter { it.marks.isEmpty() && it.address == null && it.image == null && !it.isHtml }
            .map { it.text }
    }

    private fun isTooLong(body: String): Boolean =
        body.length > 2 * MAX_BODY_CODE_POINTS || body.codePointCount(0, body.length) > MAX_BODY_CODE_POINTS

    private fun lines(body: String): List<String> = body.replace("\r\n", "\n").replace('\r', '\n').split('\n')

    private fun blocks(raw: Raw, definitions: Map<String, String>, resolver: InAppLinkResolver, links: ArticleLinks): List<ArticleBlock> {
        when (raw.kind) {
            Kind.Code -> return listOf(ArticleBlock.Code(raw.text))
            Kind.Rule -> return listOf(ArticleBlock.Rule)
            else -> Unit
        }
        val blocks = mutableListOf<ArticleBlock>()
        val text = mutableListOf<InlineRun>()
        fun flush() {
            val shown = PostContentParser.articleText(trimmed(text), resolver, links)
            text.clear()
            if (shown.text.isBlank()) return
            blocks += when (val kind = raw.kind) {
                is Kind.Heading -> ArticleBlock.Heading(kind.level, shown)
                is Kind.Item -> ArticleBlock.ListItem(kind.ordinal, kind.depth, shown)
                Kind.Quote -> ArticleBlock.Quote(shown)
                else -> ArticleBlock.Paragraph(shown)
            }
        }
        for (run in InlineMarkdown.parse(raw.text, Labels(definitions))) {
            if (run.image != null) {
                flush()
                blocks += ArticleBlock.Image(run.image, run.text)
            } else {
                text += run
            }
        }
        flush()
        return blocks
    }

    /** Without the spaces that stood between the text and an image. */
    private fun trimmed(runs: List<InlineRun>): List<InlineRun> = runs.mapIndexed { index, run ->
        var text = run.text
        if (index == 0) text = text.trimStart()
        if (index == runs.lastIndex) text = text.trimEnd()
        run.copy(text = text)
    }

    /** What a block is, before the text in it is read: a link's address may be defined further down. */
    private sealed interface Kind {
        val holdsText: Boolean get() = this != Code && this != Rule

        data object Text : Kind

        data class Heading(val level: Int) : Kind

        data class Item(val ordinal: Int?, val depth: Int) : Kind

        data object Quote : Kind

        data object Code : Kind

        data object Rule : Kind
    }

    private class Raw(val kind: Kind, val text: String)

    /** A list item's marker: [sign] tells lists apart, and its text starts at column [width]. */
    private class Marker(val sign: Char, val number: Int?, val width: Int, val isEmpty: Boolean)

    private class Fence(val char: Char, val length: Int, val indent: Int)

    private class Parser {
        val raws = mutableListOf<Raw>()
        val definitions = HashMap<String, String>()

        /** Reads [source], the lines inside a list item or a quote or the whole body; plain text in them is [kind]. */
        fun parse(source: List<String>, kind: Kind, depth: Int) {
            val lines = source.map(::withoutLeadingTabs)
            val paragraph = mutableListOf<String>()
            var listSign: Char? = null
            var ordinal = 0
            var index = 0
            fun flush() {
                val from = paragraph.indexOfFirst { !define(it) }
                if (from >= 0) raws += Raw(kind, joined(paragraph.subList(from, paragraph.size)))
                paragraph.clear()
            }
            while (index < lines.size) {
                val line = lines[index]
                if (line.isBlank()) {
                    flush()
                    index += 1
                    continue
                }
                val fence = fence(line)
                val marker = if (depth < MAX_DEPTH) marker(line)?.takeIf { paragraph.isEmpty() || it.interrupts } else null
                val heading = heading(line)
                val underline = if (paragraph.isEmpty()) null else underline(line)
                if (marker == null || isRule(line)) listSign = null
                when {
                    indent(line) >= CODE_INDENT && paragraph.isEmpty() -> {
                        var end = index
                        while (end < lines.size && (lines[end].isBlank() || indent(lines[end]) >= CODE_INDENT)) end += 1
                        raws += Raw(Kind.Code, lines.subList(index, end).joinToString("\n") { it.drop(CODE_INDENT) }.trimEnd().trim('\n'))
                        index = end
                    }
                    fence != null -> {
                        flush()
                        var end = index + 1
                        while (end < lines.size && !closes(lines[end], fence)) end += 1
                        val code = lines.subList(index + 1, end).joinToString("\n") { it.drop(minOf(fence.indent, indent(it))) }
                        raws += Raw(Kind.Code, code.trim('\n'))
                        index = end + 1
                    }
                    underline != null -> {
                        raws += Raw(Kind.Heading(underline), joined(paragraph))
                        paragraph.clear()
                        index += 1
                    }
                    isRule(line) -> {
                        flush()
                        raws += Raw(Kind.Rule, "")
                        index += 1
                    }
                    heading != null -> {
                        flush()
                        raws += Raw(Kind.Heading(heading.first), heading.second)
                        index += 1
                    }
                    isQuote(line) && depth < MAX_DEPTH -> {
                        flush()
                        val inside = mutableListOf<String>()
                        while (index < lines.size && (isQuote(lines[index]) || continues(lines[index], inside))) {
                            inside += if (isQuote(lines[index])) lines[index].trimStart().drop(1).removePrefix(" ") else lines[index].trimStart()
                            index += 1
                        }
                        parse(inside, if (kind is Kind.Item) kind else Kind.Quote, depth + 1)
                    }
                    marker != null -> {
                        flush()
                        ordinal = if (listSign == marker.sign) ordinal + 1 else marker.number ?: 0
                        listSign = marker.sign
                        val inside = mutableListOf(line.drop(marker.width))
                        index += 1
                        while (index < lines.size) {
                            val next = (index until lines.size).firstOrNull { !lines[it].isBlank() } ?: break
                            val isInside = indent(lines[next]) >= marker.width
                            // Any marker is the next item here, `2.` too, which could not break off a paragraph.
                            if (!isInside && (next > index || marker(lines[index]) != null || !continues(lines[index], inside))) break
                            for (blank in index until next) inside += ""
                            inside += if (isInside) lines[next].drop(marker.width) else lines[next].trimStart()
                            index = next + 1
                        }
                        val outer = (kind as? Kind.Item)?.depth ?: 0
                        parse(inside, Kind.Item(ordinal.takeIf { marker.number != null }, outer + 1), depth + 1)
                    }
                    else -> {
                        paragraph += line.trimStart()
                        index += 1
                    }
                }
            }
            flush()
        }

        /** Notes the address [line] defines, `[label]: address`; false when it defines none. */
        private fun define(line: String): Boolean {
            if (!line.startsWith('[')) return false
            val close = line.indexOf("]:").takeIf { it in 2..Labels.MAX_LENGTH } ?: return false
            val address = LinkAddress.ofDefinition(line, close + 2) ?: return false
            definitions.putIfAbsent(Labels.key(line.substring(1, close)), address)
            return true
        }
    }

    private const val CODE_INDENT = 4

    private val Marker.interrupts: Boolean get() = !isEmpty && (number == null || number == 1)

    private fun indent(line: String): Int = line.length - line.trimStart(' ').length

    private fun withoutLeadingTabs(line: String): String {
        val end = line.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) line.length else it }
        if (line.indexOf('\t').let { it < 0 || it >= end }) return line
        var column = 0
        for (char in line.substring(0, end)) column += if (char == '\t') CODE_INDENT - column % CODE_INDENT else 1
        return " ".repeat(column) + line.substring(end)
    }

    /** Whether [line], without a marker of its own, still belongs to the paragraph [inside] ends with. */
    private fun continues(line: String, inside: List<String>): Boolean {
        if (line.isBlank() || inside.lastOrNull().isNullOrBlank()) return false
        return fence(line) == null && !isRule(line) && heading(line) == null && !isQuote(line) && marker(line)?.interrupts != true
    }

    private fun fence(line: String): Fence? {
        val text = line.trimStart(' ')
        val char = text.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
        val length = text.length - text.trimStart(char).length
        val isFence = length >= 3 && indent(line) < CODE_INDENT && (char == '~' || '`' !in text.drop(length))
        return if (isFence) Fence(char, length, indent(line)) else null
    }

    private fun closes(line: String, fence: Fence): Boolean {
        val text = line.trim()
        return indent(line) < CODE_INDENT && text.length >= fence.length && text.all { it == fence.char }
    }

    private fun isRule(line: String): Boolean {
        val char = line.trimStart().firstOrNull() ?: return false
        return char in "-_*" && indent(line) < CODE_INDENT && line.count { it == char } >= 3 && line.all { it == char || it == ' ' || it == '\t' }
    }

    private fun heading(line: String): Pair<Int, String>? {
        val text = line.trimStart(' ')
        val level = text.length - text.trimStart('#').length
        if (level !in 1..6 || indent(line) >= CODE_INDENT || text.getOrNull(level).let { it != null && it != ' ' && it != '\t' }) return null
        val title = text.drop(level).trim()
        // `## Title ##`: closing signs count only after a space.
        val open = title.trimEnd('#')
        return level to if (open.isEmpty() || open.last().isWhitespace()) open.trimEnd() else title
    }

    /** `===` or `---` under a paragraph makes it a heading. */
    private fun underline(line: String): Int? {
        val text = line.trim()
        if (indent(line) >= CODE_INDENT) return null
        return if (text.all { it == '=' }) 1 else if (text.all { it == '-' }) 2 else null
    }

    private fun isQuote(line: String): Boolean = indent(line) < CODE_INDENT && line.trimStart(' ').startsWith('>')

    private fun marker(line: String): Marker? {
        val start = indent(line)
        if (start >= CODE_INDENT || start == line.length) return null
        val digits = line.substring(start).takeWhile { it in '0'..'9' }
        if (digits.length > 9) return null
        val sign = line.getOrNull(start + digits.length) ?: return null
        if (sign !in if (digits.isEmpty()) "-+*" else ".)") return null
        val after = line.substring(start + digits.length + 1)
        if (after.isNotEmpty() && after[0] != ' ' && after[0] != '\t') return null
        // Up to four spaces after it belong to the marker; more is one space and code.
        val spaces = after.length - after.trimStart().length
        val width = start + digits.length + 1 + if (after.isBlank() || spaces > 4) 1 else spaces
        return Marker(sign, digits.toIntOrNull(), width, isEmpty = after.isBlank())
    }

    /** A paragraph's lines as one: a line break only where two spaces or a backslash ask for one. */
    private fun joined(lines: List<String>): String {
        val isTable = lines.size > 1 && lines[1].let { row -> '|' in row && '-' in row && row.all { it in "|:- \t" } }
        val shown = if (isTable) lines.filterIndexed { index, _ -> index != 1 } else lines
        return buildString {
            shown.forEachIndexed { index, line ->
                val text = line.trimEnd()
                append(text)
                val breaks = isTable || line.endsWith("  ") || (text.length - text.trimEnd('\\').length) % 2 == 1
                if (index < shown.lastIndex) append(if (breaks) '\n' else ' ')
            }
        }
    }
}
