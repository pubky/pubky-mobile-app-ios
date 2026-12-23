package app.pubky.compose

import app.pubky.nexus.SocialUri.PostRef

/** A file of a post that is being made: what the post says of it, and its type, which can decide the post's kind. */
data class PostAttachment(val url: String, val name: String, val mimeType: String) {
    override fun toString(): String = "PostAttachment(<redacted>)"
}

/** What a composer asks of the write path. [PostWriteService] is the app's; the debug build and the tests have others. */
interface PostWrites {
    val limits: ComposeLimits

    /** [label] as it is stored; null when it is no valid tag. */
    fun storedLabel(label: String): String?

    /** [PostWriteService.prepare]. */
    fun prepare(
        content: String,
        parent: PostRef? = null,
        original: PostRef? = null,
        explicitTags: List<String> = emptyList(),
        attachments: List<PostAttachment> = emptyList(),
    ): PreparedPost

    /** [PostWriteService.prepareEdit]. */
    suspend fun prepareEdit(post: PostRef, content: String): PreparedPost

    /** [PostWriteService.articleBlocker]. */
    suspend fun articleBlocker(body: String, keptSlots: Int = 0): ArticleRules.Blocker?

    /** [PostWriteService.prepareArticle]. */
    suspend fun prepareArticle(title: String, body: String, cover: PostAttachment? = null, explicitTags: List<String> = emptyList()): PreparedPost

    /** [PostWriteService.prepareArticleEdit]. */
    suspend fun prepareArticleEdit(post: PostRef, title: String, body: String): PreparedPost

    /** [PostWriteService.publish]. */
    suspend fun publish(post: PreparedPost)

    /** [PostWriteService.writeTags]. */
    suspend fun writeTags(post: PreparedPost): TagOutcome

    /** [PostWriteService.delete]. */
    suspend fun delete(id: String)
}
