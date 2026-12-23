package app.pubky.compose

import app.pubky.nexus.SocialUri.PostRef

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
    ): PreparedPost

    /** [PostWriteService.prepareEdit]. */
    suspend fun prepareEdit(post: PostRef, content: String): PreparedPost

    /** [PostWriteService.publish]. */
    suspend fun publish(post: PreparedPost)

    /** [PostWriteService.writeTags]. */
    suspend fun writeTags(post: PreparedPost): TagOutcome

    /** [PostWriteService.delete]. */
    suspend fun delete(id: String)
}
