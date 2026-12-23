package app.pubky.signup

/**
 * What a wallet needs to make a pubky and sign it up: iOS `SignupInvite`. The [code] makes one account: never log it, nor a
 * link with it. It prints as redacted.
 */
class SignupInvite private constructor(val homeserver: String, val code: String) {
    override fun equals(other: Any?): Boolean =
        other is SignupInvite && other.homeserver == homeserver && other.code == code

    override fun hashCode(): Int = 31 * homeserver.hashCode() + code.hashCode()

    override fun toString(): String = "SignupInvite(<redacted>)"

    companion object {
        /** A bare z-base-32 key, without a `pubky` prefix. */
        private val HOMESERVER = Regex("[ybndrfg8ejkmcpqxot1uwisza345h769]{52}")

        /** A homeserver's codes are `XXXX-XXXX-XXXX`. Nothing that would need escaping in a link. */
        private val CODE = Regex("[A-Za-z0-9-]{1,64}")

        /** Null for a homeserver or a code that no link may carry. */
        fun of(homeserver: String, code: String): SignupInvite? =
            if (HOMESERVER.matches(homeserver) && CODE.matches(code)) SignupInvite(homeserver, code) else null
    }
}
