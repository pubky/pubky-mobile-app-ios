package app.pubky.profile

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.compose.ComposeRules
import app.pubky.nexus.NexusUserDetails
import app.pubky.rustadapter.ProfileLinkValue
import java.io.ByteArrayOutputStream
import java.net.IDN
import java.nio.charset.CharacterCodingException
import java.util.Locale
import kotlin.random.Random

/** What is wrong with a field, in the words under it, with the limit those name. */
data class FieldError(@param:StringRes val message: Int, val limit: Int? = null)

/**
 * The rules of the Edit profile form: iOS `ProfileFormRules`, after the web's.
 *
 * The limits of the name, the bio and a new link's label count code points of the trimmed text, as the specs do. What a field of a new
 * link takes ([capped]) and how long its address may be count UTF-16 units, as on web and iOS.
 */
class ProfileFormRules(private val limits: ProfileLimits) {
    fun nameError(name: String): FieldError? {
        val value = ComposeRules.trimmed(name)
        val length = ComposeRules.specsLength(value)
        return when {
            length < limits.nameMinLength -> FieldError(R.string.edit_profile_name_short, limits.nameMinLength)
            length > limits.nameMaxLength -> FieldError(R.string.edit_profile_name_long, limits.nameMaxLength)
            value == RESERVED_NAME -> FieldError(R.string.edit_profile_name_reserved)
            else -> null
        }
    }

    fun bioError(bio: String): FieldError? =
        if (ComposeRules.specsLength(bio) > limits.bioMaxLength) FieldError(R.string.edit_profile_bio_long, limits.bioMaxLength) else null

    /** Of a row: an empty one is fine and is not saved. It has no limit of its own; the specs refuse one that is too long. */
    fun linkError(link: ProfileLinkValue): FieldError? {
        val url = savedUrl(link)
        return if (url.isEmpty() || isAllowed(url)) null else FieldError(R.string.edit_profile_link_invalid)
    }

