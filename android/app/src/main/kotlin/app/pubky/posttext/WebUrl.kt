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
    /**
     * The host the browser will go to: lowercase, ASCII (`xn--…` for an internationalised one), without credentials or
     * port. A host a browser would rewrite or refuse makes no [WebUrl] ([Companion.parse]).
     */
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
        private const val MAX_PORT = 65_535

        /** The longest name DNS can hold, written out. */
        private const val MAX_HOST_LENGTH = 253

        /**
         * Null for anything but an `http` or `https` address with a host. Also null, so shown as text, when the host is
         * not plainly the one a browser goes to: a number read as an address (`127.1` and `0x7f000001` are both
         * 127.0.0.1), an IPv6 literal (they have many spellings), a port that does not exist, or a name too long for DNS.
         */
        fun parse(text: String): WebUrl? {
            val match = SHAPE.matchEntire(text) ?: return null
            val (writtenScheme, authority, path, query) = match.destructured
            // Checked here and not left to the pattern: ignoring case, it also takes `ſ` (U+017F) for an `s`, both on
            // Android's regex engine (ICU) and on the JVM's, where Kotlin's IGNORE_CASE folds Unicode case too.
            val scheme = writtenScheme.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return null
            val credentials = authority.substringBeforeLast('@', missingDelimiterValue = "")
            val hostAndPort = authority.substringAfterLast('@')
            val port = PORT.find(hostAndPort)?.value.orEmpty()
            if (!isPort(port.removePrefix(":"))) return null
            val written = hostAndPort.removeSuffix(port)
            val host = asciiHost(written) ?: return null
            val shownHost = if (written.all { it.code < 128 }) written else host
            val at = if ('@' in authority) "$credentials@" else ""
            val rest = text.substring(match.groups[2]!!.range.last + 1)
            return WebUrl("$scheme://$at$shownHost$port$rest", host, path, query)
        }

        private fun asciiHost(host: String): String? {
            if (host.isEmpty() || host.length > MAX_HOST_LENGTH) return null
            val ascii = if (host.all { it.code < 128 }) {
                host
            } else {
                try {
                    IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            }
            return ascii.lowercase(Locale.ROOT).takeIf(::isPlainHost)
        }

        /** Empty (`https://example.com:/`) is the scheme's own port. */
        private fun isPort(digits: String): Boolean {
            val value = digits.trimStart('0')
            return value.length <= 5 && (value.isEmpty() || value.toInt() <= MAX_PORT)
        }

        /** Dot-separated names of letters, digits, `-` and `_`, or a canonical IPv4 address. One final dot is allowed. */
        private fun isPlainHost(host: String): Boolean {
            if (host.length > MAX_HOST_LENGTH) return false
            val labels = host.removeSuffix(".").split('.')
            if (labels.any { label -> label.isEmpty() || !label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } }) return false
            return !isNumeric(labels.last()) || isCanonicalIpv4(host)
        }

        /** The URL standard's "ends in a number": a browser reads such a host as an IPv4 address, whatever its form. */
        private fun isNumeric(label: String): Boolean =
            label.all { it in '0'..'9' } ||
                (label.startsWith("0x") && label.drop(2).all { it in '0'..'9' || it in 'a'..'f' })

        private fun isCanonicalIpv4(host: String): Boolean {
            val parts = host.split('.')
            return parts.size == 4 && parts.all { part ->
                part.length in 1..3 && part.all { it in '0'..'9' } && (part.length == 1 || part[0] != '0') && part.toInt() <= 255
            }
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
    private const val OPENING = "([{"
    private const val CLOSING = ")]}"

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
        // For each kind of bracket, how many more close than open in what is kept. Counted once, then kept up to date:
        // only closing brackets and punctuation are dropped.
        val unmatched = IntArray(CLOSING.length)
        for (char in candidate) {
            val closing = CLOSING.indexOf(char)
            if (closing >= 0) unmatched[closing] += 1
            val opening = OPENING.indexOf(char)
            if (opening >= 0) unmatched[opening] -= 1
        }
        var end = candidate.length
        while (end > 0) {
            val last = candidate[end - 1]
            val closing = CLOSING.indexOf(last)
            if (closing >= 0) {
                if (unmatched[closing] <= 0) break
                unmatched[closing] -= 1
            } else if (last !in TRAILING) {
                break
            }
            end -= 1
        }
        return candidate.substring(0, end)
    }
}
