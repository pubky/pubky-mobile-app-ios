package app.pubky.linkpreview

import app.pubky.compose.ComposeRules
import app.pubky.home.ShownBody
import app.pubky.home.bodyOf
import app.pubky.moderation.Protections
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.posttext.WebUrl
import app.pubky.session.decodeRecord
import app.pubky.session.string
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What the web app's proxy knows about a link (iOS `LinkPreview`). */
data class LinkPreview(
    val title: String?,
    /** The page's social picture, on whatever host it is. Whether it may be asked for is [LinkPreviewHttp.allows]'s to say. */
    val imageUrl: String?,
    val kind: Kind,
) {
    /** A media file comes back with its kind alone. */
    enum class Kind { WEBSITE, IMAGE, VIDEO, AUDIO }

    override fun toString(): String = "LinkPreview(<redacted>)"

    companion object {
        /** The proxy's [answer]; null when it is no JSON object. A field of another type counts as absent. */
        fun decode(answer: ByteArray): LinkPreview? {
            val fields = decodeRecord(answer) ?: return null
            // The proxy hands over HTML as it was written: `&amp;` in an address has to be `&` for the picture to load.
            fun text(name: String) = fields.string(name)?.let(HtmlEntities::decode)?.trim()?.takeIf { it.isNotEmpty() }
            return LinkPreview(
                title = text("title"),
                imageUrl = text("image")?.takeIf { it.toHttpUrlOrNull() != null },
                kind = Kind.entries.firstOrNull { it.name.lowercase() == fields.string("type") } ?: Kind.WEBSITE,
            )
        }
    }
}

/** A finished lookup. */
sealed interface LinkPreviewOutcome {
    data class Found(val preview: LinkPreview) : LinkPreviewOutcome

    data object Unavailable : LinkPreviewOutcome

    companion object {
        /**
         * YouTube does not describe some videos to the proxy ("- YouTube", without a picture). Their cover then comes from the video's id, and such a
         * title is dropped, so that the card shows the host in its place (iOS `withVideoCover`).
         */
        internal fun withVideoCover(found: LinkPreview?, url: WebUrl): LinkPreviewOutcome {
            val id = ComposeRules.youTubeVideoId(url.address) ?: return found?.let(::Found) ?: Unavailable
            return Found(
                LinkPreview(
                    title = found?.title?.takeUnless(::isPlaceholderTitle),
                    imageUrl = found?.imageUrl ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg",
                    kind = found?.kind ?: LinkPreview.Kind.WEBSITE,
                ),
            )
        }

        internal fun isPlaceholderTitle(title: String): Boolean =
            title.trim { it.isWhitespace() || it in "-–—|·" }.let { it.isEmpty() || it.equals("YouTube", ignoreCase = true) }
    }
}

/** What a card shows for a finished lookup (iOS `LinkPreviewContent`). */
sealed interface LinkPreviewContent {
    data class Page(val title: String?, val imageUrl: String?) : LinkPreviewContent {
        override fun toString(): String = "Page(<redacted>)"
    }

    /** The link is itself a picture, shown from where it is. */
    data object Image : LinkPreviewContent

    /** The host alone: a failure, a page that says nothing of itself, and video and audio, which are never fetched for a preview. */
    data object Compact : LinkPreviewContent

    companion object {
        fun of(outcome: LinkPreviewOutcome): LinkPreviewContent {
            val preview = (outcome as? LinkPreviewOutcome.Found)?.preview ?: return Compact
            return when (preview.kind) {
                LinkPreview.Kind.IMAGE -> Image
                LinkPreview.Kind.WEBSITE -> if (preview.title == null && preview.imageUrl == null) Compact else Page(preview.title, preview.imageUrl)
                LinkPreview.Kind.VIDEO, LinkPreview.Kind.AUDIO -> Compact
            }
        }
    }
}

/**
 * The link [post] has a card for: the first web link its text shows (iOS `firstExternalURL`). One that leads to a screen of the app is none, and
 * neither an article nor a collection has any. Null while the post is covered, so nothing is looked up for it either.
 */
internal fun previewedLink(post: TimelinePost, protections: Protections, cache: PostTextCache = PostTextCache.shared): WebUrl? {
    if (protections.isBlurred(post.id, post.post.tags)) return null
    val text = (bodyOf(post.details, cache) as? ShownBody.Words)?.text ?: return null
    return text.runs.firstNotNullOfOrNull { (it.link as? PostLink.External)?.url }
}
