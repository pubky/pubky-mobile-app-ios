package app.pubky.preferences

import android.content.Context
import app.pubky.session.AccountFiles
import app.pubky.session.boolean
import app.pubky.session.decodeRecord
import app.pubky.session.long
import app.pubky.session.string
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File

/** What is known of one account's preferences. A half is null until it has been read once. */
data class SavedPreferences(val settings: ViewerSettings? = null, val mutes: Set<String>? = null)

/**
 * This device's copy of each account's [SavedPreferences], one file per account: iOS `UserDefaultsPreferencesStore`. It holds
 * no credential, so it is not encrypted. A copy that is damaged, cannot be read or names another account counts as none,
 * and a write that fails is dropped.
 *
 * One instance per process ([AccountFiles]). What a write dropped, the next read of the homeserver brings back.
 */
class ViewerPreferencesStore(directory: File, ioDispatcher: CoroutineDispatcher = Dispatchers.IO) {
    /** Under `noBackupFilesDir`, as the session is: left out of cloud backup and device transfer. */
    constructor(context: Context) : this(File(context.noBackupFilesDir, "viewer-preferences"))

    private val files = AccountFiles(directory, ioDispatcher)

    suspend fun read(pubky: String): SavedPreferences? = files.read(pubky) { ViewerPreferencesCoding.decode(it, pubky) }

    suspend fun write(pubky: String, preferences: SavedPreferences): Unit =
        files.write(pubky) { ViewerPreferencesCoding.encode(preferences, pubky) }

    /** Removes every account's copy but [pubky]'s. */
    suspend fun removeOthers(pubky: String): Unit = files.removeOthers(pubky)

    /** For an explicit sign-out and nothing else. */
    suspend fun removeAll(): Unit = files.removeAll()
}

internal object ViewerPreferencesCoding {
    fun encode(preferences: SavedPreferences, pubky: String): ByteArray = buildJsonObject {
        put("pubky", pubky)
        preferences.settings?.let {
            putJsonObject("settings") {
                put("blursModerated", it.blursModerated)
                put("updatedAt", it.updatedAt)
                put("version", it.version)
                put("confirmsLinks", it.confirmsLinks)
            }
        }
        preferences.mutes?.let { mutes -> putJsonArray("mutes") { mutes.forEach { add(it) } } }
    }.toString().encodeToByteArray()

    /**
     * Null unless it is [pubky]'s and every field is what [encode] writes. This is the app's own file, so unlike a settings
     * document nothing in it is made up for: a guess could show whom the viewer muted.
     */
    fun decode(bytes: ByteArray, pubky: String): SavedPreferences? {
        val json = decodeRecord(bytes) ?: return null
        if (json.string("pubky") != pubky) return null
        val settings = json["settings"]?.takeIf { it != JsonNull }?.let {
            settings(it as? JsonObject ?: return null) ?: return null
        }
        val mutes = json["mutes"]?.takeIf { it != JsonNull }?.let { element ->
            (element as? JsonArray ?: return null).mapTo(mutableSetOf()) {
                (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return null
            }
        }
        return SavedPreferences(settings, mutes)
    }

    private fun settings(json: JsonObject): ViewerSettings? = ViewerSettings(
        blursModerated = json.boolean("blursModerated") ?: return null,
        updatedAt = json.long("updatedAt") ?: return null,
        version = json.long("version") ?: return null,
        // Not in the copies of builds that did not read it yet: on, until the homeserver has answered.
        confirmsLinks = if ("confirmsLinks" in json) json.boolean("confirmsLinks") ?: return null else true,
    )
}
