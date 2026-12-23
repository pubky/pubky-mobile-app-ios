package app.pubky.notifications

import app.pubky.rustadapter.PublicReadException
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import app.pubky.session.decodeRecord
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** The file of the read mark is there and holds no time. */
class MalformedLastReadException : Exception()

/**
 * Until when the viewer has read their notifications, in Unix milliseconds, as web and iOS share it on their homeserver: `fetchLastRead`
 * and `pushLastRead` of iOS's `PreferencesSyncService`. Made for one [login], and asks and sends nothing as it once that has ended. Each call throws
 * whatever stopped it. [getPublic] is [app.pubky.rustadapter.PublicReads.get], or a test's stand-in for it.
 */
class LastReadService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val getPublic: suspend (url: String) -> String,
) {
    private val url = "pubky://${login.owner}/priv/app.pubky/v1/last_read.json"

    /** Whether the login goes on. */
    val isCurrent: Boolean get() = holder.isCurrent(login)

    /**
     * The private v1 mark or, only when there is none, the public 0.x one. Null when there is neither. iOS takes any failure to read the
     * 0.x mark for its absence; here it is a failure, because an older mark could then be written in place of a later one.
     */
    suspend fun read(): Long? {
        val text = holder.perform(login) { it.getText(url) } ?: legacy() ?: return null
        val timestamp = decodeRecord(text.encodeToByteArray())?.get("timestamp") as? JsonPrimitive
        return timestamp?.takeIf { !it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: throw MalformedLastReadException()
    }

    private suspend fun legacy(): String? = try {
        getPublic("pubky://${login.owner}/pub/pubky.app/last_read")
    } catch (_: PublicReadException.NotFound) {
        null
    } catch (error: PublicReadException.Status) {
        if (error.code == 410) null else throw error
    }

    /** Whoever calls it has read the mark there, and this one is later. */
    suspend fun write(timestamp: Long) {
        require(timestamp > 0)
        holder.perform(login) { it.putText(url, """{"timestamp":$timestamp}""") }
    }
}
