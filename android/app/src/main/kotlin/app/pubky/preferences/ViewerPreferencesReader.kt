package app.pubky.preferences

import app.pubky.posttext.InAppLinkResolver
import app.pubky.rustadapter.PublicReadException
import app.pubky.rustadapter.PublicReads
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import app.pubky.session.boolean
import app.pubky.session.decodeRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * What this app uses of the viewer's `settings.json`: iOS `SettingsDocument`, which holds all of it because iOS also writes
 * it. The defaults are those of an account that has no such file.
 */
data class ViewerSettings(
    /** `privacy.blurCensored`: moderated content is blurred until it is tapped. */
    val blursModerated: Boolean = true,
    /** Epoch milliseconds of the last change. */
    val updatedAt: Long = 0,
    val version: Long = 1,
    /** `privacy.showConfirm`: a web link asks "Leave Pubky?" before it opens. */
    val confirmsLinks: Boolean = true,
) {
    /** Web's conflict rule: a higher version, or the same version with a newer stamp. */
    fun isNewerThan(other: ViewerSettings): Boolean =
        version > other.version || (version == other.version && updatedAt > other.updatedAt)

    companion object {
        /** Null unless [text] is a JSON object. In one, whatever is missing or of another type has its default. */
        fun parse(text: String): ViewerSettings? {
            val json = decodeRecord(text.encodeToByteArray()) ?: return null
            val default = ViewerSettings()
            val privacy = json["privacy"] as? JsonObject
            return ViewerSettings(
                blursModerated = privacy?.boolean("blurCensored") ?: default.blursModerated,
                updatedAt = json.wholeNumber("updatedAt") ?: default.updatedAt,
                version = json.wholeNumber("version") ?: default.version,
                confirmsLinks = privacy?.boolean("showConfirm") ?: default.confirmsLinks,
            )
        }

        /** Another client may have written a fraction or an exponent, which iOS reads too. */
        private fun JsonObject.wholeNumber(key: String): Long? {
            val number = (this[key] as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
            return number.longOrNull ?: number.doubleOrNull?.toLong()
        }
    }
}

/** The settings file is there and is not a JSON object. */
class MalformedSettingsException : Exception()

/**
 * Reads the viewer's settings and mutes from their homeserver: the reading half of iOS `PreferencesSyncService`. Nothing here
 * writes. Each call is pinned to one login and throws whatever stopped it. [getPublic] is [PublicReads.get], or a test's
 * stand-in for it.
 */
class ViewerPreferencesReader(
    private val holder: SessionHolder,
    private val getPublic: suspend (url: String) -> String,
) {
    constructor(holder: SessionHolder, reads: PublicReads) : this(holder, reads::get)

    /**
     * The private v1 file or, only when there is none, the public 0.x one. Null when there is neither. iOS takes any
     * failure to read the 0.x file for its absence; here it is a failure, because the blur setting would be a guess.
     */
    suspend fun settings(login: SessionLogin): ViewerSettings? {
        val text = holder.perform(login) { it.getText("pubky://${login.owner}/priv/app.pubky/v1/settings.json") }
            ?: legacySettings(login.owner)
            ?: return null
        return ViewerSettings.parse(text) ?: throw MalformedSettingsException()
    }

    /** The public read has no session, so whoever uses the answer checks that the login has not ended. */
    private suspend fun legacySettings(pubky: String): String? = try {
        getPublic("pubky://$pubky/pub/pubky.app/settings.json")
    } catch (_: PublicReadException.NotFound) {
        null
    } catch (error: PublicReadException.Status) {
        // Gone is missing too. The session's read of the v1 file differs: there a 410 is a failure.
        if (error.code == 410) null else throw error
    }

    /**
     * The pubkys the viewer muted, one `{pubky}.json` each. There is no 0.x fallback: the migration moves them. An entry whose
     * name is no pubky is ignored, not a failure: it identifies nobody, and one stray file would withhold Home for good.
     */
    suspend fun mutes(login: SessionLogin): Set<String> =
        holder.perform(login) { it.listAll("pubky://${login.owner}/priv/social/v1/mutes/") }
            .map { it.trimEnd('/').substringAfterLast('/').removeSuffix(".json") }
            .filterTo(mutableSetOf(), InAppLinkResolver::isPubky)
}
