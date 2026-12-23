package app.pubky.attachments

import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.SocialUri
import app.pubky.nexus.TimelinePost
import app.pubky.rustadapter.LegacyFileAddresses
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/**
 * Deletes the 0.x files of a post that is gone, each the blob first and then the record that names it: iOS's `FileDeletionService`.
 *
 * **A social v1 file is never deleted here.** Its address comes from its content, so another post, a cover or the avatar can have the same one,
 * and nothing here could tell.
 *
 * Only the viewer's own records and blobs, by [addresses], are ever asked for. A blob that another record known to
 * [app.pubky.nexus.NexusCache] names stays. A record whose blob is not known, or could not be deleted, stays too and still leads to it.
 *
 * Best effort, and nothing is told. Everything is sent as [login], and nothing once that or its [reader] has ended or the cache was cleared,
 * which would say no more what is shared.
 */
class LegacyFileDeletion(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val reader: NexusReader,
    private val addresses: LegacyFileAddresses,
    /** [app.pubky.rustadapter.PublicReads.get]. */
    private val getPublic: suspend (url: String) -> String,
) {
    /** [post] is one whose deletion the homeserver has accepted, and that nothing points at. */
    suspend fun deleteFiles(post: TimelinePost) {
        val records = post.details.attachments.orEmpty().toSet()
        try {
            for (record in records) {
                if (SocialUri.isV1Address(record) || !addresses.isRecord(record, login.owner)) continue
                val known = post.attachments.firstOrNull { it.uri == record }?.src
                deleteFile(record, known, records)
            }
        } catch (_: NexusException.Cancelled) {
            // The login has ended, or its cache was cleared.
        }
    }

    private suspend fun deleteFile(record: String, known: String?, batch: Set<String>) {
        val blob = known ?: reader.read { repository, epoch -> repository.cache.blobOf(record, epoch) } ?: storedBlob(record) ?: return
        if (SocialUri.isV1Address(blob) || !addresses.isBlob(blob, login.owner)) return
        val isShared = reader.read { repository, epoch -> repository.cache.isBlobUsed(blob, outside = batch, epoch) }
        if (!isShared && !delete(blob)) return
        if (delete(record)) reader.read { repository, epoch -> repository.cache.forgetFile(record, epoch) }
    }

    private suspend fun delete(url: String): Boolean = holder.deleteRepeatedly(login, url) { reader.isOpen }

    /** What the record itself names; null when it is gone or cannot be read, or the login has ended: a public read does not ask [holder]. */
    private suspend fun storedBlob(record: String): String? {
        if (!holder.isCurrent(login) || !reader.isOpen) return null
        return try {
            NexusClient.json.decodeFromString(Record.serializer(), getPublic(record)).src
        } catch (_: PublicReadException) {
            null
        } catch (_: SerializationException) {
            null
        }
    }

    @Serializable
    private class Record(val src: String)
}
