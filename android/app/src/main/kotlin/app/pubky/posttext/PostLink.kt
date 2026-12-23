package app.pubky.posttext

import app.pubky.home.shortPubky
import app.pubky.nexus.SocialUri
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Where a link in post text leads (iOS `PostLink`): a screen of the app, or a web address. There is no case for anything
 * else, so other schemes are never links. Which of these can be tapped today is `PostLinkHandler`'s decision, not
 * the parser's.
 */
sealed interface PostLink {
    data class Profile(val pubky: String) : PostLink {
        override fun toString(): String = "Profile(<redacted>)"
    }

    data class Tag(val label: String) : PostLink {
        override fun toString(): String = "Tag(<redacted>)"
    }

    data class Post(val author: String, val id: String) : PostLink {
        override fun toString(): String = "Post(<redacted>)"
    }

    data class External(val url: WebUrl) : PostLink
}

/**
 * Recognises addresses that point back into Pubky (iOS `InAppLinkResolver`, the web's `matchPostRoute` and
 * `matchSingleCollectionRoute`):
 * - `https://pubky.app/profile/<pubky>`: the profile;
 * - `https://pubky.app/post/<pubky>/<id>` and `/collections/<pubky>/<id>`: the post;
 * - `https://pubky.app/search?tags=a,b`: the first tag's feed;
 * - `pubky://<pubky>` and its `profile.json` in either layout: the profile;
 * - `pubky://<pubky>/pub/pubky.app/posts/<id>`, `…/pub/social/v1/posts/<id>` and a v1 version of one: the post.
 */
data class InAppLinkResolver(val appHosts: Set<String>) {
    /** Where [address] leads: a Pubky screen, the web, or null for anything the app does not follow. */
    fun target(address: String): PostLink? {
        SocialUri.parse(address)?.let { return resolvePubkyUri(it) }
        return WebUrl.parse(address)?.let(::target)
    }

    fun target(url: WebUrl): PostLink = resolve(url) ?: PostLink.External(url)

    /** The screen a web address of the Pubky web app stands for; null for every other address. */
    private fun resolve(url: WebUrl): PostLink? {
        if (url.host !in appHosts) return null
        val segments = segments(url.path)
        return when (segments.firstOrNull()) {
            "profile" -> segments.getOrNull(1)?.takeIf(::isPubky)?.let { PostLink.Profile(it) }
            "post", "collections" ->
                if (segments.size == 3 && isPubky(segments[1])) PostLink.Post(segments[1], segments[2]) else null
            "search" -> {
                val tags = url.query.split('&').firstOrNull { it.startsWith("tags=") }?.removePrefix("tags=")
                tags?.let(::percentDecoded)?.split(',')?.firstOrNull { it.isNotEmpty() }?.let { PostLink.Tag(it) }
            }
            else -> null
        }
    }

    private fun resolvePubkyUri(uri: SocialUri.Parts): PostLink? {
        val pubky = uri.authority.lowercase(Locale.ROOT)
        if (!isPubky(pubky)) return null
        val segments = segments(uri.path)
        return when {
            segments.isEmpty() || segments == LEGACY + "profile.json" || segments == V1 + "profile.json" -> PostLink.Profile(pubky)
            segments.size == 4 && segments.subList(0, 3) == LEGACY + "posts" -> PostLink.Post(pubky, segments[3])
            segments.size in 5..6 && segments.subList(0, 4) == V1 + "posts" -> PostLink.Post(pubky, segments[4])
            else -> null
        }
    }

    /** What the card shows for a link: the destination for a screen of the app, the host for a web address. */
    fun label(link: PostLink): String = when (link) {
        is PostLink.Profile -> "@" + shortPubky(link.pubky)
        is PostLink.Post -> "post by @" + shortPubky(link.author)
        is PostLink.Tag -> "#" + link.label
        is PostLink.External -> link.url.label
    }

    companion object {
        val PRODUCTION = InAppLinkResolver(setOf("pubky.app", "www.pubky.app"))

        private val LEGACY = listOf("pub", "pubky.app")
        private val V1 = listOf("pub", "social", "v1")

        fun isPubky(text: String): Boolean = text.length == 52 && text.all { it in 'a'..'z' || it in '0'..'9' }

        internal fun segments(path: String): List<String> = path.split('/').filter { it.isNotEmpty() }.map(::percentDecoded)

        /** `%XX` as UTF-8; `+` stays a plus, as Foundation reads it. A malformed escape leaves the text as written. */
        private fun percentDecoded(text: String): String {
            if ('%' !in text) return text
            val bytes = ByteArrayOutputStream(text.length)
            var index = 0
            while (index < text.length) {
                if (text[index] == '%') {
                    val value = text.substring(index + 1, minOf(index + 3, text.length))
                        .takeIf { it.length == 2 && it.all { digit -> Character.digit(digit, 16) >= 0 } } ?: return text
                    bytes.write(value.toInt(16))
                    index += 3
                } else {
                    val end = text.indexOf('%', index).let { if (it < 0) text.length else it }
                    bytes.write(text.substring(index, end).encodeToByteArray())
                    index = end
                }
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}
