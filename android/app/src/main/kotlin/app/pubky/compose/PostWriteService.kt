package app.pubky.compose

import app.pubky.nexus.SocialUri.PostRef
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.InvalidObjectException
import app.pubky.rustadapter.PostFile
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.NotSignedInException
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * A post, or an edit of one, ready to send. It is made once per attempt and kept until it is accepted: its id is the time it
 * was made, so sending the same one again overwrites it, where making it again would publish a second. A change of the text or
 * the tags is another attempt.
 */
data class PreparedPost(
    /** The login it was made in, and the only one it is sent as. */
    val login: SessionLogin,
    val version: PostVersion,
    /** The text as it is stored: trimmed. */
    val content: String,
    val kind: PostKind,
    /** The post this one answers. */
    val parentUrl: String?,
    /** The post this one reposts or quotes. */
    val repostedUrl: String?,
    /** The files the post has, by their URLs. */
    val attachments: List<String>,
    /** The tags to write once the post is accepted, as they are stored. None for an edit. */
    val tagLabels: List<String>,
) {
    /** A repost with nothing of its own, whose tags go on the post it reposts, as on web and iOS. */
    val isPlainRepost: Boolean get() = repostedUrl != null && content.isEmpty() && attachments.isEmpty()

    val tagTarget: String get() = repostedUrl.takeIf { isPlainRepost } ?: version.url

    override fun toString(): String = "PreparedPost(<redacted>)"
}

/** Which tags of a post were written. One that was not does not undo the post. */
data class TagOutcome(val written: List<String>, val failed: List<String>) {
    override fun toString(): String = "TagOutcome(<redacted>)"
}

/**
 * Writes posts, replies, reposts, edits and deletions to the signed-in user's homeserver: iOS's `PostWriteService` over the
 * part of `SocialWriteService` it needs. One is made for one [login], and everything it sends goes through [SessionHolder.perform]
 * as that login: once it has ended nothing more is written, not even after a new sign-in to the same pubky.
 *
 * Failures are [WriteException]s; a cancelled caller gets its cancellation. Only the debug build constructs one:
 * over a scripted session for the synthetic feed, and for its real account ([app.pubky.account.AccountGraph.composers]).
 */
