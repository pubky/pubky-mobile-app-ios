package app.pubky.profile

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.compose.ComposeRules
import app.pubky.nexus.NexusUserDetails
import app.pubky.rustadapter.ProfileLinkValue
import java.util.Locale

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

        private val HANDLE = Regex("@?([A-Za-z0-9_]{1,15})")

        /** A host behind the scheme, perhaps after credentials. */
        private val WEB = Regex("https?://(?:[^/?#@]*@)?[^/?#@:\\s][^/?#\\s]*(?:[/?#].*)?", RegexOption.IGNORE_CASE)
        private val DIRECT = Regex("(?:mailto|tel):.*", RegexOption.IGNORE_CASE)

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

        /** A web address with a host, `mailto:` or `tel:`: what the profile's Links section opens. */
        fun isAllowed(url: String): Boolean {
            val value = ComposeRules.trimmed(url)
            // The patterns fold Unicode case, and `ſ` is no `s`.
            val scheme = value.substringBefore(':')
            return scheme.all { it.code < 128 } && value.none { it.isISOControl() } && (WEB.matches(value) || DIRECT.matches(value))
        }

        /** The first [units] of [text], never half of a pair. */
        fun capped(text: String, units: Int): String = when {
            text.length <= units -> text
            text[units - 1].isHighSurrogate() -> text.substring(0, units - 1)
            else -> text.substring(0, units)
        }
    }
}
