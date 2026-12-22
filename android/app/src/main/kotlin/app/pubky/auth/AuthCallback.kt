package app.pubky.auth

import app.pubky.BuildConfig
import java.util.UUID

enum class AuthCallbackKind(val path: String) {
    SUCCESS("success"),
    CANCEL("cancel"),
    ERROR("error"),
}

/**
 * Why Ring gave up, from the `errorCode` it adds to the error callback. A code this app does not know is [UNKNOWN], without
 * its text: any app can send a callback, so text from one is never kept.
 */
enum class RingErrorCode {
    /** Ring's `performAuth` returned an error. */
    AUTH_FAILED,

    /** Ring's approval threw. */
    AUTH_ERROR,
    UNKNOWN,
}

/**
 * The callback links Ring opens to return to this app: `<scheme>://auth/<success|cancel|error>?attempt=<uuid>`. One query
 * parameter and no `&`, so a link survives Ring decoding the whole request more than once, and Ring adding its error
 * parameters.
 */
object AuthCallbackLinks {
    /** This build type's scheme, set with the manifest's filter in one place: `authCallbackScheme` in `app/build.gradle.kts`. */
    const val SCHEME: String = BuildConfig.AUTH_CALLBACK_SCHEME

    /** The manifest's filter names the same host. */
    const val HOST: String = "auth"

    fun link(kind: AuthCallbackKind, attempt: UUID): String = "$SCHEME://$HOST/${kind.path}?attempt=$attempt"
}

/**
 * A well-formed callback: iOS `AuthCallback`. Any app or web page can send one, so it may only move or cancel a sign-in
 * that is waiting under the same [attempt]. It never proves an approval or an identity: only the relay's approval does.
 */
sealed interface AuthCallback {
    val attempt: UUID

    data class Success(override val attempt: UUID) : AuthCallback
    data class Cancel(override val attempt: UUID) : AuthCallback
    data class Error(override val attempt: UUID, val code: RingErrorCode) : AuthCallback

    companion object {
        /**
         * This app's own limit on untrusted input. Ring puts none on `errorMessage`, so an error callback with a longer one
         * is dropped, and the sign-in then ends by the user's own cancel or its deadline.
         */
        const val MAX_LENGTH = 8 * 1024

        private val UUID_TEXT = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        /**
         * [link] as a callback, or null unless it is exactly [AuthCallbackLinks.link]'s form, compared undecoded. An error
         * may also carry Ring's `errorCode` and `errorMessage`, once each; the message is another app's free text and is
         * dropped. Stricter than iOS, which ignores case, a trailing slash, and parameters it does not know or that repeat.
         */
        fun parse(link: String): AuthCallback? {
            if (link.length > MAX_LENGTH) return null
            val prefix = "${AuthCallbackLinks.SCHEME}://${AuthCallbackLinks.HOST}/"
            if (!link.startsWith(prefix) || '#' in link) return null
            val path = link.substring(prefix.length).substringBefore('?')
            val kind = AuthCallbackKind.entries.firstOrNull { it.path == path } ?: return null

            val allowed = if (kind == AuthCallbackKind.ERROR) setOf("attempt", "errorCode", "errorMessage") else setOf("attempt")
            val parameters = mutableMapOf<String, String>()
            for (item in link.substringAfter('?', missingDelimiterValue = "").split('&')) {
                val name = item.substringBefore('=')
                if (name !in allowed || parameters.put(name, item.substringAfter('=', "")) != null) return null
            }
            // UUID.fromString alone also takes shortened groups.
            val attempt = parameters["attempt"]?.takeIf(UUID_TEXT::matches)?.let(UUID::fromString) ?: return null

            return when (kind) {
                AuthCallbackKind.SUCCESS -> Success(attempt)
                AuthCallbackKind.CANCEL -> Cancel(attempt)
                AuthCallbackKind.ERROR -> Error(
                    attempt,
                    when (parameters["errorCode"]) {
                        "AUTH_FAILED" -> RingErrorCode.AUTH_FAILED
                        "AUTH_ERROR" -> RingErrorCode.AUTH_ERROR
                        else -> RingErrorCode.UNKNOWN
                    },
                )
            }
        }
    }
}
