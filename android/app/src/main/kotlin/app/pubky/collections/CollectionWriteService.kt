package app.pubky.collections

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparedAttachment
import app.pubky.attachments.UploadedAttachment
import app.pubky.compose.PostKind
import app.pubky.compose.PreparedPost
import app.pubky.compose.WriteException
import app.pubky.compose.built
import app.pubky.compose.write
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.SocialUri
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.rustadapter.CollectionValue
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Why a collection was not written: iOS `CollectionWriteError`, with its words for a change of the members and for a new collection. */
sealed class CollectionException(@param:StringRes val membershipMessage: Int, @param:StringRes val createMessage: Int) : Exception() {
    /** Its content breaks a rule. */
    class Rule(val reason: CollectionRefusal) : CollectionException(reason.message, reason.message)

    /** It is not on the homeserver, or deleted. */
    class NotFound : CollectionException(R.string.collection_not_found, R.string.collection_create_failed)

    /** What is on the homeserver is no collection. */
    class InvalidContent : CollectionException(R.string.collection_invalid, R.string.collection_create_failed)

    /** Its cover was not stored, and nothing was sent after it. */
    class Cover(isSignedOut: Boolean) : CollectionException(
        R.string.collection_update_failed,
        if (isSignedOut) R.string.collection_session_expired else R.string.collection_cover_failed,
    )

    /** The specs, the homeserver or the session refused. */
    class Write(val error: WriteException) : CollectionException(
        R.string.collection_update_failed,
        if (error is WriteException.NotSignedIn) R.string.collection_session_expired else R.string.collection_create_failed,
    )
}

/** What the homeserver has of a collection now, and whether this write changed it: not when it had the change already. */
data class MembershipWrite(val content: String, val isChanged: Boolean) {
    override fun toString(): String = "MembershipWrite(<redacted>)"
}

/** A new collection, and its cover as it was uploaded. */
class CreatedCollection(val post: PreparedPost, val cover: UploadedAttachment?)

/** Creates collections and changes what is in them. [CollectionWriteService] is the app's. Failures are [CollectionException]s. */
interface CollectionWrites {
    val limits: CollectionLimits

    /** Stores a new collection holding [items], in this order, and before it its [cover]. */
    suspend fun create(name: String, description: String, layout: CollectionLayout, items: List<PostRef>, cover: PreparedAttachment? = null): CreatedCollection

    /** Puts [item] into the viewer's collection [id], or takes it out. */
    suspend fun setMembership(item: PostRef, id: String, isMember: Boolean): MembershipWrite
}

/**
 * Collections on the signed-in user's homeserver: iOS's `CollectionWriteService`. What they may hold is [CollectionRules]', and the crate
 * builds the post. As [app.pubky.compose.PostWriteService] it is made for one [login] and sends nothing once that has ended.
 *
 * Every write of one login has to wait for the one before ([CollectionCuration]): each reads the collection and stores it whole.
 */