    fun newLabelError(label: String): FieldError? {
        val value = ComposeRules.trimmed(label)
        return when {
            value.isEmpty() -> FieldError(R.string.edit_profile_label_missing)
            ComposeRules.specsLength(value) > limits.linkTitleMaxLength -> FieldError(R.string.edit_profile_too_long, limits.linkTitleMaxLength)
            !value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } -> FieldError(R.string.edit_profile_label_invalid)
            else -> null
        }
    }

    /** Here a handle is no address, whatever the label. */
    fun newUrlError(url: String): FieldError? {
        val value = ComposeRules.trimmed(url)
        return when {
            !isAllowed(value) -> FieldError(R.string.edit_profile_link_invalid)
            value.length > limits.linkUrlMaxLength -> FieldError(R.string.edit_profile_too_long, limits.linkUrlMaxLength)
            else -> null
        }
    }

    companion object {
        /** What a deleted user is called. */
        const val RESERVED_NAME = "[DELETED]"

        /** The rows of a profile that has no links. */
        val DEFAULT_LINKS = listOf(ProfileLinkValue("WEBSITE", ""), ProfileLinkValue("X (TWITTER)", ""))

        /** iOS's and web's words for the name a new account is offered, in their order. */
        val NAME_ADJECTIVES = listOf(
            "Blue", "Red", "Green", "Golden", "Silver", "Purple", "Orange", "Pink", "Cosmic", "Bright",
            "Swift", "Noble", "Brave", "Calm", "Bold", "Wild", "Wise", "Lucky", "Happy", "Sunny",
            "Misty", "Rusty", "Dusty", "Frosty", "Mighty", "Gentle", "Clever", "Silent", "Ancient", "Mystic",
        )
        val NAME_NOUNS = listOf(
            "Rabbit", "Fox", "Wolf", "Bear", "Eagle", "Hawk", "Owl", "Tiger", "Lion", "Panda",
            "Koala", "Dolphin", "Falcon", "Phoenix", "Dragon", "Raven", "Sparrow", "Otter", "Badger", "Lynx",
            "Hat", "Star", "Moon", "Sun", "Cloud", "Storm", "Wave", "Stone", "Crystal", "Flame",
            "Frost", "Wind", "Thunder", "Shadow", "Light", "Blade", "Shield", "Crown", "Tower", "Garden",
        )

        /** "Adjective-Noun-Noun", with two nouns. */
        fun randomName(random: Random = Random): String {
            val first = NAME_NOUNS.random(random)
            return "${NAME_ADJECTIVES.random(random)}-$first-${(NAME_NOUNS - first).random(random)}"
        }

        private val HANDLE = Regex("@?([A-Za-z0-9_]{1,15})")

        /** What RFC 3986 lets a host hold as it is, beside letters, digits and `%` with two hexadecimal digits. */
        private const val HOST_MARKS = "-._~!$&'()*+,;="
        private val ESCAPE = Regex("%[0-9A-Fa-f]{2}")

        /** The rows the form starts with. */
        fun rowsOf(details: NexusUserDetails): List<ProfileLinkValue> =
            details.links.orEmpty().map { ProfileLinkValue(it.title.uppercase(Locale.ROOT), it.url) }.ifEmpty { DEFAULT_LINKS }

        /** Whether a row holds an X account, by its label. */
        fun isX(label: String): Boolean = "TWITTER" in label.uppercase(Locale.ROOT)

        /** What a row's address is checked and saved as: trimmed, and a bare handle in an X row is its profile's address. */
        fun savedUrl(link: ProfileLinkValue): String {
            val url = ComposeRules.trimmed(link.url)
            val handle = if (isX(link.title)) HANDLE.matchEntire(url) else null
            return if (handle == null) url else "https://x.com/${handle.groupValues[1]}"
        }

        /** What a save writes of the rows. */
        fun saved(rows: List<ProfileLinkValue>): List<ProfileLinkValue> =
            rows.map { it.copy(url = savedUrl(it)) }.filter { it.url.isNotEmpty() }

        /**
         * A web address with a host, `mailto:` or `tel:`. The profile's Links section has its own, narrower rule for what it opens
         * ([ProfileLink.of]).
         */
        fun isAllowed(url: String): Boolean {
            val value = ComposeRules.trimmed(url)
            val scheme = value.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
            if (value.any { it.isISOControl() }) return false
            return when (scheme) {
                "http", "https" -> hasHost(value.substring(scheme.length + 1))
                "mailto", "tel" -> true
                else -> false
            }
        }

        /**
         * Whether [rest], what follows the scheme, starts with a well-formed authority that names a host. Taken apart as iOS's `URLComponents`
         * does it: credentials up to the last `@`, a host or an address in brackets, and a port of digits, which may be empty.
         */
        private fun hasHost(rest: String): Boolean {
            if (!rest.startsWith("//")) return false
            val authority = rest.drop(2).takeWhile { it !in "/?#" }
            val hostAndPort = authority.substringAfterLast('@')
            val bracket = if (hostAndPort.startsWith('[')) hostAndPort.indexOf(']') else -1
            val host = if (bracket >= 0) hostAndPort.take(bracket + 1) else hostAndPort.substringBefore(':')
            val port = hostAndPort.drop(host.length)
            if (port.isNotEmpty() && (port[0] != ':' || !port.drop(1).all { it in '0'..'9' })) return false
            return if (bracket >= 0) isLiteral(host.substring(1, bracket)) else isName(host)
        }

        /** Between brackets. As on iOS its characters are checked and not whether they make an address; a zone (`%en0`) can be any. */
        private fun isLiteral(address: String): Boolean = address.substringBefore('%').all { it == ':' || isHostCharacter(it) }

        private fun isName(host: String): Boolean {
            val ascii = if (host.all { it.code < 128 }) {
                host
            } else {
                try {
                    IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
                } catch (_: IllegalArgumentException) {
                    return false
                }
            }
            return ascii.isNotEmpty() && ascii.replace(ESCAPE, "").all(::isHostCharacter) && isUnescapable(ascii)
        }

        /** Whether the escapes in [host], of which each is well-formed, make text. */
        private fun isUnescapable(host: String): Boolean {
            if ('%' !in host) return true
            val bytes = ByteArrayOutputStream()
            var index = 0
            while (index < host.length) {
                val isEscape = host[index] == '%'
                bytes.write(if (isEscape) host.substring(index + 1, index + 3).toInt(16) else host[index].code)
                index += if (isEscape) 3 else 1
            }
            return try {
                bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
                true
            } catch (_: CharacterCodingException) {
                false
            }
        }

        private fun isHostCharacter(char: Char) = char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in HOST_MARKS

        /** The first [units] of [text], never half of a pair. */
        fun capped(text: String, units: Int): String = when {
            text.length <= units -> text
            text[units - 1].isHighSurrogate() -> text.substring(0, units - 1)
            else -> text.substring(0, units)
        }
    }
}
