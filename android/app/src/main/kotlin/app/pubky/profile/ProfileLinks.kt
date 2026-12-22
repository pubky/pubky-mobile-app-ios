package app.pubky.profile

import app.pubky.nexus.NexusUserLink
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostLink
import app.pubky.posttext.WebUrl

/** One row of a profile's Links section (iOS `ProfileLinkRow`): its title and what it opens. */
data class ProfileLink(val title: String, val target: Target) {
    sealed interface Target {
        /** A screen of the app: a pubky.app address of a profile or a post. */
        data class Screen(val link: PostLink) : Target

        data class Web(val url: WebUrl) : Target

        /** `mailto:`, handed to a mail app. */
        data class Mail(val address: String) : Target

        /** `tel:`, handed to the dialler, which does not call by itself. */
        data class Phone(val address: String) : Target
    }

    companion object {
        /**
         * A row for each link iOS shows: web addresses with a host, `mailto:` and `tel:`, trimmed, in their order, repeats
         * kept. Any other scheme has no row and so no way to be opened, nor has a web address [WebUrl] refuses. A link
         * without a title is titled by its host, else its address.
         */
        fun of(links: List<NexusUserLink>?): List<ProfileLink> = links.orEmpty().mapNotNull { link ->
            val address = link.url.trim()
            val url = WebUrl.parse(address)
            val target = when {
                url != null -> appScreen(url)?.let { Target.Screen(it) } ?: Target.Web(url)
                address.any { it.isISOControl() } -> null
                address.startsWith("mailto:", ignoreCase = true) -> Target.Mail(address)
                address.startsWith("tel:", ignoreCase = true) -> Target.Phone(address)
                else -> null
            }
            target?.let { ProfileLink(link.title.ifBlank { url?.host ?: address }, it) }
        }

        /**
         * iOS `ExternalLinkPolicy.appScreen`: `/profile/<pubky>`, the key with or without its `pubky` or `pk:` prefix, and
         * `/post/<author>/<id>` on pubky.app. Every other page of the web app opens in the browser.
         */
        private fun appScreen(url: WebUrl): PostLink? {
            if (url.host !in InAppLinkResolver.PRODUCTION.appHosts) return null
            val segments = InAppLinkResolver.segments(url.path)
            return when {
                segments.size == 2 && segments[0] == "profile" -> profileKey(segments[1])?.let { PostLink.Profile(it) }
                segments.size == 3 && segments[0] == "post" && InAppLinkResolver.isPubky(segments[1]) ->
                    PostLink.Post(segments[1], segments[2])
                else -> null
            }
        }

        /** A bare key as it is (one can start with "pubky"), else the key behind its prefix. */
        private fun profileKey(segment: String): String? =
            listOf(segment, segment.removePrefix("pk:"), segment.removePrefix("pubky")).firstOrNull(InAppLinkResolver::isPubky)
    }
}
