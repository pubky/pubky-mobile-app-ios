package app.pubky.posttext

import java.net.IDN
import java.util.Locale

/**
 * A web address the app may hand to the browser: `http` or `https` with a host (iOS `URL.isWebURL`). [parse] is the only
 * way to make one, so nothing with another scheme (`tel:`, `pubkyauth:`, `javascript:`, `intent:`) can be passed to
 * what opens links.
 */
class WebUrl private constructor(
    /** The whole address, as written but for a lowercase scheme and an internationalised host in its ASCII form. */
    val address: String,
    /** The host the browser will go to: lowercase, ASCII (`xn--…` for an internationalised one), without credentials or port. */
    val host: String,
    internal val path: String,
    internal val query: String,
) {
    /** What a card shows in place of the address, e.g. `github.com` for `https://www.github.com/pubky` (iOS `compactLabel`). */
    val label: String get() = host.removePrefix("www.")

    override fun equals(other: Any?): Boolean = other is WebUrl && other.address == address

    override fun hashCode(): Int = address.hashCode()

    override fun toString(): String = address

    companion object {
        /** Scheme, authority, path, query, fragment. No whitespace, control, format (bidi) or backslash character anywhere. */
        private val SHAPE = Regex(
            "(https?)://([^/?#\\p{Z}\\p{C}\\\\]*)([^?#\\p{Z}\\p{C}\\\\]*)(?:\\?([^#\\p{Z}\\p{C}\\\\]*))?(#[^\\p{Z}\\p{C}\\\\]*)?",
            RegexOption.IGNORE_CASE,
        )
        private val PORT = Regex(":[0-9]*$")
        private val ASCII_HOST = Regex("(?:[a-z0-9_-]+\\.)*[a-z0-9_-]+\\.?|\\[[0-9a-f:.]+\\]")

        /** Null for anything but an `http` or `https` address with a host. */
        fun parse(text: String): WebUrl? {
            val match = SHAPE.matchEntire(text) ?: return null
            val (scheme, authority, path, query) = match.destructured
            val credentials = authority.substringBeforeLast('@', missingDelimiterValue = "")
            val hostAndPort = authority.substringAfterLast('@')
            val port = PORT.find(hostAndPort)?.value.orEmpty()
            val written = hostAndPort.removeSuffix(port)
            val host = asciiHost(written) ?: return null
            val shownHost = if (written.all { it.code < 128 }) written else host
            val at = if ('@' in authority) "$credentials@" else ""
            val rest = text.substring(match.groups[2]!!.range.last + 1)
            return WebUrl("${scheme.lowercase(Locale.ROOT)}://$at$shownHost$port$rest", host, path, query)
        }

        private fun asciiHost(host: String): String? {
            if (host.isEmpty()) return null
            val ascii = if (host.all { it.code < 128 }) {
                host
            } else {
                try {
                    IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            }
            return ascii.lowercase(Locale.ROOT).takeIf { ASCII_HOST.matches(it) }
        }
    }
}

/** A web address found in text: where it is, and what it is. */
internal class FoundUrl(val start: Int, val end: Int, val url: WebUrl)

/**
 * Finds the web addresses typed in text: `http://…`, `https://…` and `www.…` (which goes to `http://www.…`), up to
 * whitespace, a quote or an angle bracket, without the sentence's punctuation or an unmatched closing bracket at the
 * end. This is the web app's rule (GitHub-flavoured autolinks). iOS uses `NSDataDetector`, which also links a domain
 * typed alone (`example.com`); here that is text, because telling a domain from a file name needs a list of every
 * top-level domain.
 */
internal object WebUrlFinder {
    private const val STOP = "\\p{Z}\\p{C}<>\"`\\\\“”«»。、，！？；：「」『』【】《》（）"
    private val CANDIDATE = Regex(
        "(?<![A-Za-z0-9+.-])https?://[^$STOP]+|(?<![\\p{L}\\p{N}_/@:.=+&?#%-])www\\.[^$STOP]+",
        RegexOption.IGNORE_CASE,
    )
    private const val TRAILING = "?!.,:;*_~'’‘…"
    private val BRACKETS = mapOf(')' to '(', ']' to '[', '}' to '{')

    fun find(text: String): List<FoundUrl> = CANDIDATE.findAll(text).mapNotNull { match ->
        val written = trimmed(match.value)
        val url = if (written.startsWith("www.", ignoreCase = true)) {
            WebUrl.parse("http://$written")?.takeIf { '.' in it.host }
        } else {
            WebUrl.parse(written)
        }
        url?.let { FoundUrl(match.range.first, match.range.first + written.length, it) }
    }.toList()

    private fun trimmed(candidate: String): String {
        var end = candidate.length
        while (end > 0) {
            val last = candidate[end - 1]
            val opening = BRACKETS[last]
            val drops = if (opening == null) {
                last in TRAILING
            } else {
                val kept = candidate.substring(0, end)
                kept.count { it == last } > kept.count { it == opening }
            }
            if (!drops) break
            end -= 1
        }
        return candidate.substring(0, end)
    }
}