class PostWriteService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val objects: SocialObjects,
) : PostWrites {
    override val limits = ComposeLimits.from(objects.validationLimitsJson())

    override fun storedLabel(label: String): String? = objects.tagLabel(label)

    /**
     * Makes a post; nothing is sent. [parent] makes it a reply and [original] a repost. Only a repost and a post with
     * [attachments] may have no text. The attachments keep their order; [app.pubky.attachments.AttachmentPublisher] uploads them.
     * [WriteException.Rejected] for a text that is empty or too long, a tag that is no valid label, or too many tags.
     */
    override fun prepare(
        content: String,
        parent: PostRef?,
        original: PostRef?,
        explicitTags: List<String>,
        attachments: List<PostAttachment>,
    ): PreparedPost {
        checkLength(content, mayBeEmpty = original != null || attachments.isNotEmpty())
        val explicit = explicitTags.map { objects.tagLabel(it) ?: throw WriteException.Rejected() }.distinct()
        if (explicit.size > limits.tags) throw WriteException.Rejected()
        return built {
            val kind = ComposeRules.inferKind(ComposeRules.trimmed(content), attachments.map { it.mimeType })
            val parentUrl = parent?.let { objects.postUrl(it.author, it.id) }
            val originalUrl = original?.let { objects.postUrl(it.author, it.id) }
            val version = objects.createPost(login.owner, content, kind.wire, parentUrl, originalUrl, attachments.map { PostFile(it.url, it.name) })
            val hashtags = ComposeRules.hashtagLabels(StoredPost.read(version.json).content, objects::tagLabel)
            prepared(version, ComposeRules.mergeTagLabels(explicit, hashtags, limits.tags))
        }
    }

    /**
     * Makes the next version of [post] with another text; it is read, nothing is written. All else in it stays as the newest
     * stored version has it, its kind included, and no tags are written. Only a post that has files may be left without text.
     * [WriteException.Rejected] for another user's post, and for an article or a collection, which have edits of their own.
     */
    override suspend fun prepareEdit(post: PostRef, content: String): PreparedPost {
        if (post.author != login.owner) throw WriteException.Rejected()
        checkLength(content, mayBeEmpty = true)
        val versions = send { it.listAll(publicVersions(post.id)) }.mapNotNull { url -> objects.editId(url, post.id)?.let { it to url } }
        // The ids are times, and sort as such.
        val (editId, url) = versions.maxByOrNull { it.first } ?: throw WriteException.TryAgain(404)
        val stored = send { it.getText(url) } ?: throw WriteException.TryAgain(404)
        return built {
            val head = StoredPost.read(stored)
            if (head.kindOrNull == null) throw WriteException.Rejected()
            checkLength(content, mayBeEmpty = head.attachments.isNotEmpty())
            prepared(objects.editPost(login.owner, post.id, editId, stored, content), tagLabels = emptyList())
        }
    }

    /**
     * Sends [post]. After any failure it can be sent again as it is, whether or not the first one arrived.
     * [WriteException.NotSignedIn] for a post made in another login, also one of the same pubky.
     */
    override suspend fun publish(post: PreparedPost) {
        checkLogin(post)
        send { it.putText(post.version.versionUrl, post.version.json) }
    }

    /**
     * Writes the tags of a [post] that was accepted, one after the other. One that fails is reported, and the next is tried.
     * [WriteException.NotSignedIn] as for [publish]; when the login ends on the way, the tags not written yet have failed.
     */
    override suspend fun writeTags(post: PreparedPost): TagOutcome {
        checkLogin(post)
        val (written, failed) = post.tagLabels.partition { label ->
            try {
                val tag = built { objects.createTag(login.owner, post.tagTarget, label) }
                send { it.putText(tag.url, tag.json) }
                true
            } catch (_: WriteException) {
                false
            }
        }
        return TagOutcome(written, failed)
    }

    /** [publish], and only once that has succeeded [writeTags]. */
    suspend fun publishAndTag(post: PreparedPost): TagOutcome {
        publish(post)
        return writeTags(post)
    }

    /**
     * Deletes the user's post [id]: its 0.x file and every version, public and private, in the order the specs plan. What is
     * already gone counts as deleted, so after a failure the same call goes on from there.
     */
    override suspend fun delete(id: String) {
        val public = send { it.listAll(publicVersions(id)) }
        val private = send { it.listAll(built { objects.privatePostUrl(login.owner, id) } + "/") }
        for (url in built { objects.postDeletion(login.owner, id, public, private) }) {
            send { it.deleteIfThere(url) }
        }
    }

    private fun publicVersions(id: String) = built { objects.postUrl(login.owner, id) } + "/"

    private fun checkLogin(post: PreparedPost) {
        if (post.login != login) throw WriteException.NotSignedIn()
    }

    private fun checkLength(content: String, mayBeEmpty: Boolean) {
        val length = ComposeRules.specsLength(content)
        if (length > limits.postLength || (length == 0 && !mayBeEmpty)) throw WriteException.Rejected()
    }

    private fun prepared(version: PostVersion, tagLabels: List<String>): PreparedPost {
        val stored = StoredPost.read(version.json)
        return PreparedPost(
            login = login,
            version = version,
            content = stored.content,
            kind = stored.kindOrNull ?: throw InvalidObjectException(),
            parentUrl = stored.parent,
            repostedUrl = stored.embed,
            attachments = stored.attachments.map { it.uri },
            tagLabels = tagLabels,
        )
    }

    /** The only way to the homeserver: as [login], or not at all. */
    private suspend fun <T> send(call: suspend (GrantSession) -> T): T = holder.write(login, call)
}

/** [SessionHolder.perform] as [login], or not at all, whose failures are [WriteException]s. */
internal suspend fun <T> SessionHolder.write(login: SessionLogin, call: suspend (GrantSession) -> T): T = try {
    perform(login, call)
} catch (_: NotSignedInException) {
    throw WriteException.NotSignedIn()
} catch (error: GrantException) {
    throw writeException(error)
}

/** What is already gone counts as deleted. */
internal suspend fun GrantSession.deleteIfThere(url: String) {
    try {
        delete(url)
    } catch (_: GrantException.NotFound) {
        // Gone, or never there.
    }
}

/** An object the crate refuses is a [WriteException.Rejected]. */
internal inline fun <T> built(build: () -> T): T = try {
    build()
} catch (_: InvalidObjectException) {
    throw WriteException.Rejected()
} catch (_: SerializationException) {
    throw WriteException.Rejected()
}

/** What the app reads of a post's stored JSON. It never writes this back: the crate edits the JSON itself. */
@Serializable
private data class StoredPost(
    val content: String,
    val kind: String,
    val parent: String? = null,
    val embed: String? = null,
    val attachments: List<Attachment> = emptyList(),
) {
    override fun toString(): String = "StoredPost(<redacted>)"

    @Serializable
    data class Attachment(val uri: String)

    val kindOrNull: PostKind? get() = PostKind.entries.firstOrNull { it.wire == kind }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        fun read(json: String): StoredPost = JSON.decodeFromString(serializer(), json)
    }
}
