package app.pubky.nexus

import java.nio.charset.StandardCharsets

/**
 * A stand-in for the crate's `v1_media_filename` and `media_type_for_filename`
 * (`rust/pubky-app-specs-ffi/src/social_v1.rs`), which JVM tests cannot load. It follows the rules of pubky-social-specs
 * 1.0.0 the crate applies: public `/pub/social/v1/files/{hash}.{ext}` only, no query or fragment; an owner of 52
 * z-base32 characters whose 4 padding bits are zero (the last is `y` or `o`, `PubkyId::validate`); a 26-character
 * Crockford hash whose 2 padding bits are zero (the last is one of `048CGMRW`, `validate_hash_id_format`); an extension
 * from the specs' strip set (case-sensitive); and the type of the text after the last dot, `application/octet-stream`
 * otherwise and, as `V1MediaRules` has it, for a name that is not valid Unicode. It is in `src/sharedTest/`, compiled into the JVM tests and the instrumented tests, so
 * `CrateV1MediaNamesTest` checks on a device that it agrees with the crate ([CrateV1MediaNames]) over
 * [V1MediaNamesCorpus].
 */
object CrateRulesV1MediaNames : V1MediaNames {
    private val types = linkedMapOf(
        "jpg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp",
        "svg" to "image/svg+xml", "csv" to "text/csv", "mp4" to "video/mp4", "mpeg" to "video/mpeg",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "pdf" to "application/pdf", "json" to "application/json",
        "xml" to "application/xml", "zip" to "application/zip", "js" to "application/javascript",
        "css" to "text/css", "html" to "text/html", "txt" to "text/plain",
    )
    private val extensions = types.keys + "bin"
    private val owner = Regex("[ybndrfg8ejkmcpqxot1uwisza345h769]{51}[yo]")
    private val hash = Regex("[0-9A-HJKMNP-TV-Z]{25}[048CGMRW]")

    override fun filename(uri: String): String? {
        if (!uri.startsWith("pubky://") || '?' in uri || '#' in uri) return null
        val parts = SocialUri.parse(uri) ?: return null
        if (!owner.matches(parts.authority)) return null
        val name = parts.path.removePrefix("/pub/social/v1/files/").takeIf { it != parts.path } ?: return null
        val dot = name.indexOf('.')
        if (dot < 0 || '/' in name) return null
        return name.takeIf { hash.matches(name.substring(0, dot)) && name.substring(dot + 1) in extensions }
    }

    override fun mediaType(filename: String): String =
        types[filename.substringAfterLast('.')].takeIf { isUnicode(filename) } ?: "application/octet-stream"

    /** False for a lone surrogate, which has no UTF-8 form: `V1MediaRules` gives such a name no type. */
    private fun isUnicode(text: String): Boolean = StandardCharsets.UTF_8.newEncoder().canEncode(text)
}
