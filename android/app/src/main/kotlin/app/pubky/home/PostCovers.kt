package app.pubky.home

import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusPostDetails
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.CollectionContent

/**
 * Where the pictures an article or a collection names are: iOS's rules (`ArticleCardView.coverURL`,
 * `MarkdownBlocksView.resolveImageURL`, `CollectionContent.coverURL`), but only an address [PictureUrls.allows] accepts. Both
 * can name a picture on any host of the web, which iOS loads; here there is none then.
 */
internal class PostCovers(private val urls: PictureUrls) {
    /**
     * [NexusPostDetails] are null for an article that is not published yet, which has no attachments.
     *
     * The cover of [article]: the picture its envelope names, and when the envelope says anything about a cover, never another.
     * Else, for a 0.x article, the first attachment, if that is a picture the body does not show. [isFull] is the article's own
     * screen, which shows it as it was uploaded.
     */
    fun article(article: ArticleContent, details: NexusPostDetails?, files: List<NexusFileDetails>, isFull: Boolean): String? {
        return picture(coverAddress(article, details) ?: return null, files, isFull)
    }

    /**
     * A picture in the body: `attachment:n` is the post's attachment at that place in what its author wrote, so a file Nexus does
     * not know moves no other.
     */
    fun inBody(address: String, details: NexusPostDetails?, files: List<NexusFileDetails>): String? {
        if (!address.startsWith("attachment:")) return address.takeIf(urls::allows)
        val slot = ArticleContent.attachmentSlot(address) ?: return null
        return details?.attachments?.getOrNull(slot)?.let { picture(it, files, isFull = true) }
    }

    fun collection(collection: CollectionContent): String? {
        val address = collection.coverImage?.trim().orEmpty()
        val url = if (address.startsWith("pubky://")) {
            urls.v1File(address)?.let { file -> if (file.isImage) urls.attachment(file) else null } ?: urls.legacyFile(address)
        } else {
            address
        }
        return url?.takeIf(urls::allows)
    }

    private fun picture(uri: String, files: List<NexusFileDetails>, isFull: Boolean): String? {
        val file = (urls.v1File(uri) ?: files.firstOrNull { it.uri == uri })?.takeIf { it.isImage } ?: return null
        return (if (isFull) urls.full(file) else urls.attachment(file)).takeIf(urls::allows)
    }

    companion object {
        /** The address of the file that is the cover of [article], whether or not it can be shown; the device may have a copy of it. */
        fun coverAddress(article: ArticleContent, details: NexusPostDetails?): String? = when {
            article.hasCoverImageField -> article.coverImage
            article.referencesSlotZero -> null
            else -> details?.attachments?.firstOrNull()
        }
    }
}
