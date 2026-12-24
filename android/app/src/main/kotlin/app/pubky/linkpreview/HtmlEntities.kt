package app.pubky.linkpreview

/** The HTML entities left in a page's title and in its attributes (iOS `HTMLEntities`), read once over: `&amp;lt;` is `&lt;` and not `<`. */
internal object HtmlEntities {
    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00A0",
        "ndash" to "\u2013", "mdash" to "\u2014", "hellip" to "\u2026", "bull" to "\u2022", "middot" to "\u00B7",
        "lsquo" to "\u2018", "rsquo" to "\u2019", "ldquo" to "\u201C", "rdquo" to "\u201D",
        "copy" to "\u00A9", "reg" to "\u00AE", "trade" to "\u2122",
    )

    /** At most 12 characters with its `&` and `;`. */
    private val ENTITY = Regex("&([^;]{1,10});")

    /** What is no entity stays as it is. */
    fun decode(text: String): String {
        val decoded = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val match = if (text[index] == '&') ENTITY.matchAt(text, index) else null
            val character = match?.let { character(it.groupValues[1]) }
            decoded.append(character ?: text[index])
            index = if (character == null) index + 1 else match.range.last + 1
        }
        return decoded.toString()
    }

    /** Of `amp`, `#39` or `#x27`. */
    private fun character(name: String): String? {
        if (!name.startsWith("#")) return NAMED[name]
        val isHex = name.startsWith("#x", ignoreCase = true)
        val digits = name.drop(if (isHex) 2 else 1)
        if (digits.isEmpty() || !digits.all { it in '0'..'9' || isHex && it.lowercaseChar() in 'a'..'f' }) return null
        val value = digits.toLongOrNull(if (isHex) 16 else 10) ?: return null
        if (value !in 1..Character.MAX_CODE_POINT || value in 0xD800..0xDFFF) return null
        return String(Character.toChars(value.toInt()))
    }
}
