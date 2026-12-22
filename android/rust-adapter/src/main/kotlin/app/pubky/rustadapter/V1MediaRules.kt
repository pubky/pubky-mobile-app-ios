package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.mediaTypeForFilename
import app.pubky.rustadapter.ffi.v1MediaFilename
import java.nio.charset.CharacterCodingException

/**
 * Which v1 URIs name media the social data model accepts, and the type a media filename stands for: the crate's
 * `v1_media_filename` and `media_type_for_filename` (`rust/pubky-app-specs-ffi/src/social_v1.rs`), which the iPhone app
 * calls directly. Both are synchronous and pure: no network and no initialisation needed ([PubkyCore.initialize] is
 * only for the network).
 *
 * A Kotlin string that is not valid Unicode (a lone surrogate, which a JSON `\ud800` escape decodes to) has no UTF-8
 * form, and the bindings refuse it before the call. Such a string names no media: [filename] answers null and
 * [mediaType] the unknown type, as the crate does for any other name it does not know.
 */
object V1MediaRules {
    /** The type the crate gives a filename it does not know. */
    const val UNKNOWN_TYPE = "application/octet-stream"

    /** The `{hash}.{ext}` filename of a v1 public media URI, or null for anything else. */
    fun filename(uri: String): String? =
        try {
            v1MediaFilename(uri)
        } catch (notUnicode: CharacterCodingException) {
            null
        }

    /** The declared type a filename's extension stands for; [UNKNOWN_TYPE] when the extension is unknown. */
    fun mediaType(filename: String): String =
        try {
            mediaTypeForFilename(filename)
        } catch (notUnicode: CharacterCodingException) {
            UNKNOWN_TYPE
        }
}
