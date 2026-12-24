package app.pubky.compose

import android.content.Context
import app.pubky.nexus.TimelinePost
import app.pubky.session.AccountFiles
import app.pubky.session.decodeRecord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File

/**
 * What a composer had when it was left: iOS `ComposerDraft`, for posts and articles. There is none of an edit, which is made again
 * from the post, and it holds no photo and no cover.
 */
data class ComposerDraft(
    val target: Target,
    val text: String,
    val tags: List<String> = emptyList(),
    /** What was typed as the next tag. */
    val tagDraft: String = "",
    /** An article's title, and [text] is its body; null for a post, which every [Target] but [Target.Post] is. */
    val articleTitle: String? = null,
) {
    /** What it was for, with the whole post it answers or reposts, so that it opens again without a request. */
    sealed interface Target {
        data object Post : Target

        data class Reply(val parent: TimelinePost) : Target {
            override fun toString(): String = "Reply(<redacted>)"
        }

        data class Repost(val original: TimelinePost) : Target {
            override fun toString(): String = "Repost(<redacted>)"
        }
    }

    /** Whether anything of it is worth keeping. */
    val hasContent: Boolean get() = (tags + text + tagDraft + articleTitle.orEmpty()).any { ComposeRules.trimmed(it).isNotEmpty() }

    override fun toString(): String = "ComposerDraft(<redacted>)"
}

/**
 * The one draft of each account, on this device only. A draft that is damaged, cannot be read or names another account counts as none,
 * and a write that fails is dropped. So does one of a kind only a later version knows: opened as a post, it could be published as one by
 * mistake. Its file stays until the next draft is written or removed. One instance per process.
 *
 * An explicit sign-out removes every draft ([app.pubky.account.AccountGraph]); a write must not come after it.
 */
class ComposerDraftStore(directory: File, ioDispatcher: CoroutineDispatcher = Dispatchers.IO) {
    /** Under `noBackupFilesDir`, as the session is: left out of cloud backup and device transfer. */
    constructor(context: Context) : this(File(context.noBackupFilesDir, "composer-drafts"))

    private val files = AccountFiles(directory, ioDispatcher)

    suspend fun read(pubky: String): ComposerDraft? = files.read(pubky) { decode(it, pubky) }

    suspend fun write(pubky: String, draft: ComposerDraft): Unit = files.write(pubky) { encode(draft, pubky) }

    suspend fun remove(pubky: String): Unit = files.remove(pubky)

    suspend fun removeOthers(pubky: String): Unit = files.removeOthers(pubky)

    suspend fun removeAll(): Unit = files.removeAll()

    /** Neither [parent] nor [original] for a post of its own. */
    @Serializable
    private class Saved(
        val pubky: String,
        /**
         * What the draft is for ([kindOf]), an article being a post with an [articleTitle]. Null in what a version before it saved. Whatever a later
         * version must not have opened as one of these needs a kind of its own.
         */
        val kind: String? = null,
        val text: String,
        val tags: List<String>,
        val tagDraft: String,
        val parent: TimelinePost? = null,
        val original: TimelinePost? = null,
        /** Missing for a post, and in what a version without an article editor saved. */
        val articleTitle: String? = null,
    )

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }

        /** In the files of every version: never change one. */
        fun kindOf(target: ComposerDraft.Target): String = when (target) {
            ComposerDraft.Target.Post -> "post"
            is ComposerDraft.Target.Reply -> "reply"
            is ComposerDraft.Target.Repost -> "repost"
        }

        fun encode(draft: ComposerDraft, pubky: String): ByteArray {
            val parent = (draft.target as? ComposerDraft.Target.Reply)?.parent
            val original = (draft.target as? ComposerDraft.Target.Repost)?.original
            val saved = Saved(pubky, kindOf(draft.target), draft.text, draft.tags, draft.tagDraft, parent, original, draft.articleTitle)
            return JSON.encodeToString(Saved.serializer(), saved).encodeToByteArray()
        }

        fun decode(bytes: ByteArray, pubky: String): ComposerDraft? {
            val json = decodeRecord(bytes) ?: return null
            val saved = try {
                JSON.decodeFromJsonElement(Saved.serializer(), json)
            } catch (_: SerializationException) {
                return null
            }
            if (saved.pubky != pubky) return null
            val target = when {
                saved.parent != null && saved.original != null -> return null
                saved.parent != null -> ComposerDraft.Target.Reply(saved.parent)
                saved.original != null -> ComposerDraft.Target.Repost(saved.original)
                else -> ComposerDraft.Target.Post
            }
            if (saved.kind != null && saved.kind != kindOf(target)) return null
            return ComposerDraft(target, saved.text, saved.tags, saved.tagDraft, saved.articleTitle)
        }
    }
}
