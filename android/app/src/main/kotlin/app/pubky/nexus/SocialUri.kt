package app.pubky.nexus

/**
 * `pubky://` URI helpers that read both data layouts: 0.x (`/pub/pubky.app/…`) and social v1 (`/pub/social/v1/…`,
 * `/priv/social/v1/…`). The iPhone app's `SocialURI` (`PubkyApp/Nexus/SocialURI.swift`), a port of the web's
 * `parsePubkyUri`, `buildCompositeIdFromPubkyUri` and `isV1Address`. Form-agnostic on purpose: which v1 URIs name media
 * the data model accepts is [V1MediaNames]'s question.
 */
object SocialUri {
    /** The id segment a composite id is built from: the one after the last `posts` or `files`. */
    enum class Domain(val segment: String) {
        POSTS("posts"),
        FILES("files"),
    }

    /** A URI's authority (the owner's pubky, case kept) and path (`""` for a bare host, else starting with `/`). */
    data class Parts(val authority: String, val path: String)

    /** A post's author and id. */
    data class PostRef(val author: String, val id: String)

    private const val SCHEME = "pubky://"

    /**
     * Web `parsePubkyUri`: the scheme is case-insensitive, query and fragment are dropped, and an empty authority or
     * one with userinfo (`@`) or a port (`:`) is refused.
     */
    fun parse(uri: String): Parts? {
        if (!uri.regionMatches(0, SCHEME, 0, SCHEME.length, ignoreCase = true)) return null
        val rest = uri.substring(SCHEME.length).takeWhile { it != '?' && it != '#' }
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else ""
        if (authority.isEmpty() || ':' in authority || '@' in authority) return null
        return Parts(authority, path)
    }

    /**
     * Web `buildCompositeIdFromPubkyUri`: `author:id`, the id being the segment after the last [domain] segment. A 0.x
     * post, a v1 post and a v1 version `posts/{id}/{editId}.json` all give `{id}`; a v1 file `files/{hash}.{ext}` gives
     * the hash (cut at the first `.`, how Nexus keys media) and a 0.x file its id.
     */
    fun compositeId(uri: String, domain: Domain): String? {
        val parts = parse(uri) ?: return null
        val segments = parts.path.split('/').filter { it.isNotEmpty() }
        val index = segments.indexOfLast { it == domain.segment }
        if (index < 0 || index + 1 >= segments.size) return null
        val segment = segments[index + 1]
        val id = if (domain == Domain.FILES) segment.takeWhile { it != '.' } else segment
        if (id.isEmpty()) return null
        return "${parts.authority}:$id"
    }

    /** The author and id of a post URI of either layout, or null. */
    fun post(uri: String): PostRef? {
        val composite = compositeId(uri, Domain.POSTS) ?: return null
        val colon = composite.indexOf(':')
        return PostRef(composite.substring(0, colon), composite.substring(colon + 1))
    }

    /** Web `isV1Address`: the URI addresses the v1 tree at all, whether or not the data model accepts the name. */
    fun isV1Address(uri: String): Boolean {
        val path = parse(uri)?.path ?: return false
        return path.startsWith("/pub/social/v1/") || path.startsWith("/priv/social/v1/")
    }
}