class CollectionWriteService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val objects: SocialObjects,
    /** [app.pubky.attachments.AttachmentPublisher.uploadAlone] of the login. Null uploads no cover. */
    private val uploadCover: (suspend (PreparedAttachment) -> String)? = null,
) : CollectionWrites {
    override val limits = CollectionLimits.from(objects.validationLimitsJson())
    private val rules = CollectionRules(limits)

    /** Fair: whoever asks first is first. */
    private val oneAtATime = Mutex()

    /**
     * Runs [block] in turn with the writes: one under way ends first, a new collection with its cover, and those asked for meanwhile wait. They go on
     * behind a sheet that was closed, so the account's deletion needs this; on iOS it does not wait for them.
     */
    suspend fun exclusively(block: suspend () -> Unit) = oneAtATime.withLock { block() }

    /**
     * What the form says is checked first, so that nothing is uploaded for a collection that is refused. A cover that was uploaded stays when the
     * post is refused, as on web and iOS: another post can have the same file, and the next try finds it there.
     */
    override suspend fun create(name: String, description: String, layout: CollectionLayout, items: List<PostRef>, cover: PreparedAttachment?): CreatedCollection = oneAtATime.withLock {
        val members = writing { items.map { CollectionEnvelope.Item(postUrl(it)) } }
        val uncovered = ruled { rules.normalize(CollectionEnvelope(name, description, members, cover = null, layout)) }
        val uploaded = cover?.let { upload(it) }
        val envelope = if (uploaded == null) uncovered else ruled { rules.normalize(uncovered.copy(cover = uploaded.url)) }
        writing {
            val post = prepared(built { objects.createCollection(login.owner, envelope.toValue()) })
            put(post)
            CreatedCollection(post, uploaded)
        }
    }

    private suspend fun upload(cover: PreparedAttachment): UploadedAttachment = try {
        // It stays whatever comes after it, so whether it was there before does not matter.
        UploadedAttachment(login, cover, checkNotNull(uploadCover)(cover), wasAbsent = false)
    } catch (error: WriteException) {
        throw CollectionException.Cover(isSignedOut = error is WriteException.NotSignedIn)
    } catch (_: PreparationException) {
        throw CollectionException.Cover(isSignedOut = false)
    }

    /**
     * Reads the newest version from the homeserver, whatever Nexus or this device knows, and stores the next one with nothing but the
     * members changed: what another client put in meanwhile stays, and so do the notes, a lock, and what the app does not know. When the
     * change is there already nothing is sent.
     */
    override suspend fun setMembership(item: PostRef, id: String, isMember: Boolean): MembershipWrite = oneAtATime.withLock {
        val (editId, json) = try {
            newestVersion(id)
        } catch (error: WriteException) {
            throw if (error is WriteException.TryAgain && error.status == 404) CollectionException.NotFound() else CollectionException.Write(error)
        }
        val content = contentOf(json) ?: throw CollectionException.InvalidContent()
        if (content == NexusPostDetails.TOMBSTONE_CONTENT) throw CollectionException.NotFound()
        val stored = rules.parse(content) ?: throw CollectionException.InvalidContent()
        val uri = writing { postUrl(item) }
        val changed = ruled { if (isMember) rules.adding(uri, stored) else rules.removing(uri, stored) }
        if (changed.items == stored.items) return@withLock MembershipWrite(content, isChanged = false)
        writing {
            val post = prepared(built { objects.editCollection(login.owner, id, editId, json, changed.toValue()) })
            put(post)
            MembershipWrite(post.content, isChanged = true)
        }
    }

    private suspend fun newestVersion(id: String): Pair<String, String> {
        val directory = built { objects.postUrl(login.owner, id) } + "/"
        val versions = holder.write(login) { it.listAll(directory) }.mapNotNull { url -> objects.editId(url, id)?.let { it to url } }
        // The ids are times, and sort as such.
        val (editId, url) = versions.maxByOrNull { it.first } ?: throw WriteException.TryAgain(404)
        return editId to (holder.write(login) { it.getText(url) } ?: throw WriteException.TryAgain(404))
    }

    private suspend fun put(post: PreparedPost) = holder.write(login) { it.putText(post.version.versionUrl, post.version.json) }

    private fun postUrl(post: PostRef): String = built { objects.postUrl(post.author, post.id) }

    private fun prepared(version: PostVersion) = PreparedPost(
        login = login,
        version = version,
        content = contentOf(version.json) ?: throw WriteException.Rejected(),
        kind = PostKind.COLLECTION,
        parentUrl = null,
        repostedUrl = null,
        attachments = emptyList(),
        tagLabels = emptyList(),
    )

    private fun CollectionEnvelope.toValue() = CollectionValue(
        name = name,
        description = description.ifEmpty { null },
        items = items.map { CollectionValue.Item(canonical(it.uri), it.note) },
        cover = cover,
        layout = layout.wire,
    )

    /** A post or a profile under its v1 address, whichever it had; anything else as it is. */
    private fun canonical(uri: String): String {
        val parts = SocialUri.parse(uri) ?: return uri
        return when {
            parts.path in PROFILE_PATHS -> objects.profileUrl(parts.authority)
            POST_PATHS.any(parts.path::startsWith) -> SocialUri.post(uri)?.let { objects.postUrl(it.author, it.id) } ?: uri
            else -> uri
        }
    }

    private companion object {
        /** Another app's posts are left as they are named. */
        val POST_PATHS = listOf("/pub/pubky.app/posts/", "/pub/social/v1/posts/", "/priv/social/v1/posts/")
        val PROFILE_PATHS = setOf("/pub/pubky.app/profile.json", "/pub/social/v1/profile.json")

        inline fun <T> ruled(apply: () -> T): T = try {
            apply()
        } catch (error: CollectionRuleException) {
            throw CollectionException.Rule(error.reason)
        }

        inline fun <T> writing(write: () -> T): T = try {
            write()
        } catch (error: WriteException) {
            throw CollectionException.Write(error)
        }

        fun contentOf(json: String): String? = try {
            ((Json.parseToJsonElement(json) as? JsonObject)?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.content
        } catch (_: SerializationException) {
            null
        }
    }
}
