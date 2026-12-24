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
import kotlinx.serialization.json.JsonElement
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
data class SavedPreferences(
    /** As the viewer sees them, [unsent] included. */
    val settings: ViewerSettings? = null,
    val mutes: Set<String>? = null,
    /** What the viewer changed in [settings] and no homeserver is known to have yet. */
    val unsent: Map<ViewerSetting, Boolean> = emptyMap(),
    /**
     * Whether [settings] are all of a file the homeserver had. Otherwise some of them are defaults nobody chose: there was no file yet, or an
     * earlier build saved the copy, which read less of it; or a later one did, with a switch this one does not know; or the file could be read only
     * in part, and some are from before it. They can be shown, and never count against a file that is there.
     */
    val isWhole: Boolean = true,
) {
    override fun toString(): String = "SavedPreferences(<redacted>)"
}

/**
 * This device's copy of each account's [SavedPreferences], one file per account: iOS `UserDefaultsPreferencesStore`. It holds
 * no credential, so it is not encrypted. A copy that is damaged, cannot be read or names another account counts as none,
 * and a write that fails is dropped.
 *
 * One instance per process ([AccountFiles]). What a write dropped, the next read of the homeserver brings back, but for a change that
 * was not sent yet.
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
                putJsonArray("notificationsOff") { it.notificationsOff.forEach { off -> add(off.key) } }
                put("rest", it.rest)
            }
        }
        put("isWhole", preferences.isWhole)
        if (preferences.unsent.isNotEmpty()) {
            putJsonObject("unsent") { preferences.unsent.forEach { (setting, isOn) -> put(setting.key, isOn) } }
        }
        preferences.mutes?.let { mutes -> putJsonArray("mutes") { mutes.forEach { add(it) } } }
    }.toString().encodeToByteArray()

    /**
     * Null unless it is [pubky]'s and every field is what [encode] writes. This is the app's own file, so unlike a settings
     * document nothing in it is made up for: a guess could show whom the viewer muted.
     *
     * But a switch only a later build knows is skipped, where it is off and where its change was not sent. What is left is then not
     * [SavedPreferences.isWhole], so it replaces no file of the homeserver's, which may say more of that switch.
     */
    fun decode(bytes: ByteArray, pubky: String): SavedPreferences? {
        val json = decodeRecord(bytes) ?: return null
        if (json.string("pubky") != pubky) return null
        val settings = json["settings"]?.takeIf { it != JsonNull }?.let {
            settings(it as? JsonObject ?: return null) ?: return null
        }
        val mutes = json["mutes"]?.takeIf { it != JsonNull }?.let { strings(it) ?: return null }
        val changes = json["unsent"]?.let { it as? JsonObject ?: return null } ?: JsonObject(emptyMap())
        val unsent = changes.keys.mapNotNull(::settingOf).associateWith { changes.boolean(it.key) ?: return null }
        val names = changes.keys + (json["settings"] as? JsonObject)?.get("notificationsOff")?.let(::strings).orEmpty()
        val isWhole = if ("isWhole" in json) json.boolean("isWhole") ?: return null else false
        return SavedPreferences(settings, mutes, unsent, isWhole = isWhole && names.all { settingOf(it) != null })
    }

    private fun strings(element: JsonElement): Set<String>? = (element as? JsonArray ?: return null).mapTo(mutableSetOf()) {
        (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return null
    }

    /** Their names in the file are unique across its groups. */
    private fun settingOf(key: String): ViewerSetting? = ViewerSetting.entries.firstOrNull { it.key == key }

    private fun settings(json: JsonObject): ViewerSettings? = ViewerSettings(
        blursModerated = json.boolean("blursModerated") ?: return null,
        updatedAt = json.long("updatedAt") ?: return null,
        version = json.long("version") ?: return null,
        // Not in the copies of builds that did not read it yet: on, until the homeserver has answered.
        confirmsLinks = if ("confirmsLinks" in json) json.boolean("confirmsLinks") ?: return null else true,
        // Nor the rest of the file: as if it had none, until then.
        notificationsOff = json["notificationsOff"]
            ?.let { off -> (strings(off) ?: return null).mapNotNullTo(mutableSetOf(), ::settingOf) }.orEmpty(),
        rest = json["rest"]?.let { it as? JsonObject ?: return null } ?: JsonObject(emptyMap()),
    )
}
