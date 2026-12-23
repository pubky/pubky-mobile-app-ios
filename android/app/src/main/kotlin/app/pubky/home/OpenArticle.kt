package app.pubky.home

import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.ArticleBlock
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.PostTextCache

/**
 * An article as its own screen shows it, with its body read and its pictures found, so that drawing it does neither. Reading one of
 * the longest takes a while: [openArticle] belongs on a background thread.
 */
class OpenArticle(
    /** The post's content, which this was read from. */
    val source: String,
    val content: ArticleContent,
    /** Null when it has none that can be shown. */
    val cover: String?,
    /** The address of the cover's file. */
    val coverAddress: String?,
    /** The blocks of the body that are shown, each a row of the screen's list. */
    val parts: List<ArticlePart>,
)

/** A block of an article's body; [index] is its place in the body, also among the pictures that are not shown. */
class ArticlePart(
    val index: Int,
    val block: ArticleBlock,
    /** Where the picture of an [ArticleBlock.Image] is. */
    val picture: String? = null,
)

/** The article [post] holds; null for any other post and for a malformed one, whose words are then read into [cache] for the card. */
internal fun openArticle(post: TimelinePost, urls: PictureUrls?, cache: PostTextCache): OpenArticle? {
    if (post.isTombstone || !isArticle(post.details)) return null
    val content = articleOf(post.details, cache)
    if (content == null) {
        cache.text(post.details.content)
        return null
    }
    return openArticle(content, post.details.content, post.details, post.attachments, urls, cache)
}

/** The same for [content] that no post holds yet, or with which the post of [details] is being edited. */
internal fun openArticle(
    content: ArticleContent,
    source: String,
    details: NexusPostDetails?,
    files: List<NexusFileDetails>,
    urls: PictureUrls?,
    cache: PostTextCache,
): OpenArticle {
    val covers = urls?.let(::PostCovers)
    // A body can show one picture many times.
    val pictures = HashMap<String, String?>()
    val parts = cache.blocks(content.body).mapIndexedNotNull { index, block ->
        if (block !is ArticleBlock.Image) return@mapIndexedNotNull ArticlePart(index, block)
        val url = pictures.getOrPut(block.address) { covers?.inBody(block.address, details, files) }
        // One that cannot be shown leaves no gap.
        url?.let { ArticlePart(index, block, it) }
    }
    return OpenArticle(
        source = source,
        content = content,
        cover = covers?.article(content, details, files, isFull = true),
        coverAddress = PostCovers.coverAddress(content, details),
        parts = parts,
    )
}
